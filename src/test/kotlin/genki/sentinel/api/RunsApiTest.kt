package genki.sentinel.api

import genki.host.NoLauncher
import genki.host.AgentLauncher
import genki.host.AgentProcess
import genki.host.AgentSpec
import genki.protocol.StageNode
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.runs.*
import genki.sentinel.store.*
import genki.sentinel.vault.bootVault
import go.context.background
import go.encoding.json.unmarshal
import go.github.com.coder.websocket.*
import go.net.http.Header
import go.net.http.httptest.*
import go.os.mkdirTemp
import go.os.removeAll
import go.time.sleep
import gokotlin.GoTags
import gokotlin.concurrent.*
import kotlin.test.*

// The run REST routes and the WebSocket snapshot / log backfill (P3-05). The scheduler is never started here: runs stay Queued, which is
// what the numbering, authorization, cancel and rerun cases need; the log case drives a LogSink straight into the hub.

private class RunsApiEnv(val api: ApiEnv, val inputs: InputRepo, val writer: RunWriter, val stages: StageRunRepo, val runRepo: RunRepo, val builds: AgentBuildRepo, val service: RunService)

// GK-017: non-generic block (Unit-returning lambdas)
private fun withRunsApi(block: (RunsApiEnv) -> Unit) {
    val dir = mkdirTemp("", "genki-runsapi-")
    try {
        val store = openStore(dir + "/genki.db")
        val hub = Hub()
        val repos = RepoRepo(store)
        val runRepo = RunRepo(store)
        val stages = StageRunRepo(store)
        val inputRepo = InputRepo(store)
        val writer = RunWriter(runRepo, stages, hub, inputRepo)
        val broker = InputBroker(writer, inputRepo)
        val builds = AgentBuildRepo(store)
        val supervisor = Supervisor(dir, runRepo, repos, AgentRegistry(dir, builds, repos), writer, hub, NoLauncher(), NoCleaner())
        val scheduler = Scheduler(1, { _ -> false }, { ctx, id -> supervisor.run(ctx, id) })
        val service = RunService(dir, repos, runRepo, stages, writer, scheduler, supervisor, builds, inputRepo, broker)
        val srv = newServer(apiMux(buildApiDeps(store, dir, service), hub))
        try {
            block(RunsApiEnv(ApiEnv(store, dir, hub, srv, bootVault(store, dir, "").vault), inputRepo, writer, stages, runRepo, builds, service))
        } finally {
            srv.close()
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}

@GoTags("json")
data class WsLogFrame(val topic: String = "", val type: String = "", val payload: LogBatch = LogBatch())

@GoTags("json")
data class WsSnapshotFrame(val topic: String = "", val type: String = "", val payload: RunSnapshot = RunSnapshot())

private fun dialWs(env: ApiEnv, token: String): Conn {
    val header = Header()
    header.set("Authorization", "Bearer " + token)
    val opts = DialOptions()
    opts.httpHeader = header
    val (conn, _) = dial(background(), "ws://" + env.url.substring(7) + "/api/ws", opts)
    conn!!.setReadLimit(MAX_MESSAGE_BYTES.toLong())
    return conn
}

private fun readFrame(conn: Conn): String {
    val (ctx, cancel) = background().withTimeout(10.seconds)
    try {
        val (_, data) = conn.read(ctx)
        return data.decodeToString()
    } finally {
        cancel()
    }
}

private fun wsSend(conn: Conn, text: String) {
    conn.write(background(), MessageText, text.toByteArray())
}

@Test
fun runsApiViewerReadsMaintainerStartsAndNumbersIncrement() {
    withRunsApi { e ->
        val env = e.api
        val maint = env.userWithToken("maint", false)
        val viewer = env.userWithToken("viewer", false)
        val outsider = env.userWithToken("outsider", false)
        val repo = env.repos.create("r", "file:///x", "main")
        env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
        env.members.set(repo.id, viewer.first, ROLE_VIEWER)
        val base = env.url + "/api/repos/" + repo.id.toString() + "/runs"

        assertEquals(403, call("POST", base, viewer.second, "{}").status, "a viewer cannot start")
        assertEquals(404, call("POST", base, outsider.second, "{}").status, "a non-member does not see the repo")
        assertEquals(401, call("POST", base, null, "{}").status)

        val first = call("POST", base, maint.second, null)
        assertEquals(201, first.status, first.body)
        assertTrue(first.body.contains("\"number\":1"), first.body)
        assertTrue(first.body.contains("\"status\":\"Queued\""), first.body)
        assertTrue(first.body.contains("\"ref\":\"main\""), first.body)
        val second = call("POST", base, maint.second, "{\"ref\":\"dev\",\"params\":{\"a\":\"b\"}}")
        assertEquals(201, second.status, second.body)
        assertTrue(second.body.contains("\"number\":2"), second.body)
        assertTrue(second.body.contains("\"ref\":\"dev\""), second.body)
        assertTrue(second.body.contains("\"params\":{\"a\":\"b\"}"), second.body)
        assertEquals(400, call("POST", base, maint.second, "{\"ref\":\"-x\"}").status)
        assertEquals(400, call("POST", base, maint.second, "{\"ref\":\"a b\"}").status)

        val list = call("GET", base, viewer.second, null)
        assertEquals(200, list.status, list.body)
        assertTrue(list.body.indexOf("\"number\":2") < list.body.indexOf("\"number\":1"), "newest first: " + list.body)
        assertEquals(200, call("GET", base + "?limit=1", viewer.second, null).status)
        assertEquals(404, call("GET", base, outsider.second, null).status)
        val one = call("GET", base + "/1", viewer.second, null)
        assertEquals(200, one.status, one.body)
        assertTrue(one.body.contains("\"run\":{") && one.body.contains("\"stages\":"), one.body)
        assertEquals(404, call("GET", base + "/9", viewer.second, null).status)
    }
}

@Test
fun runsApiLogEndpointServesTheFileForViewers() {
    withRunsApi { e ->
        val env = e.api
        val viewer = env.userWithToken("viewer", false)
        val admin = env.userWithToken("admin", true)
        val repo = env.repos.create("r", "file:///x", "main")
        env.members.set(repo.id, viewer.first, ROLE_VIEWER)
        val run = e.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        e.writer.insertStages(run.id, StageNode("sequence", listOf(StageNode("build", listOf(), false)), false))
        e.writer.sync()
        val sink = LogSink(run.id, env.dir, e.writer, env.hub)
        for (i in 1..5) sink.append("build", "stdout", "line " + i.toString())
        sink.close()
        val url = env.url + "/api/repos/" + repo.id.toString() + "/runs/" + run.number.toString() + "/stages/build/log"

        val all = call("GET", url, viewer.second, null)
        assertEquals(200, all.status, all.body)
        val page = LogPage()
        unmarshal(all.body.toByteArray(), page)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), page.lines.map { it.n })
        assertEquals("line 3", page.lines[2].l)
        val rest = LogPage()
        unmarshal(call("GET", url + "?from=3&limit=1", viewer.second, null).body.toByteArray(), rest)
        assertEquals(listOf(4L), rest.lines.map { it.n })
        assertEquals(404, call("GET", url.replace("build", "nope"), viewer.second, null).status)
        assertEquals(400, call("GET", url + "?from=-1", viewer.second, null).status)
        assertEquals(200, call("GET", url, admin.second, null).status)
        // The line count of the stage was reported.
        e.writer.sync()
        assertEquals(5L, e.stages.get(run.id, "build")!!.lineCount)
    }
}

