package genki.sentinel.api

import genki.sentinel.auth.Principal
import genki.sentinel.auth.WRITE
import genki.sentinel.store.ApiToken
import go.net.http.ServeMux
import gokotlin.GoTags
import gokotlin.http.*

// /api/repos/{id}/tokens: the repo tokens (spec 07 Repo tokens, spec 08). All three routes need maintainer; a repo token gets 403.
// The plaintext is in the 201 of the create call and nowhere else: not in lists, the audit trail or errors.
const val MAX_TOKEN_LABEL = 64
const val DEFAULT_TOKEN_DAYS = 90L
const val MAX_TOKEN_DAYS = 3650L

// Times are unix ms, null when never (createdAt: unknown).
@GoTags("json")
data class RepoTokenDto(
    val id: Long = 0,
    val repoId: Long = 0,
    val label: String = "",
    val user: String = "",
    val expiresAt: Long? = null,
    val lastUsedAt: Long? = null,
    val createdAt: Long? = null,
)

@GoTags("json")
data class CreatedRepoTokenDto(
    val id: Long = 0,
    val repoId: Long = 0,
    val label: String = "",
    val user: String = "",
    val expiresAt: Long? = null,
    val lastUsedAt: Long? = null,
    val createdAt: Long? = null,
    val token: String = "",
)

// expiresInDays: absent = 90, 0 = never, else 1 to 3650.
@GoTags("json")
data class CreateRepoTokenRequest(val label: String = "", val expiresInDays: Long? = null)

fun toRepoTokenDto(t: ApiToken, repoId: Long, user: String): RepoTokenDto =
    RepoTokenDto(t.id, repoId, t.label, user, t.expiresAt, t.lastUsedAt, t.createdAt)

// 1 to 64 characters, none of them a control character.
fun validTokenLabel(label: String): Boolean {
    val n = label.runeCount()
    if (n < 1 || n > MAX_TOKEN_LABEL) return false
    for (ch in label) {
        if (ch < ' ' || (ch >= '\u007f' && ch <= '\u009f')) return false
    }
    return true
}

fun ServeMux.tokensRoutes(deps: ApiDeps, svc: ApiServices) {
    val audit = svc.audit!!
    fun record(p: Principal, action: String, repoId: Long) {
        audit.append(actorOf(p), action, null, "", repoId, "ok")
    }
    post("/api/repos/{id}/tokens") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { p, repo ->
                val req = CreateRepoTokenRequest()
                if (readJson(w, r, req)) {
                    val days = req.expiresInDays ?: DEFAULT_TOKEN_DAYS
                    if (!validTokenLabel(req.label)) {
                        writeError(w, 400, "bad_request", "label is 1 to 64 characters without control characters")
                    } else if (days < 0L || days > MAX_TOKEN_DAYS) {
                        writeError(w, 400, "bad_request", "expiresInDays is 0 (never) or 1 to 3650")
                    } else {
                        val made = svc.tokens.createRepoToken(p.userId, repo.id, req.label, days)
                        record(p, "token.create", repo.id)
                        val t = made.row
                        w.json(CreatedRepoTokenDto(t.id, repo.id, t.label, p.username, t.expiresAt, t.lastUsedAt, t.createdAt, made.token), 201)
                    }
                }
            }
        }
    }
    get("/api/repos/{id}/tokens") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { _, repo ->
                val page = pageParams(w, r)
                if (page != null) {
                    val out = mutableListOf<RepoTokenDto>()
                    for (o in svc.tokens.listOfRepo(repo.id, page.limit, page.before)) out.add(toRepoTokenDto(o.token, repo.id, o.username))
                    w.json(out)
                }
            }
        }
    }
    delete("/api/repos/{id}/tokens/{tid}") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { p, repo ->
                val tid = pathId(r, "tid")
                if (tid == null || !svc.tokens.revokeRepoToken(repo.id, tid)) {
                    writeError(w, 404, "not_found", "no such token")
                } else {
                    record(p, "token.revoke", repo.id)
                    w.status(204)
                }
            }
        }
    }
}
