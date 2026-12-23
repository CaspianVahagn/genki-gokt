package genki.cli

import genki.sentinel.api.AgentDto
import genki.sentinel.api.LatestRunDto
import genki.sentinel.api.RepoDto
import genki.sentinel.api.SecretDto
import genki.sentinel.api.TriggerDto
import genki.sentinel.runs.RunDto
import genki.tui.Headless
import go.charm.land.bubbletea.v2.WindowSizeMsg
import go.github.com.charmbracelet.x.ansi.strip
import go.net.http.ResponseWriter
import go.net.http.httptest.newServer
import go.net.http.newServeMux
import go.os.setenv
import go.os.unsetenv
import go.sync.Mutex
import gokotlin.http.get
import gokotlin.http.json
import kotlin.test.*

// P7-01 (tui side): who started a run, roles (a viewer's screens have no maintainer keys), the Repos table from one request, the replay line
// through the real wiring, and the Spec 09 Constraints audit: every screen at 80x24 and 120x34 / 120x40 (no line wider than the terminal, no
// more lines than rows) and without an escape sequence under NO_COLOR. Helpers: TuiScreensTest.kt.

fun sized(w: Int, h: Int): WindowSizeMsg {
    val m = WindowSizeMsg()
    m.width = w
    m.height = h
    return m
}

@Test
fun theRunsTableShowsWhoStartedEachRun() {
    val api = FakeApi()
    api.runList = mutableListOf(
        RunDto(id = 15, repoId = 1, number = 5, status = "Queued", ref = "main", triggerId = 3, triggerKind = "poll"),
        RunDto(id = 14, repoId = 1, number = 4, status = "Queued", ref = "main", triggerId = 4, triggerKind = "cron"),
        RunDto(id = 13, repoId = 1, number = 3, status = "Queued", ref = "main", triggerKind = "plugin:webhook"),
        RunDto(id = 12, repoId = 1, number = 2, status = "Running", ref = "main", startedBy = 7),
        RunDto(id = 11, repoId = 1, number = 1, status = "Succeeded", ref = "main", triggerId = 9),
    )
    val h = startedModel(fakeEnv(api), CREDS)
    pressKey(h, "enter")
    val f = h.frame()
    assertTrue(f.contains("Started by"), f)
    assertTrue(lineOf(f, "#5").trimEnd().endsWith("poll"), f)
    assertTrue(lineOf(f, "#4").trimEnd().endsWith("cron"), f)
    assertTrue(lineOf(f, "#3").trimEnd().endsWith("plugin:webhook"), f)
    assertTrue(lineOf(f, "#2").trimEnd().endsWith("user 7"), f)
    // an old trigger run whose kind was not recorded still reads as a trigger
    assertTrue(lineOf(f, "#1").trimEnd().endsWith("trigger"), f)
}

// The line holding part, without the panel border around it (P8 panels: "│ ... │").
fun lineOf(frame: String, part: String): String {
    for (l in frame.split("\n")) {
        if (l.contains(part)) return l.trim().trimStart('│').trimEnd('│', '┃').trim()
    }
    return ""
}

@Test
fun theReposTableShowsTheRoleAndTheLatestRunNumber() {
    val api = FakeApi()
    api.role = "maintainer"
    val h = startedModel(fakeEnv(api), CREDS)
    val f = h.frame()
    assertTrue(f.contains("Role") && lineOf(f, "demo").contains("● Running #2") && lineOf(f, "demo").trimEnd().endsWith("maintainer"), f)
    assertTrue(lineOf(f, "other").contains("-"), f)
}

@Test
fun aViewerSeesNoMaintainerKeysAndTheKeysDoNothing() {
    val api = FakeApi()
    api.role = "viewer"
    val h = startedModel(fakeEnv(api), CREDS)
    // Repos: no `b`, and the key gives a notice instead of a 403 from the server
    assertFalse(h.frame().contains("b secrets of repo"), h.frame())
    pressKey(h, "b")
    assertTrue(h.frame().contains("viewers cannot bind secrets") && h.frame().contains("Last run"), h.frame())
    // Runs: no `n`
    pressKey(h, "enter")
    assertFalse(h.frame().contains("n new run"), h.frame())
    pressKey(h, "n")
    assertTrue(h.frame().contains("viewers cannot start runs") && h.frame().contains("demo ─ runs"), h.frame())
    // RunView: no c, c does not cancel
    pressKey(h, "enter")
    assertFalse(h.frame().contains("c cancel"), h.frame())
    pressKey(h, "c")
    assertEquals(listOf<Long>(), api.cancelled)
    pressKey(h, "ctrl+c")
    assertTrue(h.frame().contains("demo ─ runs"), "ctrl+c leaves the view of a viewer: " + h.frame())
    assertEquals(listOf<Long>(), api.cancelled)
    // Triggers: the table, and no a / space / d
    pressKey(h, "q")
    pressKey(h, "t")
    var f = h.frame()
    assertTrue(f.contains("demo ─ triggers") && f.contains("poll"), f)
    assertFalse(f.contains("a add") || f.contains("space on/off") || f.contains("d delete"), f)
    for (k in listOf("a", "space", "d")) {
        pressKey(h, k)
        assertTrue(h.frame().contains("viewers cannot change triggers"), h.frame())
        pressKey(h, "r")
    }
    assertEquals(listOf<String>(), api.trigLog)
    assertTrue(h.frame().contains("demo ─ triggers"), h.frame())
}

