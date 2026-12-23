package genki.sentinel.runs

import genki.host.ChildLauncher
import genki.testkit.*
import genki.sentinel.store.*
import go.context.background
import go.encoding.base64.rawURLEncoding
import go.encoding.base64.stdEncoding
import go.encoding.base64.urlEncoding
import go.net.url.pathEscape
import go.net.url.queryEscape
import go.os.readDir
import go.os.readFile
import go.time.sleep
import gokotlin.concurrent.*
import kotlin.test.*

// Run requests on the Sentinel (P4-03): secret, data, input, action. Agents are the test binary re-executed (ChildLauncher), the
// pipelines are childPipeline("secret" | "denied" | "data" | "input" | "action...").

// Differs from its base64 and URL forms, and its length (11 bytes) leaves a partial base64 group (the newline form differs in the tail).
private const val TOKEN = "s3cr3t/+?&="

// The value and the forms a log could show it in.
private fun leakForms(v: String): List<String> {
    val b = v.toByteArray()
    val bn = (v + "\n").toByteArray()
    return listOf(
        v,
        stdEncoding.encodeToString(b),
        urlEncoding.encodeToString(b),
        rawURLEncoding.encodeToString(b),
        stdEncoding.encodeToString(bn),
        urlEncoding.encodeToString(bn),
        queryEscape(v),
        pathEscape(v),
    )
}

private fun assertNoLeak(where: String, text: String, forms: List<String>) {
    for (f in forms) assertFalse(text.contains(f), where + " contains " + f.length.toString() + "-char form of the secret")
}

// Every file under dir, recursively, as text.
private fun filesUnder(dir: String): List<Pair<String, String>> {
    val out = mutableListOf<Pair<String, String>>()
    for (e in readDir(dir)) {
        val path = dir + "/" + e.name()
        if (e.isDir()) out.addAll(filesUnder(path)) else out.add(Pair(path, readFile(path).decodeToString()))
    }
    return out
}

private fun stageLines(env: RunEnv, runId: Long, stage: String): String =
    readLogLines(env.dir + "/" + env.stages.get(runId, stage)!!.logPath, 0, 1000).joinToString("\n") { it.l }

private fun boundSecret(env: RunEnv, repo: Repo, name: String, value: String) {
    val m = env.vault.put(name, null, value)
    env.secrets.bind(repo.id, m.id)
}

@Test
fun requestsSecretGrantedAndMaskedEverywhere() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("sec", url)
        boundSecret(env, repo, "DEMO_TOKEN", TOKEN)
        val run = env.queue(repo)
        val sup = env.supervisor(ChildLauncher("secret"))
        sup.run(background(), run.id)
        env.writer.sync()

        val done = env.runs.get(run.id)!!
        assertEquals(RUN_SUCCEEDED, done.status, done.error)
        // The log shows the masked lines, so the absence below means something.
        val lines = stageLines(env, run.id, "s")
        assertTrue(lines.contains("plain=***"), lines)
        assertTrue(lines.contains("query=*** path=***"), lines)

        val forms = leakForms(TOKEN)
        // Every file of the run's log dir (stage logs and agent.log).
        val files = filesUnder(env.dir + "/logs/" + run.id.toString())
        assertTrue(files.size >= 2, files.map { it.first }.toString())
        for ((path, text) in files) assertNoLeak(path, text, forms)
        // The REST bodies: run detail and the stage logs.
        for (b in env.restBodies(sup, run.id)) assertNoLeak("REST body", b, forms)
        // The frames the hub would have broadcast.
        for (e in env.sink.events()) assertNoLeak("event " + e.type, e.payload, forms)
        // The run and stage rows (errors included) and the audit trail.
        assertNoLeak("run error", done.error, forms)
        for (a in env.audit.list(100, null)) assertNoLeak("audit", a.actor + a.action + a.secretName + a.outcome, forms)

        val granted = env.audit.list(100, null).filter { it.actor == "run:" + run.id.toString() }
        assertEquals(1, granted.size)
        assertEquals("secret.get", granted[0].action)
        assertEquals("granted", granted[0].outcome)
        assertEquals("DEMO_TOKEN", granted[0].secretName)
        assertEquals(repo.id, granted[0].repoId)
    }
}

