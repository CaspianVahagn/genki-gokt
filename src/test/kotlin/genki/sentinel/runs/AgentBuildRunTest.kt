package genki.sentinel.runs

import gokotlin.fs.exists
import genki.host.ChildLauncher
import genki.testkit.*
import genki.host.ProcessLauncher
import genki.sentinel.agents.AgentBuilder
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.agents.BuildRequest
import genki.sentinel.agents.BuildResult
import genki.sentinel.agents.DEFAULT_BUILDER_IMAGE
import genki.sentinel.agents.DockerAgentBuilder
import genki.sentinel.agents.NoBuildEvents
import genki.sentinel.store.*
import go.context.Context
import go.context.background
import go.os.FileMode
import go.os.getuid
import go.os.getwd
import go.os.exec.command
import go.os.mkdirAll
import go.os.writeFile
import go.sync.Mutex
import go.time.now
import gokotlin.concurrent.*
import kotlin.test.*

// Runs of a repo whose agent source is `build` (P5-01): the supervisor side of the resolve state machine with a fake builder, and the
// whole path through the genki-builder image (skipped when the image is missing).

// A builder the test controls: waits for the gate, then writes a script agent (the launcher of these tests ignores the binary anyway).
private class GateBuilder : AgentBuilder {
    private val mu = Mutex()
    private var count = 0
    var gate = Chan<Boolean>()
    var failLine = ""
    // The graph the built agent describes (`--describe`): the root node and the declared params.
    var graph = "{\"name\":\"sequence\",\"children\":[],\"parallel\":false}"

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
        onLine("==> gate build")
        gate.receive()
        if (failLine != "") {
            onLine(failLine)
            return BuildResult(false, "build exited with code 1")
        }
        writeFile(req.workDir + "/out/agent", ("#!/bin/sh\necho '" + graph + "'\n").toByteArray(), FileMode("755".toInt(8)))
        return BuildResult(true, "")
    }

    override fun removeBuildContainers() { }
}

private fun pipelineFiles(extra: String): Map<String, String> = mapOf(
    ".genki/gokt.yaml" to "program: agent\n",
    ".genki/src/main/kotlin/Pipeline.kt" to extra,
)

private fun buildRepo(env: RunEnv, name: String, url: String): Repo = env.repos.create(name, url, "main", "build", false, 3600)

@Test
fun aRunWaitsForTheBuildInPreparingAndCancellingItLeavesTheBuildRunning() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", pipelineFiles("// v1\n"))
        val repo = buildRepo(env, "b1", url)
        val gb = GateBuilder()
        val agents = AgentRegistry(env.dir, env.builds, env.repos, gb, NoBuildEvents(), "")
        val sup = env.supervisor(ChildLauncher("plain"), agents = agents)

        val run = env.queue(repo)
        val done = env.runAsync(sup, run.id)
        env.waitFor("the build to start", 10000) { gb.calls() == 1 }
        // Waiting: Preparing, and the run names the build (run.updated carries agentBuildId, a client follows agentbuild:<id>).
        env.waitFor("the run to name its build", 5000) { env.runs.get(run.id)!!.agentBuildId != null }
        val buildId = env.runs.get(run.id)!!.agentBuildId!!
        assertEquals(RUN_PREPARING, env.status(run.id))
        assertEquals(STATUS_BUILDING, env.builds.get(buildId)!!.status)
        env.writer.sync()
        assertTrue(env.sink.events().any { it.topic == runTopic(run.id) && it.type == "run.updated" && it.payload.contains("\"agentBuildId\":" + buildId.toString()) })

        // A second run of the same tree waits on the same build: still one build.
        val run2 = env.queue(repo)
        val done2 = env.runAsync(sup, run2.id)
        env.waitFor("the second run to name the build", 5000) { env.runs.get(run2.id)!!.agentBuildId == buildId }
        assertEquals(1, gb.calls())

        // Cancel the first: it ends Cancelled, the build and the other run are not touched.
        assertTrue(sup.cancel(run.id, "cancelled"))
        done.receive()
        env.writer.sync()
        assertEquals(RUN_CANCELLED, env.status(run.id))
        assertEquals(STATUS_BUILDING, env.builds.get(buildId)!!.status)
        assertEquals(RUN_PREPARING, env.status(run2.id))

        gb.gate.close()
        done2.receive()
        env.writer.sync()
        assertEquals(RUN_SUCCEEDED, env.status(run2.id), env.runs.get(run2.id)!!.error)
        assertEquals(STATUS_READY, env.builds.get(buildId)!!.status)
        assertEquals(buildId, env.runs.get(run2.id)!!.agentBuildId)

        // A third run reuses the Ready build: no new build.
        val run3 = env.queue(repo)
        sup.run(background(), run3.id)
        env.writer.sync()
        assertEquals(RUN_SUCCEEDED, env.status(run3.id), env.runs.get(run3.id)!!.error)
        assertEquals(buildId, env.runs.get(run3.id)!!.agentBuildId)
        assertEquals(1, gb.calls())
    }
}

