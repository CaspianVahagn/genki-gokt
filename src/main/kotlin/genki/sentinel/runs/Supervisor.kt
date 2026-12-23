package genki.sentinel.runs

import genki.dsl.writeErr
import genki.host.AgentLauncher
import genki.host.AgentProcess
import genki.host.AgentSpec
import genki.host.KILL_AFTER_MS
import genki.host.NO_CONNECT_GRACE_MS
import genki.host.RunConfig
import genki.host.RunHost
import genki.host.TERM_AFTER_MS
import genki.host.agentEnv
import genki.protocol.Hello
import genki.protocol.Log
import genki.protocol.Message
import genki.protocol.StageEnd
import genki.protocol.StageStart
import genki.sentinel.agents.AgentException
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.agents.undeclaredNames
import genki.sentinel.store.*
import go.context.CancelFunc
import go.context.Context
import go.os.FileMode
import go.os.mkdirAll
import go.os.removeAll
import go.sync.Mutex
import go.time.now
import gokotlin.concurrent.*
import gokotlin.fs.readText

// Runs one run from Queued to its end. Spec: docs/spec/04-runs-and-triggers.md (Supervisor sequence, Run states),
// docs/spec/03-run-protocol.md (Cancellation, Connection loss). Called by the Scheduler on its own goroutine, one per run.

// The end of a run as the supervisor decides it.
class Outcome(val status: String, val error: String)

// Per run, guarded by Supervisor.mu: what cancel() needs to reach the run wherever it is.
private class ActiveRun(val runId: Long, val cancelCtx: CancelFunc) {
    var cancelReason = ""
    var timedOut = false
    var host: RunHost? = null
    var proc: AgentProcess? = null
    // Releases the requests that wait (an input): the run is cancelled or over.
    var cancelRequests: CancelFunc? = null
}

