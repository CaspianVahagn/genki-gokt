package genki.sentinel.runs

import genki.dsl.writeErr
import genki.protocol.StageNode
import genki.sentinel.store.*
import go.time.now

// The one goroutine that writes run and stage status (spec 11: single writer). Everything else sends it an operation and, where it needs the
// answer, waits: the order of the writes is the order of the sends, and every write is followed by its event, so the event stream never
// shows a state older than the one the database holds.
private class WriteOp(val apply: () -> Unit, val done: Chan<Boolean>?, val stop: Boolean)

// One leaf stage of the graph: its name and the containers around it ("sequence/parallel").
class FlatStage(val name: String, val parentPath: String, val ord: Long)

// The stages of a graph in order. A stage is a leaf; "sequence" and "parallel" nodes are the containers (spec 02, describe()).
fun flattenStages(root: StageNode): List<FlatStage> {
    val out = mutableListOf<FlatStage>()
    flattenInto(root, "", out)
    return out
}

private fun flattenInto(n: StageNode, path: String, out: MutableList<FlatStage>) {
    if (n.children.isEmpty() && !n.parallel && n.name != "sequence") {
        out.add(FlatStage(n.name, path, out.size.toLong()))
        return
    }
    val here = if (path == "") n.name else path + "/" + n.name
    for (c in n.children) flattenInto(c, here, out)
}

// The log file of a stage, relative to the data dir: logs/<runId>/<stage>.ndjson (spec 11). Characters outside [A-Za-z0-9._-] become '_'.
fun stageLogPath(runId: Long, stage: String): String {
    val sb = StringBuilder()
    for (ch in stage) {
        val ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '.' || ch == '-' || ch == '_'
        sb.append(if (ok) ch else '_')
    }
    return "logs/" + runId.toString() + "/" + sb.toString() + ".ndjson"
}

