package genki.sentinel.plugins

import go.context.Context
import go.sync.Mutex
import gokotlin.concurrent.*

// Spec 10 "Event delivery": one buffered Chan and one goroutine per listener, so a slow plugin never blocks the hub.
const val LISTENER_BUFFER = 256

// A full buffer drops the event and counts it; the first drop and then every LOG_EVERY_DROPS-th is logged.
const val LOG_EVERY_DROPS = 100L

class ListenerPump(
    private val handler: (SentinelEvent) -> Unit,
    private val log: Logger,
    buffer: Int = LISTENER_BUFFER,
    private val logEvery: Long = LOG_EVERY_DROPS,
) {
    private val ch = Chan<SentinelEvent>(buffer)
    private val done = Chan<Boolean>()
    private val mu = Mutex()
    private var drops = 0L

    // Called by the hub for every event; never blocks.
    fun offer(e: SentinelEvent) {
        var queued = false
        select {
            onSend(ch, e) { queued = true }
            default { }
        }
        if (queued) return
        mu.lock()
        drops++
        val n = drops
        mu.unlock()
        if (n == 1L || n % logEvery == 0L) log.warn("event listener is too slow, " + n.toString() + " event(s) dropped so far")
    }

    fun dropped(): Long {
        mu.lock()
        val n = drops
        mu.unlock()
        return n
    }

    fun start(ctx: Context) {
        go { loop(ctx) }
    }

    private fun loop(ctx: Context) {
        var alive = true
        while (alive) {
            select {
                onReceive(ch) { e -> deliver(e) }
                onDone(ctx) { alive = false }
            }
        }
        done.close()
    }

    // A throwing listener is logged and keeps receiving.
    private fun deliver(e: SentinelEvent) {
        try {
            handler(e)
        } catch (ex: Exception) {
            log.error("onEvent(" + e.type + ") failed: " + (ex.message ?: "exception"))
        }
    }

    // true: the goroutine has exited (ctx done and the event in flight finished) within ms.
    fun awaitStopped(ms: Long): Boolean {
        var ok = false
        select {
            onReceive(done) { _ -> ok = true }
            onAfter(ms.milliseconds) { }
        }
        return ok
    }
}