// Needs a Docker daemon. The container prints the token and computes its base64 itself: the masker must know that form.
@Test
fun requestsDockerSecretIsMaskedInContainerOutput() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("dockersec", url)
        boundSecret(env, repo, "DEMO_TOKEN", TOKEN)
        val run = env.queue(repo)
        val sup = env.supervisor(ChildLauncher("dockersecret"))
        sup.run(background(), run.id)
        env.writer.sync()

        val done = env.runs.get(run.id)!!
        assertEquals(RUN_SUCCEEDED, done.status, done.error + stageLines(env, run.id, "test"))
        val lines = stageLines(env, run.id, "test")
        assertTrue(lines.contains("token is ***"), lines)
        val forms = leakForms(TOKEN)
        for ((path, text) in filesUnder(env.dir + "/logs/" + run.id.toString())) assertNoLeak(path, text, forms)
        for (b in env.restBodies(sup, run.id)) assertNoLeak("REST body", b, forms)
        for (e in env.sink.events()) assertNoLeak("event " + e.type, e.payload, forms)
        assertEquals("granted", env.audit.list(10, null)[0].outcome)
        assertEquals("", dockerContainersOf(run.id))
    }
}

@Test
fun requestsUnboundSecretIsDenied() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("deny", url)
        // The secret exists but is not bound to the repo.
        env.vault.put("DEMO_TOKEN", null, TOKEN)
        val run = env.queue(repo)
        env.supervisor(ChildLauncher("denied")).run(background(), run.id)
        env.writer.sync()

        assertEquals(RUN_FAILED, env.status(run.id))
        assertEquals(STAGE_FAILED, env.stageStatus(run.id, "s"))
        val lines = stageLines(env, run.id, "s")
        assertTrue(lines.contains("denied"), lines)
        val rows = env.audit.list(100, null).filter { it.actor == "run:" + run.id.toString() }
        assertEquals(1, rows.size)
        assertEquals("denied", rows[0].outcome)
        assertEquals("DEMO_TOKEN", rows[0].secretName)
        assertTrue(rows[0].secretId == null)
        assertNoLeak("log", lines, leakForms(TOKEN))
    }
}

@Test
fun requestsDataRepoOverridesGlobal() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("data", url)
        env.data.put(null, "k", "global-value")
        env.data.put(repo.id, "k", "repo-value")
        env.data.put(null, "g", "global-value")
        val run = env.queue(repo)
        env.supervisor(ChildLauncher("data")).run(background(), run.id)
        env.writer.sync()
        assertEquals(RUN_SUCCEEDED, env.status(run.id), env.runs.get(run.id)!!.error + stageLines(env, run.id, "s"))

        // A key neither scope has: "not found" fails the stage.
        val run2 = env.queue(repo)
        env.supervisor(ChildLauncher("datamissing")).run(background(), run2.id)
        env.writer.sync()
        assertEquals(RUN_FAILED, env.status(run2.id))
        assertTrue(stageLines(env, run2.id, "s").contains("not found"), stageLines(env, run2.id, "s"))
    }
}

private fun waitingInput(env: RunEnv, runId: Long): InputRequest {
    env.waitFor("an open input request", 20000L) { env.inputs.openFor(runId).isNotEmpty() && env.status(runId) == RUN_WAITING_INPUT }
    return env.inputs.openFor(runId)[0]
}

private fun serviceOf(env: RunEnv, sup: Supervisor): RunService =
    RunService(env.dir, env.repos, env.runs, env.stages, env.writer, Scheduler(1, { _ -> false }, { _, _ -> }), sup, env.builds, env.inputs, env.broker)