@Test
fun aMaintainerAndAnAdminKeepTheirKeys() {
    for (role in listOf("maintainer", "admin")) {
        val api = FakeApi()
        api.role = role
        api.admin = role == "admin"
        val h = startedModel(fakeEnv(api), CREDS)
        assertTrue(h.frame().contains("b secrets of repo"), h.frame())
        assertEquals(role == "admin", h.frame().contains("s secrets"), h.frame())
        pressKey(h, "enter")
        assertTrue(h.frame().contains("n new run"), h.frame())
        pressKey(h, "enter")
        assertTrue(h.frame().contains("c cancel"), h.frame())
        pressKey(h, "q")
        pressKey(h, "q")
        pressKey(h, "t")
        assertTrue(h.frame().contains("a add") && h.frame().contains("d delete"), h.frame())
    }
}

// The real HttpApi.repos(): one request for the whole list, role and latestRun from it (no request per repo).
@Test
fun httpApiReposIsOneRequest() {
    val mu = Mutex()
    var calls = mutableListOf<String>()
    val mux = newServeMux()
    mux.get("/api/repos") { w, r ->
        mu.lock()
        calls.add("repos")
        mu.unlock()
        w.json(listOf(RepoDto(id = 1, name = "a", defaultBranch = "main", role = "admin", latestRun = LatestRunDto(9, 4, "Failed")), RepoDto(id = 2, name = "b", defaultBranch = "main", role = "viewer")))
    }
    mux.get("/api/repos/{id}/runs") { w, r ->
        mu.lock()
        calls.add("runs")
        mu.unlock()
        w.json(listOf<RunDto>())
    }
    val srv = newServer(mux)
    try {
        val rows = HttpApi(srv.url, "gk_t").repos()
        assertEquals(listOf("repos"), calls)
        assertEquals(2, rows.size)
        assertEquals("Failed", rows[0].lastStatus)
        assertEquals(4L, rows[0].lastNumber)
        assertEquals("admin", rows[0].repo.role)
        assertEquals("", rows[1].lastStatus)
        assertEquals("viewer", rows[1].repo.role)
    } finally {
        srv.close()
    }
}

// The replay line through the screens: a finished run of the list, opened, `r`.
@Test
fun theReplayLineOfAFinishedRunIsOneKeyAway() {
    val api = FakeApi()
    api.runList = mutableListOf(
        RunDto(id = 12, repoId = 1, number = 2, status = "Failed", ref = "main", commitSha = "3f2c1a9d77", startedAt = 1000, finishedAt = 9000, params = mapOf("env" to "prod")),
    )
    val env = fakeEnv(api)
    val h = startedModel(env, CREDS)
    pressKey(h, "enter")
    pressKey(h, "enter")
    val tr = RunTranslator(12, "demo #2")
    // the snapshot as the Sentinel sends it: the run with its ref, commit and params
    val snap = snapshotFrame("Failed", "Failed", 1).replace(
        "\"run\":{\"id\":12,\"status\":\"Failed\"}",
        "\"run\":{\"id\":12,\"status\":\"Failed\",\"ref\":\"main\",\"commitSha\":\"3f2c1a9d77\",\"params\":{\"env\":\"prod\"},\"startedAt\":1000,\"finishedAt\":9000}",
    )
    deliverFrames(h, env, tr, api.feeds[0], snap, logFrame("build", 1, 1))
    assertTrue(h.frame().contains("r replay") && !h.frame().contains("genki local"), h.frame())
    pressKey(h, "r")
    assertTrue(h.frame().contains("replay: genki local <dir> --param env=prod") && h.frame().contains("at main@3f2c1a9"), h.frame())
}

// ---- Spec 09 Constraints audit

// A repo of the audit data: long names and messages, so the lines would overflow if a screen did not fit them.
fun auditApi(): FakeApi {
    val api = FakeApi()
    api.admin = true
    api.role = "admin"
    api.secretList = mutableListOf(SecretDto(id = 1, name = "A_RATHER_LONG_SECRET_NAME_FOR_A_DEPLOY_KEY", scope = "global", kekVersion = 1))
    api.buildList = mutableListOf(
        AgentDto(id = 3, repoId = 1, source = "build", status = "Failed", treeSha256 = "abcdef0123456789", error = "Pipeline.kt:12:5: error: Unresolved reference 'foo' in a long diagnostic that goes on and on and on"),
    )
    api.trigList = mutableListOf(
        TriggerDto(id = 1, repoId = 1, kind = "poll", spec = "release/*", intervalS = 60, enabled = true, lastError = "git ls-remote: exit status 128: fatal: unable to access the repository: could not resolve host"),
    )
    api.runList = mutableListOf(
        RunDto(id = 12, repoId = 1, number = 2, status = "WaitingInput", ref = "feature/a-long-branch-name", commitSha = "3f2c1a9d77", startedAt = 1000, startedBy = 7),
    )
    return api
}

