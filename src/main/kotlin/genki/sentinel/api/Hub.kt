package genki.sentinel.api

import genki.sentinel.auth.Principal
import genki.sentinel.runs.EventSink
import genki.sentinel.runs.LogBatch
import go.github.com.coder.websocket.Conn
import gokotlin.concurrent.*

// Spec: docs/spec/08-api-realtime.md ("Hub fan-out", "Slow client").
const val CLIENT_BUFFER = 256

// One connected WebSocket client. Ownership:
// - send: filled by Hub.publish (non-blocking) and by the reader's replies; drained only by the writer goroutine.
// - dropped: closed by the hub when the client lagged (send was full). The writer then closes the connection with 4008.
// - stop / done: closed by the reader when the connection ends / by the writer when it exits.
// - topics, holds, cursors: touched only by the hub goroutine. holds: log topics whose backfill is still running -> the live batches kept aside.
//   cursors: log topics after the backfill -> the last line the client has; a batch that still starts at or before it is trimmed (the file is
//   written before the batch is published, so such a batch can hold lines the backfill read). Dropped with the first batch that starts after it.
class WsClient(val principal: Principal, val conn: Conn) {
    val send = Chan<String>(CLIENT_BUFFER)
    val dropped = Chan<Boolean>()
    val stop = Chan<Boolean>()
    val done = Chan<Boolean>()
    val topics = mutableSetOf<String>()
    val holds = mutableMapOf<String, MutableList<LogBatch>>()
    val cursors = mutableMapOf<String, Long>()
}

// hold: the client backfills this log topic (spec 08): live batches are kept aside until release().
class Subscription(val client: WsClient, val topic: String, val subscribe: Boolean, val hold: Boolean)

// batch: the structure of a log.batch frame, so a holding client can get it trimmed.
class Publication(val topic: String, val frame: String, val batch: LogBatch?)

// The backfill of client for topic is done up to line lastN: held batches are sent trimmed to n > lastN and the client goes live.
class Release(val client: WsClient, val topic: String, val lastN: Long)

// The frame of a published event: {"topic":..,"type":..,"payload":..}. payloadJson must be a valid JSON value.
fun eventFrame(topic: String, type: String, payloadJson: String): String =
    "{\"topic\":" + jsonString(topic) + ",\"type\":" + jsonString(type) + ",\"payload\":" + payloadJson + "}"

// One goroutine owns the client set and the topic -> subscribers map; everything else talks to it through channels.
// publish never blocks on a client: a full client buffer drops that client.
class Hub : EventSink {
    private val registerCh = Chan<WsClient>()
    private val unregisterCh = Chan<WsClient>()
    private val subscriptionCh = Chan<Subscription>()
    private val publicationCh = Chan<Publication>()
    private val releaseCh = Chan<Release>()
    private val clients = mutableSetOf<WsClient>()
    private val byTopic = mutableMapOf<String, MutableSet<WsClient>>()
    private val taps = mutableListOf<(String, String, String) -> Unit>()

    init {
        go { loop() }
    }

    fun register(c: WsClient) {
        registerCh.send(c)
    }

    fun unregister(c: WsClient) {
        unregisterCh.send(c)
    }

    fun subscribe(c: WsClient, topic: String) {
        subscriptionCh.send(Subscription(c, topic, true, false))
    }

    // Subscribes to a log topic that the caller backfills: live batches wait until release().
    fun subscribeHolding(c: WsClient, topic: String) {
        subscriptionCh.send(Subscription(c, topic, true, true))
    }

    fun release(c: WsClient, topic: String, lastN: Long) {
        releaseCh.send(Release(c, topic, lastN))
    }

    fun unsubscribe(c: WsClient, topic: String) {
        subscriptionCh.send(Subscription(c, topic, false, false))
    }

    // Spec 10 "Event delivery": a tap sees every published event (not the log batches) before the clients do. It must not block or throw (the plugin
    // runtime's tap only offers into a buffered Chan). Added at boot, before anything publishes: the list is not locked.
    fun addTap(tap: (topic: String, type: String, payloadJson: String) -> Unit) {
        taps.add(tap)
    }

