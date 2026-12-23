package genki.sentinel.api

import genki.dsl.writeErr
import go.net.http.ServeMux
import gokotlin.http.*

// /api/plugins/<name>/... Spec: docs/spec/10-plugins.md (ApiRoutes), 08-api-realtime.md. The routes are the ones the plugins registered at boot
// (RouteBuilder); every request needs a valid token (401 before the handler, 503 while no user exists) and the handler gets the user.
// An exception in a handler is a 500 like in every other route.
fun pluginPattern(plugin: String, path: String): String =
    "/api/plugins/" + plugin + (if (path == "/") "/{\$}" else path)

fun ServeMux.pluginRoutes(deps: ApiDeps, svc: ApiServices) {
    // GET /api/plugins (admin): the installed plugins with their state and, for a Disabled one, the reason (spec 10, 08).
    get("/api/plugins") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null && allowed(w, svc.authz.adminOnly(p))) w.json(svc.pluginStatus())
        }
    }
    for (set in svc.pluginRoutes) {
        for (r in set.routes) {
            val route = r
            val pattern = route.method + " " + pluginPattern(set.plugin, route.path)
            try {
                handleFunc(pattern) { w, req ->
                    guarded(w) {
                        val p = requireUser(w, req, deps)
                        // A repo token never reaches plugin code (spec 07): a handler sees only the Principal and could not know the limits.
                        if (p != null && allowed(w, svc.authz.globalRead(p))) route.handler(p, w, req)
                    }
                }
            } catch (e: Exception) {
                // net/http panics on a pattern that conflicts with another: the route is skipped, the Sentinel boots
                writeErr("genki sentinel: plugin " + set.plugin + ": route " + pattern + " not mounted: " + (e.message ?: "conflict") + "\n")
            }
        }
    }
}