// P7-01 (spec 04, Params validation): for a build source the params are checked against the agent of the run's own commit, after resolve, not
// against the newest Ready build of some other tree (that would refuse the very run whose build declares the new param).
@Test
fun aBuildSourceChecksParamsAgainstTheAgentOfThisCommitAfterResolve() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", pipelineFiles("// v1 declares x\n"))
        val repo = buildRepo(env, "bp", url)
        val gb = GateBuilder()
        gb.graph = "{\"name\":\"sequence\",\"children\":[],\"parallel\":false,\"params\":[\"x\"]}"
        gb.gate.close()
        // The newest Ready build is of another tree and does not declare x.
        env.builds.insert(repo.id, "build", "a", "/old", "Ready", "{\"name\":\"sequence\",\"children\":[],\"parallel\":false,\"params\":[]}")
        val agents = AgentRegistry(env.dir, env.builds, env.repos, gb, NoBuildEvents(), "")
        val sup = env.supervisor(ChildLauncher("param"), agents = agents)
        val service = RunService(env.dir, env.repos, env.runs, env.stages, env.writer, Scheduler(1, { _ -> false }, { _, _ -> }), sup, env.builds)

        // Enqueue does not refuse x (a build source: the graph is not known yet) ...
        val withX = service.start(env.repos.get(repo.id)!!, "", mapOf("x" to "1"), null)
        sup.run(background(), withX.id)
        env.writer.sync()
        // ... the build of this commit declares x, so the run is built and succeeds
        assertEquals(RUN_SUCCEEDED, env.status(withX.id), env.runs.get(withX.id)!!.error)
        assertEquals(1, gb.calls())

        // y is not declared by the agent that resolve returns: Errored before the agent is spawned, with the names
        val withY = service.start(env.repos.get(repo.id)!!, "", mapOf("x" to "1", "y" to "2"), null)
        sup.run(background(), withY.id)
        env.writer.sync()
        assertEquals(RUN_ERRORED, env.status(withY.id))
        assertEquals("invalid params: unknown params: y", env.runs.get(withY.id)!!.error)
        assertEquals(1, gb.calls(), "the build is reused")
        assertEquals(0, env.stages.list(withY.id).size, "the agent was not spawned")
        // a trigger run is treated alike
        val trig = TriggerRepo(env.store).create(repo.id, "poll", "main", "{}", 60L, true, 0L).id
        val byTrigger = service.startFromTrigger(env.repos.get(repo.id)!!, "main", "", mapOf("z" to "1"), trig, "poll")
        assertEquals(RUN_QUEUED, env.status(byTrigger.id), "queued, not refused at enqueue")
        sup.run(background(), byTrigger.id)
        env.writer.sync()
        assertEquals("invalid params: unknown params: z", env.runs.get(byTrigger.id)!!.error)
    }
}

