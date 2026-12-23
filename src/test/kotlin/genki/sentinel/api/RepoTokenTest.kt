package genki.sentinel.api

import genki.host.AgentLauncher
import genki.host.AgentProcess
import genki.host.AgentSpec
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.auth.Principal
import genki.sentinel.auth.TokenService
import genki.sentinel.auth.newToken
import genki.sentinel.auth.sha256Hex
import genki.sentinel.plugins.PluginRoutes
import genki.sentinel.plugins.RouteBuilder
import genki.sentinel.runs.ContainerCleaner
import genki.sentinel.runs.InputBroker
import genki.sentinel.runs.RunService
import genki.sentinel.runs.RunWriter
import genki.sentinel.runs.Scheduler
import genki.sentinel.runs.Supervisor
import genki.sentinel.runs.TriggerService
import genki.sentinel.store.*
import genki.sentinel.vault.bootVault
import go.context.background
import go.database.sql.open
import go.github.com.coder.websocket.*
import go.net.http.Header
import go.net.http.ServeMux
import go.net.http.httptest.newServer
import go.os.FileMode
import go.os.mkdirAll
import go.os.mkdirTemp
import go.os.readFile
import go.os.removeAll
import go.os.writeFile
import go.reflect.Value
import go.reflect.valueOf
import go.time.now
import gokotlin.concurrent.seconds
import gokotlin.concurrent.withTimeout
import gokotlin.fs.readText
import gokotlin.http.*
import gokotlin.sql.*
import kotlin.test.*

// Repo-scoped API tokens (P9-01). Spec: docs/spec/07-users-auth.md (Repo tokens, Permission matrix), 08-api-realtime.md.

private class NeverLauncher : AgentLauncher {
    override fun launch(spec: AgentSpec): AgentProcess = throw IllegalStateException("no agent in this test")
}

private class IdleCleaner : ContainerCleaner {
    override fun removeRunContainers(runId: Long): Int = 0
}

// Every service wired, so that every route is registered: two repos R (the token's) and S, each with a member list, a finished-looking
// built agent with its log, a queued run with a stage, data, a trigger and a bound secret. The scheduler is not started: runs stay Queued.
private class TokenEnv(val api: ApiEnv, val mux: ServeMux) {
    var r = 0L
    var s = 0L
    var owner = 0L
}

private fun demoPluginRoutes(): List<PluginRoutes> {
    val b = RouteBuilder()
    b.get("/last") { _, w, _ -> w.text("plugin reached") }
    b.post("/echo") { _, w, _ -> w.text("plugin reached") }
    return listOf(PluginRoutes("demo", b.routes.toList()))
}

