package genki.sentinel

import genki.host.ProcessLauncher
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.agents.DEFAULT_BUILDER_IMAGE
import genki.sentinel.agents.DEFAULT_BUILD_TIMEOUT_S
import genki.sentinel.agents.DockerAgentBuilder
import genki.sentinel.api.HubBuildEvents
import genki.sentinel.api.Hub
import genki.sentinel.api.buildApiDeps
import genki.sentinel.api.serve
import genki.sentinel.auth.Prompter
import genki.sentinel.auth.hashPassword
import genki.dsl.writeErr
import genki.sentinel.plugins.PLUGIN_STOP_BOUND_MS
import genki.sentinel.plugins.PluginRuntime
import genki.sentinel.plugins.PluginServices
import genki.sentinel.plugins.emitPluginRun
import genki.sentinel.plugins.nameProblem
import genki.sentinel.runs.DEFAULT_INPUT_TIMEOUT_S
import genki.sentinel.runs.DEFAULT_POLL_MIN_INTERVAL_S
import genki.sentinel.runs.DockerCleaner
import genki.sentinel.runs.GitCredentials
import genki.sentinel.runs.TriggerService
import genki.sentinel.store.TriggerRepo
import genki.sentinel.runs.InputBroker
import genki.sentinel.runs.RequestServices
import genki.sentinel.runs.RunService
import genki.sentinel.runs.RunWriter
import genki.sentinel.runs.Scheduler
import genki.sentinel.runs.Supervisor
import genki.sentinel.runs.recoverBuilds
import genki.sentinel.runs.recoverRuns
import genki.sentinel.runs.removeBuildCheckouts
import genki.sentinel.store.AgentBuildRepo
import genki.sentinel.store.AuditRepo
import genki.sentinel.store.DataRepo
import genki.sentinel.store.InputRepo
import genki.sentinel.store.PluginKvRepo
import genki.sentinel.store.SecretRepo
import genki.sentinel.store.RepoRepo
import genki.sentinel.store.RunRepo
import genki.sentinel.store.StageRunRepo
import genki.sentinel.store.UserRepo
import genki.sentinel.store.openStore
import genki.sentinel.vault.VaultBoot
import genki.sentinel.vault.VaultException
import genki.sentinel.vault.bootVault
import genki.sentinel.vault.decodeKey
import genki.sentinel.vault.envKey
import genki.sentinel.vault.fileExists
import genki.sentinel.vault.loadMasterKey
import genki.sentinel.vault.newMasterKey
import genki.sentinel.vault.rotateKek
import genki.sentinel.vault.writeKeyFile
import go.context.background
import go.os.FileMode
import go.os.exit
import go.os.environ
import go.os.getenv
import go.os.interrupt
import go.os.mkdirAll
import go.os.signal.notifyContext
import go.syscall.SIGTERM
import gokotlin.GoName
import gokotlin.concurrent.*
import gokotlin.fs.readText

// Sentinel as a library. Spec: docs/spec/10-plugins.md
// The extension points are declared in genki.sentinel.plugins (the api and runs packages cannot import this one) and re-exported here, so a
// custom Sentinel needs `import genki.sentinel.*` only.
typealias Plugin = genki.sentinel.plugins.Plugin
typealias ActionHandler = genki.sentinel.plugins.ActionHandler
typealias EventListener = genki.sentinel.plugins.EventListener
typealias TriggerSource = genki.sentinel.plugins.TriggerSource
typealias ApiRoutes = genki.sentinel.plugins.ApiRoutes
typealias PluginContext = genki.sentinel.plugins.PluginContext
typealias KvStore = genki.sentinel.plugins.KvStore
typealias VaultReader = genki.sentinel.plugins.VaultReader
typealias Logger = genki.sentinel.plugins.Logger
typealias SentinelEvent = genki.sentinel.plugins.SentinelEvent
typealias RouteBuilder = genki.sentinel.plugins.RouteBuilder
typealias RunInfo = genki.sentinel.runs.RunInfo

class SentinelConfig {
    var home: String = "/var/lib/genki"
    var maxConcurrentRuns: Int = 2

