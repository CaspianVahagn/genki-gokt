package genki.sentinel.auth

import genki.sentinel.store.ApiToken
import genki.sentinel.store.OwnedToken
import genki.sentinel.store.TokenRepo
import genki.sentinel.store.User
import genki.sentinel.store.UserRepo
import go.crypto.sha256.sum256
import go.encoding.base64.rawURLEncoding
import go.encoding.hex.encodeToString
import go.time.now

const val TOKEN_PREFIX = "gk_"
const val LAST_USED_THROTTLE_MS = 60000L

fun sha256Hex(s: String): String = encodeToString(sum256(s.toByteArray()))

// gk_ + 32 random bytes, base64url without padding.
fun newToken(): String = TOKEN_PREFIX + rawURLEncoding.encodeToString(randomBytes(32))

class IssuedToken(val token: String, val user: User)

// Who an active token belongs to; repoId != null: it is a repo token and may only do what spec 07 "Repo tokens" allows.
class Authenticated(val user: User, val repoId: Long?)

// The answer of createRepoToken: the plaintext (the only time it exists) and the row.
class NewRepoToken(val token: String, val row: ApiToken)

const val DAY_MS = 86400000L

// Login and bearer-token authentication. Spec: docs/spec/07-users-auth.md. clock = unix milliseconds (injected for tests).
class TokenService(
    private val users: UserRepo,
    private val tokens: TokenRepo,
    private val clock: () -> Long = { now().unixMilli() },
) {
    // The token (plaintext, once) or null for unknown user / disabled user / wrong password. All three do the same argon2 work.
    fun login(username: String, password: String, label: String, expiresAt: Long? = null): IssuedToken? {
        val user = users.byUsername(username)
        if (user == null) {
            verifyDummy(password)
            return null
        }
        val ok = verifyPassword(password, user.passwordHash)
        if (!ok || user.disabled) return null
        val token = newToken()
        tokens.create(user.id, sha256Hex(token), label, expiresAt, null, clock())
        return IssuedToken(token, user)
    }

    // A token for one repo, owned by userId. expiresInDays 0 = never. The caller has authorized and validated.
    fun createRepoToken(userId: Long, repoId: Long, label: String, expiresInDays: Long): NewRepoToken {
        val t = clock()
        val expiresAt: Long? = if (expiresInDays == 0L) null else t + expiresInDays * DAY_MS
        val token = newToken()
        return NewRepoToken(token, tokens.create(userId, sha256Hex(token), label, expiresAt, repoId, t))
    }

    // The repo's tokens that are not revoked, newest first.
    fun listOfRepo(repoId: Long, limit: Long, before: Long?): List<OwnedToken> = tokens.pageOfRepo(repoId, limit, before)

    // True when a token of the repo was revoked.
    fun revokeRepoToken(repoId: Long, id: Long): Boolean = tokens.revokeOfRepo(repoId, id, clock())

    // The owner (and repo, for a repo token) of an active token, or null: unknown, expired, revoked, or the user is disabled. last_used_at moves at most once a minute.
    fun authenticate(token: String): Authenticated? {
        if (!token.startsWith(TOKEN_PREFIX)) return null
        val row = tokens.byHash(sha256Hex(token)) ?: return null
        val t = clock()
        if (row.revokedAt != null) return null
        val exp = row.expiresAt
        if (exp != null && exp <= t) return null
        val user = users.byId(row.userId) ?: return null
        if (user.disabled) return null
        val used = row.lastUsedAt
        if (used == null || t - used >= LAST_USED_THROTTLE_MS) tokens.touch(row.id, t)
        return Authenticated(user, row.repoId)
    }

    // True when an active token was revoked.
    fun revoke(token: String): Boolean {
        val row = tokens.byHash(sha256Hex(token)) ?: return false
        if (row.revokedAt != null) return false
        tokens.revoke(row.id, clock())
        return true
    }
}
