package genki.cli

import genki.protocol.Message
import genki.sentinel.api.AgentDto
import genki.sentinel.api.AgentLogDto
import genki.sentinel.api.BindableSecretDto
import genki.sentinel.api.TriggerDto
import genki.sentinel.api.MeResponse
import genki.sentinel.api.CreateRepoRequest
import genki.sentinel.api.CreatedRepoTokenDto
import genki.sentinel.api.PatchRepoRequest
import genki.sentinel.api.RepoDto
import genki.sentinel.api.RepoTokenDto
import genki.sentinel.api.SecretDto
import genki.sentinel.api.TokenResponse
import genki.sentinel.runs.RunDto
import genki.sentinel.plugins.PluginStatus
import genki.tui.Headless
import genki.tui.MessageBatch
import genki.tui.StateModel
import genki.tui.TextField
import genki.tui.key
import genki.tui.shiftKey
import go.charm.land.bubbletea.v2.Cmd
import genki.sentinel.api.TokenRequest
import genki.sentinel.api.writeError
import go.encoding.json.unmarshal
import go.io.readAll
import go.net.http.ResponseWriter
import go.net.http.httptest.Server
import go.net.http.httptest.newServer
import go.net.http.newServeMux
import gokotlin.http.get
import gokotlin.http.json
import gokotlin.http.post
import go.os.mkdirTemp
import go.os.readFile
import go.os.removeAll
import go.os.setenv
import go.os.stat
import gokotlin.fs.exists
import kotlin.test.*

// Headless tests of the `genki tui` screens (P3-06): navigation Repos -> Runs -> RunView over a fake API and canned WebSocket frames,
// StartRun, the Login screen against an httptest server (it posts and stores the token). Spec: docs/spec/09-tui.md.

class FakeApi : TuiApi {
    val repo = RepoDto(id = 1, name = "demo", url = "https://git.test/demo.git", defaultBranch = "main", agentSource = "build")
    // GK-072: a property named runs next to the function runs() is renamed Runs_2 with a warning; renamed here to runList
    var runList = mutableListOf(
        RunDto(id = 12, repoId = 1, number = 2, status = "Running", ref = "main", commitSha = "3f2c1a9d77", startedAt = 1000, startedBy = 7),
        RunDto(id = 11, repoId = 1, number = 1, status = "Succeeded", ref = "dev", commitSha = "aaaaaaa1", startedAt = 1000, finishedAt = 66000),
    )
    var started = mutableListOf<String>()
    var cancelled = mutableListOf<Long>()
    var feeds = mutableListOf<Chan<Message>>()
    var stopped = 0
    var meName = "alice"
    var admin = false
    var answers = mutableListOf<String>()
    var answerError = ""
    var secretList = mutableListOf<SecretDto>()
    // name|repoId|value of every putSecret: the test checks the value reached the API, the frames are checked for it never being drawn
    var puts = mutableListOf<String>()
    var deleted = mutableListOf<String>()
    var boundNames = mutableSetOf<String>()
    // The caller's role in the repos (RepoDto.role of GET /api/repos): "" = unknown, "viewer" hides the maintainer keys (P7-01).
    var role = ""
    // P9-03 / P9-04: calls records every repo, secret and token call in order ("create demo", "put GIT_CREDENTIAL 3", "patch 3 cred=GIT_CREDENTIAL;", ...).
    // The *Error fields make the next call of that kind refuse with the text. repoCredName is the gitCredentialSecret the admin's list shows.
    var calls = mutableListOf<String>()
    var createError = ""
    var putError = ""
    var buildError = ""
    var repoCredName = ""
    var created = mutableListOf<RepoDto>()
    var tokenList = mutableListOf(RepoTokenDto(id = 5, repoId = 1, label = "ci", user = "alice", expiresAt = 4102444800000L, createdAt = 1700000000000L))
    var tokenLog = mutableListOf<String>()
    var tokenError = ""
    var tokenNext = 0

