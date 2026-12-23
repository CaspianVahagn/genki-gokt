package genki.cli

import genki.sentinel.api.RepoTokenDto
import genki.tui.Headless
import genki.tui.key
import genki.tui.wrapRunes
import go.github.com.charmbracelet.x.ansi.strip
import go.os.unsetenv
import kotlin.test.*

// Headless tests of P9-04: the repo tokens screens (list, add, the token shown once, revoke), the validation and the viewer's notice.
// Spec: docs/spec/09-tui.md ("Repo tokens"), docs/spec/08-api-realtime.md (Repo tokens). Helpers: TuiScreensTest.kt, TuiRepoFormTest.kt.

// The token the FakeApi creates (a test value: the frames must show it on TOKEN_SHOWN and nowhere else).
const val FAKE_TOKEN = "gk_repo_3fa9c1d27be84f60a1c5e8d9b2"

// The Repos screen of an admin or a maintainer, then o: the token table of demo.
fun tokensOf(api: FakeApi): Headless {
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "o")
    return h
}

@Test
fun tokensListCreatesAndShowsTheTokenOnce() {
    val api = FakeApi()
    val h = tokensOf(api)
    var f = strip(h.frame())
    assertTrue(f.contains("demo ─ tokens") && f.contains("ci") && f.contains("alice") && f.contains("never"), f)
    assertFalse(f.contains(FAKE_TOKEN))

    // a: the form, the days prefilled with 90
    pressKey(h, "a")
    f = strip(h.frame())
    assertTrue(f.contains("New token of demo") && f.contains("90"), f)
    typeText(h, "deploy")
    pressKey(h, "enter")
    pressKey(h, "enter")
    assertEquals(listOf("create deploy 90"), api.tokenLog)

    // the token panel: the token and the run line, whole
    f = h.frame()
    assertTrue(f.contains(FAKE_TOKEN), "the whole token is drawn: " + f)
    val line = runWithTokenLine(stateOf(h), FAKE_TOKEN)
    assertTrue(line == "GENKI_URL=http://sentinel.test GENKI_TOKEN=" + FAKE_TOKEN + " genki run demo", line)
    for (piece in wrapRunes(line, 76)) assertTrue(f.contains(piece), "the run line is drawn, piece: " + piece + "\n" + f)
    assertEquals(FAKE_TOKEN, stateOf(h).shownToken)

    // enter: the token leaves the screen and the state, the list is back
    pressKey(h, "enter")
    f = h.frame()
    assertFalse(f.contains(FAKE_TOKEN), f)
    assertEquals("", stateOf(h).shownToken, "no state field holds the token after enter")
    assertTrue(f.contains("demo ─ tokens") && f.contains("deploy"), f)
}

@Test
fun escAndQAlsoDropTheShownToken() {
    for (leave in listOf("esc", "q")) {
        val api = FakeApi()
        val h = tokensOf(api)
        pressKey(h, "a")
        typeText(h, "t")
        pressKey(h, "enter")
        pressKey(h, "enter")
        assertTrue(h.frame().contains(FAKE_TOKEN), leave)
        pressKey(h, leave)
        assertFalse(h.frame().contains(FAKE_TOKEN), leave + " draws no token")
        assertEquals("", stateOf(h).shownToken, leave + " drops the token")
    }
}

@Test
fun aNeedLoginDropsTheShownToken() {
    val api = FakeApi()
    val h = tokensOf(api)
    pressKey(h, "a")
    typeText(h, "t")
    pressKey(h, "enter")
    pressKey(h, "enter")
    assertEquals(FAKE_TOKEN, stateOf(h).shownToken)
    settle(h, NeedLogin("not logged in: token revoked"))
    assertEquals("", stateOf(h).shownToken, "a login ends the screen and the token with it")
    assertFalse(h.frame().contains(FAKE_TOKEN))
}

@Test
fun revokeAsksYesOrNoFirst() {
    val api = FakeApi()
    val h = tokensOf(api)
    pressKey(h, "d")
    assertTrue(strip(h.frame()).contains("revoke ci? y yes"), h.frame())
    pressKey(h, "x")
    assertEquals(listOf<String>(), api.tokenLog)
    pressKey(h, "d")
    pressKey(h, "y")
    assertEquals(listOf("revoke 5"), api.tokenLog)
    assertTrue(strip(h.frame()).contains("(none)"), h.frame())
}

