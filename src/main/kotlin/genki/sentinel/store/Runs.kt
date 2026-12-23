package genki.sentinel.store

import go.database.sql.Rows
import go.time.now
import gokotlin.sql.*

// Spec: docs/spec/04-runs-and-triggers.md (Run states), docs/spec/11-data-model.md (RUN, STAGE_RUN).
// Run statuses are the state names of spec 04, stage statuses those of spec 02 (capitalized). Plain strings: the columns have no CHECK.
const val RUN_QUEUED = "Queued"
const val RUN_PREPARING = "Preparing"
const val RUN_RUNNING = "Running"
const val RUN_WAITING_INPUT = "WaitingInput"
const val RUN_SUCCEEDED = "Succeeded"
const val RUN_FAILED = "Failed"
const val RUN_CANCELLED = "Cancelled"
const val RUN_ERRORED = "Errored"
const val RUN_TIMED_OUT = "TimedOut"

const val STAGE_PENDING = "Pending"
const val STAGE_RUNNING = "Running"
const val STAGE_WAITING_INPUT = "WaitingInput"
const val STAGE_SUCCEEDED = "Succeeded"
const val STAGE_FAILED = "Failed"
const val STAGE_SKIPPED = "Skipped"
const val STAGE_CANCELLED = "Cancelled"

// The runs that hold a slot (a supervisor owns them), and the end states.
val ACTIVE_RUN_STATUSES = listOf(RUN_PREPARING, RUN_RUNNING, RUN_WAITING_INPUT)

fun isFinishedRun(status: String): Boolean =
    status == RUN_SUCCEEDED || status == RUN_FAILED || status == RUN_CANCELLED || status == RUN_ERRORED || status == RUN_TIMED_OUT

// One run row. Nullable columns read as "" / 0 / null: times are unix milliseconds, 0 = not yet.
class Run(
    val id: Long,
    val repoId: Long,
    val number: Long,
    val agentBuildId: Long?,
    val triggerId: Long?,
    val startedBy: Long?,
    val rerunOf: Long?,
    val ref: String,
    val commitSha: String,
    val paramsJson: String,
    val status: String,
    val error: String,
    val queuedAt: Long,
    val startedAt: Long,
    val finishedAt: Long,
    // "plugin:<kind>" for a run a plugin TriggerSource started (no trigger row), else "" (spec 04).
    val triggerKind: String = "",
)

// The newest run of a repo: what the repo list shows.
class LatestRun(val id: Long, val number: Long, val status: String)

class StageRun(
    val id: Long,
    val runId: Long,
    val name: String,
    val parentPath: String,
    val ord: Long,
    val status: String,
    val lineCount: Long,
    val logPath: String,
    val startedAt: Long,
    val finishedAt: Long,
)

// Reads are free for everybody; the writes (create, transition, setCommit, setAgent) belong to the RunWriter goroutine (spec 11: single writer).
class RunRepo(private val store: Store) {
    // Allocates the next run number of the repo and inserts the Queued run, in one transaction.
    fun create(repoId: Long, ref: String, paramsJson: String, startedBy: Long?, rerunOf: Long?, commitSha: String, triggerId: Long? = null, triggerKind: String = ""): Run {
        val id = store.db.transaction {
            val number = queryValueOrNull<Long>("SELECT next_run_number FROM repo WHERE id = ?", repoId) ?: throw StoreException("no such repo: " + repoId.toString())
            exec("UPDATE repo SET next_run_number = ? WHERE id = ?", number + 1, repoId)
            exec(
                "INSERT INTO run (repo_id, number, trigger_id, started_by, rerun_of, ref, commit_sha, params_json, status, queued_at, trigger_kind) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                repoId, number, triggerId, startedBy, rerunOf, ref, if (commitSha == "") null else commitSha, paramsJson, RUN_QUEUED, now().unixMilli(), triggerKind,
            ).lastInsertId()
        }
        return get(id)!!
    }

    fun get(id: Long): Run? {
        val l = query(RUN_COLUMNS + " WHERE id = ?", id)
        return if (l.isEmpty()) null else l[0]
    }

