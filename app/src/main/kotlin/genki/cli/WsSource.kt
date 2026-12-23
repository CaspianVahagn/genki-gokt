package genki.cli

import genki.protocol.Hello
import genki.protocol.Log
import genki.protocol.Message
import genki.protocol.Request
import genki.protocol.Response
import genki.protocol.RunMeta
import genki.protocol.RunEnd
import genki.protocol.StageEnd
import genki.protocol.StageStart
import genki.sentinel.api.AgentBuildLog
import genki.sentinel.api.AgentDto
import genki.sentinel.api.ClientFrame
import genki.sentinel.api.agentBuildTopic
import genki.sentinel.api.ErrorFrame
import genki.sentinel.api.MAX_MESSAGE_BYTES
import genki.sentinel.api.RepoDto
import genki.sentinel.runs.InputDto
import genki.sentinel.runs.LogBatch
import genki.sentinel.runs.RunDto
import genki.sentinel.runs.RunSnapshot
import genki.sentinel.runs.StageDto
import genki.sentinel.runs.StageUpdated
import genki.sentinel.runs.logTopic
import genki.sentinel.runs.runTopic
import go.context.Context
import go.context.background
import go.encoding.json.marshal
import go.github.com.coder.websocket.Conn
import go.github.com.coder.websocket.DialOptions
import go.github.com.coder.websocket.MessageText
import go.github.com.coder.websocket.closeStatus
import go.github.com.coder.websocket.dial
import go.net.http.Header
import go.time.Millisecond
import go.time.now
import go.time.sleep
import gokotlin.GoTags
import gokotlin.concurrent.*
import gokotlin.json.decodeJson

// The WebSocket source of the RunView (P3-06). Spec: docs/spec/08-api-realtime.md (WebSocket session, events) and docs/spec/09-tui.md.
// The server's frames (snapshot, stage.updated, log.batch, run.finished) are translated into the protocol Messages of the RunView
// (Hello, StageStart, StageEnd, Log, RunEnd), so the RunView reducer is the one `genki local` uses.
// An input request (input.requested, or `inputs` of the snapshot) becomes the protocol Request(kind "input") of the agent, its end
// (input.answered, or the run leaving WaitingInput) the Response with the same id: the prompt bar of the RunView reads exactly those two.

// What the screen reads: protocol messages until the run ends; stop() ends the source (the connection is closed).
class RunFeed(val events: Chan<Message>, val stop: () -> Unit)

// A subscribe frame to send: fromLine = -1 means none (live only, or a run topic).
class Subscribe(val topic: String, val fromLine: Long)

// The result of one frame: the messages for the screen and the frames to send back. armEnd: the run is over but the end is held
// back until the logs are in, the source forces it after a grace time.
class Step(val messages: List<Message>, val subscribe: List<Subscribe>, val armEnd: Boolean)

@GoTags("json")
data class FrameHead(val type: String = "", val topic: String = "")

@GoTags("json")
data class SnapshotIn(val payload: RunSnapshot = RunSnapshot())

@GoTags("json")
data class StageIn(val payload: StageUpdated = StageUpdated())

@GoTags("json")
data class LogIn(val payload: LogBatch = LogBatch())

@GoTags("json")
data class InputIn(val payload: InputDto = InputDto())

@GoTags("json")
data class RunIn(val payload: RunDto = RunDto())

// The run status of the API as the RunEnd status of the RunView; "" while the run is not over.
fun runEndStatus(wire: String): String = when (wire.lowercase()) {
    "queued", "preparing", "running", "waitinginput" -> ""
    "succeeded" -> "succeeded"
    "cancelled" -> "cancelled"
    else -> "failed"
}

// Frames in, RunView messages out. Pure and single threaded (the source goroutine owns it), so the tests feed it canned frames.
// It remembers the status of each stage (an event repeated for the line count must not restart the stage's clock) and the number of
// log lines it has per stage: that is the fromLine of a resubscribe after the connection dropped (close 4008, spec 08).
class RunTranslator(val runId: Long, val title: String) {
    private var helloSent = false
    private var graphKnown = false
    private var regraphAsked = false
    private val status = mutableMapOf<String, String>()
    private val received = mutableMapOf<String, Long>()
    private val expected = mutableMapOf<String, Long>()
    private val logSubscribed = mutableSetOf<String>()
    private var pendingEnd = ""
    private val openInputs = mutableSetOf<Long>()
    private var lastMeta: RunMeta? = null
    var ended = false