class Supervisor(
    private val home: String,
    private val runs: RunRepo,
    private val repos: RepoRepo,
    private val agents: AgentRegistry,
    private val writer: RunWriter,
    private val events: EventSink,
    private val launcher: AgentLauncher,
    private val cleaner: ContainerCleaner,
    private val termAfterMs: Long = TERM_AFTER_MS,
    private val killAfterMs: Long = KILL_AFTER_MS,
    // The vault, data, input and action machinery (P4-03); null: every request is answered ok=false.
    private val requests: RequestServices? = null,
) {
    private val mu = Mutex()
    private val active = mutableMapOf<Long, ActiveRun>()
    private val credentials: GitCredentials? = if (requests == null) null else GitCredentials(requests.secrets, requests.vault, requests.audit)

    // Runs the run to its end and returns. parent: the sentinel's context (its cancellation cancels every run, "context done").
    fun run(parent: Context, runId: Long) {
        val (ctx, cancelCtx) = parent.withCancel()
        val ar = ActiveRun(runId, cancelCtx)
        // Registered before the run leaves Queued: a cancel that finds the run Queued in the database either wins the transition
        // or finds it here (spec 04, conditional transitions).
        mu.lock()
        active[runId] = ar
        mu.unlock()
        try {
            execute(ctx, ar)
        } catch (e: Exception) {
            writer.finish(runId, RUN_ERRORED, "internal: " + (e.message ?: "unexpected failure"))
        } finally {
            mu.lock()
            active.remove(runId)
            mu.unlock()
            cancelCtx()
        }
    }

    // Cancels an active run (Preparing, Running, WaitingInput). false: the supervisor does not have it. The run ends Cancelled
    // once the agent has acknowledged (run.end cancelled) or the grace has run out.
    fun cancel(runId: Long, reason: String): Boolean {
        mu.lock()
        val ar = active[runId]
        if (ar == null) {
            mu.unlock()
            return false
        }
        if (ar.cancelReason == "") ar.cancelReason = reason
        val host = ar.host
        val proc = ar.proc
        val release = ar.cancelRequests
        mu.unlock()
        if (release != null) release()
        if (host == null) {
            // Preparing: no agent yet, stop the checkout.
            ar.cancelCtx()
        } else {
            host.cancel(reason)
            // The grace clock starts now (spec 03): SIGTERM after 10 s without an end, SIGKILL 5 s later.
            if (proc != null) proc.escalateInBackground(termAfterMs, killAfterMs)
        }
        return true
    }

    fun isActive(runId: Long): Boolean {
        mu.lock()
        val a = active.containsKey(runId)
        mu.unlock()
        return a
    }

    private fun cancelReasonOf(ar: ActiveRun): String {
        mu.lock()
        val r = ar.cancelReason
        mu.unlock()
        return r
    }

    private fun execute(ctx: Context, ar: ActiveRun) {
        val run = runs.get(ar.runId) ?: return
        val repo = repos.get(run.repoId) ?: return
        if (!writer.begin(run.id)) return // cancelled while it waited
        val workspace = home + "/workspaces/" + run.id.toString()
        var outcome = Outcome(RUN_ERRORED, "internal: no outcome")
        try {
            outcome = prepareAndRun(ctx, ar, run, repo, workspace)
        } catch (e: Exception) {
            outcome = Outcome(RUN_ERRORED, "internal: " + (e.message ?: "unexpected failure"))
        }
        // Containers first: whoever sees the final status finds them gone.
        cleaner.removeRunContainers(run.id)
        writer.finish(run.id, outcome.status, outcome.error)
        if (!(repo.keepFailedWorkspace && outcome.status != RUN_SUCCEEDED)) removeAll(workspace)
    }

    private fun prepareAndRun(ctx: Context, ar: ActiveRun, run: Run, repo: Repo, workspace: String): Outcome {
        mkdirAll(home + "/workspaces", FileMode("700".toInt(8)))
        removeAll(workspace)
        val ref = if (run.ref != "") run.ref else repo.defaultBranch
        val sha = try {
            val auth = openGitAuth(credentials, repo, "run:" + run.id.toString(), true)
            try {
                gitCheckout(ctx, repo.url, ref, run.commitSha, workspace, auth.env)
            } finally {
                auth.close()
            }
        } catch (e: GitException) {
            if (cancelReasonOf(ar) != "") return Outcome(RUN_CANCELLED, "")
            return Outcome(RUN_ERRORED, "checkout: " + (e.message ?: "git failed"))
        }
        writer.setCommit(run.id, sha)
        // A build (or the wait for one): the run stays Preparing, its agent_build_id shows which build to follow (agentbuild:<id>).
        val agent = try {
            agents.resolve(ctx, repo, workspace) { id -> writer.setAgent(run.id, id) }
        } catch (e: AgentException) {
            if (cancelReasonOf(ar) != "") return Outcome(RUN_CANCELLED, "")
            return Outcome(RUN_ERRORED, "agent: " + e.detail)
        }
        writer.setAgent(run.id, agent.id)
        if (cancelReasonOf(ar) != "") return Outcome(RUN_CANCELLED, "")
        // A build source: the agent of THIS commit is known now, so the params are checked against its graph (spec 04, Params validation).
        if (repo.agentSource == SOURCE_BUILD) {
            val bad = undeclaredNames(agents.declaredOf(agent.id), decodeParams(run.paramsJson))
            if (bad.isNotEmpty()) return Outcome(RUN_ERRORED, "invalid params: unknown params: " + bad.joinToString(", "))
        }
        return host(ctx, ar, run, repo, workspace, agent.path, sha)
    }

    // The agent half: socket, process, events, final status.
    // sha: the commit the checkout resolved (run.commitSha is empty for a run started without one).
    private fun host(ctx: Context, ar: ActiveRun, run: Run, repo: Repo, workspace: String, agentPath: String, sha: String): Outcome {
        val params = decodeParams(run.paramsJson)
        val sink = LogSink(run.id, home, writer, events)
        val agentLog = home + "/logs/" + run.id.toString() + "/agent.log"
        var handshaken = false
        // Called from the goroutine that runs serve(), in arrival order.
        var hostRef: RunHost? = null
        val onEvent: (Message) -> Unit = { m ->
            try {
                if (m is Hello) {
                    handshaken = true
                    writer.insertStages(run.id, m.graph)
                    writer.running(run.id)
                    // A cancel that came before the handshake could not reach the agent.
                    val r = cancelReasonOf(ar)
                    val h = hostRef
                    if (r != "" && h != null) h.cancel(r)
                } else if (m is StageStart) {
                    writer.stageStatus(run.id, m.stage, STAGE_RUNNING, now().unixMilli(), 0L)
                } else if (m is StageEnd) {
                    sink.endStage(m.stage)
                    writer.stageStatus(run.id, m.stage, stageStatusOf(m.status), 0L, now().unixMilli())
                } else if (m is Log) {
                    sink.append(m.stage, m.stream, m.line)
                }
            } catch (e: Exception) {
                writeErr("genki: run " + run.id.toString() + ": event: " + (e.message ?: "failed") + "\n")
            }
        }
        // The run id the agent labels its containers with is the database id (cleanup finds them by genki.run=<id>).
        // The requests of the run wait on reqCtx: a cancel, a timeout or the end of the run releases them.
        val (reqCtx, cancelRequests) = ctx.withCancel()
        mu.lock()
        ar.cancelRequests = cancelRequests
        val cancelledEarly = ar.cancelReason != ""
        mu.unlock()
        if (cancelledEarly) cancelRequests()
        val runHost = RunHost(RunConfig(run.id.toString(), params, workspace, listOf()), SentinelRequestHandler(run, requests, reqCtx, sha), onEvent)
        hostRef = runHost

        val args = mutableListOf<String>()
        val keys = params.keys.toList().sorted()
        for (k in keys) {
            args.add("--param")
            args.add(k + "=" + params[k])
        }
        val (hostCtx, cancelHost) = ctx.withCancel()
        val proc: AgentProcess
        try {
            proc = launcher.launch(AgentSpec(agentPath, args, agentEnv(runHost.socketPath), workspace, agentLog))
        } catch (e: Exception) {
            // Nobody will connect: serve() with a finished context releases the socket.
            cancelHost()
            cancelRequests()
            runHost.serve(hostCtx)
            sink.close()
            return Outcome(RUN_ERRORED, "agent: cannot start: " + (e.message ?: "failed"))
        }
        mu.lock()
        ar.host = runHost
        ar.proc = proc
        val early = ar.cancelReason
        mu.unlock()
        if (early != "") proc.escalateInBackground(termAfterMs, killAfterMs)

        val ended = Chan<Boolean>()
        // The timeout clock (spec 04: TimedOut sends cancel(reason=timeout)).
        go {
            select {
                onAfter(repo.runTimeoutS.seconds) { timeOut(ar) }
                onReceive(ended) { _ -> }
            }
        }
        // An agent that exits without ever connecting leaves serve() in accept(): stop waiting for it shortly after the process ended.
        proc.watchNeverConnected(NO_CONNECT_GRACE_MS, ended) { cancelHost() }

        val result = runHost.serve(hostCtx)
        ended.close()
        // A run that is lost leaves a process that may still be alive: terminate it now, then the usual grace.
        if (result.lost) proc.terminate()
        val code = proc.waitWithGrace(termAfterMs, killAfterMs)
        sink.close()
        cancelHost()
        cancelRequests()

        mu.lock()
        val cancelled = ar.cancelReason != ""
        val timedOut = ar.timedOut
        mu.unlock()
        if (timedOut) return Outcome(RUN_TIMED_OUT, "run exceeded " + repo.runTimeoutS.toString() + " s")
        if (result.status == "rejected") return Outcome(RUN_ERRORED, "protocol: " + result.reason)
        if (result.lost) {
            if (cancelled) return Outcome(RUN_CANCELLED, "")
            var msg = "connection lost: " + result.reason + " (agent exit " + code.toString() + ")"
            // Before the handshake no secret exists on either side: the agent's own complaint is safe to show.
            if (!handshaken) {
                val tail = tailOf(agentLog, 400)
                if (tail != "") msg = msg + ": " + tail
            }
            return Outcome(RUN_ERRORED, msg)
        }
        if (result.status == "succeeded") return Outcome(RUN_SUCCEEDED, "")
        if (result.status == "failed") return Outcome(RUN_FAILED, "")
        if (result.status == "cancelled") return Outcome(RUN_CANCELLED, "")
        return Outcome(RUN_ERRORED, "protocol: unknown run.end status " + result.status)
    }

    private fun timeOut(ar: ActiveRun) {
        mu.lock()
        ar.timedOut = true
        if (ar.cancelReason == "") ar.cancelReason = "timeout"
        val host = ar.host
        val proc = ar.proc
        val release = ar.cancelRequests
        mu.unlock()
        if (release != null) release()
        if (host != null) host.cancel("timeout")
        if (proc != null) proc.escalateInBackground(termAfterMs, killAfterMs)
    }
}

// Wire stage status (spec 03 stage.end) to the stored one.
fun stageStatusOf(wire: String): String = when (wire) {
    "pending" -> STAGE_PENDING
    "running" -> STAGE_RUNNING
    "waiting_input" -> STAGE_WAITING_INPUT
    "succeeded" -> STAGE_SUCCEEDED
    "failed" -> STAGE_FAILED
    "skipped" -> STAGE_SKIPPED
    "cancelled" -> STAGE_CANCELLED
    else -> STAGE_FAILED
}

// The last max bytes of a file, trimmed; "" when it cannot be read.
private fun tailOf(path: String, max: Int): String {
    val text = try {
        readText(path)
    } catch (e: Exception) {
        return ""
    }
    val t = text.trim()
    return if (t.length > max) t.substring(t.length - max) else t
}