class Shot(val label: String, val frame: String)

// Walks every screen of the TUI at w x h and returns the frames (raw: with the colour sequences unless NO_COLOR is set).
fun auditShots(w: Int, hgt: Int): List<Shot> {
    val api = auditApi()
    val env = fakeEnv(api)
    val h = startedModel(env, CREDS)
    h.send(sized(w, hgt))
    val out = mutableListOf<Shot>()
    fun shot(label: String) {
        out.add(Shot(label, h.model.view().content))
    }
    shot("repos")
    pressKey(h, "enter")
    shot("runs")
    pressKey(h, "n")
    shot("start")
    pressKey(h, "esc")
    pressKey(h, "enter")
    val tr = RunTranslator(12, "demo #2")
    deliverFrames(h, env, tr, api.feeds[0], snapshotFrame("Running", "Running", 0), logFrame("build", 1, 30))
    shot("runview")
    pressKey(h, "q")
    pressKey(h, "q")
    pressKey(h, "t")
    shot("triggers")
    pressKey(h, "d")
    shot("triggers-confirm")
    pressKey(h, "x")
    pressKey(h, "a")
    shot("trigger-add")
    pressKey(h, "esc")
    pressKey(h, "q")
    pressKey(h, "a")
    shot("builds")
    pressKey(h, "enter")
    loadBuildLog(h, api, 3)
    shot("buildlog")
    pressKey(h, "q")
    pressKey(h, "q")
    pressKey(h, "s")
    shot("secrets")
    pressKey(h, "a")
    shot("secret-add")
    pressKey(h, "esc")
    pressKey(h, "q")
    pressKey(h, "b")
    shot("bindings")
    pressKey(h, "q")
    // a long server message as the notice, on a form
    h.send(Notice("a very long refusal of the server: " + "x".repeat(200)))
    shot("notice")
    // P8: the Dashboard, and the RunView opened from its Jobs panel
    h.send(Notice(""))
    pressKey(h, "1")
    shot("dashboard")
    pressKey(h, "enter")
    shot("runview-from-dashboard")
    pressKey(h, "q")
    // Login
    val login = tuiModel(env, TuiState(screen = Screen.LOGIN, creds = CREDS, urlField = genki.tui.TextField("http://sentinel.test"), loginFocus = 1))
    val lh = Headless(login)
    lh.send(sized(w, hgt))
    out.add(Shot("login", lh.model.view().content))
    return out
}

fun checkFits(shots: List<Shot>, w: Int, hgt: Int, plain: Boolean) {
    for (s in shots) {
        if (plain) assertFalse(s.frame.contains("\u001b"), s.label + " has an escape sequence under NO_COLOR")
        val lines = strip(s.frame).split("\n")
        for (l in lines) assertTrue(l.runeCount() <= w, s.label + " at " + w.toString() + "x" + hgt.toString() + ": " + l.runeCount().toString() + " columns: " + l)
        assertTrue(lines.size <= hgt, s.label + " at " + w.toString() + "x" + hgt.toString() + " has " + lines.size.toString() + " lines:\n" + strip(s.frame))
    }
}

@Test
fun everyScreenFitsAt80x24() {
    unsetenv("NO_COLOR")
    val shots = auditShots(80, 24)
    checkFits(shots, 80, 24, false)
    // nothing that matters is cut: the key hints and the ends of the screens are whole
    val byLabel = mutableMapOf<String, String>()
    for (s in shots) byLabel[s.label] = strip(s.frame)
    assertTrue((byLabel["repos"] ?: "").contains("q dashboard") && (byLabel["repos"] ?: "").contains("a agent builds"), byLabel["repos"] ?: "")
    assertTrue((byLabel["trigger-add"] ?: "").contains("params are") && (byLabel["trigger-add"] ?: "").contains("k=v pairs"), byLabel["trigger-add"] ?: "")
    assertTrue((byLabel["notice"] ?: "").contains("x".repeat(60)), byLabel["notice"] ?: "")
    assertTrue((byLabel["builds"] ?: "").contains("…"), "a cut table row ends in an ellipsis: " + (byLabel["builds"] ?: ""))
}

@Test
fun everyScreenFitsAt120x34And120x40() {
    unsetenv("NO_COLOR")
    checkFits(auditShots(120, 34), 120, 34, false)
    checkFits(auditShots(120, 40), 120, 40, false)
}

@Test
fun noColorFramesHaveNoEscapeSequenceOnAnyScreen() {
    setenv("NO_COLOR", "1")
    try {
        checkFits(auditShots(80, 24), 80, 24, true)
        checkFits(auditShots(120, 34), 120, 34, true)
    } finally {
        unsetenv("NO_COLOR")
    }
}