@Test
fun aFailedBuildErrorsTheRunWithTheBuildIdAndTheDiagnosticAndItIsNotRebuilt() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", pipelineFiles("// broken\n"))
        val repo = buildRepo(env, "b2", url)
        val gb = GateBuilder()
        gb.gate.close()
        gb.failLine = "/work/repo/.genki/src/main/kotlin/Pipeline.kt:3:9: error: Type mismatch"
        val sup = env.supervisor(ChildLauncher("plain"), agents = AgentRegistry(env.dir, env.builds, env.repos, gb, NoBuildEvents(), ""))

        val first = env.queue(repo)
        sup.run(background(), first.id)
        env.writer.sync()
        val a = env.runs.get(first.id)!!
        assertEquals(RUN_ERRORED, a.status)
        val build = env.builds.page(repo.id, 10, null)[0]
        assertEquals(STATUS_FAILED, build.status)
        assertEquals("agent: agent build failed (build " + build.id.toString() + "): .genki/src/main/kotlin/Pipeline.kt:3:9: error: Type mismatch", a.error)

        val second = env.queue(repo)
        sup.run(background(), second.id)
        env.writer.sync()
        assertEquals(a.error, env.runs.get(second.id)!!.error)
        assertEquals(1, gb.calls())
    }
}

// ---- the Docker path: needs the image (builder/build-image.sh) and a daemon

private fun builderImagePresent(): Boolean = try {
    command("docker", "image", "inspect", DEFAULT_BUILDER_IMAGE).output()
    true
} catch (e: Exception) {
    false
}

// The text of every build.log below the data dir (for the message of a failed assertion).
private fun buildLogsUnder(dir: String): String =
    command("sh", "-c", "tail -n 40 '" + dir + "'/agents/*/build-*/build.log 2>&1").output().decodeToString()

// The genki library checkout: GENKI_LIBRARY_DIR, else the first parent of the working directory that has the library sources.
private fun libraryRoot(): String {
    val env = go.os.getenv("GENKI_LIBRARY_DIR")
    if (env != "") return env
    var d = getwd()
    for (i in 0 until 10) {
        if (exists(d + "/src/main/kotlin/genki/sentinel") && exists(d + "/gokt.yaml")) return d
        val slash = d.lastIndexOf("/")
        if (slash <= 0) break
        d = d.substring(0, slash)
    }
    fail("cannot find the genki library checkout: set GENKI_LIBRARY_DIR")
    return ""
}

// A fresh consumer project as `gokt init` leaves it: go.mod with only the rt requirement of the library, no go.sum. The first build in the
// container completes both (gokt v0.7.0-alpha).
private fun consumerFiles(pipeline: String): Map<String, String> {
    val hello = libraryRoot() + "/examples/hello/.genki"
    val rt = go.os.readFile(hello + "/go.mod").decodeToString().split("\n").first { it.trim().startsWith("github.com/CaspianVahagn/gokotlin/rt ") }.trim()
    return mapOf(
        ".genki/gokt.yaml" to "source: src/main/kotlin\n\ndependencies:\n  - path: ../../genki\n\nprogram: agent\n",
        ".genki/build.gradle.kts" to go.os.readFile(hello + "/build.gradle.kts").decodeToString(),
        ".genki/go.mod" to "module example.com/built/agent\n\ngo 1.26\n\nrequire " + rt + "\n",
        ".genki/src/main/kotlin/Pipeline.kt" to pipeline,
        // The repo's own Go workspace, which does not list .genki: the agent build must ignore it.
        "go.work" to "go 1.26\n\nuse .\n",
        "go.mod" to "module example.com/built\n\ngo 1.26\n",
    )
}