@Test
fun runsApiCancelQueuedRunAndRerunCopiesShaAndParams() {
    withRunsApi { e ->
        val env = e.api
        val maint = env.userWithToken("maint", false)
        val viewer = env.userWithToken("viewer", false)
        val repo = env.repos.create("r", "file:///x", "main")
        env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
        env.members.set(repo.id, viewer.first, ROLE_VIEWER)
        val base = env.url + "/api/repos/" + repo.id.toString() + "/runs"
        val made = call("POST", base, maint.second, "{\"ref\":\"dev\",\"params\":{\"k\":\"v\"}}")
        assertEquals(201, made.status, made.body)
        val sha = "0123456789abcdef0123456789abcdef01234567"
        e.writer.setCommit(idOf(made.body), sha)
        e.writer.sync()

        assertEquals(403, call("POST", base + "/1/cancel", viewer.second, null).status)
        assertEquals(403, call("POST", base + "/1/rerun", viewer.second, null).status)
        val rerun = call("POST", base + "/1/rerun", maint.second, null)
        assertEquals(201, rerun.status, rerun.body)
        assertTrue(rerun.body.contains("\"number\":2"), rerun.body)
        assertTrue(rerun.body.contains("\"commitSha\":\"" + sha + "\""), rerun.body)
        assertTrue(rerun.body.contains("\"params\":{\"k\":\"v\"}"), rerun.body)
        assertTrue(rerun.body.contains("\"ref\":\"dev\""), rerun.body)
        assertTrue(rerun.body.contains("\"rerunOf\":" + idOf(made.body).toString()), rerun.body)

        val cancelled = call("POST", base + "/1/cancel", maint.second, null)
        assertEquals(200, cancelled.status, cancelled.body)
        assertTrue(cancelled.body.contains("\"status\":\"Cancelled\""), cancelled.body)
        assertEquals(409, call("POST", base + "/1/cancel", maint.second, null).status, "a finished run cannot be cancelled again")
        assertEquals(404, call("POST", base + "/7/cancel", maint.second, null).status)
    }
}

