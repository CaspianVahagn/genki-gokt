package genki.sentinel.agents

import gokotlin.fs.exists
import genki.sentinel.store.*
import go.context.Context
import go.context.background
import go.context.withCancel
import go.os.FileMode
import go.os.mkdirAll
import go.os.mkdirTemp
import go.os.readFile
import go.os.removeAll
import go.os.writeFile
import go.sync.Mutex
import go.time.sleep
import gokotlin.concurrent.*
import kotlin.test.*

// The agent registry's build path (P5-01) with a fake builder behind AgentBuilder: the resolve state machine of spec 05, one build per
// (repo, tree hash), events, retention and boot recovery. The Docker builder has its own test (runs/AgentBuildRunTest.kt).

private const val FAKE_AGENT = "#!/bin/sh\necho '{\"name\":\"sequence\",\"children\":[],\"parallel\":false}'\n"

class FakeBuilder : AgentBuilder {
    private val mu = Mutex()
    private var count = 0
    var failLine = "" // non-empty: the build prints it and fails
    var gate: Chan<Boolean>? = null // when set, a build waits until it is closed
    var agentText = FAKE_AGENT
    var sawRepo = false
    var sawLibrary = false
    var removedContainers = 0

    fun calls(): Int {
        mu.lock()
        val c = count
        mu.unlock()
        return c
    }

    override fun build(ctx: Context, req: BuildRequest, onLine: (String) -> Unit): BuildResult {
        mu.lock()
        count++
        mu.unlock()
        sawRepo = exists(req.workDir + "/repo/" + req.pipelineDir + "/gokt.yaml")
        sawLibrary = exists(req.workDir + "/genki/gokt.yaml") && !exists(req.workDir + "/genki/app") && !exists(req.workDir + "/genki/.git")
        onLine("==> fake build " + req.buildId.toString())
        val g = gate
        if (g != null) g.receive()
        if (failLine != "") {
            onLine(failLine)
            return BuildResult(false, "build exited with code 2")
        }
        writeFile(req.workDir + "/out/agent", agentText.toByteArray(), FileMode("755".toInt(8)))
        return BuildResult(true, "")
    }

    override fun removeBuildContainers() {
        removedContainers++
    }
}

class RecordingEvents : BuildEvents {
    private val mu = Mutex()
    val statuses = mutableListOf<String>()
    val lines = mutableListOf<String>()

    override fun updated(build: AgentBuild) {
        mu.lock()
        statuses.add(build.status)
        mu.unlock()
    }

    override fun log(buildId: Long, lines: List<String>) {
        mu.lock()
        this.lines.addAll(lines)
        mu.unlock()
    }

    fun statusList(): List<String> {
        mu.lock()
        val c = statuses.toList()
        mu.unlock()
        return c
    }

    fun lineList(): List<String> {
        mu.lock()
        val c = lines.toList()
        mu.unlock()
        return c
    }
}

class BuildEnv(val dir: String, val store: Store) {
    val repos = RepoRepo(store)
    val builds = AgentBuildRepo(store)
    val fake = FakeBuilder()
    val events = RecordingEvents()
    val library = dir + "/library"
    val registry = AgentRegistry(dir, builds, repos, fake, events, library)

    init {
        mkdirAll(library + "/src/main/kotlin", FileMode("755".toInt(8)))
        mkdirAll(library + "/app/src", FileMode("755".toInt(8)))
        mkdirAll(library + "/.git", FileMode("755".toInt(8)))
        writeFile(library + "/gokt.yaml", "source: src/main/kotlin\n".toByteArray(), FileMode("644".toInt(8)))
        writeFile(library + "/app/src/x", "x".toByteArray(), FileMode("644".toInt(8)))
        writeFile(library + "/.git/config", "x".toByteArray(), FileMode("644".toInt(8)))
    }

    fun repo(name: String = "r"): Repo = repos.create(name, "file:///x", "main", "build", false, 3600)