    // payloadJson must be a valid JSON value; it is spliced into the frame as is.
    override fun publish(topic: String, type: String, payloadJson: String) {
        for (t in taps) {
            try {
                t(topic, type, payloadJson)
            } catch (e: Exception) {
                // a tap never stops the clients from getting the event
            }
        }
        publicationCh.send(Publication(topic, eventFrame(topic, type, payloadJson), null))
    }

    override fun publishLog(topic: String, batch: LogBatch) {
        publicationCh.send(Publication(topic, eventFrame(topic, "log.batch", encodeFrame(batch)), batch))
    }

    private fun loop() {
        while (true) {
            select {
                onReceive(registerCh) { c -> clients.add(c) }
                onReceive(unregisterCh) { c -> remove(c) }
                onReceive(subscriptionCh) { s -> change(s) }
                onReceive(publicationCh) { p -> fanOut(p) }
                onReceive(releaseCh) { r -> goLive(r) }
            }
        }
    }

    private fun change(s: Subscription) {
        val c = s.client
        if (!clients.contains(c)) return
        if (s.subscribe) {
            val set = byTopic[s.topic] ?: mutableSetOf<WsClient>()
            set.add(c)
            byTopic[s.topic] = set
            c.topics.add(s.topic)
            if (s.hold) c.holds[s.topic] = mutableListOf<LogBatch>()
        } else {
            leaveTopic(c, s.topic)
        }
    }

    private fun fanOut(p: Publication) {
        val set = byTopic[p.topic] ?: return
        val lagging = mutableListOf<WsClient>()
        for (c in set) {
            val held = c.holds[p.topic]
            val cursor = c.cursors[p.topic]
            val b = p.batch
            if (held != null && b != null) {
                held.add(b)
            } else if (cursor != null && b != null) {
                if (!sendAfterCursor(c, p.topic, b, cursor)) lagging.add(c)
            } else if (!trySend(c, p.frame)) {
                lagging.add(c)
            }
        }
        for (c in lagging) drop(c)
    }

    // Never blocks: false when the client's buffer is full.
    private fun trySend(c: WsClient, frame: String): Boolean {
        var queued = false
        select {
            onSend(c.send, frame) { queued = true }
            default { }
        }
        return queued
    }

    // The backfill is done: the held batches, trimmed to the lines after lastN, and then live (spec 08 "Backfill without gap or duplicate").
    // The client keeps a cursor at the last line it has until a batch starts after it.
    private fun goLive(r: Release) {
        val c = r.client
        val held = c.holds.remove(r.topic) ?: return
        var upto = r.lastN
        for (b in held) {
            if (!sendAfterCursor(c, r.topic, b, upto)) {
                drop(c)
                return
            }
            if (b.lines.isNotEmpty() && b.lines[b.lines.size - 1].n > upto) upto = b.lines[b.lines.size - 1].n
        }
        c.cursors[r.topic] = upto
    }

    // Sends the lines of b after cursor, if any. The cursor is dropped once a batch starts after it (the numbers are contiguous from there).
    // false: the client's buffer is full.
    private fun sendAfterCursor(c: WsClient, topic: String, b: LogBatch, cursor: Long): Boolean {
        if (b.lines.isEmpty()) return true
        if (b.lines[0].n > cursor) {
            c.cursors.remove(topic)
            return trySend(c, eventFrame(topic, "log.batch", encodeFrame(b)))
        }
        val lines = b.lines.filter { it.n > cursor }
        if (lines.isEmpty()) return true
        c.cursors.remove(topic)
        return trySend(c, eventFrame(topic, "log.batch", encodeFrame(LogBatch(b.runId, b.stage, lines))))
    }

    // Unregistered client: remove it from every topic. Idempotent (a dropped client is already gone).
    private fun remove(c: WsClient) {
        if (!clients.remove(c)) return
        for (t in c.topics.toList()) leaveTopic(c, t)
    }

    private fun leaveTopic(c: WsClient, topic: String) {
        c.topics.remove(topic)
        c.holds.remove(topic)
        c.cursors.remove(topic)
        val set = byTopic[topic] ?: return
        set.remove(c)
        if (set.isEmpty()) byTopic.remove(topic)
    }

    // Closing dropped twice would panic: only the first drop of a registered client closes it.
    private fun drop(c: WsClient) {
        if (!clients.contains(c)) return
        remove(c)
        c.dropped.close()
    }
}