@Test
fun dockerBuilderBuildsRunsReusesAndReportsACompileError() {
    if (!builderImagePresent()) {
        println("SKIPPED dockerBuilderBuildsRunsReusesAndReportsACompileError: image " + DEFAULT_BUILDER_IMAGE + " is missing, build it with builder/build-image.sh")
        return
    }
    withRunEnv { env ->
        val builder = DockerAgentBuilder(DEFAULT_BUILDER_IMAGE, 900L)
        val agents = AgentRegistry(env.dir, env.builds, env.repos, builder, NoBuildEvents(), libraryRoot())
        val sup = env.supervisor(ProcessLauncher(), agents = agents)

        val good = makeGitRepo(env.dir + "/good", consumerFiles("import genki.dsl.*\n\nfun main() = pipeline(\"built\") {\n    stage(\"hello\") { sh(\"echo built-agent-ok\") }\n}\n"))
        val repo = buildRepo(env, "good", good)
        val run1 = env.queue(repo)
        val t0 = now().unixMilli()
        sup.run(background(), run1.id)
        env.writer.sync()
        val ms1 = now().unixMilli() - t0
        val r1 = env.runs.get(run1.id)!!
        assertEquals(RUN_SUCCEEDED, r1.status, r1.error + "\n" + buildLogsUnder(env.dir))
        val build = env.builds.get(r1.agentBuildId!!)!!
        assertEquals(STATUS_READY, build.status)
        assertEquals(SOURCE_BUILD, build.source)
        assertTrue(build.graphJson.contains("hello"), build.graphJson)
        val log = readLogLines(env.dir + "/" + env.stages.get(run1.id, "hello")!!.logPath, 0, 100)
        assertTrue(log.any { it.l == "built-agent-ok" }, log.toString())
        val buildLog = go.os.readFile(env.dir + "/agents/" + repo.id.toString() + "/build-" + build.treeSha256 + "/build.log").decodeToString()
        assertTrue(buildLog.contains("==> go build") && buildLog.contains("==> done"), buildLog)
        println("first run (build in the container): " + ms1.toString() + " ms")

        // The second run reuses the build: no container, no new row, far faster.
        val run2 = env.queue(repo)
        val t1 = now().unixMilli()
        sup.run(background(), run2.id)
        env.writer.sync()
        val ms2 = now().unixMilli() - t1
        val r2 = env.runs.get(run2.id)!!
        assertEquals(RUN_SUCCEEDED, r2.status, r2.error)
        assertEquals(build.id, r2.agentBuildId)
        assertEquals(1, env.builds.page(repo.id, 10, null).size)
        assertEquals("", command("docker", "ps", "-a", "-q", "--filter", "label=genki.agentbuild").output().decodeToString().trim())
        println("second run (reused build): " + ms2.toString() + " ms")

        // A compile error: the build is Failed with the first file.kt:line:col diagnostic, the run Errored with it.
        val bad = makeGitRepo(env.dir + "/bad", consumerFiles("import genki.dsl.*\n\nval broken: Int = \"text\"\n\nfun main() = pipeline(\"bad\") {\n    stage(\"x\") { sh(\"true\") }\n}\n"))
        val badRepo = buildRepo(env, "bad", bad)
        val run3 = env.queue(badRepo)
        sup.run(background(), run3.id)
        env.writer.sync()
        val r3 = env.runs.get(run3.id)!!
        assertEquals(RUN_ERRORED, r3.status)
        val failed = env.builds.page(badRepo.id, 10, null)[0]
        assertEquals(STATUS_FAILED, failed.status)
        assertTrue(failed.error.startsWith("src/main/kotlin/Pipeline.kt:3:"), failed.error)
        assertTrue(failed.error.contains(": error:"), failed.error)
        assertTrue(r3.error.contains("agent build failed (build " + failed.id.toString() + "): " + failed.error), r3.error)
        assertEquals("", command("docker", "ps", "-a", "-q", "--filter", "label=genki.agentbuild").output().decodeToString().trim())

        // Nothing below the data dir belongs to another user (the container ran as ours).
        val foreign = command("find", env.dir, "!", "-user", getuid().toString()).output().decodeToString().trim()
        assertEquals("", foreign, "files not owned by uid " + getuid().toString())
        // The work copies were removed, and the host library checkout got no build output.
        assertFalse(exists(env.dir + "/agents/" + repo.id.toString() + "/build-" + build.treeSha256 + "/work"))
        assertFalse(exists(libraryRoot() + "/.genki"))
    }
}