    fun byNumber(repoId: Long, number: Long): Run? {
        val l = query(RUN_COLUMNS + " WHERE repo_id = ? AND number = ?", repoId, number)
        return if (l.isEmpty()) null else l[0]
    }

    // The runs of several repos (null: every repo), newest first with an exclusive id cursor: GET /api/runs (P8), one query.
    fun pageOfRepos(repoIds: List<Long>?, limit: Long, before: Long?): List<Run> {
        val b = before ?: Long.MAX_VALUE
        if (repoIds == null) return query(RUN_COLUMNS + " WHERE id < ? ORDER BY id DESC LIMIT ?", b, limit)
        if (repoIds.isEmpty()) return listOf()
        val args = mutableListOf<Any?>(b)
        for (id in repoIds) args.add(id)
        args.add(limit)
        return query(RUN_COLUMNS + " WHERE id < ? AND repo_id IN (" + repoIds.joinToString(",") { "?" } + ") ORDER BY id DESC LIMIT ?", *args.toTypedArray())
    }

    // Newest first with an exclusive id cursor.
    fun page(repoId: Long, limit: Long, before: Long?): List<Run> =
        query(RUN_COLUMNS + " WHERE repo_id = ? AND id < ? ORDER BY id DESC LIMIT ?", repoId, before ?: Long.MAX_VALUE, limit)

    // The newest run (highest id) of each given repo, in ONE query (a window function over the run table): repo id -> (number, status).
    // A repo without a run is not in the map. Used by GET /api/repos so the list needs no request per repo.
    fun latestPerRepo(repoIds: List<Long>): Map<Long, LatestRun> {
        val out = mutableMapOf<Long, LatestRun>()
        if (repoIds.isEmpty()) return out
        val marks = repoIds.joinToString(",") { "?" }
        val args = mutableListOf<Any?>()
        for (id in repoIds) args.add(id)
        store.db.forEachRow(
            "SELECT repo_id, id, number, status FROM (SELECT repo_id, id, number, status, ROW_NUMBER() OVER (PARTITION BY repo_id ORDER BY id DESC) AS rn " +
                "FROM run WHERE repo_id IN (" + marks + ")) WHERE rn = 1",
            *args.toTypedArray(),
        ) {
            var repoId = 0L
            var id = 0L
            var number = 0L
            var status = ""
            scan(ptr(repoId), ptr(id), ptr(number), ptr(status))
            out[repoId] = LatestRun(id, number, status)
        }
        return out
    }

    // Runs in any of the statuses, oldest queued first (the order the scheduler re-queues them in).
    fun withStatus(statuses: List<String>): List<Run> {
        val marks = statuses.joinToString(",") { "?" }
        val args = mutableListOf<Any?>()
        for (s in statuses) args.add(s)
        return query(RUN_COLUMNS + " WHERE status IN (" + marks + ") ORDER BY queued_at, id", *args.toTypedArray())
    }

    // Moves the run to `to` when its status is one of `from`. false: it was somewhere else (a cancel won the race).
    // started: sets started_at; finished: sets finished_at; error: replaces the error text when not empty.
    fun transition(id: Long, from: List<String>, to: String, error: String, started: Long, finished: Long): Boolean {
        val marks = from.joinToString(",") { "?" }
        val args = mutableListOf<Any?>(to, if (error == "") null else error, started, started, finished, finished, id)
        for (s in from) args.add(s)
        val res = store.db.exec(
            "UPDATE run SET status = ?, error = COALESCE(?, error), started_at = CASE WHEN ? > 0 THEN ? ELSE started_at END, finished_at = CASE WHEN ? > 0 THEN ? ELSE finished_at END " +
                "WHERE id = ? AND status IN (" + marks + ")",
            *args.toTypedArray(),
        )
        return res.rowsAffected() > 0L
    }

    fun setCommit(id: Long, sha: String) {
        store.db.exec("UPDATE run SET commit_sha = ? WHERE id = ?", sha, id)
    }

    fun setAgent(id: Long, agentBuildId: Long) {
        store.db.exec("UPDATE run SET agent_build_id = ? WHERE id = ?", agentBuildId, id)
    }