    override fun me(): MeResponse = MeResponse(meName, admin)
    override fun repos(): List<RepoRow> {
        val out = mutableListOf(RepoRow(repo.copy(role = role, gitCredentialSecret = repoCredName), "Running", 2), RepoRow(RepoDto(id = 2, name = "other", defaultBranch = "trunk", role = role), ""))
        for (r in created) out.add(RepoRow(r.copy(role = role), "", 0))
        return out
    }
    override fun runs(repoId: Long): List<RunDto> = runList.toList()
    override fun startRun(repoId: Long, ref: String, params: Map<String, String>): RunDto {
        var p = ""
        for (k in params.keys.sorted()) p += k + "=" + (params[k] ?: "") + ";"
        started.add(ref + "|" + p)
        return RunDto(id = 13, repoId = repoId, number = 3, status = "Queued", ref = if (ref == "") "main" else ref)
    }
    override fun cancel(repoId: Long, number: Long) {
        cancelled.add(number)
    }
    override fun openFeed(repo: RepoDto, run: RunDto): RunFeed {
        val ch = Chan<Message>(64)
        feeds.add(ch)
        return RunFeed(ch, { stopped++ })
    }
    override fun answerInput(repoId: Long, number: Long, reqId: Long, approve: Boolean) {
        if (answerError != "") throw ApiError(409, answerError)
        answers.add(number.toString() + "/" + reqId.toString() + "/" + approve.toString())
    }
    override fun secrets(): List<SecretDto> = secretList.toList()
    override fun putSecret(name: String, value: String, repoId: Long?) {
        if (putError != "") throw ApiError(500, putError)
        calls.add("put " + name + " " + (if (repoId == null) "global" else repoId.toString()))
        puts.add(name + "|" + (if (repoId == null) "global" else repoId.toString()) + "|" + value)
        val kept = mutableListOf<SecretDto>()
        for (m in secretList) {
            if (!(m.name == name && m.repoId == repoId)) kept.add(m)
        }
        kept.add(SecretDto(id = 100 + puts.size.toLong(), name = name, scope = if (repoId == null) "global" else "repo", repoId = repoId, kekVersion = 1))
        secretList = kept
    }
    override fun deleteSecret(name: String, repoId: Long?) {
        calls.add("delete " + name + " " + (if (repoId == null) "global" else repoId.toString()))
        deleted.add(name + "|" + (if (repoId == null) "global" else repoId.toString()))
        val kept = mutableListOf<SecretDto>()
        for (m in secretList) {
            if (!(m.name == name && m.repoId == repoId)) kept.add(m)
        }
        secretList = kept
    }
    override fun bindable(repoId: Long): List<BindableSecretDto> {
        val out = mutableListOf<BindableSecretDto>()
        for (n in listOf("API_KEY", "DEMO_TOKEN")) out.add(BindableSecretDto(name = n, scope = "global", bound = boundNames.contains(n)))
        return out
    }
    override fun bind(repoId: Long, name: String) {
        boundNames.add(name)
    }
    override fun unbind(repoId: Long, name: String) {
        boundNames.remove(name)
    }

    // P5-03: triggers and agent builds. trigLog records "create kind|spec|interval|k=v;", "enable id true", "delete id".
    var trigList = mutableListOf(TriggerDto(id = 1, repoId = 1, kind = "poll", spec = "main", intervalS = 60, enabled = true, nextDueAt = 3600000))
    var trigLog = mutableListOf<String>()
    var trigError = ""
    var buildList = mutableListOf(
        AgentDto(id = 3, repoId = 1, source = "build", status = "Failed", treeSha256 = "abcdef0123456789", error = "Pipeline.kt:12:5: error: Unresolved reference 'foo'."),
        AgentDto(id = 2, repoId = 1, source = "build", status = "Ready", treeSha256 = "0123456789abcdef"),
    )
    var buildLogText = "gokt: building\nPipeline.kt:12:5: error: Unresolved reference 'foo'.\nPipeline.kt:20:1: warning: unused\n"
    var buildFeeds = mutableListOf<Chan<Message>>()
    var buildStopped = 0