// GK-017: non-generic block (Unit-returning lambdas)
private fun withTokenApi(block: (TokenEnv) -> Unit) {
    val dir = mkdirTemp("", "genki-repotoken-")
    try {
        val store = openStore(dir + "/genki.db")
        val hub = Hub()
        val repos = RepoRepo(store)
        val runRepo = RunRepo(store)
        val stages = StageRunRepo(store)
        val inputRepo = InputRepo(store)
        val writer = RunWriter(runRepo, stages, hub, inputRepo)
        val broker = InputBroker(writer, inputRepo)
        val builds = AgentBuildRepo(store)
        val registry = AgentRegistry(dir, builds, repos)
        val supervisor = Supervisor(dir, runRepo, repos, registry, writer, hub, NeverLauncher(), IdleCleaner())
        val scheduler = Scheduler(1, { _ -> false }, { ctx, id -> supervisor.run(ctx, id) })
        val service = RunService(dir, repos, runRepo, stages, writer, scheduler, supervisor, builds, inputRepo, broker)
        val triggers = TriggerService(TriggerRepo(store), repos, service)
        val vault = bootVault(store, dir, "").vault
        val mux = apiMux(buildApiDeps(store, dir, service, vault, registry, triggers, demoPluginRoutes()), hub)
        val srv = newServer(mux)
        try {
            val env = TokenEnv(ApiEnv(store, dir, hub, srv, vault), mux)
            seed(env)
            block(env)
        } finally {
            srv.close()
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}

private fun seed(env: TokenEnv) {
    val a = env.api
    val db = a.store.db
    env.r = a.repos.create("alpha", "https://example.com/alpha.git").id
    env.s = a.repos.create("beta", "https://example.com/beta.git").id
    for (id in listOf(env.r, env.s)) {
        val dir = a.dir + "/agents/" + id.toString() + "/build-x"
        mkdirAll(dir, FileMode("700".toInt(8)))
        writeFile(dir + "/build.log", "built\n".toByteArray(), FileMode("600".toInt(8)))
        // agent ids, run ids and trigger ids are 1 for R and 2 for S
        db.exec("INSERT INTO agent_build (repo_id, source, tree_sha256, path, status, created_at) VALUES (?, 'build', 'x', ?, 'Ready', 0)", id, dir + "/agent")
        db.exec("INSERT INTO run (repo_id, number, status, queued_at, ref) VALUES (?, 1, 'Queued', 0, 'main')", id)
        db.exec("UPDATE repo SET next_run_number = 2 WHERE id = ?", id)
        db.exec("INSERT INTO stage_run (run_id, name, status) VALUES (last_insert_rowid(), 'build', 'Pending')")
        a.data.put(id, "key", "value-of-" + id.toString())
        TriggerRepo(a.store).create(id, TRIGGER_CRON, "0 0 * * *", "{}", 0L, false, 0L)
    }
    a.data.put(null, "key", "global-value")
}

// The token of userId for repo, made directly in the store (the create route has its own tests).
private fun repoToken(a: ApiEnv, userId: Long, repoId: Long, expiresAt: Long? = null): String {
    val t = newToken()
    a.tokens.create(userId, sha256Hex(t), "ci", expiresAt, repoId, 1L)
    return t
}

// Every pattern the mux serves. There is no API for that in net/http, so the registration index is read by reflection; if Go renames a
// field this fails loudly (an empty or wrong set does not match the table).
private fun registeredPatterns(mux: ServeMux): Set<String> {
    val index = valueOf(mux).elem().fieldByName("index")
    val out = mutableSetOf<String>()
    val it = index.fieldByName("segments").mapRange()!!
    while (it.next()) addPatterns(it.value(), out)
    addPatterns(index.fieldByName("multis"), out)
    return out
}

private fun addPatterns(list: Value, out: MutableSet<String>) {
    var i = 0
    while (i < list.len()) {
        out.add(list.index(i).elem().fieldByName("str").string())
        i++
    }
}

// What a repo token of an admin gets on a route: own = on its repo (or the global route), other = the same route of another repo
// (0: the route has no repo). path: {r} is the repo. has: a text the own-repo answer must contain, hasNot: must not ("{s}" = id of S).
private class Route(
    val pattern: String, val path: String, val own: Int, val other: Int = 0,
    val body: String? = null, val has: String = "", val hasNot: String = "",
)

private val ROUTES = listOf(
    Route("GET /api/health", "/api/health", 200),
    Route("GET /api/ws", "/api/ws", 426), // a plain GET: authenticated, no upgrade. Topics: wsTopicsOfARepoToken
    Route("/api/", "/api/nothing-here", 404),
    Route("POST /api/auth/token", "/api/auth/token", 401, body = "{\"username\":\"root\",\"password\":\"wrong\"}"),
    Route("GET /api/me", "/api/me", 200, has = "\"isAdmin\":false,\"repoId\":1"),
    Route("GET /api/users", "/api/users", 403),
    Route("POST /api/users", "/api/users", 403, body = "{\"username\":\"new\",\"password\":\"pw\"}"),
    Route("PATCH /api/users/{id}", "/api/users/1", 403, body = "{\"disabled\":false}"),
    Route("GET /api/repos", "/api/repos", 200, has = "\"name\":\"alpha\"", hasNot = "beta"),
    Route("POST /api/repos", "/api/repos", 403, body = "{\"name\":\"n\",\"url\":\"u\"}"),
    Route("GET /api/repos/{id}", "/api/repos/{r}", 200, 404, has = "\"name\":\"alpha\""),
    Route("PATCH /api/repos/{id}", "/api/repos/{r}", 403, 404, body = "{\"url\":\"u2\"}"),
    Route("DELETE /api/repos/{id}", "/api/repos/{r}", 403, 404),
    Route("GET /api/repos/{id}/members", "/api/repos/{r}/members", 403, 404),
    Route("PUT /api/repos/{id}/members/{userId}", "/api/repos/{r}/members/1", 403, 404, body = "{\"role\":\"viewer\"}"),
    Route("DELETE /api/repos/{id}/members/{userId}", "/api/repos/{r}/members/1", 403, 404),
    Route("POST /api/repos/{id}/agents", "/api/repos/{r}/agents", 403, 404, body = "x"),
    Route("POST /api/repos/{id}/agents/build", "/api/repos/{r}/agents/build", 403, 404),
    Route("GET /api/repos/{id}/agents", "/api/repos/{r}/agents", 200, 404),
    Route("GET /api/repos/{id}/agents/{agentId}/log", "/api/repos/{r}/agents/1/log", 200, 404, has = "built"),
    Route("PUT /api/repos/{id}/pinned-agent", "/api/repos/{r}/pinned-agent", 403, 404, body = "{\"agentId\":1}"),
    Route("GET /api/repos/{id}/runs", "/api/repos/{r}/runs", 200, 404),
    Route("POST /api/repos/{id}/runs", "/api/repos/{r}/runs", 201, 404, body = "{}"),
    Route("GET /api/repos/{id}/runs/{n}", "/api/repos/{r}/runs/1", 200, 404),
    Route("GET /api/repos/{id}/runs/{n}/stages/{name}/log", "/api/repos/{r}/runs/1/stages/build/log", 200, 404),
    Route("POST /api/repos/{id}/runs/{n}/cancel", "/api/repos/{r}/runs/1/cancel", 200, 404),
    Route("POST /api/repos/{id}/runs/{n}/rerun", "/api/repos/{r}/runs/1/rerun", 201, 404),
    Route("POST /api/repos/{id}/runs/{n}/input/{reqId}", "/api/repos/{r}/runs/1/input/1", 403, 404, body = "{\"approve\":true}"),
    Route("PUT /api/secrets/{name}", "/api/secrets/TOKEN", 403, body = "{\"value\":\"v\"}"),
    Route("GET /api/secrets", "/api/secrets", 403),
    Route("DELETE /api/secrets/{name}", "/api/secrets/TOKEN", 403),
    Route("GET /api/repos/{id}/secret-bindings", "/api/repos/{r}/secret-bindings", 403, 404),
    Route("GET /api/repos/{id}/secrets", "/api/repos/{r}/secrets", 403, 404),
    Route("PUT /api/repos/{id}/secret-bindings/{name}", "/api/repos/{r}/secret-bindings/TOKEN", 403, 404),
    Route("DELETE /api/repos/{id}/secret-bindings/{name}", "/api/repos/{r}/secret-bindings/TOKEN", 403, 404),
    Route("GET /api/audit", "/api/audit", 403),
    Route("GET /api/data", "/api/data", 403),
    Route("GET /api/data/{key...}", "/api/data/key", 403),
    Route("PUT /api/data/{key...}", "/api/data/key", 403, body = "{\"value\":\"v\"}"),
    Route("DELETE /api/data/{key...}", "/api/data/key", 403),
    Route("GET /api/repos/{id}/data", "/api/repos/{r}/data", 200, 404, has = "value-of-1"),
    Route("GET /api/repos/{id}/data/{key...}", "/api/repos/{r}/data/key", 200, 404, has = "value-of-1"),
    Route("PUT /api/repos/{id}/data/{key...}", "/api/repos/{r}/data/key", 403, 404, body = "{\"value\":\"v\"}"),
    Route("DELETE /api/repos/{id}/data/{key...}", "/api/repos/{r}/data/key", 403, 404),
    Route("GET /api/repos/{id}/triggers", "/api/repos/{r}/triggers", 200, 404),
    Route("POST /api/repos/{id}/triggers", "/api/repos/{r}/triggers", 403, 404, body = "{\"kind\":\"cron\",\"spec\":\"0 0 * * *\"}"),
    Route("PATCH /api/repos/{id}/triggers/{tid}", "/api/repos/{r}/triggers/1", 403, 404, body = "{\"enabled\":false}"),
    Route("DELETE /api/repos/{id}/triggers/{tid}", "/api/repos/{r}/triggers/1", 403, 404),
    Route("POST /api/repos/{id}/tokens", "/api/repos/{r}/tokens", 403, 404, body = "{\"label\":\"x\"}"),
    Route("GET /api/repos/{id}/tokens", "/api/repos/{r}/tokens", 403, 404),
    Route("DELETE /api/repos/{id}/tokens/{tid}", "/api/repos/{r}/tokens/1", 403, 404),
    Route("GET /api/plugins", "/api/plugins", 403),
    Route("GET /api/plugins/demo/last", "/api/plugins/demo/last", 403),
    Route("POST /api/plugins/demo/echo", "/api/plugins/demo/echo", 403, body = "x"),
    Route("GET /api/runs", "/api/runs", 200, has = "\"repoId\":1", hasNot = "\"repoId\":2"),
    Route("GET /api/agents", "/api/agents", 200, has = "\"repoId\":1", hasNot = "\"repoId\":2"),
)

private fun methodOf(pattern: String): String = if (pattern.startsWith("/")) "GET" else pattern.substring(0, pattern.indexOf(" "))

@Test
fun everyRegisteredRouteAnswersARepoTokenAsSpec07Says() = withTokenApi { env ->
    val a = env.api
    val registered = registeredPatterns(env.mux)
    val known = ROUTES.map { it.pattern }.toSet()
    assertEquals(listOf<String>(), registered.filter { !known.contains(it) }.sorted(), "routes without a row in ROUTES")
    assertEquals(listOf<String>(), known.filter { !registered.contains(it) }.sorted(), "rows of routes that are not registered")

    val root = a.userWithToken("root", true)
    val token = repoToken(a, root.first, env.r)
    for (route in ROUTES) {
        val method = methodOf(route.pattern)
        // the other repo first: it must not depend on what the own-repo call changes
        if (route.other != 0) {
            val path = route.path.replace("{r}", env.s.toString())
            val res = call(method, a.url + path, token, route.body)
            assertEquals(route.other, res.status, "other repo: " + method + " " + path + ": " + res.body)
        }
        val path = route.path.replace("{r}", env.r.toString())
        val res = call(method, a.url + path, token, route.body)
        assertEquals(route.own, res.status, method + " " + path + ": " + res.body)
        if (route.has != "") assertTrue(res.body.contains(route.has), method + " " + path + ": " + res.body)
        if (route.hasNot != "") assertFalse(res.body.contains(route.hasNot), method + " " + path + ": " + res.body)
    }
    // nothing of the denied calls happened
    assertEquals("https://example.com/alpha.git", a.repos.get(env.r)!!.url)
    assertEquals("value-of-1", a.data.get(env.r, "key"))
    assertEquals("global-value", a.data.get(null, "key"))
}

private fun send(a: ApiEnv, method: String, path: String, token: String, body: String? = null): HttpReply =
    call(method, a.url + path, token, body)

@Test
fun aRepoTokenIsLimitedByTheOwnersRoleOfNow() = withTokenApi { env ->
    val a = env.api
    val vera = a.userWithToken("vera", false)
    a.members.set(env.r, vera.first, ROLE_VIEWER)
    a.repos.update(a.repos.get(env.r)!!.copy(gitCredentialSecret = "GIT_TOKEN"))
    val token = repoToken(a, vera.first, env.r)
    val base = "/api/repos/" + env.r.toString()
    for (path in listOf(base, base + "/runs", base + "/runs/1", base + "/agents", base + "/data", base + "/triggers")) {
        assertEquals(200, send(a, "GET", path, token).status, path)
    }
    assertTrue(send(a, "GET", base, token).body.contains("\"role\":\"viewer\""))
    assertEquals(403, send(a, "POST", base + "/runs", token, "{}").status)
    assertEquals(403, send(a, "POST", base + "/runs/1/cancel", token).status)
    assertEquals(403, send(a, "POST", base + "/runs/1/rerun", token).status)

    a.members.set(env.r, vera.first, ROLE_MAINTAINER)
    val started = send(a, "POST", base + "/runs", token, "{}")
    assertEquals(201, started.status, started.body)
    assertTrue(started.body.contains("\"startedBy\":" + vera.first.toString()), started.body)
    val repo = send(a, "GET", base, token).body
    assertTrue(repo.contains("\"role\":\"maintainer\""), repo)
    assertFalse(repo.contains("GIT_TOKEN"), repo)
    // still not more than a repo token: the owner's maintainer role does not reach bindings
    assertEquals(403, send(a, "GET", base + "/secrets", token).status)

    a.members.remove(env.r, vera.first)
    for (path in listOf(base, base + "/runs", base + "/data")) assertEquals(404, send(a, "GET", path, token).status, path)
    assertEquals(404, send(a, "POST", base + "/runs", token, "{}").status)
    assertEquals(404, send(a, "POST", base + "/runs/1/cancel", token).status)
    assertEquals(404, send(a, "PATCH", base, token, "{}").status)
    for (path in listOf("/api/repos", "/api/runs", "/api/agents")) assertEquals("[]\n", send(a, "GET", path, token).body, path)
    assertEquals(200, send(a, "GET", "/api/me", token).status)

    a.members.set(env.r, vera.first, ROLE_MAINTAINER)
    a.users.setDisabled(vera.first, true)
    assertEquals(401, send(a, "GET", base, token).status)
    a.users.setDisabled(vera.first, false)
    val expired = repoToken(a, vera.first, env.r, now().unixMilli() - 1L)
    assertEquals(401, send(a, "GET", base, expired).status)
    assertEquals(200, send(a, "GET", base, token).status)
    TokenService(a.users, a.tokens).revoke(token)
    assertEquals(401, send(a, "GET", base, token).status)
}

private fun dialAs(a: ApiEnv, token: String): Conn {
    val header = Header()
    header.set("Authorization", "Bearer " + token)
    val opts = DialOptions()
    opts.httpHeader = header
    val (conn, _) = dial(background(), "ws://" + a.url.substring(7) + "/api/ws", opts)
    conn!!.setReadLimit(MAX_MESSAGE_BYTES.toLong())
    return conn
}

private fun next(conn: Conn): String {
    val (ctx, cancel) = background().withTimeout(5.seconds)
    try {
        val (_, data) = conn.read(ctx)
        return data.decodeToString()
    } finally {
        cancel()
    }
}

// Subscribes and returns the error frame, or "" when the subscription was accepted (the pong then comes first, after a snapshot).
private fun subscribe(conn: Conn, topic: String): String {
    conn.write(background(), MessageText, ("{\"type\":\"subscribe\",\"topic\":\"" + topic + "\"}").toByteArray())
    conn.write(background(), MessageText, "{\"type\":\"ping\"}".toByteArray())
    var error = ""
    while (true) {
        val frame = next(conn)
        if (frame.contains("\"type\":\"pong\"")) return error
        if (frame.contains("\"type\":\"error\"")) error = frame
    }
}

@Test
fun wsTopicsOfARepoToken() = withTokenApi { env ->
    val a = env.api
    val root = a.userWithToken("root", true)
    val ws = dialAs(a, repoToken(a, root.first, env.r))
    next(ws) // hello
    val own = env.r.toString()
    for (topic in listOf("repo:" + own, "run:1", "run:1:log:build", "agentbuild:1")) assertEquals("", subscribe(ws, topic), topic)
    for (topic in listOf("repo:" + env.s.toString(), "run:2", "run:2:log:build", "agentbuild:2", "run:99")) {
        val e = subscribe(ws, topic)
        assertTrue(e.contains("\"code\":404"), topic + ": " + e)
    }
    for (topic in listOf("repos", "secrets")) {
        val e = subscribe(ws, topic)
        assertTrue(e.contains("\"code\":403"), topic + ": " + e)
    }
    ws.close(StatusNormalClosure, "")
}

private fun tokenOf(json: String): String {
    val i = json.indexOf("\"token\":\"") + 9
    return json.substring(i, json.indexOf("\"", i))
}

private fun databaseBytes(a: ApiEnv): String {
    var bytes = readFile(a.dir + "/genki.db").decodeToString()
    try {
        bytes += readFile(a.dir + "/genki.db-wal").decodeToString() // WAL mode: recent rows may only be there
    } catch (e: Exception) {
        // no wal file
    }
    return bytes
}

@Test
fun theTokenIsShownOnceAndCreateAndRevokeAreAudited() = withTokenApi { env ->
    val a = env.api
    val mo = a.userWithToken("mo", false)
    a.members.set(env.r, mo.first, ROLE_MAINTAINER)
    val base = "/api/repos/" + env.r.toString() + "/tokens"

    val created = send(a, "POST", base, mo.second, "{\"label\":\"pipeline\"}")
    assertEquals(201, created.status, created.body)
    val token = tokenOf(created.body)
    assertTrue(token.startsWith("gk_"), created.body)
    assertTrue(created.body.contains("\"label\":\"pipeline\"") && created.body.contains("\"user\":\"mo\""), created.body)
    assertTrue(created.body.contains("\"repoId\":" + env.r.toString()) && created.body.contains("\"lastUsedAt\":null"), created.body)
    assertEquals(200, send(a, "GET", "/api/repos/" + env.r.toString(), token).status)

    val list = send(a, "GET", base, mo.second)
    assertEquals(200, list.status)
    assertTrue(list.body.contains("\"label\":\"pipeline\""), list.body)
    assertFalse(list.body.contains(token) || list.body.contains(sha256Hex(token)) || list.body.contains("\"token\""), list.body)

    assertEquals(204, send(a, "DELETE", base + "/" + idOf(created.body), mo.second).status)
    assertEquals(401, send(a, "GET", "/api/me", token).status)
    assertEquals("[]\n", send(a, "GET", base, mo.second).body)

    val rows = a.audit.list(10L, null)
    assertEquals(listOf("token.revoke", "token.create"), rows.map { it.action })
    for (row in rows) {
        assertEquals("user:mo", row.actor)
        assertEquals(env.r, row.repoId)
        assertFalse((row.actor + row.action + row.secretName + row.outcome).contains(token))
    }
    val bytes = databaseBytes(a)
    assertTrue(bytes.contains(sha256Hex(token)), "sanity: the scan reads the database")
    assertFalse(bytes.contains(token), "plaintext token in the db")
}

@Test
fun labelExpiryAndRevokeAreValidated() = withTokenApi { env ->
    val a = env.api
    val root = a.userWithToken("root", true)
    val base = "/api/repos/" + env.r.toString() + "/tokens"
    fun create(body: String): HttpReply = send(a, "POST", base, root.second, body)

    var long = ""
    for (i in 1..64) long += "ä"
    assertEquals(201, create("{\"label\":\"" + long + "\"}").status)
    for (bad in listOf("{}", "{\"label\":\"\"}", "{\"label\":\"" + long + "x\"}", "{\"label\":\"a\\nb\"}", "{\"label\":\"a\\u007f\"}", "not json")) {
        assertEquals(400, create(bad).status, bad)
    }
    for (days in listOf("-1", "3651", "1.5", "\"7\"")) {
        assertEquals(400, create("{\"label\":\"l\",\"expiresInDays\":" + days + "}").status, days)
    }
    // absent = 90 days, 0 = never, 1 and 3650 are the bounds
    for ((body, days) in listOf("" to 90L, ",\"expiresInDays\":0" to 0L, ",\"expiresInDays\":1" to 1L, ",\"expiresInDays\":3650" to 3650L)) {
        val res = create("{\"label\":\"d" + days.toString() + "\"" + body + "}")
        assertEquals(201, res.status, res.body)
        val row = a.tokens.byHash(sha256Hex(tokenOf(res.body)))!!
        val exp = row.expiresAt
        if (days == 0L) {
            assertNull(exp)
            assertTrue(res.body.contains("\"expiresAt\":null"), res.body)
        } else {
            assertEquals(row.createdAt!! + days * 86400000L, exp)
        }
    }

    val other = idOf(send(a, "POST", "/api/repos/" + env.s.toString() + "/tokens", root.second, "{\"label\":\"s\"}").body)
    val login = a.tokens.listForUser(root.first)[0]
    assertNull(login.repoId)
    assertEquals(404, send(a, "DELETE", base + "/" + other.toString(), root.second).status)
    assertEquals(404, send(a, "DELETE", base + "/" + login.id.toString(), root.second).status)
    assertEquals(404, send(a, "DELETE", base + "/9999", root.second).status)
    assertEquals(404, send(a, "DELETE", base + "/abc", root.second).status)
    assertEquals(200, send(a, "GET", "/api/me", root.second).status, "the login token is untouched")
    assertTrue(send(a, "GET", "/api/me", root.second).body.contains("\"repoId\":null"))

    // an expired token is listed and can be revoked, once
    val old = a.tokens.create(root.first, "h", "old", 1L, env.r, 1L)
    val list = send(a, "GET", base + "?limit=1", root.second).body
    assertTrue(list.contains("\"label\":\"old\""), list)
    assertFalse(list.contains("d3650"), list)
    assertTrue(send(a, "GET", base + "?limit=1&before=" + old.id.toString(), root.second).body.contains("d3650"))
    assertEquals(204, send(a, "DELETE", base + "/" + old.id.toString(), root.second).status)
    assertEquals(404, send(a, "DELETE", base + "/" + old.id.toString(), root.second).status)
}

@Test
fun deletingARepoDeletesItsTokens() = withTokenApi { env ->
    val a = env.api
    val root = a.userWithToken("root", true)
    val token = repoToken(a, root.first, env.r)
    val kept = repoToken(a, root.first, env.s)
    assertEquals(204, send(a, "DELETE", "/api/repos/" + env.r.toString(), root.second).status)
    assertNull(a.tokens.byHash(sha256Hex(token)))
    assertEquals(401, send(a, "GET", "/api/me", token).status)
    assertNotNull(a.tokens.byHash(sha256Hex(kept)))
    assertEquals(2, a.tokens.listForUser(root.first).size)
}

@Test
fun loginTokensOfAVersion5DatabaseKeepWorking() {
    val dir = mkdirTemp("", "genki-v5-")
    try {
        val path = dir + "/genki.db"
        val token = newToken()
        val db = open("sqlite", "file:" + path)
        db.exec("CREATE TABLE schema_version (version INTEGER PRIMARY KEY)")
        val names = migrationFiles.readDir("migrations").map { it.name() }.sorted().filter { it < "006" }
        assertEquals(5, names.size)
        var version = 0
        for (name in names) {
            version++
            db.exec(migrationFiles.readText("migrations/" + name))
            db.exec("INSERT INTO schema_version (version) VALUES (?)", version)
        }
        db.exec("INSERT INTO user (username, password_hash, is_admin, disabled, created_at) VALUES ('old', 'x', 1, 0, 0)")
        db.exec("INSERT INTO api_token (user_id, token_sha256, label) VALUES (1, ?, 'laptop')", sha256Hex(token))
        db.close()

        val store = openStore(path)
        try {
            assertEquals(1, store.migrationsApplied)
            val auth = TokenService(UserRepo(store), TokenRepo(store)).authenticate(token)!!
            assertEquals("old", auth.user.username)
            assertNull(auth.repoId)
            val row = TokenRepo(store).byHash(sha256Hex(token))!!
            assertNull(row.createdAt)
            assertTrue(Principal(auth.user.id, auth.user.username, auth.user.isAdmin, auth.repoId).isAdmin)
        } finally {
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}
