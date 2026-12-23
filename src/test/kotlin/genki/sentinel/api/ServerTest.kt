package genki.sentinel.api

import genki.sentinel.auth.ALLOW
import genki.sentinel.auth.FORBIDDEN
import genki.sentinel.auth.Principal
import go.github.com.coder.websocket.*
import go.net.http.Client
import go.net.http.Header
import go.net.http.httptest.*
import go.net.http.newRequest
import go.io.readAll
import go.context.background
import gokotlin.concurrent.seconds
import gokotlin.concurrent.withTimeout
import kotlin.test.*

private const val TOKEN = "gk_test_token"

private fun testDeps(): ApiDeps = ApiDeps(
    authenticate = { t -> if (t == TOKEN) Principal(1, "alice", false) else null },
    authorize = { _, topic -> if (topic != "secret:1") ALLOW else FORBIDDEN },
)

private class HttpResult(val status: Int, val body: String)

// Plain request. token == null sends no Authorization header.
private fun httpGet(url: String, token: String?): HttpResult {
    val req = newRequest("GET", url, null)
    if (token != null) req.header.set("Authorization", "Bearer " + token)
    val resp = Client().`do`(req)
    val body = readAll(resp.body).decodeToString()
    return HttpResult(resp.statusCode, body)
}

private fun dialWs(url: String, token: String): Conn {
    val header = Header() // make(http.Header)
    header.set("Authorization", "Bearer " + token)
    val opts = DialOptions()
    opts.httpHeader = header
    val (conn, _) = dial(background(), url, opts)
    conn!!.setReadLimit(MAX_MESSAGE_BYTES.toLong()) // the dial default is 32 KiB; the slow test publishes 64 KiB frames
    return conn
}

// One text frame, or a thrown GoError after 5 seconds (no test hangs on a missing frame).
private fun readText(conn: Conn): String {
    val (ctx, cancel) = background().withTimeout(5.seconds)
    try {
        val (_, data) = conn.read(ctx)
        return data.decodeToString()
    } finally {
        cancel()
    }
}

private fun sendText(conn: Conn, text: String) {
    conn.write(background(), MessageText, text.toByteArray())
}

private fun wsUrl(srv: Server): String = "ws://" + srv.url.substring(7) + "/api/ws"

@Test
fun healthIsOpenWithoutToken() {
    val srv = newServer(apiMux(testDeps(), Hub()))
    try {
        val r = httpGet(srv.url + "/api/health", null)
        assertEquals(200, r.status)
        assertTrue(r.body.contains("\"ok\":true"), r.body)
        assertTrue(r.body.contains("\"db\":\"ok\""), r.body)
    } finally {
        srv.close()
    }
}

@Test
fun apiWithoutTokenIs401WithErrorJson() {
    val srv = newServer(apiMux(testDeps(), Hub()))
    try {
        val r = httpGet(srv.url + "/api/x", null)
        assertEquals(401, r.status)
        assertTrue(r.body.contains("\"error\":{\"code\":\"unauthorized\""), r.body)
    } finally {
        srv.close()
    }
}

@Test
fun apiWithInvalidTokenIs401() {
    val srv = newServer(apiMux(testDeps(), Hub()))
    try {
        assertEquals(401, httpGet(srv.url + "/api/x", "gk_wrong").status)
    } finally {
        srv.close()
    }
}

@Test
fun apiWithTokenUnknownRouteIs404() {
    val srv = newServer(apiMux(testDeps(), Hub()))
    try {
        val r = httpGet(srv.url + "/api/x", TOKEN)
        assertEquals(404, r.status)
        assertTrue(r.body.contains("\"error\""), r.body)
    } finally {
        srv.close()
    }
}

@Test
fun wsWithoutTokenIsHttp401() {
    val srv = newServer(apiMux(testDeps(), Hub()))
    try {
        assertEquals(401, httpGet(srv.url + "/api/ws", null).status)
    } finally {
        srv.close()
    }
}