    // The frame that starts a session: the run topic is answered with a snapshot.
    fun firstSubscription(): Subscribe = Subscribe(runTopic(runId), -1)

    // A new connection: every log topic is subscribed again, from the lines already received.
    fun reconnected() {
        logSubscribed.clear()
        regraphAsked = false
    }

    // The RunMeta of a run frame (status, error, build, times, ref, commit, params), only when it differs from the last one sent.
    private fun metaOf(r: RunDto, msgs: MutableList<Message>) {
        val m = RunMeta(r.status, r.error, r.agentBuildId ?: 0L, r.startedAt, r.finishedAt, r.ref, r.commitSha, r.params)
        if (m != lastMeta) {
            lastMeta = m
            msgs.add(m)
        }
    }

    fun frame(data: ByteArray): Step {
        val head = FrameHead()
        data.decodeJson(head)
        val msgs = mutableListOf<Message>()
        val subs = mutableListOf<Subscribe>()
        if (head.type == "snapshot") {
            val f = SnapshotIn()
            data.decodeJson(f)
            val snap = f.payload
            metaOf(snap.run, msgs)
            if (!helloSent || (!graphKnown && snap.graph.name != "")) {
                msgs.add(Hello(pipeline = title, graph = snap.graph))
                helloSent = true
            }
            if (snap.graph.name != "") graphKnown = true
            for (st in snap.stages) stageChange(st, msgs, subs)
            // The open requests of the snapshot are the truth after a (re)connect: new ones open, the ones it does not list are closed.
            val open = mutableSetOf<Long>()
            for (i in snap.inputs) {
                open.add(i.id)
                inputOpened(i, msgs)
            }
            closeInputsExcept(open, "cancelled", msgs)
            val end = runEndStatus(snap.run.status)
            if (end != "") pendingEnd = end
        } else if (head.type == "stage.updated") {
            val f = StageIn()
            data.decodeJson(f)
            stageChange(f.payload.stage, msgs, subs)
            // The rows are inserted from the graph once the agent has said hello; a run that was Queued when the snapshot came has no graph yet.
            if (!graphKnown && !regraphAsked) {
                regraphAsked = true
                subs.add(firstSubscription())
            }
        } else if (head.type == "input.requested") {
            val f = InputIn()
            data.decodeJson(f)
            inputOpened(f.payload, msgs)
        } else if (head.type == "input.answered") {
            val f = InputIn()
            data.decodeJson(f)
            inputClosed(f.payload.id, f.payload.status, msgs)
        } else if (head.type == "run.updated") {
            // The run left WaitingInput (answered, timed out, cancelled): no request is open any more, whatever frames were missed.
            val f = RunIn()
            data.decodeJson(f)
            metaOf(f.payload, msgs)
            if (f.payload.status.lowercase() != "waitinginput") closeInputsExcept(setOf(), f.payload.status.lowercase(), msgs)
        } else if (head.type == "log.batch") {
            val f = LogIn()
            data.decodeJson(f)
            val b = f.payload
            var have = received[b.stage] ?: 0L
            for (l in b.lines) {
                // A batch the backfill and the live stream both carry: lines at or below what we have are skipped.
                if (l.n > have) {
                    msgs.add(Log(b.stage, l.s, l.l, false))
                    have = l.n
                }
            }
            received[b.stage] = have
        } else if (head.type == "run.finished") {
            val f = RunIn()
            data.decodeJson(f)
            metaOf(f.payload, msgs)
            val end = runEndStatus(f.payload.status)
            if (end != "") pendingEnd = end
            closeInputsExcept(setOf(), f.payload.status.lowercase(), msgs)
        } else if (head.type == "error") {
            val f = ErrorFrame()
            data.decodeJson(f)
            msgs.add(Log("sentinel", "error", "subscription " + f.topic + " refused (code " + f.code.toString() + ")", false))
            pendingEnd = "failed"
        }
        endIfReady(false, msgs)
        return Step(msgs, subs, pendingEnd != "" && !ended)
    }