    override fun triggers(repoId: Long): List<TriggerDto> = trigList.toList()
    override fun createTrigger(repoId: Long, kind: String, spec: String, intervalS: Long, params: Map<String, String>): TriggerDto {
        if (trigError != "") throw ApiError(400, trigError)
        var p = ""
        for (k in params.keys.sorted()) p += k + "=" + (params[k] ?: "") + ";"
        trigLog.add("create " + kind + "|" + spec + "|" + intervalS.toString() + "|" + p)
        val t = TriggerDto(id = 10 + trigLog.size.toLong(), repoId = repoId, kind = kind, spec = spec, intervalS = intervalS, params = params, enabled = true)
        trigList.add(t)
        return t
    }
    override fun setTriggerEnabled(repoId: Long, triggerId: Long, enabled: Boolean) {
        if (trigError != "") throw ApiError(403, trigError)
        trigLog.add("enable " + triggerId.toString() + " " + enabled.toString())
        val next = mutableListOf<TriggerDto>()
        for (t in trigList) next.add(if (t.id == triggerId) t.copy(enabled = enabled) else t)
        trigList = next
    }
    override fun deleteTrigger(repoId: Long, triggerId: Long) {
        trigLog.add("delete " + triggerId.toString())
        val next = mutableListOf<TriggerDto>()
        for (t in trigList) {
            if (t.id != triggerId) next.add(t)
        }
        trigList = next
    }
    override fun builds(repoId: Long): List<AgentDto> = buildList.toList()
    override fun buildLog(repoId: Long, buildId: Long): AgentLogDto {
        for (b in buildList) {
            if (b.id == buildId) return AgentLogDto(b.id, b.status, b.error, false, buildLogText)
        }
        return AgentLogDto(buildId, "Building", "", false, buildLogText)
    }
    override fun openBuildFeed(buildId: Long): RunFeed {
        val ch = Chan<Message>(64)
        buildFeeds.add(ch)
        return RunFeed(ch, { buildStopped++ })
    }

    // P8: the Dashboard's lists (all repos) and the plugins (admin).
    var pluginList = mutableListOf(PluginStatus("webhook", "Running", ""))
    override fun allRuns(limit: Int): List<RunDto> = runList.toList()
    override fun allAgents(limit: Int): List<AgentDto> = buildList.toList()
    override fun plugins(): List<PluginStatus> = pluginList.toList()

    override fun createRepo(req: CreateRepoRequest): RepoDto {
        if (createError != "") throw ApiError(409, createError)
        calls.add("create " + req.name + " " + req.url + " " + req.defaultBranch + " " + req.agentSource)
        val r = RepoDto(id = 3, name = req.name, url = req.url, defaultBranch = req.defaultBranch, agentSource = req.agentSource, role = "admin")
        created.add(r)
        return r
    }
    override fun patchRepo(repoId: Long, req: PatchRepoRequest): RepoDto {
        var p = ""
        if (req.url != null) p += "url=" + req.url + ";"
        if (req.defaultBranch != null) p += "branch=" + req.defaultBranch + ";"
        if (req.agentSource != null) p += "source=" + req.agentSource + ";"
        if (req.gitCredentialSecret != null) p += "cred=" + req.gitCredentialSecret + ";"
        calls.add("patch " + repoId.toString() + " " + p)
        return RepoDto(id = repoId, name = repo.name, url = repo.url, defaultBranch = repo.defaultBranch, agentSource = repo.agentSource, role = "admin")
    }
    override fun buildAgent(repoId: Long, ref: String): AgentDto {
        if (buildError != "") throw ApiError(409, buildError)
        calls.add("build " + repoId.toString() + " " + ref)
        return AgentDto(id = 21, repoId = repoId, source = "build", status = "Building")
    }
    override fun repoTokens(repoId: Long): List<RepoTokenDto> = tokenList.toList()
    override fun createRepoToken(repoId: Long, label: String, days: Long): CreatedRepoTokenDto {
        if (tokenError != "") throw ApiError(400, tokenError)
        tokenNext++
        tokenLog.add("create " + label + " " + days.toString())
        tokenList.add(RepoTokenDto(id = 10L + tokenNext.toLong(), repoId = repoId, label = label, user = meName, expiresAt = null, createdAt = 1700000000000L))
        return CreatedRepoTokenDto(id = 10L + tokenNext.toLong(), repoId = repoId, label = label, user = meName, createdAt = 1700000000000L, token = FAKE_TOKEN)
    }
    override fun revokeRepoToken(repoId: Long, tokenId: Long) {
        tokenLog.add("revoke " + tokenId.toString())
        val next = mutableListOf<RepoTokenDto>()
        for (t in tokenList) {
            if (t.id != tokenId) next.add(t)
        }
        tokenList = next
    }
}