@Test
fun requestsInputApproveContinuesTheRun() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("approve", url)
        val user = UserRepo(env.store).create("alice", "x", false)
        val run = env.queue(repo)
        val sup = env.supervisor(ChildLauncher("input"))
        val svc = serviceOf(env, sup)
        val done = env.runAsync(sup, run.id)

        val req = waitingInput(env, run.id)
        assertEquals("ask", req.stage)
        assertEquals("deploy to prod?", req.prompt)
        // The snapshot (run detail) carries the open request, the stage is WaitingInput.
        val snap = svc.snapshot(run.id)!!
        assertEquals(1, snap.inputs.size)
        assertEquals("deploy to prod?", snap.inputs[0].prompt)
        assertEquals(STAGE_WAITING_INPUT, env.stageStatus(run.id, "ask"))
        assertTrue(env.sink.events().any { it.topic == runTopic(run.id) && it.type == "input.requested" && it.payload.contains("deploy to prod?") })

        val answered = svc.answerInput(env.runs.get(run.id)!!, req.id, true, user.id)
        assertEquals(INPUT_APPROVED, answered.status)
        assertEquals(user.id, answered.answeredBy)
        done.receive()
        env.writer.sync()

        assertEquals(RUN_SUCCEEDED, env.status(run.id), env.runs.get(run.id)!!.error)
        assertTrue(stageLines(env, run.id, "ask").contains("went-on"))
        val statuses = env.sink.runStatuses(runTopic(run.id))
        assertEquals(listOf(RUN_QUEUED, RUN_PREPARING, RUN_RUNNING, RUN_WAITING_INPUT, RUN_RUNNING, RUN_SUCCEEDED), statuses)
        assertTrue(env.sink.events().any { it.type == "input.answered" && it.payload.contains("\"status\":\"approved\"") })
        assertEquals(0, svc.snapshot(run.id)!!.inputs.size)
        val row = env.inputs.get(req.id)!!
        assertEquals(INPUT_APPROVED, row.status)
        assertTrue(row.answeredAt > 0)
        // A second answer is a conflict, a request of another run does not exist.
        val e = failsRun { svc.answerInput(env.runs.get(run.id)!!, req.id, false, user.id) }
        assertEquals(409, e.status)
        val other = env.queue(repo)
        assertEquals(404, failsRun { svc.answerInput(other, req.id, true, user.id) }.status)
    }
}

private fun failsRun(block: () -> Unit): RunException {
    try {
        block()
    } catch (e: RunException) {
        return e
    }
    fail("expected a RunException")
}

@Test
fun requestsInputRejectFailsTheStage() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("reject", url)
        val user = UserRepo(env.store).create("bob", "x", false)
        val run = env.queue(repo)
        val sup = env.supervisor(ChildLauncher("input"))
        val svc = serviceOf(env, sup)
        val done = env.runAsync(sup, run.id)
        val req = waitingInput(env, run.id)
        svc.answerInput(env.runs.get(run.id)!!, req.id, false, user.id)
        done.receive()
        env.writer.sync()

        assertEquals(RUN_FAILED, env.status(run.id))
        assertEquals(STAGE_FAILED, env.stageStatus(run.id, "ask"))
        assertEquals(INPUT_REJECTED, env.inputs.get(req.id)!!.status)
        assertFalse(stageLines(env, run.id, "ask").contains("went-on"))
    }
}

@Test
fun requestsInputCancelWhileWaitingIsCancelled() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("cancel", url)
        val run = env.queue(repo)
        val sup = env.supervisor(ChildLauncher("input"))
        val done = env.runAsync(sup, run.id)
        val req = waitingInput(env, run.id)
        assertTrue(sup.cancel(run.id, "cancelled"))
        done.receive()
        env.writer.sync()

        assertEquals(RUN_CANCELLED, env.status(run.id), env.runs.get(run.id)!!.error)
        assertEquals(INPUT_CANCELLED, env.inputs.get(req.id)!!.status)
        assertEquals(0, env.inputs.openFor(run.id).size)
        assertTrue(env.sink.events().any { it.type == "input.answered" && it.payload.contains("\"status\":\"cancelled\"") })
    }
}