    // How long a run's input() waits for an answer before it fails with "timeout" (spec 04). Seconds, default 24 h.
    var inputTimeoutS: Long = DEFAULT_INPUT_TIMEOUT_S

    // The image agents are built in (spec 05, builder/build-image.sh) and the genki library checkout a pipeline's `../../genki` resolves to.
    // The environment variable GENKI_LIBRARY_DIR wins over builderLibraryDir; without either, no library is mounted.
    var builderImage: String = DEFAULT_BUILDER_IMAGE
    var builderLibraryDir: String = ""

    // How long one agent build may take before its container is removed and the build is Failed. Seconds, default 15 min.
    var buildTimeoutS: Long = DEFAULT_BUILD_TIMEOUT_S

    // The shortest interval a poll trigger may have (spec 04 Trigger details). Seconds, default 30; tests and demos may lower it.
    var pollMinIntervalS: Long = DEFAULT_POLL_MIN_INTERVAL_S
}

class SentinelBuilder {
    val config = SentinelConfig()
    val plugins = mutableListOf<Plugin>()
    val pluginConfigs = mutableMapOf<String, Map<String, String>>()

    @GoName("Configure") // GK-005
    fun config(block: SentinelConfig.() -> Unit) {
        config.block()
    }

    // config: the plugin's settings (PluginContext.config); the environment variables GENKI_PLUGIN_<NAME>_<KEY> override them.
    fun install(plugin: Plugin, config: Map<String, String> = mapOf()) {
        plugins.add(plugin)
        pluginConfigs[plugin.name] = config
    }
}

fun sentinel(args: List<String>, block: SentinelBuilder.() -> Unit) {
    val b = SentinelBuilder()
    b.block()
    if (args.isNotEmpty() && args[0] == "serve") {
        serveCommand(args.drop(1), b.config, b.plugins, b.pluginConfigs)
        return
    }
    if (args.isNotEmpty() && args[0] == "admin") {
        val code = adminCommand(args.drop(1), b.config.home)
        if (code != 0) exit(code)
        return
    }
    if (args.isNotEmpty() && args[0] == "vault") {
        val code = vaultCommand(args.drop(1), b.config.home)
        if (code != 0) exit(code)
        return
    }
    println("genki sentinel: home=${b.config.home} plugins=${b.plugins.size} args=$args (expected serve, admin or vault)")
}

// Where the database lives: GENKI_HOME, else the configured home (default /var/lib/genki). Created 0700.
fun homeDir(configured: String): String {
    val env = getenv("GENKI_HOME")
    val home = if (env != "") env else configured
    mkdirAll(home, FileMode("700".toInt(8)))
    return home
}

// The Sentinel's default port (spec 01): `serve` listens on DEFAULT_ADDR, `login` and `tui` talk to DEFAULT_URL when no URL is given.
const val DEFAULT_PORT = 9307
const val DEFAULT_ADDR = "127.0.0.1:9307"
const val DEFAULT_URL = "http://127.0.0.1:9307"