@Test
fun wsSubscribeRunSendsSnapshotThenEvents() {
    withRunsApi { e ->
        val env = e.api
        val viewer = env.userWithToken("viewer", false)
        val stranger = env.userWithToken("stranger", false)
        val repo = env.repos.create("r", "file:///x", "main")
        env.members.set(repo.id, viewer.first, ROLE_VIEWER)
        val run = e.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        e.writer.insertStages(run.id, StageNode("sequence", listOf(StageNode("build", listOf(), false)), false))
        e.writer.sync()

        val conn = dialWs(env, viewer.second)
        readFrame(conn) // hello
        wsSend(conn, "{\"type\":\"subscribe\",\"topic\":\"run:" + run.id.toString() + "\"}")
        val snap = WsSnapshotFrame()
        unmarshal(readFrame(conn).toByteArray(), snap)
        assertEquals("snapshot", snap.type)
        assertEquals(run.id, snap.payload.run.id)
        assertEquals(RUN_QUEUED, snap.payload.run.status)
        assertEquals(listOf("build"), snap.payload.stages.map { it.name })
        // A later change arrives as an event.
        e.writer.cancelQueued(run.id)
        val ev = readFrame(conn)
        assertTrue(ev.contains("\"type\":\"run.updated\"") && ev.contains("\"status\":\"Cancelled\""), ev)
        conn.closeNow()

        val other = dialWs(env, stranger.second)
        readFrame(other)
        wsSend(other, "{\"type\":\"subscribe\",\"topic\":\"run:" + run.id.toString() + "\"}")
        assertTrue(readFrame(other).contains("\"code\":404"))
        other.closeNow()
    }
}