class RunWriter(
    private val runs: RunRepo,
    private val stages: StageRunRepo,
    private val events: EventSink,
    // The input requests (P4-03); null: the run machinery of tests that never ask for input.
    private val inputs: InputRepo? = null,
) {
    private val ops = Chan<WriteOp>(1024)
    private val ended = Chan<Boolean>()

    init {
        go { loop() }
    }

    private fun loop() {
        var alive = true
        while (alive) {
            val op = ops.receive()
            if (op.stop) {
                alive = false
            } else {
                try {
                    op.apply()
                } catch (e: Exception) {
                    writeErr("genki: run writer: " + (e.message ?: "write failed") + "\n")
                }
            }
            val d = op.done
            if (d != null) d.send(true)
        }
        ended.close()
    }

    // Queues the write and returns.
    private fun submit(block: () -> Unit) {
        ops.send(WriteOp(block, null, false))
    }

    // Queues the write and waits until it has been applied (and its events published).
    private fun call(block: () -> Unit) {
        val done = Chan<Boolean>(1)
        ops.send(WriteOp(block, done, false))
        done.receive()
    }

    // Waits for every write queued before this call.
    fun sync() {
        call { }
    }

    // Applies what is queued, then ends the goroutine. Writes after stop() would block: stop only at shutdown.
    fun stop() {
        val done = Chan<Boolean>(1)
        ops.send(WriteOp({ }, done, true))
        done.receive()
        ended.receive()
    }

    // A new Queued run with the next run number of the repo (spec 04 "Enqueue").
    fun createRun(repoId: Long, ref: String, params: Map<String, String>, startedBy: Long?, rerunOf: Long?, commitSha: String, triggerId: Long? = null, triggerKind: String = ""): Run {
        var created: Run? = null
        var failure: Exception? = null
        call {
            try {
                val r = runs.create(repoId, ref, encodeParams(params), startedBy, rerunOf, commitSha, triggerId, triggerKind)
                created = r
                publishRun(r)
            } catch (e: Exception) {
                failure = e
            }
        }
        val f = failure
        if (f != null) throw f
        return created!!
    }

    // Queued -> Preparing. false: the run is not Queued any more (cancelled while it waited).
    fun begin(runId: Long): Boolean = transition(runId, listOf(RUN_QUEUED), RUN_PREPARING, "")

    // Preparing -> Running (welcome sent).
    fun running(runId: Long): Boolean = transition(runId, listOf(RUN_PREPARING), RUN_RUNNING, "")

    // Queued -> Cancelled. false: the run has left the queue.
    fun cancelQueued(runId: Long): Boolean = transition(runId, listOf(RUN_QUEUED), RUN_CANCELLED, "")

    // Queued -> Errored (invalid params, spec 04).
    fun failQueued(runId: Long, error: String): Boolean = transition(runId, listOf(RUN_QUEUED), RUN_ERRORED, error)

    // An active run (Preparing, Running, WaitingInput) ends in `status`. Its open stages end with it (spec 04). false: it had ended already.
    fun finish(runId: Long, status: String, error: String): Boolean {
        var ok = false
        call {
            val ts = now().unixMilli()
            ok = runs.transition(runId, ACTIVE_RUN_STATUSES, status, error, 0L, ts)
            if (ok) {
                val cancelled = status == RUN_CANCELLED || status == RUN_TIMED_OUT
                stages.closeOpen(runId, if (cancelled) STAGE_CANCELLED else STAGE_FAILED, if (cancelled) STAGE_CANCELLED else STAGE_SKIPPED, ts)
                // A request still open when the run ends (cancel, restart) is closed with it.
                if (inputs != null) {
                    for (i in inputs.openFor(runId)) {
                        if (inputs.close(i.id, INPUT_CANCELLED, null)) publishInput(i.id, "input.answered")
                    }
                }
                publishStages(runId)
                publishRunById(runId)
                publishFinished(runId)
            }
        }
        return ok
    }

    // A stage asks for approval (spec 04): the request row is inserted open, the run (and the stage) go WaitingInput, input.requested is published.
    fun openInput(runId: Long, stage: String, prompt: String): InputRequest {
        val repo = inputs ?: throw IllegalStateException("no input repo")
        var created: InputRequest? = null
        var failure: Exception? = null
        call {
            try {
                val i = repo.open(runId, stage, prompt)
                created = i
                // false when the run is WaitingInput already (another request is open) or was cancelled meanwhile: both fine.
                if (runs.transition(runId, listOf(RUN_RUNNING), RUN_WAITING_INPUT, "", 0L, 0L)) publishRunById(runId)
                if (stages.get(runId, stage)?.status == STAGE_RUNNING) {
                    stages.setStatus(runId, stage, STAGE_WAITING_INPUT, 0L, 0L)
                    publishStage(runId, stage)
                }
                publishInput(i.id, "input.requested")
            } catch (e: Exception) {
                failure = e
            }
        }
        val f = failure
        if (f != null) throw f
        return created!!
    }

    // open -> status (approved | rejected | timeout | cancelled). false: it was answered already. The run goes back to Running when it was the
    // last open request of the run and the run was not cancelled.
    fun closeInput(inputId: Long, status: String, answeredBy: Long?): Boolean {
        val repo = inputs ?: return false
        var won = false
        call {
            val i = repo.get(inputId)
            if (i != null && repo.close(inputId, status, answeredBy)) {
                won = true
                if (status != INPUT_CANCELLED && repo.openFor(i.runId).isEmpty()) {
                    if (runs.transition(i.runId, listOf(RUN_WAITING_INPUT), RUN_RUNNING, "", 0L, 0L)) publishRunById(i.runId)
                }
                if (status != INPUT_CANCELLED && stages.get(i.runId, i.stage)?.status == STAGE_WAITING_INPUT) {
                    var others = false
                    for (o in repo.openFor(i.runId)) if (o.stage == i.stage) others = true
                    if (!others) {
                        stages.setStatus(i.runId, i.stage, STAGE_RUNNING, 0L, 0L)
                        publishStage(i.runId, i.stage)
                    }
                }
                publishInput(inputId, "input.answered")
            }
        }
        return won
    }

    private fun publishInput(inputId: Long, type: String) {
        val i = inputs?.get(inputId) ?: return
        events.publish(runTopic(i.runId), type, encodeJson(toInputDto(i)))
    }

    fun setCommit(runId: Long, sha: String) {
        submit {
            runs.setCommit(runId, sha)
            publishRunById(runId)
        }
    }

    fun setAgent(runId: Long, agentBuildId: Long) {
        submit {
            runs.setAgent(runId, agentBuildId)
            publishRunById(runId)
        }
    }

    // Rows for the stages of the graph, all Pending.
    fun insertStages(runId: Long, graph: StageNode) {
        submit {
            for (s in flattenStages(graph)) {
                stages.insertIfMissing(runId, s.name, s.parentPath, s.ord, STAGE_PENDING, stageLogPath(runId, s.name))
            }
            publishStages(runId)
        }
    }

    // A stage changes status. started / finished: unix ms, 0 = leave. A stage the graph did not list (a post block) is inserted first.
    fun stageStatus(runId: Long, name: String, status: String, started: Long, finished: Long) {
        submit {
            if (stages.get(runId, name) == null) {
                stages.insertIfMissing(runId, name, "post", stages.list(runId).size.toLong(), STAGE_PENDING, stageLogPath(runId, name))
            }
            stages.setStatus(runId, name, status, started, finished)
            publishStage(runId, name)
        }
    }

    fun lineCount(runId: Long, name: String, n: Long) {
        submit {
            stages.setLineCount(runId, name, n)
            publishStage(runId, name)
        }
    }

    private fun transition(runId: Long, from: List<String>, to: String, error: String): Boolean {
        var ok = false
        call {
            val ts = now().unixMilli()
            ok = runs.transition(runId, from, to, error, if (to == RUN_PREPARING) ts else 0L, if (isFinishedRun(to)) ts else 0L)
            if (ok) {
                publishRunById(runId)
                if (isFinishedRun(to)) publishFinished(runId)
            }
        }
        return ok
    }

    private fun publishRunById(runId: Long) {
        val r = runs.get(runId) ?: return
        publishRun(r)
    }

    // run.finished: the final run DTO, after the last run.updated (spec 04 supervisor sequence), for clients that stop a spinner.
    private fun publishFinished(runId: Long) {
        val r = runs.get(runId) ?: return
        val json = encodeJson(toRunDto(r))
        events.publish(runTopic(r.id), "run.finished", json)
        events.publish(repoTopic(r.repoId), "run.finished", json)
    }

    private fun publishRun(r: Run) {
        val json = encodeJson(toRunDto(r))
        events.publish(runTopic(r.id), "run.updated", json)
        events.publish(repoTopic(r.repoId), "run.updated", json)
    }

    private fun publishStage(runId: Long, name: String) {
        val s = stages.get(runId, name) ?: return
        events.publish(runTopic(runId), "stage.updated", encodeJson(StageUpdated(runId, toStageDto(s))))
    }

    private fun publishStages(runId: Long) {
        for (s in stages.list(runId)) events.publish(runTopic(runId), "stage.updated", encodeJson(StageUpdated(runId, toStageDto(s))))
    }
}
