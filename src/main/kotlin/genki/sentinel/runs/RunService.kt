package genki.sentinel.runs

import genki.protocol.StageNode
import genki.sentinel.store.*
import gokotlin.json.decodeJson

// What the REST and WebSocket layers use of the run machinery (spec 08 Runs resources, spec 04 Trigger -> queue).
// A failure with its HTTP answer: 400 bad ref, 404 no such run or stage, 409 the run is not in a state for it.
class RunException(val status: Int, val code: String, val detail: String) : Exception(detail)

class RunService(
    private val home: String,
    private val repos: RepoRepo,
    private val runs: RunRepo,
    private val stages: StageRunRepo,
    private val writer: RunWriter,
    private val scheduler: Scheduler,
    private val supervisor: Supervisor,
    // The agent builds: the snapshot carries the graph of the run's agent. null (tests): an empty graph.
    private val builds: AgentBuildRepo? = null,
    // Input requests (P4-03): the REST answer goes through the broker; null (tests): no input.
    private val inputs: InputRepo? = null,
    private val broker: InputBroker? = null,
) {
    // Manual trigger: a Queued run with the next number of the repo, put on the queue. ref "" = the repo's default branch.
    fun start(repo: Repo, ref: String, params: Map<String, String>, startedBy: Long?): Run {
        val r = if (ref == "") repo.defaultBranch else ref
        if (!validRef(r)) throw RunException(400, "bad_request", "ref must not be empty, start with '-' or contain whitespace or control characters")
        checkParams(repo, params)
        val run = writer.createRun(repo.id, r, params, startedBy, null, "")
        scheduler.enqueue(run.id, repo.id)
        return run
    }

    // A trigger fired (spec 04 Trigger details): the same path as a manual start, with trigger_id and no started_by. sha "" = checkout resolves the ref.
    // kind ("poll" / "cron") is shown on the run (RunDto.triggerKind). Params the pipeline does not declare: the run is created and ends Errored (spec 04).
    fun startFromTrigger(repo: Repo, ref: String, sha: String, params: Map<String, String>, triggerId: Long, kind: String = ""): Run {
        if (!validRef(ref)) throw RunException(400, "bad_request", "bad ref")
        if (sha != "" && !validSha(sha)) throw RunException(400, "bad_request", "bad commit sha")
        val run = writer.createRun(repo.id, ref, params, null, null, sha, triggerId, kind)
        return enqueueChecked(repo, run, params)
    }

    // A plugin TriggerSource emitted a request (spec 10): the same path, no trigger row, `kind` ("plugin:<source kind>") shown on the run.
    fun startFromPlugin(repo: Repo, ref: String, sha: String, params: Map<String, String>, kind: String): Run {
        val r = if (ref == "") repo.defaultBranch else ref
        if (!validRef(r)) throw RunException(400, "bad_request", "bad ref")
        if (sha != "" && !validSha(sha)) throw RunException(400, "bad_request", "bad commit sha")
        val run = writer.createRun(repo.id, r, params, null, null, sha, null, kind)
        return enqueueChecked(repo, run, params)
    }

    // A new run of the same commit and params; rerun_of points at the original.
    fun rerun(repo: Repo, original: Run, startedBy: Long?): Run {
        checkParams(repo, decodeParams(original.paramsJson))
        val run = writer.createRun(repo.id, original.ref, decodeParams(original.paramsJson), startedBy, original.id, original.commitSha)
        scheduler.enqueue(run.id, repo.id)
        return run
    }

    // The param names the repo's pipeline declares, known at enqueue only for an upload source (the graph of its pinned Ready agent: the one that will
    // run). A build source's agent depends on the commit being run, so its params are checked by the Supervisor after resolve (spec 04). null = not known:
    // every param is accepted here (no pin yet, an agent that predates `params`).
    fun declaredParams(repo: Repo): List<String>? {
        val repoBuilds = builds ?: return null
        if (repo.agentSource != SOURCE_UPLOAD) return null
        val pinned = repo.pinnedAgentId ?: return null
        val build = repoBuilds.get(pinned) ?: return null
        if (build.status != STATUS_READY || build.repoId != repo.id) return null
        return genki.sentinel.agents.graphParams(build.graphJson)
    }

    // The sorted names of params that the pipeline does not declare; empty when all are declared or the graph is not known.
    fun undeclaredParams(repo: Repo, params: Map<String, String>): List<String> =
        genki.sentinel.agents.undeclaredNames(declaredParams(repo), params)

    // Manual starts and reruns: a param the pipeline does not declare is a 400 invalid_params naming them.
    private fun checkParams(repo: Repo, params: Map<String, String>) {
        val bad = undeclaredParams(repo, params)
        if (bad.isNotEmpty()) throw RunException(400, "invalid_params", "unknown params: " + bad.joinToString(", "))
    }

    // Trigger and plugin starts: the run exists (so the failure is visible in the list) and ends Errored when a param is not declared, else it is queued.
    private fun enqueueChecked(repo: Repo, run: Run, params: Map<String, String>): Run {
        val bad = undeclaredParams(repo, params)
        if (bad.isEmpty()) {
            scheduler.enqueue(run.id, repo.id)
            return run
        }
        writer.failQueued(run.id, "invalid params: unknown params: " + bad.joinToString(", "))
        return runs.get(run.id) ?: run
    }

    // Queued: cancelled on the spot. Active: the supervisor cancels it (the run ends when the agent has acknowledged). Ended: 409.
    fun cancel(run: Run): Run {
        if (!writer.cancelQueued(run.id) && !supervisor.cancel(run.id, "cancelled")) {
            val now = runs.get(run.id)
            if (now != null && isFinishedRun(now.status)) throw RunException(409, "conflict", "the run has finished")
        }
        return runs.get(run.id) ?: run
    }

    fun get(repoId: Long, number: Long): Run? = runs.byNumber(repoId, number)

    fun list(repoId: Long, limit: Long, before: Long?): List<Run> = runs.page(repoId, limit, before)

    fun snapshot(runId: Long): RunSnapshot? {
        val run = runs.get(runId) ?: return null
        val out = mutableListOf<StageDto>()
        for (s in stages.list(runId)) out.add(toStageDto(s))
        val open = mutableListOf<InputDto>()
        val repo = inputs
        if (repo != null) for (i in repo.openFor(runId)) open.add(toInputDto(i))
        return RunSnapshot(toRunDto(run), out, graphOf(run), open)
    }

    // POST .../input/:reqId: a maintainer answers an open request of the run. 404: no such request of this run; 409: it is answered already.
    fun answerInput(run: Run, reqId: Long, approve: Boolean, userId: Long): InputDto {
        val b = broker ?: throw RunException(404, "not_found", "no such input request")
        val repo = inputs ?: throw RunException(404, "not_found", "no such input request")
        val i = repo.get(reqId)
        if (i == null || i.runId != run.id) throw RunException(404, "not_found", "no such input request")
        if (!b.answer(i, approve, userId)) throw RunException(409, "conflict", "the input request is answered already or timed out")
        return toInputDto(repo.get(reqId) ?: i)
    }

    // The graph the run's agent describes (graph_json of its build); an empty node when the run has no agent yet or the JSON is not a graph.
    private fun graphOf(run: Run): StageNode {
        val id = run.agentBuildId ?: return StageNode()
        val b = builds?.get(id) ?: return StageNode()
        val g = StageNode()
        try {
            b.graphJson.decodeJson(g)
        } catch (e: Exception) {
            return StageNode()
        }
        return g
    }

    // The WebSocket backfill: the lines with n > after of the stage's file, whether or not the stage row exists yet.
    fun backfill(runId: Long, stage: String, after: Long): List<LogLine> =
        readLogLines(home + "/" + stageLogPath(runId, stage), after, Long.MAX_VALUE)

    // The lines of a stage log with n > after, from the file. null: the run has no such stage.
    fun logLines(runId: Long, stage: String, after: Long, limit: Long): List<LogLine>? {
        val s = stages.get(runId, stage) ?: return null
        return readLogLines(home + "/" + s.logPath, after, limit)
    }
}
