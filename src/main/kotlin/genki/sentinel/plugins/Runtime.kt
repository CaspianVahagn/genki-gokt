package genki.sentinel.plugins

import genki.dsl.writeErr
import genki.sentinel.runs.ACTION_TIMEOUT_MS
import genki.sentinel.runs.ActionTable
import genki.sentinel.runs.RunService
import genki.sentinel.store.RepoRepo
import genki.sentinel.store.AuditRepo
import genki.sentinel.store.PluginKvRepo
import genki.sentinel.store.SecretRepo
import genki.sentinel.vault.Vault
import go.context.Context
import go.regexp.mustCompile
import go.sync.Mutex
import go.time.now
import gokotlin.GoTags
import gokotlin.concurrent.*

// The plugin lifecycle of spec 10: Registered -> Initialized | Disabled -> Running -> Stopped.
const val PLUGIN_REGISTERED = "Registered"
const val PLUGIN_INITIALIZED = "Initialized"
const val PLUGIN_DISABLED = "Disabled"
const val PLUGIN_RUNNING = "Running"
const val PLUGIN_STOPPED = "Stopped"

// How long the shutdown waits for the listeners to leave and the plugins' stop() to return.
const val PLUGIN_STOP_BOUND_MS = 5000L

private val NAME_RE = mustCompile("^[a-z][a-z0-9_-]{0,31}\$")

// null: the names are fine, else why the boot must fail. A name is lowercase letters, digits, '-' and '_' (it is a URL segment and, upper-cased,
// part of an environment variable) and unique.
fun nameProblem(plugins: List<Plugin>): String? {
    val seen = mutableSetOf<String>()
    for (p in plugins) {
        if (!NAME_RE.matchString(p.name)) return "plugin name \"" + p.name + "\" is invalid (a lowercase letter, then lowercase letters, digits, '-' or '_', at most 32)"
        if (seen.contains(p.name)) return "plugin name \"" + p.name + "\" is installed twice (plugin names must be unique)"
        seen.add(p.name)
    }
    return null
}

// The part of an environment variable name: upper case, every character outside A-Z0-9 becomes '_'.
fun envName(s: String): String {
    val sb = StringBuilder()
    for (ch in s.uppercase()) sb.append(if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) ch else '_')
    return sb.toString()
}

// The config of a plugin: what install(plugin, config = ...) gave, overlaid by the environment variables GENKI_PLUGIN_<NAME>_<KEY>
// (environ: "K=V" lines). A variable for a key that install did not give adds that key, lower-cased. The environment wins.
fun mergeConfig(plugin: String, given: Map<String, String>, environ: List<String>): Map<String, String> {
    val prefix = "GENKI_PLUGIN_" + envName(plugin) + "_"
    val fromEnv = mutableMapOf<String, String>()
    for (line in environ) {
        val eq = line.indexOf("=")
        if (eq <= 0) continue
        val k = line.substring(0, eq)
        if (k.startsWith(prefix) && k.length > prefix.length) fromEnv[k.substring(prefix.length)] = line.substring(eq + 1)
    }
    val out = mutableMapOf<String, String>()
    for (k in given.keys.toList()) {
        val v = fromEnv[envName(k)]
        out[k] = v ?: (given[k] ?: "")
        fromEnv.remove(envName(k))
    }
    for (k in fromEnv.keys.toList()) out[k.lowercase()] = fromEnv[k] ?: ""
    return out
}

// What a plugin's context is built from.
class PluginServices(val kv: PluginKvRepo, val secrets: SecretRepo, val vault: Vault, val audit: AuditRepo)

// One installed plugin as GET /api/plugins shows it: state is Registered, Initialized, Disabled, Running or Stopped; error is why it is Disabled ("" otherwise).
@GoTags("json")
data class PluginStatus(val name: String = "", val state: String = "", val error: String = "")

class PluginEntry(val plugin: Plugin, val config: Map<String, String>) {
    var state = PLUGIN_REGISTERED
    var error = ""
    var routes: List<PluginRoute> = listOf()
    var pump: ListenerPump? = null
}

