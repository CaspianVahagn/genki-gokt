package genki.sentinel.api

import genki.sentinel.agents.AgentRegistry
import genki.sentinel.runs.AgentBuildService
import genki.sentinel.auth.ALLOW
import genki.sentinel.auth.Authz
import genki.sentinel.auth.Principal
import genki.sentinel.auth.TokenService
import genki.sentinel.auth.parseId
import genki.sentinel.plugins.PluginRoutes
import genki.sentinel.plugins.PluginStatus
import genki.sentinel.store.RunRepo
import genki.sentinel.runs.LogBatch
import genki.sentinel.runs.LogLine
import genki.sentinel.runs.RunService
import genki.sentinel.runs.TriggerService
import genki.sentinel.store.TriggerRepo
import genki.sentinel.vault.Vault
import genki.sentinel.store.AuditRepo
import genki.sentinel.store.DataRepo
import genki.sentinel.store.MemberRepo
import genki.sentinel.store.RepoRepo
import genki.sentinel.store.SecretRepo
import genki.sentinel.store.UserRepo
import go.github.com.coder.websocket.*
import go.net.http.Request
import go.net.http.ResponseWriter
import go.net.http.ServeMux
import gokotlin.GoTags
import go.context.background
import gokotlin.concurrent.seconds
import gokotlin.concurrent.withTimeout
import gokotlin.http.*
import gokotlin.json.decodeJson

// HTTP API skeleton. Spec: docs/spec/08-api-realtime.md (Resources, Constraints), docs/spec/07-users-auth.md (Request authorization).
const val SERVER_VERSION = "dev"
const val MAX_MESSAGE_BYTES = 1 shl 20
const val CLOSE_LAGGING = 4008

// The services behind the REST routes (library wiring: Sentinel.kt). Without them (null) only /health, /ws and the 404 fallback exist.
class ApiServices(
    val tokens: TokenService,
    val users: UserRepo,
    val repos: RepoRepo,
    val members: MemberRepo,
    val authz: Authz,
    val agents: AgentRegistry,
    val runs: RunService? = null,
    val vault: Vault? = null,
    val secrets: SecretRepo? = null,
    val data: DataRepo? = null,
    val audit: AuditRepo? = null,
    val triggers: TriggerRepo? = null,
    val triggerService: TriggerService? = null,
    // The routes the installed plugins registered (spec 10), mounted under /api/plugins/<name>/.
    val pluginRoutes: List<PluginRoutes> = listOf(),
    // The run table for the latest run of each repo (GET /repos); null (tests): no latestRun.
    val runRepo: RunRepo? = null,
    // The installed plugins and their state, for GET /api/plugins (admin). Called on every request (the state changes while booting).
    val pluginStatus: () -> List<PluginStatus> = { listOf() },
    // POST /repos/:id/agents/build (P9-02).
    val agentBuilds: AgentBuildService? = null,
)

// Injected policy. All of it is called from HTTP and WebSocket goroutines: it must not throw.
// authenticate: Bearer token -> principal, or null (401).
// authorize: may the principal subscribe to the topic: authz.ALLOW (200), FORBIDDEN (403) or NOT_FOUND (404), sent as the error frame code.
// setupRequired: no user exists yet; every route but /health then answers 503 (spec 07 Bootstrap).
class ApiDeps(
    val authenticate: (token: String) -> Principal?,
    val authorize: (principal: Principal, topic: String) -> Int,
    val setupRequired: () -> Boolean = { false },
    val services: ApiServices? = null,
    val vaultState: () -> String = { "unknown" },
)

@GoTags("json")
data class ErrorDetail(val code: String = "", val message: String = "")

@GoTags("json")
data class ErrorBody(val error: ErrorDetail = ErrorDetail())

// vault: ApiDeps.vaultState ("unlocked" once the Sentinel has booted the vault; "unknown" without one). db is fixed.
@GoTags("json")
data class Health(val ok: Boolean = true, val vault: String = "unknown", val db: String = "ok")

