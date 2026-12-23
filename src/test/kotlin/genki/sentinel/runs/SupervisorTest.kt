package genki.sentinel.runs

import gokotlin.fs.exists
import genki.host.ChildLauncher
import genki.testkit.*
import genki.sentinel.store.*
import go.context.background
import go.time.now
import gokotlin.concurrent.*
import kotlin.test.*

// The run supervisor (P3-04): checkout, agent process, records, events, cancel, timeout, loss. Agents are the test binary re-executed
// (ChildLauncher, real protocol on the real socket) or shell scripts; the Docker tests need a daemon.

@Test
fun supervisorRunSucceedsAndRecords() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("README.md" to "hi\n"))
        val repo = env.repoWithAgent("plain", url)
        val run = env.queue(repo)
        env.supervisor(ChildLauncher("plain")).run(background(), run.id)
        env.writer.sync()

        val done = env.runs.get(run.id)!!
        assertEquals(RUN_SUCCEEDED, done.status, done.error)
        assertEquals(headSha(url), done.commitSha)
        assertTrue(done.agentBuildId != null)
        assertTrue(done.startedAt > 0 && done.finishedAt >= done.startedAt)
        assertEquals(listOf("a", "b", "c"), env.stages.list(run.id).map { it.name })
        for (s in env.stages.list(run.id)) assertEquals(STAGE_SUCCEEDED, s.status, s.name)
        assertEquals("sequence", env.stages.get(run.id, "a")!!.parentPath)
        assertEquals("sequence/parallel", env.stages.get(run.id, "b")!!.parentPath)

        // The log file: the lines of the stage with n, ts, stream and text.
        val a = readLogLines(env.dir + "/" + env.stages.get(run.id, "a")!!.logPath, 0, 100)
        assertTrue(a.any { it.l == "hello-a" && it.s == "stdout" }, a.toString())
        assertTrue(a.any { it.l == "oops" && it.s == "stderr" }, a.toString())
        assertEquals((1..a.size).map { it.toLong() }, a.map { it.n })
        assertEquals(a.size.toLong(), env.stages.get(run.id, "a")!!.lineCount)

        // Events: the run went Preparing -> Running -> Succeeded on both topics; a log.batch reached the stage's log topic.
        val expected = listOf(RUN_QUEUED, RUN_PREPARING, RUN_RUNNING, RUN_SUCCEEDED)
        assertEquals(expected, env.sink.runStatuses(runTopic(run.id)))
        assertEquals(expected.drop(1), env.sink.runStatuses(repoTopic(repo.id)).drop(1))
        assertTrue(env.sink.events().any { it.topic == logTopic(run.id, "a") && it.type == "log.batch" && it.payload.contains("hello-a") })
        assertTrue(env.sink.events().any { it.topic == runTopic(run.id) && it.type == "stage.updated" && it.payload.contains("\"status\":\"Succeeded\"") })
        val finished = env.sink.events().filter { it.type == "run.finished" }
        assertEquals(listOf(runTopic(run.id), repoTopic(repo.id)), finished.map { it.topic })
        assertTrue(finished[0].payload.contains("\"status\":\"Succeeded\""))
        assertEquals("run.finished", env.sink.events().filter { it.topic == runTopic(run.id) && it.type.startsWith("run.") }.last().type)
        // The workspace is gone (the run did not fail).
        assertFalse(exists(env.dir + "/workspaces/" + run.id.toString()))
    }
}

@Test
fun supervisorFailedStageFailsRun() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("keep", url)
        env.store.db.exec("UPDATE repo SET keep_failed_workspace = 1 WHERE id = ?", repo.id)
        val run = env.queue(repo, mapOf("nope" to "1"))
        // An unknown param: the agent refuses before the handshake, the run is Errored with the agent's complaint and the workspace is kept.
        env.supervisor(ChildLauncher("plain")).run(background(), run.id)
        val done = env.runs.get(run.id)!!
        assertEquals(RUN_ERRORED, done.status)
        assertTrue(done.error.contains("unknown param"), done.error)
        assertTrue(exists(env.dir + "/workspaces/" + run.id.toString() + "/a"), "keep_failed_workspace keeps the checkout")
    }
}

@Test
fun supervisorBadUrlIsErroredCheckout() {
    withRunEnv { env ->
        val repo = env.repoWithAgent("bad", "file://" + env.dir + "/does-not-exist.git")
        val run = env.queue(repo)
        env.supervisor(ChildLauncher("plain")).run(background(), run.id)
        val done = env.runs.get(run.id)!!
        assertEquals(RUN_ERRORED, done.status)
        assertTrue(done.error.startsWith("checkout:"), done.error)
        assertTrue(env.stages.list(run.id).isEmpty())
    }
}

@Test
fun supervisorCredentialsInUrlNeverReachTheError() {
    withRunEnv { env ->
        val repo = env.repoWithAgent("cred", "https://user:hunter2@127.0.0.1:1/x.git")
        val run = env.queue(repo)
        env.supervisor(ChildLauncher("plain")).run(background(), run.id)
        val done = env.runs.get(run.id)!!
        assertEquals(RUN_ERRORED, done.status)
        assertFalse(done.error.contains("hunter2"), done.error)
    }
}

@Test
fun supervisorNoAgentIsErroredAgent() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repos.create("noagent", url, "main", "upload", false, 3600)
        val run = env.queue(repo)
        env.supervisor(ChildLauncher("plain")).run(background(), run.id)
        val done = env.runs.get(run.id)!!
        assertEquals(RUN_ERRORED, done.status)
        assertTrue(done.error.startsWith("agent:"), done.error)
        assertTrue(done.commitSha != "", "the checkout happened")
    }
}