// Holds the installed plugins and drives them: initAll (boot), tap (hub events), actions, routeSets, start (after recovery), stopAll (shutdown).
// A plugin whose init, routes or start throws is Disabled: the Sentinel continues without its extension points.
class PluginRuntime(
    plugins: List<Plugin>,
    configs: Map<String, Map<String, String>>,
    private val services: PluginServices,
    // The log lines (with their newline); tests capture them.
    private val sink: (String) -> Unit = { s -> writeErr(s) },
    environ: List<String> = listOf(),
) {
    private val mu = Mutex()
    private val entries = mutableListOf<PluginEntry>()

    init {
        for (p in plugins) entries.add(PluginEntry(p, mergeConfig(p.name, configs[p.name] ?: mapOf(), environ)))
    }

    fun state(name: String): String {
        mu.lock()
        try {
            for (e in entries) if (e.plugin.name == name) return e.state
            return ""
        } finally {
            mu.unlock()
        }
    }

    // Every installed plugin in install order with its state and, when Disabled, the reason (GET /api/plugins).
    fun statuses(): List<PluginStatus> {
        mu.lock()
        try {
            return entries.map { e -> PluginStatus(e.plugin.name, e.state, e.error) }
        } finally {
            mu.unlock()
        }
    }

    // The reason a plugin is Disabled, "" otherwise.
    fun error(name: String): String {
        mu.lock()
        try {
            for (e in entries) if (e.plugin.name == name) return e.error
            return ""
        } finally {
            mu.unlock()
        }
    }

    // The listener's drop counter, 0 for a plugin without a listener.
    fun dropped(name: String): Long {
        for (e in entries) {
            val p = e.pump
            if (e.plugin.name == name && p != null) return p.dropped()
        }
        return 0L
    }

    private fun setState(e: PluginEntry, state: String, error: String = "") {
        mu.lock()
        e.state = state
        if (error != "") e.error = error
        mu.unlock()
    }

    private fun usable(e: PluginEntry): Boolean {
        mu.lock()
        val s = e.state
        mu.unlock()
        return s == PLUGIN_INITIALIZED || s == PLUGIN_RUNNING
    }

    private fun logOf(name: String): Logger = PluginLogger(name, sink)

    // Registered -> Initialized | Disabled, in install order.
    fun initAll() {
        for (e in entries) {
            val p = e.plugin
            val log = logOf(p.name)
            try {
                val ctx = PluginContext(
                    p.name,
                    PluginKv(p.name, services.kv),
                    AuditedVaultReader(p.name, services.secrets, services.vault, services.audit, log),
                    log,
                    e.config,
                )
                p.init(ctx)
                var routes: List<PluginRoute> = listOf()
                if (p is ApiRoutes) {
                    val b = RouteBuilder()
                    p.routes(b)
                    routes = b.routes.toList()
                }
                var pump: ListenerPump? = null
                if (p is EventListener) {
                    val l: EventListener = p
                    pump = ListenerPump({ ev -> l.onEvent(ev) }, log)
                }
                e.routes = routes
                e.pump = pump
                setState(e, PLUGIN_INITIALIZED)
            } catch (ex: Exception) {
                val msg = ex.message ?: "exception"
                log.error("init failed, the plugin is disabled: " + msg)
                setState(e, PLUGIN_DISABLED, msg)
            }
        }
    }

    // The ActionHandlers of the usable plugins by actionName; a second handler with a name replaces the first (a warning).
    fun actions(timeoutMs: Long = ACTION_TIMEOUT_MS): ActionTable {
        val t = ActionTable(timeoutMs)
        for (e in entries) {
            val p = e.plugin
            if (p is ActionHandler && usable(e)) {
                val h: ActionHandler = p
                if (!t.add(h.actionName) { run, args -> h.handle(run, args) }) {
                    sink("genki sentinel: action " + h.actionName + " is installed twice, the last one wins\n")
                }
            }
        }
        return t
    }

    // The routes of the usable plugins that have any.
    fun routeSets(): List<PluginRoutes> {
        val out = mutableListOf<PluginRoutes>()
        for (e in entries) if (usable(e) && e.routes.isNotEmpty()) out.add(PluginRoutes(e.plugin.name, e.routes))
        return out
    }

    // The hub calls this for every published event (never blocks). The repo:<id> topics repeat the run: and agentbuild: events and are skipped.
    fun tap(topic: String, type: String, payloadJson: String) {
        if (topic.startsWith("repo:")) return
        var ev: SentinelEvent? = null
        for (e in entries) {
            val pump = e.pump ?: continue
            if (!usable(e)) continue
            val made = ev ?: SentinelEvent(topic, type, payloadJson)
            ev = made
            pump.offer(made)
        }
    }

    // Initialized -> Running: the listeners' goroutines and the trigger sources start. emit(kind, request): kind is "plugin:<source kind>".
    fun start(ctx: Context, emit: (String, TriggerRequest) -> Unit) {
        for (e in entries) {
            if (!usable(e) || e.state == PLUGIN_RUNNING) continue
            setState(e, PLUGIN_RUNNING)
            val pump = e.pump
            if (pump != null) pump.start(ctx)
            val p = e.plugin
            if (p is TriggerSource) {
                val src: TriggerSource = p
                val kind = "plugin:" + src.kind
                go {
                    try {
                        src.start(ctx) { req -> emit(kind, req) }
                    } catch (ex: Exception) {
                        val msg = ex.message ?: "exception"
                        logOf(src.name).error("trigger source start failed, the plugin is disabled: " + msg)
                        setState(e, PLUGIN_DISABLED, msg)
                    }
                }
            }
        }
    }

    // Running -> Stopped: waits (within boundMs in all) for the listeners to leave (their context is cancelled) and calls every plugin's stop()
    // in a goroutine of its own, so one that hangs costs the bound, not the shutdown.
    fun stopAll(boundMs: Long = PLUGIN_STOP_BOUND_MS) {
        val deadline = now().unixMilli() + boundMs
        for (e in entries) {
            val pump = e.pump
            if (pump != null && e.state == PLUGIN_RUNNING) {
                val left = deadline - now().unixMilli()
                if (!pump.awaitStopped(if (left < 1L) 1L else left)) logOf(e.plugin.name).warn("the event listener did not stop in time")
            }
        }
        val finished = Chan<Boolean>(entries.size)
        var n = 0
        for (e in entries) {
            if (!usable(e)) continue
            n++
            setState(e, PLUGIN_STOPPED)
            val p = e.plugin
            go {
                try {
                    p.stop()
                } catch (ex: Exception) {
                    logOf(p.name).error("stop failed: " + (ex.message ?: "exception"))
                }
                finished.send(true)
            }
        }
        var got = 0
        var timedOut = false
        while (got < n && !timedOut) {
            val left = deadline - now().unixMilli()
            select {
                onReceive(finished) { _ -> got++ }
                onAfter((if (left < 1L) 1L else left).milliseconds) { timedOut = true }
            }
        }
        if (timedOut) sink("genki sentinel: plugins: stop() did not return within " + boundMs.toString() + " ms\n")
    }
}

// A TriggerSource's emit (spec 10): a run of the repo through RunService; kind is "plugin:<source kind>". Never throws: the plugin may be on a goroutine
// of its own, where an exception would be a Go panic. A failure is logged.
fun emitPluginRun(repos: RepoRepo, service: RunService, kind: String, req: TriggerRequest, sink: (String) -> Unit = { s -> writeErr(s) }) {
    try {
        val repo = repos.get(req.repoId)
        if (repo == null) {
            sink("genki sentinel: " + kind + ": no such repo " + req.repoId.toString() + "\n")
            return
        }
        service.startFromPlugin(repo, req.ref, req.sha ?: "", req.params, kind)
    } catch (e: Exception) {
        sink("genki sentinel: " + kind + ": could not start a run: " + (e.message ?: "failed") + "\n")
    }
}