fun fakeEnv(api: FakeApi): TuiEnv = TuiEnv(
    api,
    { _ -> api },
    { _, _, _ -> TokenResponse("gk_x", "alice", false) },
    { _ -> },
    0L,
)

// The message a command delivers; the batch of the RunView start (clock and pump) is not run.
fun deliver(c: Cmd?): Any? {
    if (c == null) return null
    val m = c()
    // GK-068: `m is List<*>` is refused ("instanceof from kotlin.Any? to kotlin.collections.List"), so a tea.BatchMsg (the RunView's
    // clock + pump) is told apart by the messages the screens expect instead.
    if (m is Connected || m is NeedLogin || m is LoggedIn || m is ReposLoaded || m is RunsLoaded || m is RunStarted || m is SecretsLoaded || m is BindingsLoaded || m is TriggersLoaded || m is BuildsLoaded || m is BuildLogLoaded || m is BuildBatch || m is AnswerFailed || m is Notice || m is Failed || m is FeedBatch || m is DashLoaded || m is DashFailed || m is RunHistory || m is RepoSaved || m is BuildStarted || m is TokensLoaded || m is TokenCreated) return m
    return null
}

// The model's state (the screen fields): the tests check what a screen keeps, e.g. that a credential is gone after a save.
fun stateOf(h: Headless): TuiState = (h.model as StateModel<TuiState>).state

// Sends a message and follows the commands it returns until one delivers nothing.
fun settle(h: Headless, first: Any?) {
    var msg = first
    var guard = 0
    while (msg != null && guard < 10) {
        msg = deliver(h.send(msg))
        guard++
    }
}

fun pressKey(h: Headless, k: String) {
    settle(h, key(k))
}

fun typeText(h: Headless, t: String) {
    // A capital arrives from a terminal as shift+<letter> (keystroke() "shift+t"): typed that way, so the tests see what a user's keyboard sends.
    for (ch in t) h.model.update(if (ch >= 'A' && ch <= 'Z') shiftKey(ch.toString()) else key(ch.toString()))
}

// Connect opens the Dashboard (P8); the screen tests start on Repos (menu key 2), dashboardModel stays on the Dashboard.
fun startedModel(env: TuiEnv, creds: Credentials): Headless {
    val h = dashboardModel(env, creds)
    pressKey(h, "2")
    return h
}

fun dashboardModel(env: TuiEnv, creds: Credentials): Headless {
    val model = tuiModel(env, TuiState(screen = Screen.CONNECT, creds = creds))
    val h = Headless(model)
    settle(h, deliver(model.init()))
    return h
}

val CREDS = Credentials("http://sentinel.test", "gk_secret_token", "alice")

fun snapshotFrame(runStatus: String, stageStatus: String, lines: Int): String =
    "{\"topic\":\"run:12\",\"type\":\"snapshot\",\"payload\":{\"run\":{\"id\":12,\"status\":\"" + runStatus + "\"}," +
        "\"stages\":[{\"name\":\"build\",\"parentPath\":\"sequence\",\"ord\":0,\"status\":\"" + stageStatus + "\",\"lineCount\":" + lines.toString() + ",\"startedAt\":1000,\"finishedAt\":3000}]," +
        "\"graph\":{\"name\":\"sequence\",\"children\":[{\"name\":\"build\"}]}}}"

fun logFrame(stage: String, from: Int, to: Int): String {
    var ls = ""
    for (i in from..to) ls += (if (ls == "") "" else ",") + "{\"n\":" + i.toString() + ",\"ts\":1,\"s\":\"stdout\",\"l\":\"line-" + i.toString() + "\"}"
    return "{\"topic\":\"run:12:log:" + stage + "\",\"type\":\"log.batch\",\"payload\":{\"runId\":12,\"stage\":\"" + stage + "\",\"lines\":[" + ls + "]}}"
}

fun stageFrame(status: String, lines: Int): String =
    "{\"topic\":\"run:12\",\"type\":\"stage.updated\",\"payload\":{\"runId\":12,\"stage\":{\"name\":\"build\",\"parentPath\":\"sequence\",\"ord\":0,\"status\":\"" +
        status + "\",\"lineCount\":" + lines.toString() + ",\"startedAt\":1000,\"finishedAt\":0}}}"

