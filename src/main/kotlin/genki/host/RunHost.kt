package genki.host

import genki.dsl.GenkiRequestError
import genki.dsl.Masker
import genki.protocol.*
import go.context.Context
import go.net.Conn
import go.net.listen
import go.os.FileMode
import go.os.chmod
import go.os.mkdirTemp
import go.os.removeAll
import go.sync.Mutex
import gokotlin.concurrent.*

// Host side of the run socket (spec 03-run-protocol.md). The mirror of genki.dsl SocketHost: this side listens, the agent dials.
// One RunHost is one run: the socket is listening from the constructor (so the agent may dial as soon as it is spawned),
// serve() accepts the one agent, runs the handshake and the event loop, then closes the socket and removes the temp dir.

// Answers the agent's requests (spec 03 "Request / response"). Throw GenkiRequestError (or any exception) to answer ok=false.
// Called from a goroutine per request: implementations must be safe for concurrent use.
interface RequestHandler {
    fun handle(kind: String, name: String, args: Map<String, String>): String
}

// What the host tells the agent in Welcome (spec 03 "Handshake"). maskList: values the agent masks from the start.
class RunConfig(val runId: String, val params: Map<String, String>, val workspace: String, val maskList: List<String>)

// The end of a run. status: succeeded | failed | cancelled (run.end), rejected (handshake refused), errored (lost before run.end).
// lost: the socket ended or broke before run.end. reason: empty on a clean run end.
data class HostResult(val status: String, val lost: Boolean, val reason: String)

// Events are handed to onEvent in arrival order, from the goroutine that runs serve(): a slow callback delays the reads, which is the back-pressure.
// Log lines are masked by the host (values from maskList and from secret requests) before they leave, whatever the agent did.
class RunHost(
    private val config: RunConfig,
    private val handler: RequestHandler,
    private val onEvent: (Message) -> Unit,
) {
    // Directory mode 0700 (mkdirTemp); the socket inside is 0600. Both are removed when serve() returns.
    private val dir: String = mkdirTemp("", "genki-run-")
    val socketPath: String = dir + "/run.sock"
    private val ln = listen("unix", socketPath)
    private val mu = Mutex()
    private val masker = Masker()
    private var writer: NdjsonWriter? = null

    init {
        chmod(socketPath, FileMode("600".toInt(8)))
        for (v in config.maskList) masker.add(v)
    }

    // Blocks until the run ends: run.end (its status), a rejected handshake, or a lost connection. ctx done before the agent
    // connects gives a lost result; ctx done later sends Cancel("context done") to the agent.
    fun serve(ctx: Context): HostResult {
        val finished = Chan<Boolean>(1)
        go {
            select {
                onDone(ctx) {
                    cancel("context done")
                    closeListener()
                }
                onReceiveOk(finished) { _, _ -> }
            }
        }
        try {
            return session()
        } finally {
            setWriter(null)
            finished.close()
            closeListener()
            removeAll(dir)
        }
    }

    // Sends Cancel(reason) to the agent. A no-op before the handshake and after the socket is gone.
    fun cancel(reason: String) {
        mu.lock()
        val w = writer
        mu.unlock()
        if (w != null) safeWrite(w, Cancel(reason))
    }

    // Accepts the one agent, then runs the handshake and the event loop on its connection.
    private fun session(): HostResult {
        val conn = try {
            ln.accept()
        } catch (e: Exception) {
            null
        }
        // One agent per run: stop listening as soon as it is accepted.
        closeListener()
        if (conn == null) return lost("no agent connected")
        try {
            return converse(conn)
        } finally {
            try {
                conn.close()
            } catch (e: Exception) {
                // already closed
            }
        }
    }

    private fun converse(conn: Conn): HostResult {
        val reader = NdjsonReader(conn)
        val w = NdjsonWriter(conn)
        val first: Message? = try {
            reader.next()
        } catch (e: Exception) {
            return lost("handshake: " + e.message)
        }
        if (first == null) return lost("agent closed the socket before hello")
        if (first !is Hello) {
            val reason = "expected hello, got " + first.type
            safeWrite(w, Reject(reason))
            return HostResult("rejected", false, reason)
        }
        if (first.protocol != PROTOCOL_VERSION) {
            val reason = "protocol " + first.protocol + " not supported, host speaks " + PROTOCOL_VERSION
            safeWrite(w, Reject(reason))
            return HostResult("rejected", false, reason)
        }
        setWriter(w)
        safeWrite(w, Welcome(config.runId, config.params, config.workspace, config.maskList))
        // The graph comes in Hello: the run view and the plain printer need it, so it goes to onEvent like the other messages.
        onEvent(first)
        return eventLoop(reader, w)
    }

    // Reads agent messages until run.end. Requests are answered concurrently; everything else goes to onEvent in order.
    private fun eventLoop(reader: NdjsonReader, w: NdjsonWriter): HostResult {
        while (true) {
            val m: Message? = try {
                reader.next()
            } catch (e: Exception) {
                return lost("bad message from agent: " + e.message)
            }
            if (m == null) return lost("connection closed before run.end")
            if (m is Request) {
                go {
                    safeWrite(w, answer(m))
                }
                continue
            }
            if (m is RunEnd) {
                onEvent(m)
                return HostResult(m.status, false, "")
            }
            if (m is Hello || m is Welcome || m is Reject || m is Response || m is Cancel) {
                return lost("unexpected " + m.type + " from agent")
            }
            if (m is Log) {
                onEvent(Log(m.stage, m.stream, masker.mask(m.line), m.cont))
            } else {
                onEvent(m)
            }
        }
    }

    // A handler failure is an ok=false response, never a panic of the request goroutine.
    private fun answer(r: Request): Response {
        try {
            val value = handler.handle(r.kind, r.name, r.args)
            // Masked before the response leaves: the agent can only print the value after it has it.
            if (r.kind == "secret") masker.add(value)
            return Response(r.id, true, value, "")
        } catch (e: Exception) {
            return Response(r.id, false, "", e.message ?: "request failed")
        }
    }

    private fun setWriter(w: NdjsonWriter?) {
        mu.lock()
        writer = w
        mu.unlock()
    }

    private fun closeListener() {
        try {
            ln.close()
        } catch (e: Exception) {
            // already closed
        }
    }

    private fun lost(reason: String): HostResult = HostResult("errored", true, reason)
}

// A write to a connection that is gone: the reader sees the same failure and reports it as lost.
private fun safeWrite(w: NdjsonWriter, m: Message) {
    try {
        w.write(m)
    } catch (e: Exception) {
        // connection gone
    }
}