@Test
fun wsConnectWithTokenGetsHello() {
    val srv = newServer(apiMux(testDeps(), Hub()))
    try {
        val conn = dialWs(wsUrl(srv), TOKEN)
        val hello = readText(conn)
        assertTrue(hello.contains("\"type\":\"hello\""), hello)
        assertTrue(hello.contains("\"user\":\"alice\""), hello)
        conn.close(StatusNormalClosure, "")
    } finally {
        srv.close()
    }
}

@Test
fun wsPingGetsPong() {
    val srv = newServer(apiMux(testDeps(), Hub()))
    try {
        val conn = dialWs(wsUrl(srv), TOKEN)
        readText(conn) // hello
        sendText(conn, "{\"type\":\"ping\"}")
        assertTrue(readText(conn).contains("\"type\":\"pong\""))
        conn.close(StatusNormalClosure, "")
    } finally {
        srv.close()
    }
}

@Test
fun wsSubscribedClientGetsOnlyItsTopic() {
    val hub = Hub()
    val srv = newServer(apiMux(testDeps(), hub))
    try {
        val conn = dialWs(wsUrl(srv), TOKEN)
        readText(conn) // hello
        sendText(conn, "{\"type\":\"subscribe\",\"topic\":\"run:1\"}")
        sendText(conn, "{\"type\":\"ping\"}")
        assertTrue(readText(conn).contains("pong")) // subscribe is processed before the pong
        hub.publish("run:2", "log", "{\"n\":2}")
        hub.publish("run:1", "log", "{\"n\":1}")
        val got = readText(conn)
        assertTrue(got.contains("\"topic\":\"run:1\""), got)
        assertTrue(got.contains("\"payload\":{\"n\":1}"), got)
        conn.close(StatusNormalClosure, "")
    } finally {
        srv.close()
    }
}

@Test
fun wsDeniedTopicGets403() {
    val srv = newServer(apiMux(testDeps(), Hub()))
    try {
        val conn = dialWs(wsUrl(srv), TOKEN)
        readText(conn) // hello
        sendText(conn, "{\"type\":\"subscribe\",\"topic\":\"secret:1\"}")
        val err = readText(conn)
        assertTrue(err.contains("\"type\":\"error\""), err)
        assertTrue(err.contains("\"code\":403"), err)
        assertTrue(err.contains("secret:1"), err)
        conn.close(StatusNormalClosure, "")
    } finally {
        srv.close()
    }
}

@Test
fun wsSlowClientIsDroppedWhileFastClientKeepsReceiving() {
    val hub = Hub()
    val srv = newServer(apiMux(testDeps(), hub))
    try {
        val slow = dialWs(wsUrl(srv), TOKEN)
        val fast = dialWs(wsUrl(srv), TOKEN)
        readText(slow) // hello
        readText(fast) // hello
        sendText(slow, "{\"type\":\"subscribe\",\"topic\":\"run:1\"}")
        sendText(slow, "{\"type\":\"ping\"}")
        assertTrue(readText(slow).contains("pong"))
        sendText(fast, "{\"type\":\"subscribe\",\"topic\":\"run:1\"}")
        sendText(fast, "{\"type\":\"ping\"}")
        assertTrue(readText(fast).contains("pong"))
        // From here slow never reads. Each publish is read by fast before the next one, so fast never lags.
        // 64 KiB payloads fill the socket buffers of slow, so its writer blocks and its 256-frame buffer overflows.
        val payload = "\"" + "x".repeat(64 * 1024) + "\""
        for (i in 0 until 600) {
            hub.publish("run:1", "log", payload)
            assertTrue(readText(fast).contains("run:1"), "fast client missed frame " + i)
        }
        // slow: drain what it got; the connection must end with the lagging close (4008) once the buffered frames are gone.
        var status = -1
        try {
            while (true) readText(slow)
        } catch (e: GoError) {
            status = closeStatus(e).toInt()
        }
        assertEquals(4008, status)
        fast.close(StatusNormalClosure, "")
    } finally {
        srv.close()
    }
}