// A subscriber that joins mid-run with fromLine=0 gets every line once and in order: the backfill from the file, then the live
// batches without the lines the backfill already sent (spec 08 "Backfill without gap or duplicate").
@Test
fun wsLogSubscribeMidRunGetsEveryLineExactlyOnceInOrder() {
    withRunsApi { e ->
        val env = e.api
        val viewer = env.userWithToken("viewer", false)
        val repo = env.repos.create("r", "file:///x", "main")
        env.members.set(repo.id, viewer.first, ROLE_VIEWER)
        val run = e.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        e.writer.insertStages(run.id, StageNode("sequence", listOf(StageNode("build", listOf(), false)), false))
        e.writer.sync()
        val total = 3000
        val sink = LogSink(run.id, env.dir, e.writer, env.hub)
        val path = env.dir + "/" + stageLogPath(run.id, "build")
        val topic = "run:" + run.id.toString() + ":log:build"

        val finished = Chan<Boolean>()
        go {
            for (i in 1..total) {
                sink.append("build", "stdout", "line " + i.toString())
                if (i % 100 == 0) sleep(5.milliseconds)
            }
            finished.close()
        }
        // Join once a good part of the log is in the file, while the writer is still going.
        var waited = 0
        while (readLogLines(path, 0, 700).size < 600 && waited < 5000) {
            sleep(5.milliseconds)
            waited += 5
        }
        val conn = dialWs(env, viewer.second)
        readFrame(conn) // hello
        wsSend(conn, "{\"type\":\"subscribe\",\"topic\":\"" + topic + "\",\"fromLine\":0}")
        val got = mutableListOf<Long>()
        var shape = "" // first-last of every frame, for the failure message
        while (got.size < total) {
            val f = WsLogFrame()
            unmarshal(readFrame(conn).toByteArray(), f)
            assertEquals("log.batch", f.type)
            if (f.payload.lines.isNotEmpty()) shape = shape + " " + f.payload.lines[0].n.toString() + "-" + f.payload.lines[f.payload.lines.size - 1].n.toString()
            for (l in f.payload.lines) {
                got.add(l.n)
                assertEquals("line " + l.n.toString(), l.l)
            }
        }
        finished.receive()
        sink.close()
        // The first difference only: a failure should not print 3000 numbers.
        var bad = ""
        for (i in 0 until total) {
            if (bad == "" && (i >= got.size || got[i] != (i + 1).toLong())) bad = "position " + i.toString() + " holds " + (if (i < got.size) got[i].toString() else "nothing") + ", want " + (i + 1).toString()
        }
        assertEquals("", bad, shape)
        assertEquals(total, got.size)
        conn.closeNow()
    }
}

@Test
fun wsLogSubscribeWithFromLineSkipsWhatTheClientHas() {
    withRunsApi { e ->
        val env = e.api
        val admin = env.userWithToken("admin", true)
        val repo = env.repos.create("r", "file:///x", "main")
        val run = e.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        e.writer.insertStages(run.id, StageNode("sequence", listOf(StageNode("build", listOf(), false)), false))
        val sink = LogSink(run.id, env.dir, e.writer, env.hub)
        for (i in 1..10) sink.append("build", "stdout", "line " + i.toString())
        sink.close()
        val conn = dialWs(env, admin.second)
        readFrame(conn)
        wsSend(conn, "{\"type\":\"subscribe\",\"topic\":\"run:" + run.id.toString() + ":log:build\",\"fromLine\":7}")
        val f = WsLogFrame()
        unmarshal(readFrame(conn).toByteArray(), f)
        assertEquals(listOf(8L, 9L, 10L), f.payload.lines.map { it.n })
        conn.closeNow()
    }
}

// P3-06: the snapshot carries the graph of the run's agent (spec 08), so the TUI can draw parallel blocks the stage rows do not show.
@Test
fun snapshotCarriesTheGraphOfTheRunsAgent() {
    withRunsApi { e ->
        val env = e.api
        val viewer = env.userWithToken("viewer", false)
        val repo = env.repos.create("r", "file:///x", "main")
        env.members.set(repo.id, viewer.first, ROLE_VIEWER)
        val graph = "{\"name\":\"sequence\",\"children\":[{\"name\":\"build\"},{\"name\":\"parallel\",\"parallel\":true,\"children\":[{\"name\":\"a\"},{\"name\":\"b\"}]}]}"
        val build = e.builds.insert(repo.id, "upload", "abc", "/x", "Ready", graph)
        val withAgent = e.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        e.writer.setAgent(withAgent.id, build.id)
        val without = e.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        e.writer.sync()

        val base = env.url + "/api/repos/" + repo.id.toString() + "/runs/"
        val a = RunSnapshot()
        unmarshal(call("GET", base + withAgent.number.toString(), viewer.second, null).body.toByteArray(), a)
        assertEquals("sequence", a.graph.name)
        assertEquals(listOf("build", "parallel"), a.graph.children.map { it.name })
        assertTrue(a.graph.children[1].parallel)
        assertEquals(listOf("a", "b"), a.graph.children[1].children.map { it.name })
        val b = RunSnapshot()
        unmarshal(call("GET", base + without.number.toString(), viewer.second, null).body.toByteArray(), b)
        assertEquals("", b.graph.name)
    }
}

