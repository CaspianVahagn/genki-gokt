package genki.cli

import genki.tui.Headless
import genki.tui.key
import go.charm.land.bubbletea.v2.PasteMsg
import go.github.com.charmbracelet.x.ansi.strip
import go.os.FileMode
import go.os.getenv
import go.os.mkdirTemp
import go.os.removeAll
import go.os.setenv
import go.os.unsetenv
import go.os.writeFile
import kotlin.test.*

// Headless tests of P9-03: the repo form (add and edit, the credential rules, the order of the add and its failures), Build now on Builds,
// the roles, and the paste into the masked credential field. Spec: docs/spec/09-tui.md ("Add and edit a repo", "Build now", "Paste").
// Helpers: TuiScreensTest.kt (FakeApi, startedModel, pressKey, typeText, settle), TuiPolishTest.kt (sized, auditApi).

// A paste as the terminal delivers it (bracketed paste: one message with the text).
fun pasteOf(text: String): PasteMsg {
    val p = PasteMsg()
    p.content = text
    return p
}

// The bullets of a masked field as drawn.
fun countBullets(frame: String): Int {
    var n = 0
    for (c in strip(frame)) {
        if (c == '•') n++
    }
    return n
}

// Every line of a frame fits the terminal and the frame has exactly its height (the check of TuiPolishTest, with the height exact).
fun assertFrameFits(f: String, w: Int, hgt: Int, label: String) {
    val lines = strip(f).split("\n")
    assertEquals(hgt, lines.size, label + " has " + lines.size.toString() + " lines at " + w.toString() + "x" + hgt.toString() + ":\n" + strip(f))
    for (l in lines) assertTrue(l.runeCount() <= w, label + " line too wide at " + w.toString() + ": " + l)
}

// Opens the add form as an admin: Repos (menu 2), then n.
fun adminAddForm(api: FakeApi): Headless {
    api.admin = true
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "n")
    return h
}

// Fills the add form: name, URL, branch and source as prefilled, the credential typed (the last field).
fun fillAddForm(h: Headless, name: String, url: String, cred: String) {
    typeText(h, name)
    pressKey(h, "tab")
    typeText(h, url)
    pressKey(h, "tab")
    pressKey(h, "tab")
    pressKey(h, "tab")
    typeText(h, cred)
}

@Test
fun addingARepoRunsTheStepsInOrderAndOpensTheBuildLog() {
    val api = FakeApi()
    val h = adminAddForm(api)
    var f = h.frame()
    assertTrue(f.contains("New repo") && f.contains("main") && f.contains("build"), f)
    fillAddForm(h, "newrepo", "https://git.test/new.git", "gk_cred_value")
    f = h.frame()
    assertFalse(f.contains("gk_cred"), "the credential is masked: " + f)
    assertEquals("gk_cred_value".runeCount(), countBullets(f))

    // enter on the credential: create, put the secret with the repo id, patch the name, build; the log of the build opens
    pressKey(h, "enter")
    assertEquals(
        listOf("create newrepo https://git.test/new.git main build", "put GIT_CREDENTIAL 3", "patch 3 cred=GIT_CREDENTIAL;", "build 3 "),
        api.calls,
    )
    assertEquals(listOf("GIT_CREDENTIAL|3|gk_cred_value"), api.puts)
    f = h.frame()
    assertTrue(f.contains("newrepo ─ agent build #21"), "the build log is open: " + f)
    assertFalse(f.contains("gk_cred_value"), "the credential is not drawn: " + f)
    assertEquals("", stateOf(h).repoCredField.value, "the credential left the state on submit")

    // q: back to the builds of the new repo, reloaded
    pressKey(h, "q")
    assertTrue(h.frame().contains("newrepo ─ agent builds"), h.frame())
}

@Test
fun addWithSourceUploadDoesNotBuild() {
    val api = FakeApi()
    val h = adminAddForm(api)
    typeText(h, "uprepo")
    pressKey(h, "tab")
    typeText(h, "https://git.test/up.git")
    pressKey(h, "tab")
    pressKey(h, "tab")
    // the source is prefilled build: replace it with upload
    for (i in 0 until 5) pressKey(h, "backspace")
    typeText(h, "upload")
    pressKey(h, "tab")
    pressKey(h, "enter")
    assertEquals(listOf("create uprepo https://git.test/up.git main upload"), api.calls)
    val f = h.frame()
    assertTrue(f.contains("Last run") && f.contains("uprepo"), "back on Repos with the new repo: " + f)
}

