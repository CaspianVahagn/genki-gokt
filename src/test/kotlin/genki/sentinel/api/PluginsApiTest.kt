package genki.sentinel.api

import genki.sentinel.plugins.PluginRoutes
import genki.sentinel.plugins.PluginStatus
import genki.sentinel.plugins.RouteBuilder
import genki.sentinel.store.openStore
import genki.sentinel.vault.bootVault
import go.io.readAll
import go.net.http.httptest.*
import go.os.mkdirTemp
import go.os.removeAll
import gokotlin.http.*
import kotlin.test.*

// ApiRoutes of plugins (P6-01): mounted under /api/plugins/<name>/, the token is checked before the handler, a throwing handler is a 500.

// GK-017: non-generic block (Unit-returning lambdas)
private fun withPluginApi(routes: List<PluginRoutes>, block: (ApiEnv) -> Unit) {
    val dir = mkdirTemp("", "genki-pluginapi-")
    try {
        val store = openStore(dir + "/genki.db")
        val hub = Hub()
        val vault = bootVault(store, dir, "").vault
        val srv = newServer(apiMux(buildApiDeps(store, dir, null, vault, null, null, routes), hub))
        try {
            block(ApiEnv(store, dir, hub, srv, vault))
        } finally {
            srv.close()
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}

private fun demoRoutes(): List<PluginRoutes> {
    val b = RouteBuilder()
    b.get("/last") { p, w, r -> w.json(mapOf("user" to p.username, "env" to r.query("env"))) }
    b.get("/") { _, w, _ -> w.text("root") }
    b.get("/items/{id}") { _, w, r -> w.text("item " + r.pathValue("id")) }
    b.post("/echo") { _, w, r -> w.text(readAll(r.body).decodeToString()) }
    b.get("/boom") { _, _, _ -> throw IllegalStateException("plugin handler boom") }
    val other = RouteBuilder()
    other.get("/last") { _, w, _ -> w.text("other plugin") }
    return listOf(PluginRoutes("demo", b.routes.toList()), PluginRoutes("other", other.routes.toList()))
}

@Test
fun pluginRoutesAreMountedUnderTheirNameAndNeedAToken() {
    withPluginApi(demoRoutes()) { env ->
        val (_, token) = env.userWithToken("ann", false)
        val base = env.url + "/api/plugins/demo"

        val ok = call("GET", base + "/last?env=prod", token, null)
        assertEquals(200, ok.status, ok.body)
        assertTrue(ok.body.contains("\"user\":\"ann\""), ok.body)
        assertTrue(ok.body.contains("\"env\":\"prod\""), ok.body)

        assertEquals(401, call("GET", base + "/last", null, null).status)
        assertEquals(401, call("GET", base + "/last", "gk_not-a-token", null).status)
        assertEquals(401, call("POST", base + "/echo", null, "x").status)

        val root = call("GET", base + "/", token, null)
        assertEquals("root", root.body)
        assertEquals("item 7", call("GET", base + "/items/7", token, null).body)
        assertEquals("hello", call("POST", base + "/echo", token, "hello").body)
        // the other plugin's namespace is its own
        assertEquals("other plugin", call("GET", env.url + "/api/plugins/other/last", token, null).body)
        // what no plugin registered stays the API's JSON 404 (with a token), 401 without
        assertEquals(404, call("GET", base + "/nope", token, null).status)
        assertEquals(404, call("GET", env.url + "/api/plugins/ghost/last", token, null).status)
        assertEquals(401, call("GET", base + "/nope", null, null).status)
    }
}

@Test
fun throwingPluginHandlerIsA500AndTheServerKeepsServing() {
    withPluginApi(demoRoutes()) { env ->
        val (_, token) = env.userWithToken("bob", false)
        val base = env.url + "/api/plugins/demo"
        val r = call("GET", base + "/boom", token, null)
        assertEquals(500, r.status)
        assertTrue(r.body.contains("\"code\":\"internal\""), r.body)
        assertFalse(r.body.contains("plugin handler boom"), "the exception text is not shown: " + r.body)
        assertEquals(401, call("GET", base + "/boom", null, null).status, "the token is checked before the handler")
        assertEquals(200, call("GET", base + "/last", token, null).status)
    }
}

@Test
fun noPluginsMeansNoPluginRoutes() {
    withApi { env ->
        val (_, token) = env.userWithToken("cy", false)
        assertEquals(404, call("GET", env.url + "/api/plugins/demo/last", token, null).status)
    }
}

@Test
fun pluginPatternMountsRootExactly() {
    assertEquals("/api/plugins/demo/last", pluginPattern("demo", "/last"))
    assertEquals("/api/plugins/demo/{\$}", pluginPattern("demo", "/"))
}

// ---- GET /api/plugins (P7-01): admin only, the installed plugins with their state and the reason of a Disabled one

@Test
fun pluginListIsAdminOnlyAndShowsStateAndError() {
    val dir = mkdirTemp("", "genki-pluginlist-")
    try {
        val store = openStore(dir + "/genki.db")
        val vault = bootVault(store, dir, "").vault
        val status = { listOf(PluginStatus("audit", "Running", ""), PluginStatus("slack", "Disabled", "init failed: no token")) }
        val srv = newServer(apiMux(buildApiDeps(store, dir, null, vault, null, null, demoRoutes(), status), Hub()))
        try {
            val env = ApiEnv(store, dir, Hub(), srv, vault)
            val admin = env.userWithToken("root", true)
            val member = env.userWithToken("ann", false)
            val ok = call("GET", env.url + "/api/plugins", admin.second, null)
            assertEquals(200, ok.status, ok.body)
            assertTrue(ok.body.contains("{\"name\":\"audit\",\"state\":\"Running\",\"error\":\"\"}"), ok.body)
            assertTrue(ok.body.contains("{\"name\":\"slack\",\"state\":\"Disabled\",\"error\":\"init failed: no token\"}"), ok.body)
            assertEquals(403, call("GET", env.url + "/api/plugins", member.second, null).status)
            assertEquals(401, call("GET", env.url + "/api/plugins", null, null).status)
            // the plugin routes next to it keep working
            assertEquals(200, call("GET", env.url + "/api/plugins/demo/last", member.second, null).status)
        } finally {
            srv.close()
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}