@Test
fun runsApiInputAnswerNeedsMaintainerAndOpenRequest() {
    withRunsApi { e ->
        val env = e.api
        val maint = env.userWithToken("maint", false)
        val viewer = env.userWithToken("viewer", false)
        val outsider = env.userWithToken("outsider", false)
        val repo = env.repos.create("r", "file:///x", "main")
        env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
        env.members.set(repo.id, viewer.first, ROLE_VIEWER)
        // A run that is Running and asks for approval (no agent: the writer does what the supervisor would).
        val run = e.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        assertTrue(e.writer.begin(run.id))
        assertTrue(e.writer.running(run.id))
        val req = e.writer.openInput(run.id, "deploy", "go live?")
        e.writer.sync()
        assertEquals(RUN_WAITING_INPUT, e.runRepo.get(run.id)!!.status)
        val base = env.url + "/api/repos/" + repo.id.toString() + "/runs/" + run.number.toString()
        val url = base + "/input/" + req.id.toString()

        // The run detail carries the open request.
        val detail = call("GET", base, viewer.second, null)
        assertEquals(200, detail.status, detail.body)
        assertTrue(detail.body.contains("\"inputs\":[{") && detail.body.contains("go live?"), detail.body)

        assertEquals(401, call("POST", url, null, "{\"approve\":true}").status)
        assertEquals(403, call("POST", url, viewer.second, "{\"approve\":true}").status, "a viewer cannot answer")
        assertEquals(404, call("POST", url, outsider.second, "{\"approve\":true}").status)
        assertEquals(400, call("POST", url, maint.second, "{}").status, "approve is required")
        assertEquals(400, call("POST", url, maint.second, "nope").status)
        assertEquals(404, call("POST", base + "/input/999", maint.second, "{\"approve\":true}").status)
        assertEquals(404, call("POST", base + "/input/x", maint.second, "{\"approve\":true}").status)
        assertEquals(RUN_WAITING_INPUT, e.runRepo.get(run.id)!!.status, "no failed call changed the run")

        val ok = call("POST", url, maint.second, "{\"approve\":false}")
        assertEquals(200, ok.status, ok.body)
        assertTrue(ok.body.contains("\"status\":\"rejected\"") && ok.body.contains("\"answeredBy\":" + maint.first.toString()), ok.body)
        assertEquals(RUN_RUNNING, e.runRepo.get(run.id)!!.status)
        assertEquals(409, call("POST", url, maint.second, "{\"approve\":true}").status, "answered already")
        val after = call("GET", base, viewer.second, null)
        assertTrue(after.body.contains("\"inputs\":[]"), after.body)
    }
}

// ---- params validation on enqueue (P7-01, spec 04)

private fun graphWithParams(vararg names: String): String =
    "{\"name\":\"sequence\",\"children\":[{\"name\":\"build\"}],\"parallel\":false,\"params\":[" + names.joinToString(",") { "\"" + it + "\"" } + "]}"

