package genki.sentinel.plugins

import genki.sentinel.auth.Principal
import genki.sentinel.runs.RunInfo
import go.context.Context
import go.net.http.Request
import go.net.http.ResponseWriter

// The extension points of the Sentinel. Spec: docs/spec/10-plugins.md. They live here, not in genki.sentinel, because the packages the runtime
// is wired into (api, runs) cannot import genki.sentinel (Go import cycle); genki.sentinel re-exports them as typealiases.

// A plugin has a unique name (used in route paths, the KV namespace, the audit actor and the config environment variables).
// init runs once at boot: a throw disables the plugin (logged, the Sentinel continues). stop runs at shutdown, within a bound.
interface Plugin {
    val name: String

    fun init(ctx: PluginContext) {}

    fun stop() {}
}

// An agent's action(name, args) request is answered by the installed handler with that actionName. handle runs in a guard with a 60 s timeout:
// a throw or a timeout fails the step, never the Sentinel. RunInfo (genki.sentinel.runs) is what it learns of the run.
interface ActionHandler : Plugin {
    val actionName: String

    fun handle(run: RunInfo, args: Map<String, String>): String
}

// Run, stage, input and agent-build events of the hub (not log lines). onEvent runs on a goroutine of its own per listener; a throw is caught
// and logged, the listener keeps receiving.
interface EventListener : Plugin {
    fun onEvent(e: SentinelEvent)
}

// A source of runs. start runs on a goroutine of its own after the Sentinel's recovery: it may return after launching its own goroutines or
// block until ctx is done. emit starts a run of the repo (the same path as a poll trigger) and never throws: a failure is logged.
// A throwing start disables this plugin.
interface TriggerSource : Plugin {
    // Shown as `plugin:<kind>` on the runs it starts.
    val kind: String

    fun start(ctx: Context, emit: (TriggerRequest) -> Unit)
}

// Routes under /api/plugins/<name>/. Called once at boot, after init.
interface ApiRoutes : Plugin {
    fun routes(r: RouteBuilder)
}

// topic: run:<id>, repo-less hub topics as published (repos, agentbuild:<id>); payloadJson: the JSON payload of the hub frame.
// The repo:<id> copy of an event is not delivered (it repeats the run: / agentbuild: one).
class SentinelEvent(val topic: String, val type: String, val payloadJson: String)

// ref "" = the repo's default branch; sha null = the checkout resolves the ref.
class TriggerRequest(val repoId: Long, val ref: String = "", val sha: String? = null, val params: Map<String, String> = mapOf())

class PluginRoute(val method: String, val path: String, val handler: (Principal, ResponseWriter, Request) -> Unit)

// The routes of one plugin. path starts with "/" ("/" is exactly /api/plugins/<name>/) and may use Go 1.22 wildcards ({id}, {rest...}).
// The handler gets the authenticated user (a request without a valid token is a 401 before it) and answers itself; an exception it throws is a 500.
class RouteBuilder {
    val routes = mutableListOf<PluginRoute>()

    fun get(path: String, handler: (Principal, ResponseWriter, Request) -> Unit) = route("GET", path, handler)

    fun post(path: String, handler: (Principal, ResponseWriter, Request) -> Unit) = route("POST", path, handler)

    fun put(path: String, handler: (Principal, ResponseWriter, Request) -> Unit) = route("PUT", path, handler)

    fun delete(path: String, handler: (Principal, ResponseWriter, Request) -> Unit) = route("DELETE", path, handler)

    fun route(method: String, path: String, handler: (Principal, ResponseWriter, Request) -> Unit) {
        if (!path.startsWith("/") || path.contains(" ") || path.length > 200) throw IllegalArgumentException("bad plugin route path: " + path)
        for (r in routes) {
            if (r.method == method && r.path == path) throw IllegalArgumentException("plugin route " + method + " " + path + " is registered twice")
        }
        routes.add(PluginRoute(method, path, handler))
    }
}

// The routes of the plugins that are initialized, for the API layer to mount.
class PluginRoutes(val plugin: String, val routes: List<PluginRoute>)
