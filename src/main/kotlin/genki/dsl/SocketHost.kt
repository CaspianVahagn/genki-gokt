package genki.dsl

import genki.protocol.*
import go.context.CancelFunc
import go.context.Context
import go.sync.Mutex
import gokotlin.concurrent.*

// Managed mode host as seen by the Agent (spec 03). Events go out on the socket, requests are answered by id,
// Cancel cancels the run context. Socket loss before run.end cancels the run and marks the host lost (exit 3, spec 03 "Connection loss").
// Protocol: docs/spec/03-run-protocol.md. The handshake (Hello / Welcome / Reject) is done by runManaged in Agent.kt.
class SocketHost(private val writer: NdjsonWriter, private val ctx: Context, private val cancel: CancelFunc) : Host {
    private val mu = Mutex()
    private val pending = mutableMapOf<Long, Chan<Response>>()
    private var nextId = 0L
    private var ended = false
    private var lost = false

    override fun emit(m: Message) {
        if (m is RunEnd) {
            // Set before the write: the host may close the socket as soon as it has read run.end.
            mu.lock()
            ended = true
            mu.unlock()
        }
        try {
            writer.write(m)
        } catch (e: Exception) {
            markLost()
        }
    }

    // Sends a request and waits for the response with the same id. Several requests may be in flight at once.
    override fun request(kind: String, name: String, args: Map<String, String>): String {
        // Buffered: the reader goroutine never blocks on a requester that has given up.
        val ch = Chan<Response>(1)
        mu.lock()
        nextId += 1
        val id = nextId
        pending[id] = ch
        mu.unlock()
        try {
            writer.write(Request(id, kind, name, args))
        } catch (e: Exception) {
            forget(id)
            markLost()
            throw GenkiRequestError("connection lost")
        }
        var resp: Response? = null
        var open = false
        select {
            onReceiveOk(ch) { r, o ->
                resp = r
                open = o
            }
            onDone(ctx) { }
        }
        forget(id)
        val r = resp
        if (r == null || !open) {
            if (ctx.err() != null) throw GenkiRequestError("run cancelled")
            throw GenkiRequestError("connection lost")
        }
        if (!r.ok) throw GenkiRequestError(r.error)
        return r.value
    }

    // Secret values are masked by the engine before they reach any Log; the host masks its own copy (spec 03 constraints).
    override fun addMask(value: String) {
    }

    // Reads host messages until EOF or a bad line. Runs in its own goroutine; never throws.
    fun readLoop(reader: NdjsonReader) {
        try {
            while (true) {
                val m = reader.next() ?: break
                if (m is Response) {
                    route(m)
                } else if (m is Cancel) {
                    cancel()
                }
                // Welcome / Reject / Hello are handshake messages: not expected here, ignored.
            }
        } catch (e: Exception) {
            // bad line or read error: the connection is gone
            markLost()
        }
        // EOF: a clean end only after run.end; before it, the run is lost.
        mu.lock()
        if (!ended) lost = true
        val waiting = pending.values.toList()
        pending.clear()
        mu.unlock()
        for (ch in waiting) ch.close()
        cancel()
    }

    // True when the socket was lost before run.end, or a write failed.
    fun isLost(): Boolean {
        mu.lock()
        val l = lost
        mu.unlock()
        return l
    }

    private fun route(r: Response) {
        mu.lock()
        val ch = pending[r.id]
        mu.unlock()
        if (ch != null) ch.send(r)
    }

    private fun forget(id: Long) {
        mu.lock()
        pending.remove(id)
        mu.unlock()
    }

    private fun markLost() {
        mu.lock()
        lost = true
        mu.unlock()
    }
}
