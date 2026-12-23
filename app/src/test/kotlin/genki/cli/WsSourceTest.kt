package genki.cli

import genki.protocol.Hello
import genki.protocol.Log
import genki.protocol.Message
import genki.protocol.Request
import genki.protocol.Response
import genki.protocol.RunEnd
import genki.protocol.RunMeta
import genki.protocol.StageEnd
import genki.protocol.StageStart
import genki.sentinel.api.ClientFrame
import genki.sentinel.api.RepoDto
import genki.sentinel.runs.RunDto
import go.context.background
import go.encoding.json.unmarshal
import go.github.com.coder.websocket.Conn
import go.github.com.coder.websocket.MessageText
import go.github.com.coder.websocket.StatusCode
import go.github.com.coder.websocket.accept
import go.net.http.httptest.newServer
import go.net.http.newServeMux
import gokotlin.concurrent.*
import gokotlin.http.get
import kotlin.test.*

// The WebSocket source (P3-06): frames -> RunView messages, and the reconnect with fromLine after close 4008. Spec: docs/spec/08-api-realtime.md.

fun snap(runStatus: String, stageStatus: String, lines: Int): ByteArray = snapshotFrame(runStatus, stageStatus, lines).toByteArray()

@Test
fun snapshotBecomesHelloAndStageMessagesAndRepeatedStatusDoesNotRestartTheStage() {
    val tr = RunTranslator(12, "demo #2")
    val first = tr.frame(snap("Running", "Running", 0))
    assertEquals(4, first.messages.size + first.subscribe.size)
    // the run's own state first (spec 09 header), then the graph and the stage
    val meta = first.messages[0]
    assertTrue(meta is RunMeta && meta.status == "Running", meta.toString())
    val hello = first.messages[1]
    assertTrue(hello is Hello && hello.pipeline == "demo #2" && hello.graph.children[0].name == "build")
    assertTrue(first.messages[2] is StageStart)
    assertEquals("run:12:log:build", first.subscribe[0].topic)
    assertEquals(0L, first.subscribe[0].fromLine)
    // a line-count update of the running stage: no second StageStart (it would restart the stage's clock)
    val again = tr.frame(stageFrame("Running", 5).toByteArray())
    assertEquals(0, again.messages.size)
    val done = tr.frame(stageFrame("Succeeded", 5).toByteArray())
    assertTrue(done.messages[0] is StageEnd)
}

@Test
fun theEndOfAFinishedRunWaitsForItsLogLines() {
    val tr = RunTranslator(12, "demo #2")
    // opened after the run: the snapshot says Succeeded and 3 lines; the end is held back until the backfill has delivered them
    val s = tr.frame(snap("Succeeded", "Succeeded", 3))
    assertTrue(s.messages.none { it is RunEnd })
    assertTrue(s.armEnd, "the source arms the grace timer")
    val b1 = tr.frame(logFrame("build", 1, 2).toByteArray())
    assertEquals(2, b1.messages.size)
    assertTrue(b1.messages.none { it is RunEnd })
    // a line the live stream repeats is dropped
    val b2 = tr.frame(logFrame("build", 2, 3).toByteArray())
    assertEquals(2, b2.messages.size)
    assertTrue(b2.messages[0] is Log && (b2.messages[0] as Log).line == "line-3")
    assertTrue(b2.messages[1] is RunEnd, "the end follows the last line")
    assertTrue(tr.ended)
}

@Test
fun theGraceTimerEndsARunWhoseLinesNeverCome() {
    val tr = RunTranslator(12, "demo #2")
    tr.frame(snap("Failed", "Failed", 9))
    assertFalse(tr.ended)
    val step = tr.forceEnd()
    assertEquals("failed", (step.messages[0] as RunEnd).status)
    assertTrue(tr.ended)
}

@Test
fun aRefusedSubscriptionShowsAnErrorLineAndEndsTheRun() {
    val tr = RunTranslator(12, "x")
    val step = tr.frame("{\"type\":\"error\",\"topic\":\"run:12\",\"code\":404}".toByteArray())
    assertTrue(step.messages[0] is Log && (step.messages[0] as Log).line.contains("404"))
    assertTrue(step.messages[1] is RunEnd)
}

@Test
fun runEndStatusMapsTheApiStatuses() {
    assertEquals("", runEndStatus("Running"))
    assertEquals("", runEndStatus("Queued"))
    assertEquals("succeeded", runEndStatus("Succeeded"))
    assertEquals("cancelled", runEndStatus("Cancelled"))
    assertEquals("failed", runEndStatus("Errored"))
    assertEquals("failed", runEndStatus("TimedOut"))
    assertEquals("ws://h:1/api/ws", wsUrl("http://h:1"))
    assertEquals("wss://h/api/ws", wsUrl("https://h"))
}

// A server that drops the first connection with 4008 (lagging) after two lines and records the fromLine of the second connection's log subscribe.
class DropServer {
    val fromLines = Chan<Long>(8)
    val bearer = Chan<String>(8)
    // a counter behind a channel: the handler goroutines of the server share it (race detector)
    val counter = Chan<Int>(1)
}

fun readSubscribe(conn: Conn): ClientFrame {
    val (_, data) = conn.read(background())
    val f = ClientFrame()
    unmarshal(data, f)
    return f
}

fun wsWrite(conn: Conn, s: String) {
    conn.write(background(), MessageText, s.toByteArray())
}