// `genki sentinel serve [--addr host:port]` (default DEFAULT_ADDR). Opens $GENKI_HOME/genki.db; tokens come from the api_token table.
fun serveCommand(args: List<String>, config: SentinelConfig, plugins: List<Plugin> = listOf(), pluginConfigs: Map<String, Map<String, String>> = mapOf()) {
    var addr = DEFAULT_ADDR
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a == "--addr" && i + 1 < args.size) {
            addr = args[i + 1]
            i += 2
        } else if (a.startsWith("--addr=")) {
            addr = a.substring(7)
            i += 1
        } else {
            println("genki sentinel serve: unknown argument " + a + " (usage: sentinel serve [--addr host:port])")
            return
        }
    }
    val problem = nameProblem(plugins)
    if (problem != null) {
        println("genki sentinel: " + problem)
        exit(1)
        return
    }
    val dataDir = homeDir(config.home)
    val store = openStore(dataDir + "/genki.db")
    // Spec 06 Boot: no listening before the vault is unlocked. The key itself is never printed, only the path of a new key file.
    val booted: VaultBoot
    try {
        booted = bootVault(store, dataDir, envKey())
    } catch (e: VaultException) {
        println("genki sentinel: " + e.message)
        store.close()
        exit(1)
        return
    }
    if (booted.generatedKeyPath != null) {
        println("genki sentinel: generated a new master key: " + booted.generatedKeyPath + " (mode 0600). Back it up, the secrets cannot be decrypted without it.")
    }
    // SIGINT / SIGTERM: the context cancels every running run (the agents get cancel over the socket) and every agent build.
    val (ctx, stopSignals) = notifyContext(background(), interrupt, SIGTERM)
    val hub = Hub()
    // Spec 10: init every plugin (a throwing one is Disabled), then the event tap, the action table and the routes come from the usable ones.
    val audit = AuditRepo(store)
    val pluginRuntime = PluginRuntime(plugins, pluginConfigs, PluginServices(PluginKvRepo(store), SecretRepo(store), booted.vault, audit), environ = environ())
    pluginRuntime.initAll()
    hub.addTap { topic, type, payload -> pluginRuntime.tap(topic, type, payload) }
    val actions = pluginRuntime.actions()
    val repos = RepoRepo(store)
    val runRepo = RunRepo(store)
    val stageRepo = StageRunRepo(store)
    val inputRepo = InputRepo(store)
    val writer = RunWriter(runRepo, stageRepo, hub, inputRepo)
    val broker = InputBroker(writer, inputRepo)
    val requests = RequestServices(SecretRepo(store), booted.vault, DataRepo(store), audit, broker, actions, config.inputTimeoutS)
    val cleaner = DockerCleaner()
    val builds = AgentBuildRepo(store)
    val libraryDir = if (getenv("GENKI_LIBRARY_DIR") != "") getenv("GENKI_LIBRARY_DIR") else config.builderLibraryDir
    val registry = AgentRegistry(
        dataDir, builds, repos, DockerAgentBuilder(config.builderImage, config.buildTimeoutS), HubBuildEvents(hub), libraryDir, ctx,
    )
    val supervisor = Supervisor(dataDir, runRepo, repos, registry, writer, hub, ProcessLauncher(), cleaner, requests = requests)
    val scheduler = Scheduler(config.maxConcurrentRuns, { id -> repos.get(id)?.allowConcurrent ?: false }, { ctx, id -> supervisor.run(ctx, id) })
    val service = RunService(dataDir, repos, runRepo, stageRepo, writer, scheduler, supervisor, builds, inputRepo, broker)
    val triggers = TriggerService(TriggerRepo(store), repos, service, pollMinIntervalS = pollMinOf(config), credentials = GitCredentials(SecretRepo(store), booted.vault, audit))
    val deps = buildApiDeps(store, dataDir, service, booted.vault, registry, triggers, pluginRuntime.routeSets(), { pluginRuntime.statuses() })

    // Wait for the runs to stop on a signal, then leave.
    scheduler.start(ctx)
    removeBuildCheckouts(dataDir)
    val failedBuilds = recoverBuilds(registry)
    if (failedBuilds > 0) println("genki sentinel: recovery: " + failedBuilds.toString() + " agent build(s) failed (sentinel restarted)")
    val recovered = recoverRuns(dataDir, runRepo, writer, cleaner, scheduler)
    if (recovered.errored > 0 || recovered.requeued > 0) {
        println("genki sentinel: recovery: " + recovered.errored.toString() + " run(s) errored (sentinel restart), " + recovered.requeued.toString() + " re-queued")
    }
    // After the recovery: a tick missed while down is not replayed (the cron due times start from now).
    triggers.start(ctx)
    pluginRuntime.start(ctx) { kind, req -> emitPluginRun(repos, service, kind, req) }
    go {
        select {
            onDone(ctx) { }
        }
        println("genki sentinel: shutting down, cancelling running runs")
        if (!scheduler.awaitStopped(30000L)) println("genki sentinel: runs did not stop within 30 s")
        writer.stop()
        pluginRuntime.stopAll(PLUGIN_STOP_BOUND_MS)
        stopSignals()
        store.close()
        exit(0)
    }
    if (deps.setupRequired()) println("genki sentinel: no users yet, create the first admin: genki sentinel admin create --username <name>")
    println("genki sentinel: serving on " + addr + " (API under /api)")
    serve(addr, deps, hub)
}

