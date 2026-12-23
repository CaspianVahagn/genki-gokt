package genki.sentinel.store

import go.time.now
import gokotlin.sql.*

// Input requests of a run (spec 04 Running <-> WaitingInput, spec 11 INPUT_REQUEST). answeredAt: unix ms, 0 = not answered.
const val INPUT_OPEN = "open"
const val INPUT_APPROVED = "approved"
const val INPUT_REJECTED = "rejected"
const val INPUT_TIMEOUT = "timeout"
const val INPUT_CANCELLED = "cancelled"

class InputRequest(
    val id: Long,
    val runId: Long,
    val stage: String,
    val prompt: String,
    val status: String,
    val answeredBy: Long?,
    val answeredAt: Long,
)

class InputRepo(private val store: Store) {
    fun open(runId: Long, stage: String, prompt: String): InputRequest {
        val res = store.db.exec("INSERT INTO input_request (run_id, stage, prompt, status) VALUES (?, ?, ?, 'open')", runId, stage, prompt)
        return get(res.lastInsertId())!!
    }

    fun get(id: Long): InputRequest? {
        val l = query(COLUMNS + " WHERE id = ?", id)
        return if (l.isEmpty()) null else l[0]
    }

    // The open requests of a run, oldest first.
    fun openFor(runId: Long): List<InputRequest> = query(COLUMNS + " WHERE run_id = ? AND status = 'open' ORDER BY id", runId)

    // open -> status, once. false: it was answered already (an answer and a timeout of the same request have exactly one winner).
    fun close(id: Long, status: String, answeredBy: Long?): Boolean {
        val res = store.db.exec(
            "UPDATE input_request SET status = ?, answered_by = ?, answered_at = ? WHERE id = ? AND status = 'open'",
            status, answeredBy, now().unixMilli(), id,
        )
        return res.rowsAffected() > 0L
    }

    private fun query(sql: String, vararg args: Any?): List<InputRequest> {
        return store.db.queryAll(sql, *args) {
            var id = 0L
            var runId = 0L
            var stage = ""
            var prompt = ""
            var status = ""
            var by: Long? = null
            var at: Long? = null
            scan(ptr(id), ptr(runId), ptr(stage), ptr(prompt), ptr(status), ptr(by), ptr(at))
            InputRequest(id, runId, stage, prompt, status, by, at ?: 0L)
        }
    }
}

private const val COLUMNS = "SELECT id, run_id, stage, prompt, status, answered_by, answered_at FROM input_request"
