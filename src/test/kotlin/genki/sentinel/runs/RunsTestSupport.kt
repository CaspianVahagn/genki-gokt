package genki.sentinel.runs

import genki.host.ChildLauncher
import genki.dsl.Pipeline
import genki.dsl.definePipeline
import genki.dsl.runAgent
import genki.host.AgentLauncher
import genki.host.AgentProcess
import genki.host.AgentSpec
import genki.host.startAgent
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.store.*
import genki.sentinel.vault.bootVault
import go.context.background
import go.encoding.json.unmarshal
import go.net.url.pathEscape
import go.net.url.queryEscape
import go.os.ModePerm
import go.os.exec.command
import go.os.executable
import go.os.exit
import go.os.getenv
import go.os.mkdirAll
import go.os.mkdirTemp
import go.os.removeAll
import go.os.writeFile
import go.sync.Mutex
import go.time.sleep
import gokotlin.concurrent.*
import kotlin.test.*

// Shared by the tests of this package; what other packages need too is in src/testFixtures/kotlin.

class Ev(val topic: String, val type: String, val payload: String)

// Collects what the run machinery publishes.
class RecordingSink : EventSink {
    private val mu = Mutex()
    private val all = mutableListOf<Ev>()

    override fun publish(topic: String, type: String, payloadJson: String) {
        mu.lock()
        all.add(Ev(topic, type, payloadJson))
        mu.unlock()
    }

    override fun publishLog(topic: String, batch: LogBatch) {
        mu.lock()
        all.add(Ev(topic, "log.batch", encodeJson(batch)))
        mu.unlock()
    }

    fun events(): List<Ev> {
        mu.lock()
        val c = all.toList()
        mu.unlock()
        return c
    }

    // The statuses of the run.updated events of topic, in order, repeats collapsed.
    fun runStatuses(topic: String): List<String> {
        val out = mutableListOf<String>()
        for (e in events()) {
            if (e.topic != topic || e.type != "run.updated") continue
            val d = RunDto()
            unmarshal(e.payload.toByteArray(), d)
            if (out.isEmpty() || out[out.size - 1] != d.status) out.add(d.status)
        }
        return out
    }
}

class RunEnv(val dir: String, val store: Store, val sink: RecordingSink) {
    val repos = RepoRepo(store)
    val runs = RunRepo(store)
    val stages = StageRunRepo(store)
    val builds = AgentBuildRepo(store)
    val inputs = InputRepo(store)
    val writer = RunWriter(runs, stages, sink, inputs)
    val agents = AgentRegistry(dir, builds, repos)
    val cleaner = DockerCleaner()

    // The P4-03 machinery: a real vault (fresh key in dir), the stores, the input broker, an action table with a short timeout.
    val vault = bootVault(store, dir, "").vault
    val secrets = SecretRepo(store)
    val data = DataRepo(store)
    val audit = AuditRepo(store)
    val broker = InputBroker(writer, inputs)
    val actions = ActionTable(1500L)

    // inputTimeoutS: how long an input() waits (the 24 h default is far too long for a test).
    fun supervisor(
        launcher: AgentLauncher,
        termMs: Long = 10000L,
        killMs: Long = 5000L,
        cleaner: ContainerCleaner = this.cleaner,
        inputTimeoutS: Long = 60L,
        agents: AgentRegistry = this.agents,
    ): Supervisor =
        Supervisor(
            dir, runs, repos, agents, writer, sink, launcher, cleaner, termMs, killMs,
            RequestServices(secrets, vault, data, audit, broker, actions, inputTimeoutS),
        )

    // What the REST layer would serve for this run: the snapshot (run detail) and the lines of every stage, as the JSON bodies.
    fun restBodies(supervisor: Supervisor, runId: Long): List<String> {
        val scheduler = Scheduler(1, { _ -> false }, { _, _ -> })
        val service = RunService(dir, repos, runs, stages, writer, scheduler, supervisor, builds, inputs, broker)
        val out = mutableListOf<String>()
        out.add(encodeJson(service.snapshot(runId)))
        for (s in stages.list(runId)) out.add(encodeJson(service.logLines(runId, s.name, 0L, 5000L)))
        return out
    }

    // A repo with source "upload" and a Ready agent pinned. The agent file is a stand-in: the tests' launchers decide what runs.
    fun repoWithAgent(name: String, url: String, runTimeoutS: Long = 3600L, allowConcurrent: Boolean = false): Repo {
        val repo = repos.create(name, url, "main", "upload", allowConcurrent, runTimeoutS)
        val b = builds.insert(repo.id, SOURCE_UPLOAD, "0".repeat(64), executable(), STATUS_READY, "{}")
        repos.setPinned(repo.id, b.id)
        return repos.get(repo.id)!!
    }

    fun queue(repo: Repo, params: Map<String, String> = mapOf()): Run = writer.createRun(repo.id, "main", params, null, null, "")

    // Runs the supervisor in a goroutine; the channel is closed when the run has returned.
    fun runAsync(sup: Supervisor, runId: Long): Chan<Boolean> {
        val done = Chan<Boolean>()
        go {
            sup.run(background(), runId)
            done.close()
        }
        return done
    }

    fun status(runId: Long): String = runs.get(runId)!!.status