    private fun inputOpened(i: InputDto, msgs: MutableList<Message>) {
        if (i.status != "open" || openInputs.contains(i.id)) return
        openInputs.add(i.id)
        msgs.add(Request(i.id, "input", i.prompt, mapOf("stage" to i.stage)))
    }

    private fun inputClosed(id: Long, status: String, msgs: MutableList<Message>) {
        if (!openInputs.contains(id)) return
        openInputs.remove(id)
        msgs.add(Response(id, status == "approved", status, ""))
    }

    private fun closeInputsExcept(keep: Set<Long>, status: String, msgs: MutableList<Message>) {
        for (id in openInputs.toList().sorted()) {
            if (!keep.contains(id)) inputClosed(id, status, msgs)
        }
    }

    // The grace time of a finished run is over: end it even though lines are missing.
    fun forceEnd(): Step {
        val msgs = mutableListOf<Message>()
        endIfReady(true, msgs)
        return Step(msgs, listOf(), false)
    }

    private fun stageChange(d: StageDto, msgs: MutableList<Message>, subs: MutableList<Subscribe>) {
        if (d.lineCount > (expected[d.name] ?: 0L)) expected[d.name] = d.lineCount
        if (!logSubscribed.contains(d.name)) {
            logSubscribed.add(d.name)
            subs.add(Subscribe(logTopic(runId, d.name), received[d.name] ?: 0L))
        }
        val st = d.status.lowercase()
        val prev = status[d.name] ?: "pending"
        if (st == prev) return
        status[d.name] = st
        if (st == "running" || st == "waitinginput") {
            if (prev != "running" && prev != "waitinginput") msgs.add(StageStart(d.name))
        } else if (st != "pending") {
            val dur = if (d.startedAt > 0L && d.finishedAt >= d.startedAt) d.finishedAt - d.startedAt else 0L
            msgs.add(StageEnd(d.name, st, dur))
        }
    }

    // The run's end goes out after its logs: the screen stops reading once it has seen the end.
    private fun endIfReady(force: Boolean, msgs: MutableList<Message>) {
        if (pendingEnd == "" || ended) return
        var complete = true
        for ((name, n) in expected) {
            if ((received[name] ?: 0L) < n) complete = false
        }
        if (force || complete) {
            msgs.add(RunEnd(pendingEnd))
            ended = true
        }
    }
}

// ws://host/api/ws for an http://host Sentinel (wss for https).
fun wsUrl(base: String): String {
    if (base.startsWith("https://")) return "wss://" + base.substring(8) + "/api/ws"
    if (base.startsWith("http://")) return "ws://" + base.substring(7) + "/api/ws"
    return "ws://" + base + "/api/ws"
}

// One frame from the reader goroutine of a connection: data, or a read failure (code = the WebSocket close code, 0 = none).
class Incoming(val data: ByteArray, val failed: Boolean, val code: Int)

const val CLOSE_LAGGING_CODE = 4008
const val GIVE_UP_AFTER = 5
const val END_GRACE_MS = 2000L

fun isDone(ctx: Context): Boolean {
    var d = false
    select {
        onDone(ctx) { d = true }
        default { }
    }
    return d
}

fun dialRun(url: String, token: String, ctx: Context): Conn {
    val header = Header()
    header.set("Authorization", "Bearer " + token)
    val opts = DialOptions()
    opts.httpHeader = header
    val (conn, _) = dial(ctx, wsUrl(url), opts)
    conn!!.setReadLimit(MAX_MESSAGE_BYTES.toLong())
    return conn
}

// The WebSocket close code behind a read error, 0 when it is not a close.
fun closeCodeOf(e: Exception): Int {
    // GK-072 (positive): `e is GoError` smart casts the caught Exception to the Go error closeStatus() takes.
    if (e is GoError) return closeStatus(e).toInt()
    return 0
}

