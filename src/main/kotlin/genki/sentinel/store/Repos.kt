package genki.sentinel.store

import gokotlin.GoName
import go.database.sql.Rows
import go.time.now
import gokotlin.sql.*

data class User(val id: Long, val username: String, val passwordHash: String, val isAdmin: Boolean, val disabled: Boolean, val createdAt: Long)

data class Repo(
    val id: Long,
    val name: String,
    val url: String,
    val defaultBranch: String,
    val pipelineDir: String,
    val agentSource: String,
    val pinnedAgentId: Long?,
    val gitCredentialSecret: String?,
    val nextRunNumber: Long,
    val allowConcurrent: Boolean,
    val runTimeoutS: Long,
    val keepFailedWorkspace: Boolean,
)

class UserRepo(private val store: Store) {
    // Username is stored as given; the column is COLLATE NOCASE UNIQUE, so "Alice" and "alice" collide.
    fun create(username: String, passwordHash: String, isAdmin: Boolean = false): User {
        val ts = now().unixMilli()
        val res = store.db.exec(
            "INSERT INTO user (username, password_hash, is_admin, created_at) VALUES (?, ?, ?, ?)",
            username, passwordHash, if (isAdmin) 1 else 0, ts,
        )
        return User(res.lastInsertId(), username, passwordHash, isAdmin, false, ts)
    }

    fun byUsername(username: String): User? = one(USER_COLUMNS + " WHERE username = ?", username)

    fun byId(id: Long): User? = one(USER_COLUMNS + " WHERE id = ?", id)

    fun count(): Long {
        return store.db.queryValue<Long>("SELECT COUNT(*) FROM user")
    }

    // Newest first; before = exclusive id cursor (null: from the top).
    fun list(limit: Long, before: Long?): List<User> {
        return store.db.queryAll(USER_COLUMNS + " WHERE id < ? ORDER BY id DESC LIMIT ?", before ?: Long.MAX_VALUE, limit) { readUser(this) }
    }

    fun setDisabled(id: Long, disabled: Boolean) {
        store.db.exec("UPDATE user SET disabled = ? WHERE id = ?", if (disabled) 1 else 0, id)
    }

    fun setAdmin(id: Long, isAdmin: Boolean) {
        store.db.exec("UPDATE user SET is_admin = ? WHERE id = ?", if (isAdmin) 1 else 0, id)
    }

    fun setPasswordHash(id: Long, passwordHash: String) {
        store.db.exec("UPDATE user SET password_hash = ? WHERE id = ?", passwordHash, id)
    }

    private fun one(sql: String, arg: Any?): User? {
        return store.db.queryFirstOrNull(sql, arg) { readUser(this) }
    }

    private fun readUser(rows: Rows): User {
        var id = 0L
        var name = ""
        var hash = ""
        var admin = 0L
        var disabled = 0L
        var created = 0L
        rows.scan(ptr(id), ptr(name), ptr(hash), ptr(admin), ptr(disabled), ptr(created))
        return User(id, name, hash, admin != 0L, disabled != 0L, created)
    }
}

private const val USER_COLUMNS = "SELECT id, username, password_hash, is_admin, disabled, created_at FROM user"

class RepoRepo(private val store: Store) {
    fun create(name: String, url: String, defaultBranch: String = "main"): Repo {
        val res = store.db.exec("INSERT INTO repo (name, url, default_branch) VALUES (?, ?, ?)", name, url, defaultBranch)
        return get(res.lastInsertId())!!
    }

    // All settings the REST API can set at creation. Go name: the exported surface needs one name per overload (api.txt).
    @GoName("CreateWithSettings")
    fun create(name: String, url: String, defaultBranch: String, agentSource: String, allowConcurrent: Boolean, runTimeoutS: Long, gitCredentialSecret: String? = null): Repo {
        val res = store.db.exec(
            "INSERT INTO repo (name, url, default_branch, agent_source, allow_concurrent, run_timeout_s, git_credential_secret) VALUES (?, ?, ?, ?, ?, ?, ?)",
            name, url, defaultBranch, agentSource, if (allowConcurrent) 1 else 0, runTimeoutS, gitCredentialSecret,
        )
        return get(res.lastInsertId())!!
    }

    fun get(id: Long): Repo? {
        val l = query(REPO_COLUMNS + " WHERE id = ?", id)
        return if (l.isEmpty()) null else l[0]
    }

    // By name, for tests and plugins.
    fun list(): List<Repo> = query(REPO_COLUMNS + " ORDER BY name")

    // Newest first with an exclusive id cursor. userId == null: every repo; else only repos the user is a member of.
    fun page(userId: Long?, limit: Long, before: Long?): List<Repo> {
        val b = before ?: Long.MAX_VALUE
        if (userId == null) return query(REPO_COLUMNS + " WHERE id < ? ORDER BY id DESC LIMIT ?", b, limit)
        return query(
            REPO_COLUMNS + " WHERE id < ? AND id IN (SELECT repo_id FROM repo_member WHERE user_id = ?) ORDER BY id DESC LIMIT ?",
            b, userId, limit,
        )
    }

    // Writes the editable settings of r (id selects the row).
    fun update(r: Repo) {
        store.db.exec(
            "UPDATE repo SET name = ?, url = ?, default_branch = ?, agent_source = ?, allow_concurrent = ?, run_timeout_s = ?, git_credential_secret = ? WHERE id = ?",
            r.name, r.url, r.defaultBranch, r.agentSource, if (r.allowConcurrent) 1 else 0, r.runTimeoutS, r.gitCredentialSecret, r.id,
        )
    }

    // Pins an agent_build of this repo (the caller checks ownership and Ready). Spec 05: pinned_agent_id.
    fun setPinned(repoId: Long, agentId: Long) {
        store.db.exec("UPDATE repo SET pinned_agent_id = ? WHERE id = ?", agentId, repoId)
    }

    fun delete(id: Long): Boolean {
        val res = store.db.exec("DELETE FROM repo WHERE id = ?", id)
        return res.rowsAffected() > 0L
    }

    // Owning repo of a run / an agent build, for topic authorization; null when it does not exist.
    fun repoIdOfRun(runId: Long): Long? = scalar("SELECT repo_id FROM run WHERE id = ?", runId)

    fun repoIdOfAgentBuild(buildId: Long): Long? = scalar("SELECT repo_id FROM agent_build WHERE id = ?", buildId)

    private fun scalar(sql: String, arg: Long): Long? {
        return store.db.queryValueOrNull<Long>(sql, arg)
    }

    private fun query(sql: String, vararg args: Any?): List<Repo> {
        return store.db.queryAll(sql, *args) {
            var id = 0L
            var name = ""
            var url = ""
            var branch = ""
            var dir = ""
            var source = ""
            var pinned: Long? = null
            var cred: String? = null
            var nextRun = 0L
            var concurrent = 0L
            var timeout = 0L
            var keep = 0L
            scan(ptr(id), ptr(name), ptr(url), ptr(branch), ptr(dir), ptr(source), ptr(pinned), ptr(cred), ptr(nextRun), ptr(concurrent), ptr(timeout), ptr(keep))
            Repo(
                id, name, url, branch, dir, source,
                pinned,
                cred,
                nextRun, concurrent != 0L, timeout, keep != 0L,
            )
        }
    }
}

private const val REPO_COLUMNS = "SELECT id, name, url, default_branch, pipeline_dir, agent_source, pinned_agent_id, git_credential_secret, " +
    "next_run_number, allow_concurrent, run_timeout_s, keep_failed_workspace FROM repo"