@Test
fun aManualRunWithAnUndeclaredParamIs400InvalidParamsForAnUploadRepoAndABuildSourceAcceptsAnything() {
    withRunsApi { e ->
        val env = e.api
        val maint = env.userWithToken("maint", false)
        // a build source: the agent depends on the commit, so nothing is checked at enqueue (the Supervisor checks after resolve)
        val built = env.repos.create("b", "file:///x", "main")
        env.members.set(built.id, maint.first, ROLE_MAINTAINER)
        e.builds.insert(built.id, "build", "a", "/x", "Ready", graphWithParams("env"))
        val bb = env.url + "/api/repos/" + built.id.toString() + "/runs"
        assertEquals(201, call("POST", bb, maint.second, "{\"params\":{\"anything\":\"1\"}}").status)

        val repo = env.repos.create("r", "file:///x", "main", "upload", false, 3600L)
        env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
        val base = env.url + "/api/repos/" + repo.id.toString() + "/runs"
        // not pinned yet: unknown graph
        assertEquals(201, call("POST", base, maint.second, "{\"params\":{\"anything\":\"1\"}}").status)
        // a pinned agent whose graph predates `params` (null, not an empty list): still unknown
        val old = e.builds.insert(repo.id, "upload", "a", "/x", "Ready", "{\"name\":\"sequence\",\"children\":[{\"name\":\"build\"}]}")
        env.repos.setPinned(repo.id, old.id)
        assertEquals(201, call("POST", base, maint.second, "{\"params\":{\"anything\":\"1\"}}").status)
        val pin = e.builds.insert(repo.id, "upload", "b", "/x", "Ready", graphWithParams("env", "region"))
        env.repos.setPinned(repo.id, pin.id)
        assertEquals(201, call("POST", base, maint.second, "{\"params\":{\"env\":\"prod\"}}").status)
        assertEquals(201, call("POST", base, maint.second, "{}").status)
        val bad = call("POST", base, maint.second, "{\"params\":{\"env\":\"prod\",\"zeta\":\"1\",\"alpha\":\"2\"}}")
        assertEquals(400, bad.status, bad.body)
        assertTrue(bad.body.contains("\"code\":\"invalid_params\"") && bad.body.contains("unknown params: alpha, zeta"), bad.body)
        // no run was created for the refused one: 4 accepted so far
        assertEquals(4, e.runRepo.page(repo.id, 50, null).size)
        // a declared-nothing pipeline refuses every param; a rerun is checked as well (run 1 had a param)
        val none = e.builds.insert(repo.id, "upload", "c", "/x", "Ready", graphWithParams())
        env.repos.setPinned(repo.id, none.id)
        assertEquals(400, call("POST", base, maint.second, "{\"params\":{\"env\":\"prod\"}}").status)
        assertEquals(201, call("POST", base, maint.second, "{}").status)
        val rerun = call("POST", base + "/1/rerun", maint.second, null)
        assertEquals(400, rerun.status, rerun.body)
        assertTrue(rerun.body.contains("invalid_params"), rerun.body)
    }
}

@Test
fun anUploadRepoChecksAgainstItsPinnedAgentNotTheNewestBuild() {
    withRunsApi { e ->
        val env = e.api
        val maint = env.userWithToken("maint", false)
        val repo = env.repos.create("up", "file:///x", "main", "upload", false, 3600L)
        env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
        val base = env.url + "/api/repos/" + repo.id.toString() + "/runs"
        val pinned = e.builds.insert(repo.id, "upload", "a", "/x", "Ready", graphWithParams("env"))
        e.builds.insert(repo.id, "upload", "b", "/x", "Ready", graphWithParams("other"))
        // nothing pinned: unknown
        assertEquals(201, call("POST", base, maint.second, "{\"params\":{\"other\":\"1\"}}").status)
        env.repos.setPinned(repo.id, pinned.id)
        assertEquals(201, call("POST", base, maint.second, "{\"params\":{\"env\":\"1\"}}").status)
        val bad = call("POST", base, maint.second, "{\"params\":{\"other\":\"1\"}}")
        assertEquals(400, bad.status, bad.body)
        assertTrue(bad.body.contains("unknown params: other"), bad.body)
    }
}