fun sendSubscribe(conn: Conn, ctx: Context, s: Subscribe) {
    conn.write(ctx, MessageText, marshal(ClientFrame("subscribe", s.topic, s.fromLine)))
}

// Opens the live view of a run: a goroutine dials, subscribes and feeds the translated messages into events. A dropped connection
// (close 4008 lagging, or any read failure) is dialled again and the logs are resubscribed with fromLine; after GIVE_UP_AFTER failures in a
// row the feed ends with an error line and RunEnd(failed). stop() ends the goroutine.
fun openWsFeed(url: String, token: String, repo: RepoDto, run: RunDto): RunFeed {
    val events = Chan<Message>(1024)
    val (ctx, cancel) = background().withCancel()
    val tr = RunTranslator(run.id, repo.name + " #" + run.number.toString())
    go {
        // GK-070: an exception that leaves a go block kills the whole program (the first reconnect test died on the closeNow above), so the body is guarded.
        try {
            feedLoop(url, token, ctx, tr, events)
        } catch (e: Exception) {
            events.send(Log("sentinel", "error", "live view failed: " + (e.message ?: ""), false))
        }
        // The screen may be waiting on events: an end it has not seen wakes it (a stale feed is ignored by the screen).
        if (!tr.ended) events.send(RunEnd(if (isDone(ctx)) "cancelled" else "failed"))
    }
    return RunFeed(events, { cancel() })
}

fun feedLoop(url: String, token: String, ctx: Context, tr: RunTranslator, events: Chan<Message>) {
    var failures = 0
    while (!tr.ended && !isDone(ctx)) {
        var conn: Conn? = null
        try {
            conn = dialRun(url, token, ctx)
        } catch (e: Exception) {
            failures++
            if (failures >= GIVE_UP_AFTER) {
                events.send(Log("sentinel", "error", "cannot reach the Sentinel: " + (e.message ?: ""), false))
                return
            }
            sleep(Millisecond * 1000)
        }
        val c = conn
        if (c != null) {
            val clean = session(c, ctx, tr, events)
            try {
                c.closeNow()
            } catch (e: Exception) {
                // GK-070: closeNow() on a connection the server has already closed throws a GoError (a Go error result is an exception)
            }
            // A session that delivered something is a working connection: the failure count starts again.
            failures = if (clean) 0 else failures + 1
            if (!tr.ended && !isDone(ctx)) {
                if (failures >= GIVE_UP_AFTER) {
                    events.send(Log("sentinel", "error", "the connection to the Sentinel keeps dropping", false))
                    return
                }
                // 4008 (lagging) is reconnected at once, other failures after a second.
                if (failures > 0) sleep(Millisecond * 1000)
            }
        }
    }
}

// One connection: subscribe to the run, then translate frames until the run has ended, the connection fails or ctx is done.
// true when at least one frame arrived (the connection worked).
fun session(conn: Conn, ctx: Context, tr: RunTranslator, events: Chan<Message>): Boolean {
    val incoming = Chan<Incoming>(256)
    go {
        var alive = true
        while (alive) {
            try {
                val (_, data) = conn.read(ctx)
                incoming.send(Incoming(data, false, 0))
            } catch (e: Exception) {
                incoming.send(Incoming(ByteArray(0), true, closeCodeOf(e)))
                alive = false
            }
        }
    }
    var got = false
    var deadline = 0L
    tr.reconnected()
    try {
        sendSubscribe(conn, ctx, tr.firstSubscription())
        while (!tr.ended) {
            var inc: Incoming? = null
            if (deadline == 0L) {
                inc = incoming.receive()
            } else {
                // The end is armed: a frame, or the grace time is over.
                var left = deadline - now().unixMilli()
                if (left < 1L) left = 1L
                select {
                    onReceive(incoming) { x -> inc = x }
                    onAfter(Millisecond * left) { inc = null }
                }
            }
            val cur = inc
            if (cur != null && cur.failed) return got
            got = true
            val step = if (cur == null) tr.forceEnd() else tr.frame(cur.data)
            for (m in step.messages) events.send(m)
            for (sub in step.subscribe) sendSubscribe(conn, ctx, sub)
            if (step.armEnd && deadline == 0L) deadline = now().unixMilli() + END_GRACE_MS
        }
    } catch (e: Exception) {
        // a write failed: the connection is gone
    }
    return got
}