fun finishedFrame(status: String): String =
    "{\"topic\":\"run:12\",\"type\":\"run.finished\",\"payload\":{\"id\":12,\"status\":\"" + status + "\"}}"

// Feeds canned frames through the translator into the feed, then runs the pump command once, as Bubble Tea would.
fun deliverFrames(h: Headless, env: TuiEnv, tr: RunTranslator, feed: Chan<Message>, vararg frames: String) {
    for (f in frames) {
        for (m in tr.frame(f.toByteArray()).messages) feed.send(m)
    }
    // One pump call; the pump command the screen returns for the next batch is not run (it would wait for frames).
    val msg = feedCmd(env.feed!!, env.session)!!()
    h.send(msg!!)
}

@Test
fun reposRunsAndRunViewNavigateFromCannedFrames() {
    val api = FakeApi()
    val env = fakeEnv(api)
    val h = startedModel(env, CREDS)

    // Connect: GET /api/me ok -> Repos with the last run status
    var f = h.frame()
    assertTrue(f.contains("alice @ http://sentinel.test"), f)
    assertTrue(f.contains("demo") && f.contains("other") && f.contains("● Running"), f)
    assertFalse(f.contains("gk_secret_token"), "the token is never drawn")

    // Repos -> Runs: number, status, ref, sha, duration, started by
    pressKey(h, "enter")
    f = h.frame()
    assertTrue(f.contains("demo ─ runs"), f)
    assertTrue(f.contains("#2") && f.contains("● Running") && f.contains("3f2c1a9") && f.contains("user 7"), f)
    assertTrue(f.contains("#1") && f.contains("✓ Succeeded") && f.contains("dev") && f.contains("1:05"), f)
    assertFalse(f.contains("3f2c1a9d7"), "the sha is cut to 7 characters: " + f)

    // Runs -> RunView: the WebSocket feed opens; snapshot + log.batch arrive as frames
    pressKey(h, "enter")
    assertEquals(1, api.feeds.size)
    val tr = RunTranslator(12, "demo #2")
    deliverFrames(h, env, tr, api.feeds[0], snapshotFrame("Running", "Running", 0), logFrame("build", 1, 2))
    f = h.frame()
    assertTrue(f.contains("demo #2"), f)
    assertTrue(f.contains("build"), f)
    assertTrue(f.contains("line-1") && f.contains("line-2"), f)

    // live: more lines, then the stage and the run end
    deliverFrames(h, env, tr, api.feeds[0], logFrame("build", 3, 3), stageFrame("Succeeded", 3), finishedFrame("Succeeded"))
    f = h.frame()
    assertTrue(f.contains("line-3"), f)
    assertTrue(f.contains("Succeeded"), f)

    // q: back to Runs, the feed is stopped
    pressKey(h, "q")
    f = h.frame()
    assertEquals(1, api.stopped)
    assertTrue(f.contains("demo ─ runs") && f.contains("#2"), f)

    // q on Runs -> Repos, q on Repos quits
    pressKey(h, "q")
    assertTrue(h.frame().contains("Last run"), h.frame())
    val c = h.send(key("q"))
    assertNotNull(c)
}

@Test
fun startRunSubmitsRefAndParamsAndOpensTheRunView() {
    val api = FakeApi()
    val env = fakeEnv(api)
    val h = startedModel(env, CREDS)
    pressKey(h, "enter")
    pressKey(h, "n")
    var f = h.frame()
    assertTrue(f.contains("New run of demo") && f.contains("main▌"), f)

    // the ref is prefilled with the default branch; replace it, tab to the params, a bad pair keeps the form
    for (i in 0 until 4) pressKey(h, "backspace")
    typeText(h, "dev")
    pressKey(h, "tab")
    typeText(h, "a=1 oops")
    pressKey(h, "enter")
    f = h.frame()
    assertTrue(f.contains("k=v pairs"), "banner for a bad pair: " + f)
    assertEquals(0, api.started.size)
    for (i in 0 until 4) pressKey(h, "backspace")
    typeText(h, "b=2")
    pressKey(h, "enter")
    assertEquals(listOf("dev|a=1;b=2;"), api.started)
    // submitted: the RunView of the new run is open
    assertEquals(1, api.feeds.size)
    assertTrue(h.frame().contains("demo #3"), h.frame())
}