@Test
fun triggerAndPluginRunsWithUndeclaredParamsEndErroredWithTheNames() {
    withRunsApi { e ->
        val made = e.api.repos.create("r", "file:///x", "main", "upload", false, 3600L)
        e.api.repos.setPinned(made.id, e.builds.insert(made.id, "upload", "a", "/x", "Ready", graphWithParams("env")).id)
        val repo = e.api.repos.get(made.id)!!
        val trig = TriggerRepo(e.api.store).create(repo.id, "poll", "main", "{}", 60L, true, 0L).id
        val ok = e.service.startFromTrigger(repo, "main", "", mapOf("env" to "prod"), trig, "poll")
        e.writer.sync()
        assertEquals("Queued", e.runRepo.get(ok.id)!!.status)
        assertEquals("poll", e.runRepo.get(ok.id)!!.triggerKind)
        val bad = e.service.startFromTrigger(repo, "main", "", mapOf("env" to "prod", "nope" to "1"), trig, "cron")
        e.writer.sync()
        val got = e.runRepo.get(bad.id)!!
        assertEquals("Errored", got.status)
        assertEquals("invalid params: unknown params: nope", got.error)
        assertTrue(got.finishedAt > 0L)
        assertEquals("cron", got.triggerKind)
        val plug = e.service.startFromPlugin(repo, "main", "", mapOf("zz" to "1"), "plugin:hook")
        e.writer.sync()
        assertEquals("Errored", e.runRepo.get(plug.id)!!.status)
        assertEquals("invalid params: unknown params: zz", e.runRepo.get(plug.id)!!.error)
        assertEquals("plugin:hook", e.runRepo.get(plug.id)!!.triggerKind)
    }
}

// P8: GET /api/runs and GET /api/agents list every visible repo's runs and agents, newest first; a non-member sees nothing of a repo.
@Test
fun overviewListsRunsAndAgentsOfTheVisibleReposOnly() {
    withRunsApi { e ->
        val env = e.api
        val admin = env.userWithToken("admin", true)
        val viewer = env.userWithToken("viewer", false)
        val loner = env.userWithToken("loner", false)
        val a = env.repos.create("a", "file:///a", "main")
        val b = env.repos.create("b", "file:///b", "main")
        env.members.set(a.id, viewer.first, ROLE_VIEWER)
        e.writer.createRun(a.id, "main", mapOf(), null, null, "")
        e.writer.createRun(b.id, "main", mapOf(), null, null, "")
        e.writer.createRun(a.id, "dev", mapOf(), null, null, "")
        e.builds.insertBuilding(b.id, "tree-b", "")
        e.builds.insertBuilding(a.id, "tree-a", "")

        val all = call("GET", env.url + "/api/runs", admin.second, null)
        assertEquals(200, all.status, all.body)
        val runs = mutableListOf<RunDto>()
        unmarshal(all.body.toByteArray(), ptr(runs))
        assertEquals(listOf(a.id, b.id, a.id), runs.map { it.repoId }, all.body)
        assertTrue(runs[0].id > runs[1].id && runs[1].id > runs[2].id, "newest first: " + all.body)

        val seen = call("GET", env.url + "/api/runs?limit=1", viewer.second, null)
        val mine = mutableListOf<RunDto>()
        unmarshal(seen.body.toByteArray(), ptr(mine))
        assertEquals(1, mine.size, seen.body)
        assertEquals("dev", mine[0].ref, seen.body)
        assertEquals("[]", call("GET", env.url + "/api/runs", loner.second, null).body.trim())
        assertEquals(401, call("GET", env.url + "/api/runs", null, null).status)

        val agents = call("GET", env.url + "/api/agents", viewer.second, null)
        assertEquals(200, agents.status, agents.body)
        assertTrue(agents.body.contains("tree-a") && !agents.body.contains("tree-b"), agents.body)
        assertTrue(call("GET", env.url + "/api/agents", admin.second, null).body.contains("tree-b"))
    }
}
