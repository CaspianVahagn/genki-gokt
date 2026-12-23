package genki.sentinel.store

import gokotlin.sql.*


// One api_token row. The plaintext token is never stored: tokenSha256 is the lookup key.
// repoId: null for a login token, else a repo token (spec 07). createdAt: null for tokens from before P9.
class ApiToken(
    val id: Long, val userId: Long, val label: String, val expiresAt: Long?, val lastUsedAt: Long?, val revokedAt: Long?,
    val repoId: Long? = null, val createdAt: Long? = null,
)

// A repo token with the name of its owner, for the list of a repo.
class OwnedToken(val token: ApiToken, val username: String)

private const val TOKEN_COLUMNS = "t.id, t.user_id, t.label, t.expires_at, t.last_used_at, t.revoked_at, t.repo_id, t.created_at"

class TokenRepo(private val store: Store) {
    fun create(userId: Long, tokenSha256: String, label: String, expiresAt: Long?, repoId: Long? = null, createdAt: Long? = null): ApiToken {
        val res = store.db.exec(
            "INSERT INTO api_token (user_id, token_sha256, label, expires_at, repo_id, created_at) VALUES (?, ?, ?, ?, ?, ?)",
            userId, tokenSha256, label, expiresAt, repoId, createdAt,
        )
        return ApiToken(res.lastInsertId(), userId, label, expiresAt, null, null, repoId, createdAt)
    }

    fun byHash(tokenSha256: String): ApiToken? {
        val l = query("WHERE t.token_sha256 = ?", tokenSha256)
        return if (l.isEmpty()) null else l[0]
    }

    fun listForUser(userId: Long): List<ApiToken> = query("WHERE t.user_id = ? ORDER BY t.id", userId)

    // The tokens of a repo that are not revoked (expired ones stay), newest first; before = exclusive id cursor.
    fun pageOfRepo(repoId: Long, limit: Long, before: Long?): List<OwnedToken> {
        return store.db.queryAll(
            "SELECT " + TOKEN_COLUMNS + ", u.username FROM api_token t JOIN user u ON u.id = t.user_id " +
                "WHERE t.repo_id = ? AND t.revoked_at IS NULL AND t.id < ? ORDER BY t.id DESC LIMIT ?",
            repoId, before ?: Long.MAX_VALUE, limit,
        ) {
            var id = 0L
            var uid = 0L
            var label = ""
            var exp: Long? = null
            var used: Long? = null
            var rev: Long? = null
            var repo: Long? = null
            var created: Long? = null
            var name = ""
            scan(ptr(id), ptr(uid), ptr(label), ptr(exp), ptr(used), ptr(rev), ptr(repo), ptr(created), ptr(name))
            OwnedToken(ApiToken(id, uid, label, exp, used, rev, repo, created), name)
        }
    }

    // True when a token of this repo that was not revoked yet is now. A login token or another repo's token is never touched.
    fun revokeOfRepo(repoId: Long, id: Long, at: Long): Boolean {
        val res = store.db.exec("UPDATE api_token SET revoked_at = ? WHERE id = ? AND repo_id = ? AND revoked_at IS NULL", at, id, repoId)
        return res.rowsAffected() > 0L
    }

    fun touch(id: Long, at: Long) {
        store.db.exec("UPDATE api_token SET last_used_at = ? WHERE id = ?", at, id)
    }

    fun revoke(id: Long, at: Long) {
        store.db.exec("UPDATE api_token SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL", at, id)
    }

    private fun query(where: String, arg: Any?): List<ApiToken> {
        return store.db.queryAll("SELECT " + TOKEN_COLUMNS + " FROM api_token t " + where, arg) {
            var id = 0L
            var uid = 0L
            var label = ""
            var exp: Long? = null
            var used: Long? = null
            var rev: Long? = null
            var repo: Long? = null
            var created: Long? = null
            scan(ptr(id), ptr(uid), ptr(label), ptr(exp), ptr(used), ptr(rev), ptr(repo), ptr(created))
            ApiToken(id, uid, label, exp, used, rev, repo, created)
        }
    }
}