@Test
fun aBadDaysOrAnEmptyLabelIsANoticeAndTheFormStays() {
    val api = FakeApi()
    val h = tokensOf(api)
    pressKey(h, "a")
    // enter on the label moves on, enter on the days submits: no label
    pressKey(h, "enter")
    pressKey(h, "enter")
    var f = h.frame()
    assertTrue(f.contains("New token of demo") && f.contains("label is 1 to 64 characters"), f)

    // tab back to the label, then the days: "90" is replaced by abc
    pressKey(h, "tab")
    typeText(h, "deploy")
    pressKey(h, "tab")
    pressKey(h, "backspace")
    pressKey(h, "backspace")
    typeText(h, "abc")
    pressKey(h, "enter")
    f = h.frame()
    assertTrue(f.contains("expires in days is 0 (never) or 1 to 3650"), f)
    assertTrue(f.contains("New token of demo"), f)
    assertEquals(listOf<String>(), api.tokenLog)

    // 4000 is out of range; 0 means never and is accepted
    for (i in 0 until 3) pressKey(h, "backspace")
    typeText(h, "4000")
    pressKey(h, "enter")
    assertTrue(h.frame().contains("expires in days is 0 (never) or 1 to 3650"), h.frame())
    assertEquals(listOf<String>(), api.tokenLog)
    for (i in 0 until 4) pressKey(h, "backspace")
    typeText(h, "0")
    pressKey(h, "enter")
    assertEquals(listOf("create deploy 0"), api.tokenLog)
}

@Test
fun aServerRefusalKeepsTheFormWithItsMessage() {
    val api = FakeApi()
    api.tokenError = "label taken"
    val h = tokensOf(api)
    pressKey(h, "a")
    typeText(h, "ci2")
    pressKey(h, "enter")
    pressKey(h, "enter")
    val f = h.frame()
    assertTrue(f.contains("label taken") && f.contains("New token of demo"), f)
    assertFalse(f.contains(FAKE_TOKEN), f)
}

@Test
fun aViewerIsNotOfferedTheTokens() {
    val api = FakeApi()
    api.role = "viewer"
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "o")
    val f = h.frame()
    assertTrue(f.contains("viewers cannot manage repo tokens (maintainer role needed)") && f.contains("Last run"), f)
    assertFalse(f.contains("  o tokens"), "no hint for a viewer: " + f)
}

@Test
fun anExpiredTokenReadsExpired() {
    val api = FakeApi()
    api.tokenList = mutableListOf(RepoTokenDto(id = 7, repoId = 1, label = "old", user = "alice", expiresAt = 1000L, createdAt = 500L))
    val h = tokensOf(api)
    assertTrue(strip(h.frame()).contains("expired"), h.frame())
}

@Test
fun theTokenScreensFitTheTerminalAt80x24And110x30() {
    unsetenv("NO_COLOR")
    for (size in listOf(listOf(80, 24), listOf(110, 30))) {
        val w = size[0]
        val hgt = size[1]
        val api = FakeApi()
        val h = tokensOf(api)
        h.send(sized(w, hgt))
        assertFrameFits(h.frame(), w, hgt, "token list")
        pressKey(h, "a")
        assertFrameFits(h.frame(), w, hgt, "token form")
        typeText(h, "deploy")
        pressKey(h, "enter")
        pressKey(h, "enter")
        assertFrameFits(h.frame(), w, hgt, "token shown")
        // the run line is whole at this width: every piece of it is drawn
        for (piece in wrapRunes("GENKI_URL=http://sentinel.test GENKI_TOKEN=" + FAKE_TOKEN + " genki run demo", w - 4)) {
            assertTrue(strip(h.frame()).contains(piece), w.toString() + ": " + piece)
        }
    }
}

// ---- review fixes (P9-04): a second submit while one runs, a failed create lets the submit go out again

@Test
fun aSecondEnterWhileTheTokenCreatesSendsNothing() {
    val api = FakeApi()
    val h = tokensOf(api)
    pressKey(h, "a")
    typeText(h, "deploy")
    pressKey(h, "enter")
    val first = h.send(key("enter"))
    // GK-127: assertNull on a Cmd? is refused in a string template, so the nil check is a boolean
    assertTrue(h.send(key("enter")) == null, "a second submit while the first runs sends nothing")
    settle(h, deliver(first))
    assertEquals(listOf("create deploy 90"), api.tokenLog, "one token")
    assertTrue(h.frame().contains(FAKE_TOKEN))
}

@Test
fun aFailedTokenCreateLetsTheSubmitGoOutAgain() {
    val api = FakeApi()
    api.tokenError = "label taken"
    val h = tokensOf(api)
    pressKey(h, "a")
    typeText(h, "deploy")
    pressKey(h, "enter")
    settle(h, deliver(h.send(key("enter"))))
    assertTrue(h.frame().contains("label taken") && h.frame().contains("New token of demo"), h.frame())
    api.tokenError = ""
    settle(h, deliver(h.send(key("enter"))))
    assertEquals(listOf("create deploy 90"), api.tokenLog)
    assertTrue(h.frame().contains(FAKE_TOKEN))
}

@Test
fun aFormOpenedWhileTheListLoadsSubmits() {
    val api = FakeApi()
    val h = startedModel(fakeEnv(api), CREDS)
    // the list is still loading: its message is not delivered, so busy holds its text
    h.send(key("o"))
    pressKey(h, "a")
    typeText(h, "early")
    pressKey(h, "enter")
    settle(h, deliver(h.send(key("enter"))))
    assertEquals(listOf("create early 90"), api.tokenLog)
}
