package genki.sentinel.store

import gokotlin.sql.*


// Spec: docs/spec/04-runs-and-triggers.md (Trigger details), docs/spec/11-data-model.md (TRIGGER).
const val TRIGGER_POLL = "poll"
const val TRIGGER_CRON = "cron"

// lastSeenSha: for a poll trigger a JSON object branch -> sha, "" = never polled. nextDueAt: unix ms, 0 = never due.
class Trigger(
    val id: Long,
    val repoId: Long,
    val kind: String,
    val spec: String,
    val paramsJson: String,
    val intervalS: Long,
    val lastSeenSha: String,
    val nextDueAt: Long,
    val enabled: Boolean,
    val lastError: String,
    val failCount: Long,
)

class TriggerRepo(private val store: Store) {
    fun create(repoId: Long, kind: String, spec: String, paramsJson: String, intervalS: Long, enabled: Boolean, nextDueAt: Long): Trigger {
        val res = store.db.exec(
            "INSERT INTO trigger (repo_id, kind, spec, params_json, interval_s, next_due_at, enabled) VALUES (?, ?, ?, ?, ?, ?, ?)",
            repoId, kind, spec, paramsJson, if (intervalS > 0L) intervalS else null, nextDueAt, if (enabled) 1 else 0,
        )
        return get(res.lastInsertId())!!
    }

    fun get(id: Long): Trigger? {
        val l = query(TRIGGER_COLUMNS + " WHERE id = ?", id)
        return if (l.isEmpty()) null else l[0]
    }

    // Newest first with an exclusive id cursor.
    fun list(repoId: Long, limit: Long, before: Long?): List<Trigger> =
        query(TRIGGER_COLUMNS + " WHERE repo_id = ? AND id < ? ORDER BY id DESC LIMIT ?", repoId, before ?: Long.MAX_VALUE, limit)

    // Every enabled trigger, the loop's work list.
    fun enabled(): List<Trigger> = query(TRIGGER_COLUMNS + " WHERE enabled = 1 ORDER BY id")

    // A PATCH: the new configuration, with the state that goes with it (seen shas, error, backoff) reset.
    fun update(id: Long, spec: String, paramsJson: String, intervalS: Long, enabled: Boolean, nextDueAt: Long, resetSeen: Boolean) {
        store.db.exec(
            "UPDATE trigger SET spec = ?, params_json = ?, interval_s = ?, enabled = ?, next_due_at = ?, " +
                "last_seen_sha = CASE WHEN ? = 1 THEN NULL ELSE last_seen_sha END, last_error = '', fail_count = 0 WHERE id = ?",
            spec, paramsJson, if (intervalS > 0L) intervalS else null, if (enabled) 1 else 0, nextDueAt, if (resetSeen) 1 else 0, id,
        )
    }

    fun setNextDue(id: Long, nextDueAt: Long) {
        store.db.exec("UPDATE trigger SET next_due_at = ? WHERE id = ?", nextDueAt, id)
    }

    // The result of a poll: seen = the new last_seen_sha JSON (null: unchanged), the error text and backoff exponent, the next due time.
    // Only applies while the trigger exists and is enabled (a disable or delete while the poll ran wins). false: it did not apply.
    fun recordPoll(id: Long, seen: String?, lastError: String, failCount: Long, nextDueAt: Long): Boolean {
        val res = store.db.exec(
            "UPDATE trigger SET last_seen_sha = COALESCE(?, last_seen_sha), last_error = ?, fail_count = ?, next_due_at = ? WHERE id = ? AND enabled = 1",
            seen, lastError, failCount, nextDueAt, id,
        )
        return res.rowsAffected() > 0L
    }

    fun delete(id: Long): Boolean {
        val res = store.db.exec("DELETE FROM trigger WHERE id = ?", id)
        return res.rowsAffected() > 0L
    }

    private fun query(sql: String, vararg args: Any?): List<Trigger> {
        return store.db.queryAll(sql, *args) {
            var id = 0L
            var repoId = 0L
            var kind = ""
            var spec = ""
            var params = ""
            var interval: Long? = null
            var seen: String? = null
            var due: Long? = null
            var enabled = 0L
            var err = ""
            var fails = 0L
            scan(ptr(id), ptr(repoId), ptr(kind), ptr(spec), ptr(params), ptr(interval), ptr(seen), ptr(due), ptr(enabled), ptr(err), ptr(fails))
            Trigger(
                id, repoId, kind, spec, params,
                interval ?: 0L,
                seen ?: "",
                due ?: 0L,
                enabled != 0L, err, fails,
            )
        }
    }
}

private const val TRIGGER_COLUMNS = "SELECT id, repo_id, kind, spec, params_json, interval_s, last_seen_sha, next_due_at, enabled, last_error, fail_count FROM trigger"