@Test
fun escOnStartRunGoesBackAndCancelPostsToTheApi() {
    val api = FakeApi()
    val env = fakeEnv(api)
    val h = startedModel(env, CREDS)
    pressKey(h, "enter")
    pressKey(h, "n")
    pressKey(h, "esc")
    assertTrue(h.frame().contains("demo ─ runs"), h.frame())
    pressKey(h, "enter")
    // c on a running run asks the API to cancel it
    pressKey(h, "c")
    assertEquals(listOf(2L), api.cancelled)
    assertTrue(h.frame().contains("cancel requested"), h.frame())
}

@Test
fun staleFeedBatchesAreIgnoredAfterLeavingTheRunView() {
    val api = FakeApi()
    val env = fakeEnv(api)
    val h = startedModel(env, CREDS)
    pressKey(h, "enter")
    pressKey(h, "enter")
    val old = env.session
    pressKey(h, "q")
    h.send(FeedBatch(old, MessageBatch(listOf(genki.protocol.RunEnd("failed")))))
    assertTrue(h.frame().contains("demo ─ runs"), h.frame())
}

@Test
fun unauthorizedConnectShowsLogin() {
    class DeniedApi : TuiApi {
        val inner = FakeApi()
        override fun me(): MeResponse = throw ApiError(401, "invalid token")
        override fun repos(): List<RepoRow> = inner.repos()
        override fun runs(repoId: Long): List<RunDto> = inner.runs(repoId)
        override fun startRun(repoId: Long, ref: String, params: Map<String, String>): RunDto = inner.startRun(repoId, ref, params)
        override fun cancel(repoId: Long, number: Long) = inner.cancel(repoId, number)
        override fun openFeed(repo: RepoDto, run: RunDto): RunFeed = inner.openFeed(repo, run)
        override fun answerInput(repoId: Long, number: Long, reqId: Long, approve: Boolean) = inner.answerInput(repoId, number, reqId, approve)
        override fun secrets(): List<SecretDto> = inner.secrets()
        override fun putSecret(name: String, value: String, repoId: Long?) = inner.putSecret(name, value, repoId)
        override fun deleteSecret(name: String, repoId: Long?) = inner.deleteSecret(name, repoId)
        override fun bindable(repoId: Long): List<BindableSecretDto> = inner.bindable(repoId)
        override fun bind(repoId: Long, name: String) = inner.bind(repoId, name)
        override fun unbind(repoId: Long, name: String) = inner.unbind(repoId, name)
        override fun triggers(repoId: Long): List<TriggerDto> = inner.triggers(repoId)
        override fun createTrigger(repoId: Long, kind: String, spec: String, intervalS: Long, params: Map<String, String>): TriggerDto = inner.createTrigger(repoId, kind, spec, intervalS, params)
        override fun setTriggerEnabled(repoId: Long, triggerId: Long, enabled: Boolean) = inner.setTriggerEnabled(repoId, triggerId, enabled)
        override fun deleteTrigger(repoId: Long, triggerId: Long) = inner.deleteTrigger(repoId, triggerId)
        override fun builds(repoId: Long): List<AgentDto> = inner.builds(repoId)
        override fun buildLog(repoId: Long, buildId: Long): AgentLogDto = inner.buildLog(repoId, buildId)
        override fun openBuildFeed(buildId: Long): RunFeed = inner.openBuildFeed(buildId)
        override fun allRuns(limit: Int): List<RunDto> = inner.allRuns(limit)
        override fun allAgents(limit: Int): List<AgentDto> = inner.allAgents(limit)
        override fun plugins(): List<PluginStatus> = inner.plugins()
        override fun createRepo(req: CreateRepoRequest): RepoDto = inner.createRepo(req)
        override fun patchRepo(repoId: Long, req: PatchRepoRequest): RepoDto = inner.patchRepo(repoId, req)
        override fun buildAgent(repoId: Long, ref: String): AgentDto = inner.buildAgent(repoId, ref)
        override fun repoTokens(repoId: Long): List<RepoTokenDto> = inner.repoTokens(repoId)
        override fun createRepoToken(repoId: Long, label: String, days: Long): CreatedRepoTokenDto = inner.createRepoToken(repoId, label, days)
        override fun revokeRepoToken(repoId: Long, tokenId: Long) = inner.revokeRepoToken(repoId, tokenId)
    }
    val h = startedModel(TuiEnv(DeniedApi(), { _ -> DeniedApi() }, { _, _, _ -> TokenResponse() }, { _ -> }), CREDS)
    val f = h.frame()
    assertTrue(f.contains("Log in") && f.contains("Username") && f.contains("Password"), f)
    assertTrue(f.contains("http://sentinel.test"), "the url is prefilled: " + f)
}