@Test
fun requestsInputTimeoutFailsTheStage() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("timeout", url)
        val user = UserRepo(env.store).create("carol", "x", false)
        val run = env.queue(repo)
        val sup = env.supervisor(ChildLauncher("input"), inputTimeoutS = 1L)
        val svc = serviceOf(env, sup)
        sup.run(background(), run.id)
        env.writer.sync()

        assertEquals(RUN_FAILED, env.status(run.id))
        val req = env.inputs.get(1L)!!
        assertEquals(INPUT_TIMEOUT, req.status)
        assertTrue(stageLines(env, run.id, "ask").contains("timeout"), stageLines(env, run.id, "ask"))
        // Too late to answer it.
        assertEquals(409, failsRun { svc.answerInput(env.runs.get(run.id)!!, req.id, true, user.id) }.status)
        assertEquals(listOf(RUN_QUEUED, RUN_PREPARING, RUN_RUNNING, RUN_WAITING_INPUT, RUN_RUNNING, RUN_FAILED), env.sink.runStatuses(runTopic(run.id)))
    }
}

@Test
fun requestsActionReturnsTheHandlersResult() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("action", url)
        env.actions.add("echo") { run, args -> "echo:" + args["a"] + ":" + run.runId.toString() + ":" + run.repoId.toString() + ":" + run.commitSha }
        val run = env.queue(repo)
        env.supervisor(ChildLauncher("action")).run(background(), run.id)
        env.writer.sync()
        assertEquals(RUN_SUCCEEDED, env.status(run.id), env.runs.get(run.id)!!.error + stageLines(env, run.id, "s"))
        assertTrue(stageLines(env, run.id, "s").contains("result=echo:1:" + run.id.toString() + ":" + repo.id.toString() + ":" + headSha(url)), stageLines(env, run.id, "s"))
    }
}

@Test
fun requestsUnknownActionFailsTheStep() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("unknown", url)
        val run = env.queue(repo)
        env.supervisor(ChildLauncher("actionunknown")).run(background(), run.id)
        env.writer.sync()
        assertEquals(RUN_FAILED, env.status(run.id))
        assertTrue(stageLines(env, run.id, "s").contains("unknown action"), stageLines(env, run.id, "s"))
    }
}

@Test
fun requestsThrowingAndSlowActionsFailTheStepNotTheSentinel() {
    withRunEnv { env ->
        val url = makeGitRepo(env.dir + "/src", mapOf("a" to "x"))
        val repo = env.repoWithAgent("boom", url)
        env.actions.add("boom") { _, _ -> throw Exception("kaboom") }
        env.actions.add("slow") { _, _ ->
            sleep(5.seconds)
            "late"
        }
        env.actions.add("echo") { _, _ -> "alive" }
        val boom = env.queue(repo)
        env.supervisor(ChildLauncher("actionthrow")).run(background(), boom.id)
        val slow = env.queue(repo)
        env.supervisor(ChildLauncher("actionslow")).run(background(), slow.id)
        // The Sentinel (this process) still serves: a normal action works afterwards.
        val ok = env.queue(repo)
        env.supervisor(ChildLauncher("action")).run(background(), ok.id)
        env.writer.sync()

        assertEquals(RUN_FAILED, env.status(boom.id))
        assertTrue(stageLines(env, boom.id, "s").contains("kaboom"), stageLines(env, boom.id, "s"))
        assertEquals(RUN_FAILED, env.status(slow.id))
        assertTrue(stageLines(env, slow.id, "s").contains("timed out"), stageLines(env, slow.id, "s"))
        assertEquals(RUN_SUCCEEDED, env.status(ok.id))
    }
}

@Test
fun requestsMaskerCoversTheForms() {
    val m = genki.dsl.Masker()
    m.add(TOKEN)
    for (f in leakForms(TOKEN)) assertEquals("[***]", m.mask("[" + f + "]"), f)
    // Raw (unpadded) base64 of the value, and a long stable prefix.
    val sixteen = "abcdefghijklmnop"
    val m2 = genki.dsl.Masker()
    m2.add(sixteen)
    assertEquals("***", m2.mask(stdEncoding.encodeToString((sixteen + "\n").toByteArray()))) // "...==" tail is part of the newline form
    assertEquals("a b", m2.mask("a b"))
}