// SentinelConfig.pollMinIntervalS, or the environment variable GENKI_POLL_MIN_INTERVAL_S when it is a positive number (demos, manual checks).
private fun pollMinOf(config: SentinelConfig): Long {
    val n = getenv("GENKI_POLL_MIN_INTERVAL_S").toIntOrNull()
    return if (n != null && n > 0) n.toLong() else config.pollMinIntervalS
}

// `genki sentinel admin create --username x [--password-stdin]`. Returns the exit code.
fun adminCommand(args: List<String>, home: String): Int {
    if (args.isEmpty() || args[0] != "create") {
        println("usage: genki sentinel admin create --username <name> [--password-stdin]")
        return 2
    }
    var username = ""
    var fromStdin = false
    var i = 1
    while (i < args.size) {
        val a = args[i]
        if (a == "--username" && i + 1 < args.size) {
            username = args[i + 1]
            i += 2
        } else if (a.startsWith("--username=")) {
            username = a.substring(11)
            i += 1
        } else if (a == "--password-stdin") {
            fromStdin = true
            i += 1
        } else {
            println("genki sentinel admin create: unknown argument " + a)
            return 2
        }
    }
    if (username.trim() == "") {
        println("genki sentinel admin create: --username is required")
        return 2
    }
    val prompter = Prompter()
    var password = prompter.password("Password: ")
    if (!fromStdin && prompter.interactive) {
        if (prompter.password("Repeat password: ") != password) {
            println("genki sentinel admin create: the passwords differ")
            return 1
        }
    }
    if (password == "") {
        println("genki sentinel admin create: the password must not be empty")
        return 1
    }
    val store = openStore(homeDir(home) + "/genki.db")
    try {
        val users = UserRepo(store)
        if (users.byUsername(username.trim()) != null) {
            println("genki sentinel admin create: user " + username.trim() + " exists already")
            return 1
        }
        users.create(username.trim(), hashPassword(password), true)
        println("created admin " + username.trim())
        return 0
    } finally {
        store.close()
    }
}

// `genki sentinel vault rotate --new-key-file <path>`: re-wraps every secret's DEK under the new key (spec 06 KEK rotation). The current key comes
// from GENKI_MASTER_KEY or $GENKI_HOME/master.key; the new key file is read, or generated (0600) when it does not exist. Stop the Sentinel first.
fun vaultCommand(args: List<String>, home: String): Int {
    if (args.isEmpty() || args[0] != "rotate") {
        println("usage: genki sentinel vault rotate --new-key-file <path>")
        return 2
    }
    var newFile = ""
    var i = 1
    while (i < args.size) {
        val a = args[i]
        if (a == "--new-key-file" && i + 1 < args.size) {
            newFile = args[i + 1]
            i += 2
        } else if (a.startsWith("--new-key-file=")) {
            newFile = a.substring(15)
            i += 1
        } else {
            println("genki sentinel vault rotate: unknown argument " + a)
            return 2
        }
    }
    if (newFile == "") {
        println("genki sentinel vault rotate: --new-key-file is required")
        return 2
    }
    val dataDir = homeDir(home)
    val store = openStore(dataDir + "/genki.db")
    try {
        val oldKey = loadMasterKey(dataDir, envKey())
        if (oldKey == null) {
            println("genki sentinel vault rotate: vault locked: no current master key (set GENKI_MASTER_KEY or restore the key file)")
            return 1
        }
        val newKey: ByteArray
        if (fileExists(newFile)) {
            newKey = decodeKey(readText(newFile), newFile)
        } else {
            newKey = newMasterKey()
            writeKeyFile(newFile, newKey)
            println("generated the new master key file " + newFile + " (mode 0600)")
        }
        val res = rotateKek(store, oldKey, newKey)
        println("rotated " + res.secrets.toString() + " secret(s) to key version " + res.version.toString() + ". done, retire the old key file")
        println("the Sentinel needs the new key: move " + newFile + " to " + dataDir + "/master.key or set GENKI_MASTER_KEY")
        return 0
    } catch (e: VaultException) {
        println("genki sentinel vault rotate: " + e.message)
        return 1
    } finally {
        store.close()
    }
}