    // A checkout with a .genki/ whose Pipeline.kt says `marker`: a different marker is a different tree hash.
    fun workspace(name: String, marker: String): String {
        val w = dir + "/ws-" + name
        mkdirAll(w + "/.genki/src/main/kotlin", FileMode("755".toInt(8)))
        writeFile(w + "/.genki/gokt.yaml", "program: agent\n".toByteArray(), FileMode("644".toInt(8)))
        writeFile(w + "/.genki/src/main/kotlin/Pipeline.kt", ("// " + marker + "\n").toByteArray(), FileMode("644".toInt(8)))
        return w
    }

    fun waitFor(what: String, timeoutMs: Long, cond: () -> Boolean) {
        var waited = 0L
        while (!cond()) {
            if (waited >= timeoutMs) fail("timed out waiting for " + what)
            sleep(20.milliseconds)
            waited += 20L
        }
    }
}

// GK-017: non-generic block (Unit-returning lambdas)
fun withBuildEnv(block: (BuildEnv) -> Unit) {
    val dir = mkdirTemp("", "genki-builds-")
    try {
        val store = openStore(dir + "/genki.db")
        try {
            block(BuildEnv(dir, store))
        } finally {
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}

@Test
fun resolveBuildsOnceThenReusesTheReadyBuild() {
    withBuildEnv { env ->
        val repo = env.repo()
        val ws = env.workspace("a", "one")
        val seen = mutableListOf<Long>()
        val first = env.registry.resolve(background(), repo, ws) { id -> seen.add(id) }
        assertEquals(1, env.fake.calls())
        assertTrue(env.fake.sawRepo)
        // The library copy has the sources and leaves out app/ and .git
        assertTrue(env.fake.sawLibrary)
        assertEquals(listOf(first.id), seen)

        val row = env.builds.get(first.id)!!
        assertEquals(STATUS_READY, row.status)
        assertEquals(SOURCE_BUILD, row.source)
        assertEquals(treeHash(ws + "/.genki"), row.treeSha256)
        assertEquals(64, row.binSha256.length)
        assertTrue(row.graphJson.contains("sequence"), row.graphJson)
        assertEquals(env.dir + "/agents/" + repo.id.toString() + "/build-" + row.treeSha256 + "/agent", first.path)
        assertEquals(FAKE_AGENT, readFile(first.path).decodeToString())
        // The work copies are gone, the log stays.
        assertFalse(exists(env.dir + "/agents/" + repo.id.toString() + "/build-" + row.treeSha256 + "/work"))
        assertTrue(readFile(env.dir + "/agents/" + repo.id.toString() + "/build-" + row.treeSha256 + "/build.log").decodeToString().contains("==> fake build"))
        // The workspace itself was not touched by the build copy.
        assertFalse(exists(ws + "/.genki/gen"))

        // Another checkout of the same tree: the same build, no new one. A callback is not needed for a reused build.
        val ws2 = env.workspace("a2", "one")
        val again = env.registry.resolve(background(), repo, ws2)
        assertEquals(first.id, again.id)
        assertEquals(1, env.fake.calls())

        // An edit of a .kt file is a new tree: a second build.
        val third = env.registry.resolve(background(), repo, env.workspace("b", "two"))
        assertNotEquals(first.id, third.id)
        assertEquals(2, env.fake.calls())

        // Events: Building, Verifying, Ready per build, and the log lines.
        assertEquals(listOf(STATUS_BUILDING, STATUS_VERIFYING, STATUS_READY, STATUS_BUILDING, STATUS_VERIFYING, STATUS_READY), env.events.statusList())
        env.waitFor("log lines", 2000) { env.events.lineList().contains("==> fake build " + first.id.toString()) }
    }
}

@Test
fun failedBuildOfTheSameHashIsAnErrorWithTheDiagnosticAndNotRebuilt() {
    withBuildEnv { env ->
        val repo = env.repo()
        val ws = env.workspace("a", "broken")
        env.fake.failLine = "/work/repo/.genki/src/main/kotlin/Pipeline.kt:7:12: error: Unresolved reference 'nope'."
        var detail = ""
        try {
            env.registry.resolve(background(), repo, ws)
        } catch (e: AgentException) {
            detail = e.detail
        }
        val row = env.builds.byTree(repo.id, treeHash(ws + "/.genki"))!!
        assertEquals(STATUS_FAILED, row.status)
        // The first diagnostic is the reason, without the container's path prefix.
        assertEquals(".genki/src/main/kotlin/Pipeline.kt:7:12: error: Unresolved reference 'nope'.", row.error)
        assertTrue(detail.contains("agent build failed (build " + row.id.toString() + ")"), detail)
        assertTrue(detail.contains("Pipeline.kt:7:12: error:"), detail)
        assertEquals(1, env.fake.calls())

        // Same hash again: the same error, no rebuild.
        var again = ""
        try {
            env.registry.resolve(background(), repo, env.workspace("a2", "broken"))
        } catch (e: AgentException) {
            again = e.detail
        }
        assertEquals(detail, again)
        assertEquals(1, env.fake.calls())

        // The log is served, the failure is in the row.
        val log = env.registry.buildLog(repo, row.id)
        assertTrue(log.log.contains("error: Unresolved reference"), log.log)
        assertEquals(STATUS_FAILED, log.build.status)

        // Fixing .genki/ is a new hash, which builds.
        env.fake.failLine = ""
        val ok = env.registry.resolve(background(), repo, env.workspace("fixed", "fixed"))
        assertEquals(STATUS_READY, env.builds.get(ok.id)!!.status)
        assertEquals(2, env.fake.calls())
        assertEquals(listOf(STATUS_BUILDING, STATUS_FAILED, STATUS_BUILDING, STATUS_VERIFYING, STATUS_READY), env.events.statusList())
    }
}

@Test
fun failedWithoutADiagnosticStoresTheBuildersReason() {
    withBuildEnv { env ->
        val repo = env.repo()
        env.fake.failLine = "go: something broke"
        try {
            env.registry.resolve(background(), repo, env.workspace("a", "x"))
            fail("expected a failure")
        } catch (e: AgentException) {
            assertTrue(e.detail.contains("build exited with code 2"), e.detail)
        }
    }
}

@Test
fun aBinaryThatCannotDescribeItselfFailsTheBuild() {
    withBuildEnv { env ->
        val repo = env.repo()
        env.fake.agentText = "#!/bin/sh\necho not json\n"
        try {
            env.registry.resolve(background(), repo, env.workspace("a", "x"))
            fail("expected a failure")
        } catch (e: AgentException) {
            assertTrue(e.detail.contains("describe:"), e.detail)
        }
        val row = env.builds.byTree(repo.id, treeHash(env.dir + "/ws-a/.genki"))!!
        assertEquals(STATUS_FAILED, row.status)
        assertFalse(exists(env.dir + "/agents/" + repo.id.toString() + "/build-" + row.treeSha256 + "/agent"))
    }
}

@Test
fun concurrentResolvesOfOneHashStartOneBuildAndAWaiterThatIsCancelledDoesNotStopIt() {
    withBuildEnv { env ->
        val repo = env.repo()
        val gate = Chan<Boolean>()
        env.fake.gate = gate
        val results = Chan<Long>(8)
        val errors = Chan<String>(8)
        val seen = Mutex()
        val callbacks = mutableListOf<Long>()
        for (i in 0 until 3) {
            val ws = env.workspace("w" + i.toString(), "same")
            go {
                try {
                    val a = env.registry.resolve(background(), repo, ws) { id ->
                        seen.lock()
                        callbacks.add(id)
                        seen.unlock()
                    }
                    results.send(a.id)
                } catch (e: Exception) {
                    errors.send(e.message ?: "failed")
                }
            }
        }
        // A fourth resolve is cancelled while it waits.
        val (cctx, cancel) = background().withCancel()
        val cancelled = Chan<String>(1)
        val wsC = env.workspace("wc", "same")
        go {
            try {
                env.registry.resolve(cctx, repo, wsC)
                cancelled.send("resolved")
            } catch (e: AgentException) {
                cancelled.send(e.code)
            }
        }
        env.waitFor("the build to start", 5000) { env.fake.calls() == 1 }
        env.waitFor("the waiters to register", 5000) {
            seen.lock()
            val n = callbacks.size
            seen.unlock()
            n == 3
        }
        assertEquals(1, env.fake.calls())
        assertEquals(1, env.builds.page(repo.id, 10, null).size)
        assertEquals(STATUS_BUILDING, env.builds.page(repo.id, 10, null)[0].status)

        cancel()
        assertEquals("cancelled", cancelled.receive())
        // The build goes on: the others still get its agent.
        assertEquals(1, env.fake.calls())
        assertEquals(STATUS_BUILDING, env.builds.page(repo.id, 10, null)[0].status)

        gate.close()
        val ids = mutableSetOf<Long>()
        for (i in 0 until 3) ids.add(results.receive())
        assertEquals(1, ids.size)
        assertEquals(1, env.fake.calls())
        assertEquals(STATUS_READY, env.builds.get(ids.first())!!.status)
        seen.lock()
        assertEquals(listOf(ids.first(), ids.first(), ids.first()), callbacks.toList())
        seen.unlock()
    }
}

@Test
fun noPipelineDirOrNoBuilderIsNoAgent() {
    withBuildEnv { env ->
        val repo = env.repo()
        mkdirAll(env.dir + "/empty", FileMode("755".toInt(8)))
        try {
            env.registry.resolve(background(), repo, env.dir + "/empty")
            fail("expected no_agent")
        } catch (e: AgentException) {
            assertEquals("no_agent", e.code)
            assertTrue(e.detail.contains("no .genki/"), e.detail)
        }
        val plain = AgentRegistry(env.dir, env.builds, env.repos)
        try {
            plain.resolve(background(), repo, env.workspace("a", "x"))
            fail("expected no_agent")
        } catch (e: AgentException) {
            assertEquals("no_agent", e.code)
        }
        assertEquals(0, env.fake.calls())
    }
}

// A Ready row with a directory under agents/, for the retention tests.
private fun readyRow(env: BuildEnv, repo: Repo, n: Int): AgentBuild {
    val tree = "t" + n.toString()
    val dir = env.dir + "/agents/" + repo.id.toString() + "/build-" + tree
    mkdirAll(dir, FileMode("755".toInt(8)))
    writeFile(dir + "/agent", "x".toByteArray(), FileMode("755".toInt(8)))
    val row = env.builds.insertBuilding(repo.id, tree, dir + "/agent")
    env.builds.markReady(row.id, "b" + n.toString(), "{}")
    return env.builds.get(row.id)!!
}

@Test
fun retentionKeepsTenReadyPlusPinnedPlusAgentsOfActiveRunsAndRetiresTheRest() {
    withBuildEnv { env ->
        val repo = env.repo()
        val rows = mutableListOf<AgentBuild>()
        for (n in 1..14) rows.add(readyRow(env, repo, n))
        // rows[0] (oldest) is pinned, rows[1] is used by a Running run, rows[2] and rows[3] are the ones that go.
        env.repos.setPinned(repo.id, rows[0].id)
        val runs = RunRepo(env.store)
        val run = runs.create(repo.id, "main", "{}", null, null, "")
        runs.setAgent(run.id, rows[1].id)
        assertTrue(runs.transition(run.id, listOf(RUN_QUEUED), RUN_RUNNING, "", 1L, 0L))

        env.registry.gc(repo.id)

        val status = rows.map { env.builds.get(it.id)!!.status }
        assertEquals(STATUS_READY, status[0], "pinned")
        assertEquals(STATUS_READY, status[1], "used by an active run")
        assertEquals(STATUS_RETIRED, status[2])
        assertEquals(STATUS_RETIRED, status[3])
        for (i in 4 until 14) assertEquals(STATUS_READY, status[i], "newest ten, index " + i.toString())
        assertFalse(exists(env.dir + "/agents/" + repo.id.toString() + "/build-t3"))
        assertFalse(exists(env.dir + "/agents/" + repo.id.toString() + "/build-t4"))
        assertTrue(exists(env.dir + "/agents/" + repo.id.toString() + "/build-t1/agent"))
        assertTrue(exists(env.dir + "/agents/" + repo.id.toString() + "/build-t2/agent"))
        assertTrue(exists(env.dir + "/agents/" + repo.id.toString() + "/build-t14/agent"))

        // A Retired tree counts as none: resolving it builds again.
        assertTrue(env.events.statusList().contains(STATUS_RETIRED))
    }
}

@Test
fun aReadyBuildWhoseFileIsGoneIsRetiredAndBuiltAgain() {
    withBuildEnv { env ->
        val repo = env.repo()
        val ws = env.workspace("a", "x")
        val first = env.registry.resolve(background(), repo, ws)
        removeAll(first.path)
        val second = env.registry.resolve(background(), repo, env.workspace("a2", "x"))
        assertNotEquals(first.id, second.id)
        assertEquals(STATUS_RETIRED, env.builds.get(first.id)!!.status)
        assertEquals(2, env.fake.calls())
    }
}

@Test
fun bootRecoveryFailsBuildingRowsAndRemovesTheirContainersAndWorkCopies() {
    withBuildEnv { env ->
        val repo = env.repo()
        val dir = env.dir + "/agents/" + repo.id.toString() + "/build-tx"
        mkdirAll(dir + "/work/repo", FileMode("755".toInt(8)))
        val building = env.builds.insertBuilding(repo.id, "tx", dir + "/agent")
        val verifying = env.builds.insertBuilding(repo.id, "ty", dir + "/agent")
        env.builds.setStatus(verifying.id, STATUS_VERIFYING)
        val ready = readyRow(env, repo, 1)

        assertEquals(2, env.registry.recoverBuilds())
        assertEquals(1, env.fake.removedContainers)
        for (id in listOf(building.id, verifying.id)) {
            val r = env.builds.get(id)!!
            assertEquals(STATUS_FAILED, r.status)
            assertEquals("sentinel restarted", r.error)
        }
        assertFalse(exists(dir + "/work"))
        assertEquals(STATUS_READY, env.builds.get(ready.id)!!.status)
        assertEquals(0, env.registry.recoverBuilds())
    }
}

// Holds the build goroutine right after it has marked its build Failed, while the build still counts as running.
private class HoldOnFailed : BuildEvents {
    val reached = Chan<Boolean>(4)
    val release = Chan<Boolean>()

    override fun updated(build: AgentBuild) {
        if (build.status != STATUS_FAILED) return
        reached.send(true)
        release.receive()
    }

    override fun log(buildId: Long, lines: List<String>) { }
}

@Test
fun aRequestedBuildRetriesAFailedOneOnlyOnceItIsOver() {
    withBuildEnv { env ->
        val hold = HoldOnFailed()
        val registry = AgentRegistry(env.dir, env.builds, env.repos, env.fake, hold, env.library)
        val repo = env.repo()
        val ws = env.workspace("a", "flaky")
        env.fake.failLine = "boom"
        val first = registry.requestBuild(repo, ws)
        assertEquals(STATUS_BUILDING, first.status)
        hold.reached.receive()
        assertEquals(STATUS_FAILED, env.builds.get(first.id)!!.status)

        val answer = Chan<AgentBuild>(1)
        go { answer.send(registry.requestBuild(repo, ws)) }
        sleep(200.milliseconds)
        assertEquals(1, env.fake.calls(), "no second build while the first one is winding down")
        env.fake.failLine = ""
        hold.release.close()
        val second = answer.receive()
        assertNotEquals(first.id, second.id)
        env.waitFor("the retry", 5000) { env.builds.get(second.id)!!.status == STATUS_READY }
        assertEquals(STATUS_RETIRED, env.builds.get(first.id)!!.status)
        assertEquals(second.id, registry.requestBuild(repo, ws).id)
        assertEquals(2, env.fake.calls())
    }
}

// The start runs under the registry's lock: its failure path must not take the lock again.
@Test
fun aBuildThatCannotBePreparedFailsWithoutBlockingTheRegistry() {
    withBuildEnv { env ->
        val registry = AgentRegistry(env.dir, env.builds, env.repos, env.fake, env.events, env.dir + "/no-such-library")
        val repo = env.repo()
        val ws = env.workspace("a", "one")
        val first = assertFailsWith<AgentException> { registry.resolve(background(), repo, ws) }
        assertEquals("build_failed", first.code)
        val second = assertFailsWith<AgentException> { registry.requestBuild(repo, ws) }
        assertEquals("build_failed", second.code)
        assertEquals(0, env.fake.calls())
    }
}