// ---- the live log of an agent build (P5-03). Spec: docs/spec/08-api-realtime.md (agentbuild.*), 09-tui.md (Agent builds).

@GoTags("json")
data class BuildLogIn(val payload: AgentBuildLog = AgentBuildLog())

@GoTags("json")
data class BuildUpdatedIn(val payload: AgentDto = AgentDto())

// A build status after which nothing more is logged.
fun buildIsFinal(status: String): Boolean = status == "Ready" || status == "Failed" || status == "Retired"

// agentbuild.log -> Log("build", "stdout", line); agentbuild.updated -> Log("status", <status>) and, for a final status, RunEnd(<status>).
// Pure; the message types are the protocol's (Message is sealed), the build log screen reads them.
fun translateBuildFrame(data: ByteArray): List<Message> {
    val head = FrameHead()
    data.decodeJson(head)
    val out = mutableListOf<Message>()
    if (head.type == "agentbuild.log") {
        val f = BuildLogIn()
        data.decodeJson(f)
        for (l in f.payload.lines) out.add(Log("build", "stdout", l, false))
    } else if (head.type == "agentbuild.updated") {
        val f = BuildUpdatedIn()
        data.decodeJson(f)
        out.add(Log("status", f.payload.status, f.payload.error, false))
        if (buildIsFinal(f.payload.status)) out.add(RunEnd(f.payload.status))
    } else if (head.type == "error") {
        val f = ErrorFrame()
        data.decodeJson(f)
        out.add(Log("sentinel", "error", "subscription " + f.topic + " refused (code " + f.code.toString() + ")", false))
        out.add(RunEnd("failed"))
    }
    return out
}

// The live feed of one build: subscribes to agentbuild:<id>. A dropped connection is dialled again (a few times); lines in the gap are
// not replayed, the screen loads the whole log once the build is final. stop() ends it.
fun openBuildWsFeed(url: String, token: String, buildId: Long): RunFeed {
    val events = Chan<Message>(1024)
    val (ctx, cancel) = background().withCancel()
    go {
        // GK-070: an exception that leaves a go block kills the program, so the body is guarded.
        var ended = false
        try {
            ended = buildFeedLoop(url, token, buildId, ctx, events)
        } catch (e: Exception) {
            events.send(Log("sentinel", "error", "live view failed: " + (e.message ?: ""), false))
        }
        if (!ended) events.send(RunEnd(if (isDone(ctx)) "cancelled" else "failed"))
    }
    return RunFeed(events, { cancel() })
}

// true when a final status was delivered.
fun buildFeedLoop(url: String, token: String, buildId: Long, ctx: Context, events: Chan<Message>): Boolean {
    var failures = 0
    while (!isDone(ctx)) {
        var conn: Conn? = null
        try {
            conn = dialRun(url, token, ctx)
        } catch (e: Exception) {
            failures++
        }
        val c = conn
        if (c != null) {
            try {
                sendSubscribe(c, ctx, Subscribe(agentBuildTopic(buildId), -1))
                while (true) {
                    val (_, data) = c.read(ctx)
                    failures = 0
                    var final = false
                    for (m in translateBuildFrame(data)) {
                        events.send(m)
                        if (m is RunEnd) final = true
                    }
                    if (final) {
                        c.closeNow()
                        return true
                    }
                }
            } catch (e: Exception) {
                failures++
            }
            try {
                c.closeNow()
            } catch (e: Exception) {
                // GK-070: closeNow() on a closed connection throws
            }
        }
        if (failures >= GIVE_UP_AFTER) {
            events.send(Log("sentinel", "error", "cannot reach the Sentinel", false))
            return false
        }
        sleep(Millisecond * 1000)
    }
    return false
}