@Test
fun escOnTheFormDropsTheCredential() {
    val api = FakeApi()
    val h = adminAddForm(api)
    fillAddForm(h, "escrepo", "https://git.test/e.git", "gk_cred_escape")
    assertEquals("gk_cred_escape", stateOf(h).repoCredField.value)
    pressKey(h, "esc")
    assertTrue(h.frame().contains("Last run"), h.frame())
    assertEquals("", stateOf(h).repoCredField.value, "esc drops the credential")
    assertEquals(listOf<String>(), api.calls)
}

@Test
fun aFailedCreateKeepsTheFormAndAsksForTheCredentialAgain() {
    val api = FakeApi()
    api.createError = "repo name taken"
    val h = adminAddForm(api)
    fillAddForm(h, "demo2", "https://git.test/x.git", "gk_cred_value")
    pressKey(h, "enter")
    val f = h.frame()
    assertTrue(f.contains("New repo") && f.contains("repo name taken") && f.contains("type it again"), f)
    assertFalse(f.contains("gk_cred"), f)
    assertEquals(listOf<String>(), api.calls, "nothing after a failed create")
    assertEquals("", stateOf(h).repoCredField.value, "the credential is not kept after a failure")
}

@Test
fun aFailureAfterTheCreateLeavesForReposWithTheNotice() {
    val api = FakeApi()
    api.putError = "vault is sealed"
    val h = adminAddForm(api)
    fillAddForm(h, "halfrepo", "https://git.test/h.git", "gk_cred_value")
    pressKey(h, "enter")
    val f = h.frame()
    assertTrue(f.contains("repo added, but credential failed: vault is sealed"), f)
    assertTrue(f.contains("Last run") && f.contains("halfrepo"), "Repos, reloaded with the repo: " + f)
    assertFalse(f.contains("gk_cred"), f)
    assertEquals(listOf("create halfrepo https://git.test/h.git main build"), api.calls, "no build after the failed credential")
}

@Test
fun aFailedBuildAfterTheAddLeavesForReposWithTheNotice() {
    val api = FakeApi()
    api.buildError = "no builder"
    val h = adminAddForm(api)
    fillAddForm(h, "nobuild", "https://git.test/n.git", "")
    pressKey(h, "enter")
    val f = h.frame()
    assertTrue(f.contains("repo added, but build failed: no builder"), f)
    assertTrue(f.contains("Last run"), f)
}

@Test
fun editSendsOnlyTheChangedFields() {
    val api = FakeApi()
    api.admin = true
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "e")
    var f = h.frame()
    assertTrue(f.contains("Edit demo") && f.contains("current credential: none"), f)
    assertFalse(f.contains("Name"), "the name is not in the edit form: " + f)

    // the branch changes, nothing else: one PATCH with defaultBranch, no credential call
    pressKey(h, "tab")
    for (i in 0 until 4) pressKey(h, "backspace")
    typeText(h, "trunk")
    pressKey(h, "enter")
    pressKey(h, "enter")
    pressKey(h, "enter")
    assertEquals(listOf("patch 1 branch=trunk;"), api.calls)
    assertTrue(h.frame().contains("Last run"), h.frame())
}

@Test
fun anEmptyCredentialInEditChangesNothing() {
    val api = FakeApi()
    api.admin = true
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "e")
    for (i in 0 until 4) pressKey(h, "enter")
    assertEquals(listOf<String>(), api.calls, "nothing changed, nothing sent")
    assertTrue(h.frame().contains("Last run"), h.frame())
}

@Test
fun aNewCredentialInEditReplacesTheStoredOne() {
    val api = FakeApi()
    api.admin = true
    api.repoCredName = "GIT_CREDENTIAL"
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "e")
    assertTrue(h.frame().contains("current credential: stored"), h.frame())
    for (i in 0 until 3) pressKey(h, "tab")
    typeText(h, "gk_new_value")
    assertFalse(h.frame().contains("gk_new"), h.frame())
    pressKey(h, "enter")
    assertEquals(listOf("put GIT_CREDENTIAL 1", "patch 1 cred=GIT_CREDENTIAL;"), api.calls)
    assertEquals(listOf("GIT_CREDENTIAL|1|gk_new_value"), api.puts)
    assertEquals("", stateOf(h).repoCredField.value)
}

@Test
fun aDashInEditRemovesTheCredential() {
    val api = FakeApi()
    api.admin = true
    api.repoCredName = "GIT_CREDENTIAL"
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "e")
    for (i in 0 until 3) pressKey(h, "tab")
    typeText(h, "-")
    pressKey(h, "enter")
    // the PATCH clears the name first, then the stored secret of that name is deleted
    assertEquals(listOf("patch 1 cred=;", "delete GIT_CREDENTIAL 1"), api.calls)
}