@Test
fun supervisorAgentThatCannotStartIsErrored() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("nostart", url)
        val run = env.queue(repo)
        env.supervisor(FailingLauncher()).run(background(), run.id)
        val done = env.runs.get(run.id)!!
        assertEquals(RUN_ERRORED, done.status)
        assertTrue(done.error.contains("cannot start"), done.error)
    }
}

@Test
fun supervisorAgentThatNeverConnectsIsErrored() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("silent", url)
        val run = env.queue(repo)
        val t0 = now().unixMilli()
        env.supervisor(ScriptLauncher("echo not-an-agent; exit 3")).run(background(), run.id)
        val done = env.runs.get(run.id)!!
        assertEquals(RUN_ERRORED, done.status)
        assertTrue(done.error.contains("connection lost"), done.error)
        assertTrue(done.error.contains("not-an-agent"), "the agent's output explains a death before the handshake: " + done.error)
        assertTrue(now().unixMilli() - t0 < 15000L)
    }
}

@Test
fun supervisorCancelMidStageIsCancelled() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("cancel", url)
        val run = env.queue(repo)
        val sup = env.supervisor(ChildLauncher("slow"))
        val done = env.runAsync(sup, run.id)
        env.waitFor("stage slow running", 20000L) { env.stageStatus(run.id, "slow") == STAGE_RUNNING }
        assertTrue(sup.cancel(run.id, "cancelled"))
        done.receive()
        env.writer.sync()
        assertEquals(RUN_CANCELLED, env.status(run.id))
        assertEquals(STAGE_CANCELLED, env.stageStatus(run.id, "slow"))
        assertFalse(sup.cancel(run.id, "cancelled"), "a finished run is not active")
    }
}

@Test
fun supervisorTimeoutIsTimedOut() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("timeout", url, 1L)
        val run = env.queue(repo)
        env.supervisor(ChildLauncher("slow")).run(background(), run.id)
        val done = env.runs.get(run.id)!!
        assertEquals(RUN_TIMED_OUT, done.status, done.error)
        assertEquals(STAGE_CANCELLED, env.stageStatus(run.id, "slow"))
    }
}

@Test
fun supervisorStubbornAgentGetsSigtermThenSigkill() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("stubborn", url)
        val run = env.queue(repo)
        // Ignores SIGTERM and never connects: only the escalation (300 ms, then 300 ms) ends it.
        val sup = env.supervisor(ScriptLauncher("trap '' TERM; while true; do sleep 1; done"), 300L, 300L)
        val done = env.runAsync(sup, run.id)
        env.waitFor("run preparing or running", 20000L) { env.status(run.id) == RUN_PREPARING && sup.isActive(run.id) }
        env.waitFor("agent started", 5000L) { exists(env.dir + "/logs/" + run.id.toString() + "/agent.log") }
        val t0 = now().unixMilli()
        assertTrue(sup.cancel(run.id, "cancelled"))
        done.receive()
        assertEquals(RUN_CANCELLED, env.status(run.id))
        assertTrue(now().unixMilli() - t0 < 15000L)
    }
}

@Test
fun supervisorQueuedRunCancelledBeforeStartDoesNotRun() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("queued", url)
        val run = env.queue(repo)
        assertTrue(env.writer.cancelQueued(run.id))
        env.supervisor(ChildLauncher("plain")).run(background(), run.id)
        assertEquals(RUN_CANCELLED, env.status(run.id))
        assertTrue(env.stages.list(run.id).isEmpty(), "the supervisor did not start it")
        assertFalse(env.writer.cancelQueued(run.id), "no second transition")
    }
}

@Test
fun supervisorDockerRunSucceeds() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("hello.sh" to "echo hi\n"))
        val repo = env.repoWithAgent("docker", url)
        val run = env.queue(repo)
        env.supervisor(ChildLauncher("docker")).run(background(), run.id)
        env.writer.sync()
        val done = env.runs.get(run.id)!!
        assertEquals(RUN_SUCCEEDED, done.status, done.error)
        assertEquals(listOf("test", "lint", "build"), env.stages.list(run.id).map { it.name })
        for (s in env.stages.list(run.id)) assertEquals(STAGE_SUCCEEDED, s.status, s.name)
        val lines = readLogLines(env.dir + "/" + env.stages.get(run.id, "test")!!.logPath, 0, 100)
        assertTrue(lines.any { it.l == "hello from docker" }, lines.toString())
        assertEquals(listOf(RUN_QUEUED, RUN_PREPARING, RUN_RUNNING, RUN_SUCCEEDED), env.sink.runStatuses(runTopic(run.id)))
        assertEquals("", dockerContainersOf(run.id))
    }
}

@Test
fun supervisorDockerCancelLeavesNoContainers() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("dockercancel", url)
        val run = env.queue(repo)
        val sup = env.supervisor(ChildLauncher("dockerhold"))
        val done = env.runAsync(sup, run.id)
        env.waitFor("container running", 60000L) { dockerContainersOf(run.id) != "" && env.stageStatus(run.id, "hold") == STAGE_RUNNING }
        assertTrue(sup.cancel(run.id, "cancelled"))
        done.receive()
        assertEquals(RUN_CANCELLED, env.status(run.id))
        assertEquals("", dockerContainersOf(run.id))
    }
}

@Test
fun supervisorRemovesRunContainersAtTheEnd() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("cleaner", url)
        val run = env.queue(repo)
        val cleaner = CountingCleaner()
        env.supervisor(ChildLauncher("plain"), 10000L, 5000L, cleaner).run(background(), run.id)
        assertEquals(listOf(run.id), cleaner.ids)
    }
}
