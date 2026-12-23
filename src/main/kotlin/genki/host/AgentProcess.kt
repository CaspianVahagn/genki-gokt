package genki.host

import go.os.File
import go.os.create
import go.os.environ
import go.os.exec.Cmd
import gokotlin.exec.command
import go.syscall.SIGKILL
import go.syscall.SIGTERM
import go.syscall.SysProcAttr
import gokotlin.concurrent.*

// The agent process of a run, for every host (genki local, the Sentinel supervisor). Spec: docs/spec/03-run-protocol.md (Cancellation grace).
// 10 s without the agent finishing -> SIGTERM, 5 s later -> SIGKILL.
const val TERM_AFTER_MS = 10000L
const val KILL_AFTER_MS = 5000L

// How long a host waits for an agent that never connected after its process ended.
const val NO_CONNECT_GRACE_MS = 2000L

// What to start: the binary, its arguments (after argv[0]), the full environment, the working directory and the file that gets stdout and stderr.
class AgentSpec(val binary: String, val args: List<String>, val env: List<String>, val dir: String, val logPath: String)

// The environment of this process plus GENKI_SOCKET.
fun agentEnv(socketPath: String): List<String> {
    val env = environ().toMutableList()
    env.add("GENKI_SOCKET=" + socketPath)
    return env
}

// A started agent. A goroutine waits for it; done is closed with the exit code set.
class AgentProcess(private val cmd: Cmd, private val log: File) {
    val done = Chan<Boolean>()
    private var code = 3

    fun begin() {
        go {
            try {
                cmd.wait()
            } catch (e: Exception) {
                // the exit status is read from the process state below
            }
            val ps = cmd.processState
            if (ps != null) {
                val c = ps.exitCode()
                code = if (c < 0) 3 else c
            }
            try {
                log.close()
            } catch (e: Exception) {
                // already closed
            }
            done.close()
        }
    }

    val pid: Int get() = cmd.process?.pid ?: 0

    // Blocks until the process has ended: its exit code, or 3 when a signal killed it or it never ran.
    fun wait(): Int {
        done.receive()
        return code
    }

    fun isDone(): Boolean {
        var d = false
        select {
            onReceiveOk(done) { _, _ -> d = true }
            default { }
        }
        return d
    }

    fun terminate() {
        signalProcess(true)
    }

    fun kill() {
        signalProcess(false)
    }

    private fun signalProcess(term: Boolean) {
        val p = cmd.process ?: return
        try {
            if (term) p.signal(SIGTERM) else p.signal(SIGKILL)
        } catch (e: Exception) {
            // the process has ended
        }
    }

    // Waits for the process; one that outlives termAfterMs gets SIGTERM, and SIGKILL killAfterMs after that. Returns the exit code like wait().
    fun waitWithGrace(termAfterMs: Long, killAfterMs: Long): Int {
        var expired = false
        select {
            onReceiveOk(done) { _, _ -> }
            onAfter(termAfterMs.milliseconds) { expired = true }
        }
        if (expired) {
            terminate()
            killIfStill(killAfterMs)
        }
        return wait()
    }

    private fun killIfStill(killAfterMs: Long) {
        var expired = false
        select {
            onReceiveOk(done) { _, _ -> }
            onAfter(killAfterMs.milliseconds) { expired = true }
        }
        if (expired) kill()
    }

    // An agent that exits without ever connecting leaves RunHost.serve() waiting in accept(): graceMs after the process ended, action runs
    // (cancel the context serve() watches), unless `ended` (closed by the caller when serve() returned) came first.
    fun watchNeverConnected(graceMs: Long, ended: Chan<Boolean>, action: () -> Unit) {
        go {
            wait()
            select {
                onAfter(graceMs.milliseconds) { action() }
                onReceiveOk(ended) { _, _ -> }
            }
        }
    }

    // The same escalation without blocking the caller: the host sent Cancel and starts the clock.
    fun escalateInBackground(termAfterMs: Long, killAfterMs: Long) {
        go { waitWithGrace(termAfterMs, killAfterMs) }
    }
}

// Starts the agent in its own process group: a terminal Ctrl-C reaches the host only, which cancels the run over the socket (spec 03),
// and the agent then stops its containers and ends with run.end(cancelled). Throws when the log cannot be created or the process cannot start.
fun startAgent(spec: AgentSpec): AgentProcess {
    val log = create(spec.logPath)
    val cmd = command(spec.binary, *spec.args.toTypedArray()) {
        dir = spec.dir
        env = spec.env.toMutableList()
        stdout = log
        stderr = log
        sysProcAttr = SysProcAttr().apply { setpgid = true }
    }
    try {
        cmd.start()
    } catch (e: Exception) {
        log.close()
        throw e
    }
    val p = AgentProcess(cmd, log)
    p.begin()
    return p
}

// The agent the supervisor runs: how a run's agent is started. Tests start something else (an in-process or re-executed agent).
interface AgentLauncher {
    fun launch(spec: AgentSpec): AgentProcess
}

class ProcessLauncher : AgentLauncher {
    override fun launch(spec: AgentSpec): AgentProcess = startAgent(spec)
}