    // Polls until cond holds; the test fails after timeoutMs.
    fun waitFor(what: String, timeoutMs: Long, cond: () -> Boolean) {
        var waited = 0L
        while (!cond()) {
            if (waited >= timeoutMs) fail("timed out waiting for " + what)
            sleep(50.milliseconds)
            waited += 50L
        }
    }

    fun stageStatus(runId: Long, name: String): String = stages.get(runId, name)?.status ?: ""
}

// GK-017: non-generic block (Unit-returning lambdas)
fun withRunEnv(block: (RunEnv) -> Unit) {
    val dir = mkdirTemp("", "genki-runs-")
    try {
        val store = openStore(dir + "/genki.db")
        try {
            block(RunEnv(dir, store, RecordingSink()))
        } finally {
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}

// ---- agents for the tests

// The pipelines the re-executed test binary can be. Non-Docker ones use plain sh stages; the docker ones need a daemon.
fun childPipeline(name: String): Pipeline = when (name) {
    "plain" -> definePipeline("plain") {
        stage("a") {
            sh("echo hello-a")
            sh("echo oops 1>&2")
        }
        parallel {
            stage("b") { sh("echo hello-b") }
            stage("c") { sh("echo hello-c") }
        }
    }
    "param" -> definePipeline("param") {
        param("x", default = "0")
        stage("a") { sh("echo x=" + param("x")) }
    }
    "slow" -> definePipeline("slow") {
        stage("slow") { sh("echo started; exec sleep 30") }
    }
    "docker" -> definePipeline("docker") {
        stage("test") { docker("alpine:3") { sh("echo hello from docker") } }
        parallel {
            stage("lint") { docker("alpine:3") { sh("echo lint") } }
            stage("build") { docker("alpine:3") { sh("echo build") } }
        }
    }
    "dockerhold" -> definePipeline("dockerhold") {
        stage("hold") {
            docker("alpine:3") {
                sh("echo holding")
                sh("sleep 60")
            }
        }
    }
    // The P4-03 request pipelines. DEMO_TOKEN is the secret: its value, base64 and URL forms are printed on purpose, the masker must catch them.
    "secret" -> definePipeline("secret") {
        stage("s") {
            val t = secret("DEMO_TOKEN")
            sh("echo 'plain=" + t + "'")
            sh("printf %s '" + t + "' | base64")
            sh("echo '" + t + "' | base64")
            sh("printf %s '" + t + "' | base64 | tr '+/' '-_' | tr -d '='")
            sh("echo 'query=" + queryEscape(t) + " path=" + pathEscape(t) + "'")
        }
    }
    // The hello shape: the secret goes into a container as an env var, and the container itself computes the base64 of it.
    "dockersecret" -> definePipeline("dockersecret") {
        stage("test") {
            val token = secret("DEMO_TOKEN")
            docker("alpine:3") {
                env("DEMO_TOKEN", token)
                sh("echo \"token is \$DEMO_TOKEN\"")
                sh("echo \$DEMO_TOKEN | base64")
                sh("printf %s \"\$DEMO_TOKEN\" | base64")
            }
        }
    }
    "denied" -> definePipeline("denied") {
        stage("s") { secret("DEMO_TOKEN") }
    }
    "data" -> definePipeline("data") {
        stage("s") {
            sh("test '" + data("k") + "' = repo-value")
            sh("test '" + data("g") + "' = global-value")
        }
    }
    "datamissing" -> definePipeline("datamissing") {
        stage("s") { data("absent") }
    }
    "input" -> definePipeline("input") {
        stage("ask") {
            input("deploy to prod?")
            sh("echo went-on")
        }
    }
    "action" -> actionPipeline("echo")
    "actionunknown" -> actionPipeline("nope")
    "actionthrow" -> actionPipeline("boom")
    "actionslow" -> actionPipeline("slow")
    else -> definePipeline("none") { }
}

private fun actionPipeline(which: String): Pipeline = definePipeline("action") {
    stage("s") {
        val r = action(which, mapOf("a" to "1"))
        sh("echo result=" + r)
    }
}

// The child of ChildLauncher: the test binary run again with GENKI_TEST_CHILD set is an agent speaking the real protocol
// (runAgent) on the real socket, in its own process group like a built agent. Without the variable this test does nothing.
@Test
fun childAgent() {
    val which = getenv("GENKI_TEST_CHILD")
    if (which == "") return
    val args = getenv("GENKI_TEST_CHILD_ARGS").split("\n").filter { it != "" }
    exit(runAgent(args, childPipeline(which)))
}

// An "agent" that is a shell script (it never speaks the protocol).
class ScriptLauncher(private val script: String) : AgentLauncher {
    override fun launch(spec: AgentSpec): AgentProcess =
        startAgent(AgentSpec("sh", listOf("-c", script), spec.env, spec.dir, spec.logPath))
}

class FailingLauncher : AgentLauncher {
    override fun launch(spec: AgentSpec): AgentProcess = throw Exception("no such binary")
}

fun dockerContainersOf(runId: Long): String =
    command("docker", "ps", "-a", "-q", "--filter", "label=genki.run=" + runId.toString()).output().decodeToString().trim()

// A cleaner that remembers what it was asked to remove. GK-062: not private, because a second file-private class of the same name
// in another file of the package is "Cannot access 'class CountingCleaner : ContainerCleaner': it is private in file." at the use site.
class CountingCleaner : ContainerCleaner {
    val ids = mutableListOf<Long>()
    override fun removeRunContainers(runId: Long): Int {
        ids.add(runId)
        return 0
    }
}
