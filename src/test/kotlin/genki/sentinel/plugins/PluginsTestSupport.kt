package genki.sentinel.plugins

import genki.host.NoLauncher
import genki.dsl.Pipeline
import genki.dsl.definePipeline
import genki.dsl.runAgent
import genki.host.AgentLauncher
import genki.host.AgentProcess
import genki.host.AgentSpec
import genki.host.startAgent
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.runs.*
import genki.sentinel.store.*
import genki.sentinel.vault.Vault
import genki.sentinel.vault.bootVault
import go.os.ModePerm
import go.os.exec.command
import go.os.executable
import go.os.mkdirAll
import go.os.writeFile
import go.os.exit
import go.os.getenv
import go.os.mkdirTemp
import go.os.removeAll
import go.sync.Mutex
import go.time.sleep
import gokotlin.concurrent.*
import kotlin.test.*

// Shared by the tests of this package; what other packages need too is in src/testFixtures/kotlin.

// The server log lines the plugin runtime wrote.
class LogCapture {
    private val mu = Mutex()
    private val all = mutableListOf<String>()

    fun add(line: String) {
        mu.lock()
        all.add(line)
        mu.unlock()
    }

    fun lines(): List<String> {
        mu.lock()
        val c = all.toList()
        mu.unlock()
        return c
    }

    fun text(): String = lines().joinToString("")
}

// What the hub's tap does: every publish goes to the plugin runtime (the hub itself lives in genki.sentinel.api, which imports this package).
class TapSink(private val runtime: PluginRuntime) : EventSink {
    override fun publish(topic: String, type: String, payloadJson: String) {
        runtime.tap(topic, type, payloadJson)
    }

    override fun publishLog(topic: String, batch: LogBatch) {}
}

class NoCleaner : ContainerCleaner {
    override fun removeRunContainers(runId: Long): Int = 0
}

class PluginEnv(val dir: String, val store: Store, val vault: Vault) {
    val log = LogCapture()
    val kv = PluginKvRepo(store)
    val secrets = SecretRepo(store)
    val audit = AuditRepo(store)
    val repos = RepoRepo(store)
    val runs = RunRepo(store)
    val stages = StageRunRepo(store)
    val builds = AgentBuildRepo(store)
    val inputs = InputRepo(store)

    fun services(): PluginServices = PluginServices(kv, secrets, vault, audit)

    fun runtime(plugins: List<Plugin>, configs: Map<String, Map<String, String>> = mapOf(), environ: List<String> = listOf()): PluginRuntime =
        PluginRuntime(plugins, configs, services(), { s -> log.add(s) }, environ)

    // A repo with source "upload" and a Ready agent pinned (the agent file is a stand-in: the tests' launchers decide what runs).
    fun repoWithAgent(name: String, url: String = "file:///none"): Repo {
        val repo = repos.create(name, url, "main", "upload", false, 3600L)
        val b = builds.insert(repo.id, SOURCE_UPLOAD, "0".repeat(64), executable(), STATUS_READY, "{}")
        repos.setPinned(repo.id, b.id)
        return repos.get(repo.id)!!
    }

    // The run machinery over an event sink; the scheduler is never started (runs stay Queued unless a test runs the supervisor).
    fun runService(sink: EventSink, launcher: AgentLauncher = NoLauncher()): RunMachinery {
        val writer = RunWriter(runs, stages, sink, inputs)
        val broker = InputBroker(writer, inputs)
        val supervisor = Supervisor(dir, runs, repos, AgentRegistry(dir, builds, repos), writer, sink, launcher, NoCleaner())
        val scheduler = Scheduler(1, { _ -> false }, { _, _ -> })
        return RunMachinery(writer, supervisor, RunService(dir, repos, runs, stages, writer, scheduler, supervisor, builds, inputs, broker))
    }

    // Polls until cond holds; the test fails after timeoutMs.
    fun waitFor(what: String, timeoutMs: Long, cond: () -> Boolean) {
        var waited = 0L
        while (!cond()) {
            if (waited >= timeoutMs) fail("timed out waiting for " + what)
            sleep(20.milliseconds)
            waited += 20L
        }
    }
}

class RunMachinery(val writer: RunWriter, val supervisor: Supervisor, val service: RunService)

// GK-017: non-generic block (Unit-returning lambdas)
fun withPluginEnv(block: (PluginEnv) -> Unit) {
    val dir = mkdirTemp("", "genki-plugins-")
    try {
        val store = openStore(dir + "/genki.db")
        try {
            block(PluginEnv(dir, store, bootVault(store, dir, "").vault))
        } finally {
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}

// ---- a fake agent: the test binary re-executed speaks the real protocol (runAgent), started by ChildLauncher (genki.host fixture)

fun childPipeline(name: String): Pipeline = when (name) {
    "plain" -> definePipeline("plain") {
        stage("a") { sh("echo hello-a") }
        stage("b") { sh("echo hello-b") }
    }
    else -> definePipeline("none") { }
}

@Test
fun childAgent() {
    val which = getenv("GENKI_TEST_CHILD")
    if (which == "") return
    val args = getenv("GENKI_TEST_CHILD_ARGS").split("\n").filter { it != "" }
    exit(runAgent(args, childPipeline(which)))
}

// ---- plugins

// Records what it sees. failInit: init throws. Implements three extension points on one class (the plugin type dispatch of the runtime).
class Probe(override val name: String, private val failInit: Boolean = false) : EventListener, ActionHandler, ApiRoutes {
    private val mu = Mutex()
    private val seen = mutableListOf<SentinelEvent>()
    var ctx: PluginContext? = null
    var stopped = false
    override val actionName: String = name + "-act"

    override fun init(ctx: PluginContext) {
        if (failInit) throw IllegalStateException("boom in init")
        this.ctx = ctx
    }

    override fun stop() {
        stopped = true
    }

    override fun onEvent(e: SentinelEvent) {
        mu.lock()
        seen.add(e)
        mu.unlock()
    }

    override fun handle(run: RunInfo, args: Map<String, String>): String = "ok"

    override fun routes(r: RouteBuilder) {
        r.get("/x") { _, w, _ -> w.writeHeader(204) }
    }

    fun events(): List<SentinelEvent> {
        mu.lock()
        val c = seen.toList()
        mu.unlock()
        return c
    }
}