// Listens on addr and serves the API until the process stops (or the listener fails: the Go error is thrown).
fun serve(addr: String, deps: ApiDeps, hub: Hub = Hub()) {
    val mux = apiMux(deps, hub)
    listenAndServe(addr) {
        handler = mux
    }
}

// The API mux: /api/health (open), /api/ws (Bearer, then WebSocket upgrade), any other /api/ path (Bearer, then 404 JSON).
fun apiMux(deps: ApiDeps, hub: Hub): ServeMux = newServeMux {
    get("/api/health") { w, _ ->
        guarded(w) { w.json(Health(vault = deps.vaultState())) }
    }
    get("/api/ws") { w, r ->
        guarded(w) { serveWs(w, r, deps, hub) }
    }
    val svc = deps.services
    if (svc != null) {
        authRoutes(deps, svc)
        usersRoutes(deps, svc)
        reposRoutes(deps, svc, hub)
        agentsRoutes(deps, svc, hub)
        runsRoutes(deps, svc)
        secretsRoutes(deps, svc)
        dataRoutes(deps, svc)
        triggersRoutes(deps, svc)
        tokensRoutes(deps, svc)
        pluginRoutes(deps, svc)
        overviewRoutes(deps, svc)
    }
    any("/api/") { w, r ->
        guarded(w) {
            if (requireUser(w, r, deps) != null) writeError(w, 404, "not_found", "no such route")
        }
    }
}

fun writeError(w: ResponseWriter, status: Int, code: String, message: String) {
    w.json(ErrorBody(ErrorDetail(code, message)), status)
}

// A Go-called handler must not let a Kotlin exception escape (CLAUDE.md): answer 500 instead.
fun guarded(w: ResponseWriter, block: () -> Unit) {
    try {
        block()
    } catch (e: Exception) {
        writeError(w, 500, "internal", "internal error")
    }
}

// 503 while no user exists. Returns true when the response has been written.
fun setupGate(w: ResponseWriter, deps: ApiDeps): Boolean {
    if (!deps.setupRequired()) return false
    writeError(w, 503, "setup_required", "setup required: create the first admin with `genki sentinel admin create`")
    return true
}

// The principal of an authenticated request, or null after having answered 503 (setup) or 401.
fun requireUser(w: ResponseWriter, r: Request, deps: ApiDeps): Principal? {
    if (setupGate(w, deps)) return null
    val p = authenticate(r, deps)
    if (p == null) writeError(w, 401, "unauthorized", "missing or invalid token")
    return p
}

// Authorization: Bearer gk_... -> principal, or null. Missing header, wrong scheme, empty token or unknown token all give null.
fun authenticate(r: Request, deps: ApiDeps): Principal? {
    val h = r.header.get("Authorization")
    if (!h.startsWith("Bearer ")) return null
    val token = h.substring(7)
    if (token == "") return null
    return deps.authenticate(token)
}

// Upgrades the connection and runs the session: hello, then the reader loop until the connection ends.
fun serveWs(w: ResponseWriter, r: Request, deps: ApiDeps, hub: Hub) {
    val p = requireUser(w, r, deps) ?: return
    val conn: Conn
    try {
        conn = accept(w, r, null)
    } catch (e: Exception) {
        return // Accept has already answered the failed handshake
    }
    conn.setReadLimit(MAX_MESSAGE_BYTES.toLong())
    val c = WsClient(p, conn)
    hub.register(c)
    reply(c, encodeFrame(HelloFrame(user = p.username, serverVersion = SERVER_VERSION)))
    go { runWriter(c) }
    runReader(c, deps, hub)
    hub.unregister(c)
    c.stop.close()
    try {
        conn.close(StatusNormalClosure, "")
    } catch (e: Exception) {
        // already closed by the peer or by the writer
    }
}