@Test
fun feedReconnectsAfter4008WithFromLineAndEndsTheRun() {
    val ds = DropServer()
    ds.counter.send(0)
    val mux = newServeMux()
    mux.get("/api/ws") { w, r ->
        val n = ds.counter.receive() + 1
        ds.counter.send(n)
        ds.bearer.send(r.header.get("Authorization"))
        val conn = accept(w, r, null)
        wsWrite(conn, "{\"type\":\"hello\",\"user\":\"alice\",\"serverVersion\":\"t\"}")
        val sub = readSubscribe(conn)
        assertEquals("run:12", sub.topic)
        wsWrite(conn, snapshotFrame("Running", "Running", 3))
        val log = readSubscribe(conn)
        assertEquals("run:12:log:build", log.topic)
        ds.fromLines.send(log.fromLine)
        if (n == 1) {
            wsWrite(conn, logFrame("build", 1, 2))
            try {
                conn.close(StatusCode(4008), "lagging")
            } catch (e: Exception) {
                // the client may have gone first: the close handshake then fails
            }
        } else {
            wsWrite(conn, logFrame("build", 3, 3))
            wsWrite(conn, stageFrame("Succeeded", 3))
            wsWrite(conn, finishedFrame("Succeeded"))
            // wait for the client to close
            try {
                conn.read(background())
            } catch (e: Exception) {
                // closed
            }
        }
    }
    val srv = newServer(mux)
    try {
        val feed = openWsFeed(srv.url, "tok_test", RepoDto(id = 1, name = "demo"), RunDto(id = 12, number = 2))
        val got = mutableListOf<Message>()
        var ended = false
        while (!ended) {
            val m = feed.events.receive()
            got.add(m)
            if (m is RunEnd) ended = true
        }
        feed.stop()
        // the first connection started from line 0, the second asked for what it already had
        assertEquals(0L, ds.fromLines.receive())
        assertEquals(2L, ds.fromLines.receive())
        assertEquals("Bearer tok_test", ds.bearer.receive())
        val lines = got.filter { it is Log }.map { (it as Log).line }
        assertEquals(listOf("line-1", "line-2", "line-3"), lines)
        assertEquals("succeeded", (got.last() as RunEnd).status)
    } finally {
        srv.close()
    }
}

// ---- input requests (P4-04): input.requested / input.answered / run.updated become the protocol Request and Response of the RunView

@Test
fun inputFramesBecomeRequestAndResponseAndRunUpdatedClosesAMissedOne() {
    val tr = RunTranslator(12, "demo #2")
    tr.frame(snap("Running", "Running", 0))
    val open = tr.frame(inputRequestedFrame(5, "build", "deploy?").toByteArray())
    assertEquals(1, open.messages.size)
    val req = open.messages[0]
    assertTrue(req is Request && req.id == 5L && req.kind == "input" && req.name == "deploy?" && req.args["stage"] == "build", req.toString())
    // the same request again (the snapshot after a reconnect) is not a second prompt
    assertEquals(0, tr.frame(inputRequestedFrame(5, "build", "deploy?").toByteArray()).messages.size)
    // a run.updated that is still WaitingInput keeps it (only the new status reaches the header)
    val waiting = tr.frame(runUpdatedFrame("WaitingInput").toByteArray()).messages
    assertTrue(waiting.size == 1 && waiting[0] is RunMeta && (waiting[0] as RunMeta).status == "WaitingInput")
    val closed = tr.frame(inputAnsweredFrame(5, "build", "approved").toByteArray())
    assertEquals(1, closed.messages.size)
    val resp = closed.messages[0]
    assertTrue(resp is Response && resp.id == 5L && resp.ok, resp.toString())
    // an answer for a request that is not open says nothing
    assertEquals(0, tr.frame(inputAnsweredFrame(5, "build", "approved").toByteArray()).messages.size)

    // input.answered missed (lagging client): the next run.updated out of WaitingInput closes the bar
    tr.frame(inputRequestedFrame(6, "build", "again?").toByteArray())
    val upd = tr.frame(runUpdatedFrame("Running").toByteArray())
    assertEquals(2, upd.messages.size)
    assertTrue(upd.messages[0] is RunMeta && (upd.messages[0] as RunMeta).status == "Running")
    assertTrue(upd.messages[1] is Response && (upd.messages[1] as Response).id == 6L)
}

@Test
fun theSnapshotListsTheOpenRequestsAndClosesTheOnesItDoesNotHave() {
    val tr = RunTranslator(12, "demo #2")
    val withInput = "{\"topic\":\"run:12\",\"type\":\"snapshot\",\"payload\":{\"run\":{\"id\":12,\"status\":\"WaitingInput\"}," +
        "\"stages\":[{\"name\":\"build\",\"parentPath\":\"sequence\",\"ord\":0,\"status\":\"WaitingInput\",\"lineCount\":0,\"startedAt\":1000}]," +
        "\"graph\":{\"name\":\"sequence\",\"children\":[{\"name\":\"build\"}]}," +
        "\"inputs\":[{\"id\":9,\"runId\":12,\"stage\":\"build\",\"prompt\":\"deploy?\",\"status\":\"open\"}]}}"
    val first = tr.frame(withInput.toByteArray())
    assertTrue(first.messages.any { it is Request && it.id == 9L })
    // a snapshot after the reconnect, the request answered meanwhile
    tr.reconnected()
    val second = tr.frame(snap("Running", "Running", 0))
    assertTrue(second.messages.any { it is Response && it.id == 9L })
}