@Test
fun aMissingKeyFileIsANoticeAndNothingIsSent() {
    val api = FakeApi()
    val h = adminAddForm(api)
    fillAddForm(h, "keyrepo", "git@git.test:k.git", "@/nonexistent/genki-key-file")
    pressKey(h, "enter")
    val f = h.frame()
    assertTrue(f.contains("cannot read the key file /nonexistent/genki-key-file"), f)
    assertTrue(f.contains("New repo"), "the form stays: " + f)
    assertEquals(listOf<String>(), api.calls, "nothing sent")
}

@Test
fun anAtPathSendsTheFileContentUnchanged() {
    val home = mkdirTemp("", "genki-repo-form-home-")
    val oldHome = getenv("HOME")
    try {
        setenv("HOME", home)
        writeFile(home + "/deploy_key", "-----BEGIN TEST KEY-----\nabc123\n".toByteArray(), FileMode("600".toInt(8)))
        val api = FakeApi()
        val h = adminAddForm(api)
        fillAddForm(h, "sshrepo", "git@git.test:s.git", "@~/deploy_key")
        pressKey(h, "enter")
        // the content goes to the secret as it is, final line break included; the frames never show it
        assertEquals(listOf("GIT_CREDENTIAL|3|-----BEGIN TEST KEY-----\nabc123\n"), api.puts)
        assertFalse(h.frame().contains("BEGIN TEST"), h.frame())
    } finally {
        setenv("HOME", oldHome)
        removeAll(home)
    }
}

@Test
fun nAndEAreForAdminsAndBuildIsForMaintainers() {
    val api = FakeApi()
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "n")
    var f = h.frame()
    assertTrue(f.contains("repos are added by admins") && !f.contains("New repo"), f)
    pressKey(h, "e")
    f = h.frame()
    assertTrue(f.contains("repos are edited by admins") && !f.contains("Edit demo"), f)
    assertFalse(f.contains("n new repo"), "the hint is not offered to a non-admin: " + f)

    // a viewer of the repo: no build now, a notice
    val viewer = FakeApi()
    viewer.role = "viewer"
    val hv = startedModel(fakeEnv(viewer), CREDS)
    pressKey(hv, "a")
    pressKey(hv, "b")
    f = hv.frame()
    assertTrue(f.contains("viewers cannot build agents (maintainer role needed)"), f)
    assertFalse(f.contains("b build now"), f)
    assertEquals(listOf<String>(), viewer.calls)
}

@Test
fun maintainerBuildNowOpensTheLogOfTheBuild() {
    val api = FakeApi()
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "a")
    assertTrue(h.frame().contains("b build now"), h.frame())
    pressKey(h, "b")
    assertEquals(listOf("build 1 "), api.calls)
    assertTrue(h.frame().contains("demo ─ agent build #21"), h.frame())
}

@Test
fun aPasteLandsInTheMaskedCredentialFieldAsOneInsert() {
    val api = FakeApi()
    val h = adminAddForm(api)
    for (i in 0 until 4) pressKey(h, "tab")
    h.send(pasteOf("gk_pasted_value\n"))
    var f = h.frame()
    assertEquals("gk_pasted_value".runeCount(), countBullets(f), "one insert, the trailing line break cut: " + f)
    assertFalse(f.contains("gk_pasted"), f)

    // a line break inside is refused: the field keeps its value, the notice does not hold the text
    h.send(pasteOf("secret1\nsecret2"))
    f = h.frame()
    assertTrue(f.contains("refused"), f)
    assertFalse(f.contains("secret1") || f.contains("secret2"), f)
    assertEquals("gk_pasted_value".runeCount(), countBullets(f), "unchanged after the refusal")

    // a paste on a list screen does nothing: the same frame
    val list = startedModel(fakeEnv(FakeApi()), CREDS)
    val before = list.frame()
    list.send(pasteOf("zzz"))
    assertEquals(before, list.frame())
}

@Test
fun aPasteIntoThePlainFieldsOfTheRepoFormIsOneInsert() {
    val api = FakeApi()
    val h = adminAddForm(api)
    h.send(pasteOf("paste-name"))
    assertTrue(h.frame().contains("paste-name"), h.frame())
    assertEquals("paste-name", stateOf(h).repoNameField.value)
}

@Test
fun theRepoFormFitsTheTerminalAt80x24And110x30() {
    unsetenv("NO_COLOR")
    for (size in listOf(listOf(80, 24), listOf(110, 30))) {
        val w = size[0]
        val hgt = size[1]
        val api = FakeApi()
        val h = adminAddForm(api)
        h.send(sized(w, hgt))
        assertFrameFits(h.frame(), w, hgt, "add form")
        typeText(h, "x")
        pressKey(h, "esc")

        pressKey(h, "e")
        assertFrameFits(h.frame(), w, hgt, "edit form")
    }
}