    private fun query(sql: String, vararg args: Any?): List<Run> {
        return store.db.queryAll(sql, *args) {
            var id = 0L
            var repoId = 0L
            var number = 0L
            var agent: Long? = null
            var trigger: Long? = null
            var by: Long? = null
            var rerun: Long? = null
            var ref: String? = null
            var sha: String? = null
            var params = ""
            var status = ""
            var err: String? = null
            var queued = 0L
            var started: Long? = null
            var finished: Long? = null
            var kind = ""
            scan(ptr(id), ptr(repoId), ptr(number), ptr(agent), ptr(trigger), ptr(by), ptr(rerun), ptr(ref), ptr(sha), ptr(params), ptr(status), ptr(err), ptr(queued), ptr(started), ptr(finished), ptr(kind))
            Run(
                id, repoId, number,
                agent,
                trigger,
                by,
                rerun,
                ref ?: "",
                sha ?: "",
                params, status,
                err ?: "",
                queued,
                started ?: 0L,
                finished ?: 0L,
                kind,
            )
        }
    }
}

private const val RUN_COLUMNS = "SELECT id, repo_id, number, agent_build_id, trigger_id, started_by, rerun_of, ref, commit_sha, params_json, status, error, " +
    "queued_at, started_at, finished_at, trigger_kind FROM run"

class StageRunRepo(private val store: Store) {
    // Inserts the stage unless the run already has it (a stage.start of a post block the graph did not list).
    fun insertIfMissing(runId: Long, name: String, parentPath: String, ord: Long, status: String, logPath: String) {
        store.db.exec(
            "INSERT INTO stage_run (run_id, name, parent_path, ord, status, log_path) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (run_id, name) DO NOTHING",
            runId, name, parentPath, ord, status, logPath,
        )
    }

    fun get(runId: Long, name: String): StageRun? {
        val l = query(STAGE_COLUMNS + " WHERE run_id = ? AND name = ?", runId, name)
        return if (l.isEmpty()) null else l[0]
    }

    // In graph order.
    fun list(runId: Long): List<StageRun> = query(STAGE_COLUMNS + " WHERE run_id = ? ORDER BY ord, id", runId)

    // started / finished: unix ms, 0 leaves the column as it is.
    fun setStatus(runId: Long, name: String, status: String, started: Long, finished: Long) {
        store.db.exec(
            "UPDATE stage_run SET status = ?, started_at = CASE WHEN ? > 0 THEN ? ELSE started_at END, finished_at = CASE WHEN ? > 0 THEN ? ELSE finished_at END " +
                "WHERE run_id = ? AND name = ?",
            status, started, started, finished, finished, runId, name,
        )
    }

    fun setLineCount(runId: Long, name: String, n: Long) {
        store.db.exec("UPDATE stage_run SET line_count = ? WHERE run_id = ? AND name = ?", n, runId, name)
    }

    // The run is over: a stage still Pending or Running ends as `running` / `pending` say.
    fun closeOpen(runId: Long, runningTo: String, pendingTo: String, finished: Long) {
        store.db.exec(
            "UPDATE stage_run SET status = ?, finished_at = ? WHERE run_id = ? AND status IN (?, ?)",
            runningTo, finished, runId, STAGE_RUNNING, STAGE_WAITING_INPUT,
        )
        store.db.exec("UPDATE stage_run SET status = ?, finished_at = ? WHERE run_id = ? AND status = ?", pendingTo, finished, runId, STAGE_PENDING)
    }

    private fun query(sql: String, vararg args: Any?): List<StageRun> {
        return store.db.queryAll(sql, *args) { readStage(this) }
    }

    private fun readStage(rows: Rows): StageRun {
        var id = 0L
        var runId = 0L
        var name = ""
        var parent = ""
        var ord = 0L
        var status = ""
        var lines = 0L
        var log: String? = null
        var started: Long? = null
        var finished: Long? = null
        rows.scan(ptr(id), ptr(runId), ptr(name), ptr(parent), ptr(ord), ptr(status), ptr(lines), ptr(log), ptr(started), ptr(finished))
        return StageRun(id, runId, name, parent, ord, status, lines, log ?: "", started ?: 0L, finished ?: 0L)
    }
}

private const val STAGE_COLUMNS = "SELECT id, run_id, name, parent_path, ord, status, line_count, log_path, started_at, finished_at FROM stage_run"