@Test
fun textFieldEditsAndMasks() {
    var t = TextField("", false).press("a").press("é").press("space").press("b")
    assertEquals("aé b", t.value)
    t = t.press("backspace").press("backspace")
    assertEquals("aé", t.value)
    assertEquals("aé", t.press("ctrl+u").value, "a named key is not text")
    val p = TextField("", true).press("s").press("e")
    assertEquals("••▌", p.shown(true))
}

// ---- Login against a real HTTP server (httptest), HOME in a temp dir

@Test
fun loginScreenPostsTheTokenRequestAndStoresTheCredentials() {
    val home = mkdirTemp("", "genki-tui-home-")
    try {
        setenv("HOME", home)
        val srv = fakeSentinel()
        try {
            // no saved credentials: the Login screen with the --url value
            val initial = TuiState(screen = Screen.LOGIN, creds = Credentials(srv.url, "", ""), urlField = TextField(srv.url), loginFocus = 1)
            val model = tuiModel(realTuiEnv(initial.creds), initial)
            val h = Headless(model)
            assertTrue(h.frame().contains("Log in"), h.frame())

            // a wrong password: the API's message on the screen, still on Login, nothing stored
            typeText(h, "alice")
            pressKey(h, "enter")
            typeText(h, "wrong")
            assertTrue(h.frame().contains("•••••") && !h.frame().contains("wrong"), "the password is masked: " + h.frame())
            pressKey(h, "enter")
            var f = h.frame()
            assertTrue(f.contains("invalid credentials") && f.contains("Log in"), f)
            assertFalse(exists(home + "/.config/genki/credentials"))

            // the right one
            for (i in 0 until 5) pressKey(h, "backspace")
            typeText(h, "secret")
            pressKey(h, "enter")
            f = h.frame()
            // Login ok -> Dashboard (GET /api/repos on the new token; this fake Sentinel has no /api/runs, which the notice says)
            assertTrue(f.contains("alice @ " + srv.url) && f.contains("Last run") && f.contains("demo") && f.contains("not loaded: runs"), f)
            assertFalse(f.contains("gk_issued_token"), "the token is never drawn")
            val saved = readCredentials()
            assertNotNull(saved)
            assertEquals("gk_issued_token", saved.token)
            assertEquals("alice", saved.user)
            assertEquals(srv.url, saved.url)
            assertEquals(384L, stat(home + "/.config/genki/credentials").mode().toLong() and 511L, "file mode 0600")
            assertTrue(readFile(home + "/.config/genki/credentials").decodeToString().contains("gk_issued_token"))
        } finally {
            srv.close()
        }
    } finally {
        removeAll(home)
    }
}

// A Sentinel that knows alice / secret and answers repos for her token. The token is checked on every route but the login.
fun fakeSentinel(): Server {
    val mux = newServeMux()
    mux.post("/api/auth/token") { w, r ->
        val req = TokenRequest()
        unmarshal(readAll(r.body), req)
        if (req.username == "alice" && req.password == "secret") {
            w.json(TokenResponse("gk_issued_token", "alice", false), 201)
        } else {
            writeError(w, 401, "unauthorized", "invalid credentials")
        }
    }
    mux.get("/api/me") { w, r ->
        if (authorized(w, r.header.get("Authorization"))) w.json(MeResponse("alice", false))
    }
    mux.get("/api/repos") { w, r ->
        if (authorized(w, r.header.get("Authorization"))) w.json(listOf(RepoDto(id = 1, name = "demo", defaultBranch = "main")))
    }
    mux.get("/api/repos/{id}/runs") { w, r ->
        if (authorized(w, r.header.get("Authorization"))) w.json(listOf<RunDto>())
    }
    return newServer(mux)
}

fun authorized(w: ResponseWriter, header: String): Boolean {
    if (header == "Bearer gk_issued_token") return true
    writeError(w, 401, "unauthorized", "invalid token")
    return false
}