// ---- review fixes (P9-03): a second submit while one runs, control characters in a paste, esc during the add

@Test
fun aSecondEnterWhileTheAddRunsSendsNothing() {
    val api = FakeApi()
    val h = adminAddForm(api)
    fillAddForm(h, "dblrepo", "https://git.test/d.git", "")
    val first = h.send(key("enter"))
    // GK-127: assertNull on a Cmd? is refused in a string template, so the nil check is a boolean
    assertTrue(h.send(key("enter")) == null, "a second submit while the first runs sends nothing")
    settle(h, deliver(first))
    assertEquals(listOf("create dblrepo https://git.test/d.git main build", "build 3 "), api.calls, "one create")
    assertTrue(h.frame().contains("dblrepo ─ agent build #21"), h.frame())
}

@Test
fun aFailedAddLetsTheSubmitGoOutAgain() {
    val api = FakeApi()
    api.createError = "repo name taken"
    val h = adminAddForm(api)
    fillAddForm(h, "retry", "https://git.test/r.git", "")
    settle(h, deliver(h.send(key("enter"))))
    assertTrue(h.frame().contains("repo not added: repo name taken"), h.frame())
    api.createError = ""
    settle(h, deliver(h.send(key("enter"))))
    assertEquals(listOf("create retry https://git.test/r.git main build", "build 3 "), api.calls)
}

@Test
fun aSecondBuildNowWhileTheFirstRunsSendsNothing() {
    val api = FakeApi()
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "a")
    val first = h.send(key("b"))
    // GK-127: assertNull on a Cmd? is refused in a string template, so the nil check is a boolean
    assertTrue(h.send(key("b")) == null, "a second b sends nothing")
    settle(h, deliver(first))
    assertEquals(listOf("build 1 "), api.calls)
}

@Test
fun aPasteWithAControlCharacterIsRefusedAndNeverShown() {
    val api = FakeApi()
    val h = adminAddForm(api)
    // a tab inside, an ESC inside, a tab at the end: none of them goes into the field
    h.send(pasteOf("pa\tste"))
    assertEquals("", stateOf(h).repoNameField.value, "a tab inside is refused")
    assertTrue(h.frame().contains("refused"), h.frame())
    h.send(pasteOf("x\u001b[31m"))
    assertEquals("", stateOf(h).repoNameField.value, "an ESC is refused")
    assertFalse(h.frame().contains("[31m"), "the text is not drawn")
    h.send(pasteOf("abc\t"))
    assertEquals("", stateOf(h).repoNameField.value, "a trailing tab is not a line break: refused")
    // a clean paste still lands
    h.send(pasteOf("ok-name\n"))
    assertEquals("ok-name", stateOf(h).repoNameField.value)
}

@Test
fun aPasteWithALineBreakOnAListScreenDoesNothing() {
    val list = startedModel(fakeEnv(FakeApi()), CREDS)
    val before = list.frame()
    list.send(pasteOf("a\nb"))
    assertEquals(before, list.frame(), "no notice and no change on a list screen")
}

@Test
fun leavingTheAddWithEscShowsTheRepoOnRepos() {
    val api = FakeApi()
    val h = adminAddForm(api)
    fillAddForm(h, "escrepo", "https://git.test/e2.git", "")
    val c = h.send(key("enter"))
    pressKey(h, "esc")
    assertTrue(h.frame().contains("Last run") && !h.frame().contains("New repo"), h.frame())
    settle(h, deliver(c))
    val f = h.frame()
    assertTrue(f.contains("repo added") && f.contains("escrepo") && f.contains("Last run"), "Repos, reloaded, with the new repo: " + f)
    assertFalse(f.contains("agent build #"), "no log opened from Repos: " + f)
}

@Test
fun leavingTheAddWithEscWithoutBuildShowsRepoAdded() {
    val api = FakeApi()
    val h = adminAddForm(api)
    typeText(h, "uprepo2")
    pressKey(h, "tab")
    typeText(h, "https://git.test/u2.git")
    pressKey(h, "tab")
    pressKey(h, "tab")
    for (i in 0 until 5) pressKey(h, "backspace")
    typeText(h, "upload")
    pressKey(h, "tab")
    val c = h.send(key("enter"))
    pressKey(h, "esc")
    settle(h, deliver(c))
    val f = h.frame()
    assertTrue(f.contains("repo added") && f.contains("uprepo2"), f)
}