// The only goroutine that writes to the connection. Exits on a write error, on a drop (closes with 4008) or when the reader stops.
fun runWriter(c: WsClient) {
    var alive = true
    while (alive) {
        select {
            onReceive(c.send) { msg ->
                val (ctx, cancel) = background().withTimeout(10.seconds)
                try {
                    c.conn.write(ctx, MessageText, msg.toByteArray())
                } catch (e: Exception) {
                    alive = false
                } finally {
                    cancel()
                }
            }
            onReceive(c.dropped) { _ ->
                try {
                    c.conn.close(StatusCode(CLOSE_LAGGING), "lagging")
                } catch (e: Exception) {
                    // the peer is gone
                }
                alive = false
            }
            onReceive(c.stop) { _ -> alive = false }
        }
    }
    c.done.close()
}

// Reads client frames until the connection fails. Each frame is handled in its own try: a bad frame gets an error reply, not a dead session.
fun runReader(c: WsClient, deps: ApiDeps, hub: Hub) {
    while (true) {
        val (_, data) = try {
            c.conn.read(background()) // GoError (closed, too big, ...) is thrown: the session ends
        } catch (e: Exception) {
            return
        }
        try {
            handleFrame(c, data, deps, hub)
        } catch (e: Exception) {
            reply(c, encodeFrame(ErrorFrame(code = 500)))
        }
    }
}

fun handleFrame(c: WsClient, data: ByteArray, deps: ApiDeps, hub: Hub) {
    val f = ClientFrame()
    try {
        data.decodeJson(f)
    } catch (e: Exception) {
        reply(c, encodeFrame(ErrorFrame(code = 400)))
        return
    }
    when (f.type) {
        "ping" -> reply(c, encodeFrame(PongFrame()))
        "subscribe" -> {
            if (f.topic == "") {
                reply(c, encodeFrame(ErrorFrame(topic = f.topic, code = 400)))
            } else {
                val verdict = deps.authorize(c.principal, f.topic)
                if (verdict == ALLOW) {
                    subscribeTopic(c, f, deps, hub)
                } else {
                    reply(c, encodeFrame(ErrorFrame(topic = f.topic, code = verdict)))
                }
            }
        }
        "unsubscribe" -> hub.unsubscribe(c, f.topic)
        else -> reply(c, encodeFrame(ErrorFrame(topic = f.topic, code = 400)))
    }
}

// Queues a frame for the writer. Waits for room, but gives up when the client is dropped or its writer has exited.
fun reply(c: WsClient, frame: String) {
    select {
        onSend(c.send, frame) {}
        onReceive(c.done) { _ -> }
        onReceive(c.dropped) { _ -> }
    }
}

const val BACKFILL_CHUNK = 500

// Registers the subscription. run:<id> is answered with a snapshot; run:<id>:log:<stage> with fromLine is backfilled from the log file
// (spec 08 "WebSocket session"): the hub holds the live batches while the file is read, then trims them to what the backfill did not send.
fun subscribeTopic(c: WsClient, f: ClientFrame, deps: ApiDeps, hub: Hub) {
    val runs = deps.services?.runs
    val topic = f.topic
    val parts = topic.split(":")
    val runId = if (runs != null && parts.size >= 2 && parts[0] == "run") parseId(parts[1]) else null
    if (runs == null || runId == null) {
        hub.subscribe(c, topic)
        return
    }
    if (parts.size == 2) {
        hub.subscribe(c, topic)
        val snap = runs.snapshot(runId)
        if (snap != null) reply(c, eventFrame(topic, "snapshot", encodeFrame(snap)))
    } else if (f.fromLine >= 0) {
        val stage = topic.substring("run:".length + parts[1].length + ":log:".length)
        hub.subscribeHolding(c, topic)
        var last = f.fromLine
        try {
            val lines = runs.backfill(runId, stage, f.fromLine)
            var i = 0
            while (i < lines.size) {
                val end = if (i + BACKFILL_CHUNK < lines.size) i + BACKFILL_CHUNK else lines.size
                val chunk = lines.subList(i, end)
                reply(c, eventFrame(topic, "log.batch", encodeFrame(LogBatch(runId, stage, chunk))))
                last = chunk[chunk.size - 1].n
                i = end
            }
        } finally {
            hub.release(c, topic, last)
        }
    } else {
        hub.subscribe(c, topic)
    }
}
