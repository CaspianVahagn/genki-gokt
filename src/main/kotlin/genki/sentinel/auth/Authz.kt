package genki.sentinel.auth

import genki.sentinel.store.MemberRepo
import genki.sentinel.store.RepoRepo
import genki.sentinel.store.ROLE_MAINTAINER
import genki.sentinel.store.ROLE_VIEWER

// The user behind a request (the result of authenticating a token). tokenRepoId != null: a repo token of that repo (spec 07 Repo tokens).
// For a repo token isAdmin is false, so code that only looks at isAdmin fails closed; the owner's real flag is ownerIsAdmin, which only Authz uses.
class Principal(val userId: Long, val username: String, userIsAdmin: Boolean, val tokenRepoId: Long? = null) {
    val isAdmin: Boolean = userIsAdmin && tokenRepoId == null
    val ownerIsAdmin: Boolean = userIsAdmin
}

// Authorization decisions are HTTP status codes: ALLOW or the denial to answer with.
const val ALLOW = 200
const val FORBIDDEN = 403
const val NOT_FOUND = 404

// The role name of an admin in RepoDto.role (members are maintainer or viewer, spec 07).
const val ROLE_ADMIN = "admin"

// What a request wants from a repo: read (viewer and up) or write (maintainer and up). Admin-only routes use adminOnly.
const val READ = false
const val WRITE = true

// Spec: docs/spec/07-users-auth.md (Request authorization, Repo tokens). The one place that decides; REST handlers and WS subscribe call it.
// admin -> allow; admin-only route -> 403; repo-scoped: non-member -> 404 (existence is hidden), viewer + write -> 403, else allow.
// A repo token is denied by default: it reads its repo, and only the routes that ask runAction (start, cancel, rerun) let it write.
class Authz(private val repos: RepoRepo, private val members: MemberRepo) {
    // The caller's role in the repo for RepoDto.role: "admin", the member role, or "" for a non-member.
    // A repo token is at most "maintainer" (it may start runs), else "viewer".
    fun roleOf(p: Principal, repoId: Long): String {
        if (p.tokenRepoId != null) {
            if (tokenRead(p, repoId) != ALLOW) return ""
            return if (runAction(p, repoId) == ALLOW) ROLE_MAINTAINER else ROLE_VIEWER
        }
        return if (p.isAdmin) ROLE_ADMIN else (members.roleOf(repoId, p.userId) ?: "")
    }

    fun adminOnly(p: Principal): Int = if (p.isAdmin) ALLOW else FORBIDDEN

    // Data that belongs to no repo and that every user may read: not a repo token.
    fun globalRead(p: Principal): Int = if (p.tokenRepoId == null) ALLOW else FORBIDDEN

    // write = false: a read action. A missing repo gives NOT_FOUND to everybody but admins, and the same as a non-member.
    fun repoAction(p: Principal, repoId: Long, write: Boolean): Int {
        if (p.tokenRepoId != null) {
            val seen = tokenRead(p, repoId)
            if (seen != ALLOW) return seen
            return if (write) FORBIDDEN else ALLOW
        }
        if (p.isAdmin) return ALLOW
        val role = members.roleOf(repoId, p.userId) ?: return NOT_FOUND
        if (role == ROLE_MAINTAINER) return ALLOW
        if (role == ROLE_VIEWER && !write) return ALLOW
        return FORBIDDEN
    }

    // Start, cancel, rerun a run: maintainer. The only writes a repo token may do, with the owner's role of now.
    fun runAction(p: Principal, repoId: Long): Int {
        if (p.tokenRepoId == null) return repoAction(p, repoId, WRITE)
        val seen = tokenRead(p, repoId)
        if (seen != ALLOW) return seen
        return if (p.ownerIsAdmin || members.roleOf(repoId, p.userId) == ROLE_MAINTAINER) ALLOW else FORBIDDEN
    }

    // A repo-scoped route only admins may use (repo settings, members): a non-member still sees 404, any member 403.
    fun repoAdminAction(p: Principal, repoId: Long): Int {
        if (p.tokenRepoId != null) {
            val seen = tokenRead(p, repoId)
            return if (seen != ALLOW) seen else FORBIDDEN
        }
        if (p.isAdmin) return ALLOW
        if (members.roleOf(repoId, p.userId) == null) return NOT_FOUND
        return FORBIDDEN
    }

    // A repo token sees its own repo while the owner is an admin or a member of it; everything else is hidden.
    private fun tokenRead(p: Principal, repoId: Long): Int {
        if (p.tokenRepoId != repoId) return NOT_FOUND
        if (p.ownerIsAdmin || members.roleOf(repoId, p.userId) != null) return ALLOW
        return NOT_FOUND
    }

    // WS subscribe. Topics: repos (every user, not a repo token; the events are filtered to visible repos later), repo:<id>, run:<id>,
    // run:<id>:log:<stage>, agentbuild:<id>. Subscribing is a read. Anything else is admin-only (non-admins: 403).
    fun topic(p: Principal, topic: String): Int {
        if (p.isAdmin) return ALLOW
        if (topic == "repos") return globalRead(p)
        val parts = topic.split(":")
        val id = if (parts.size >= 2) parseId(parts[1]) else null
        if (id == null) return FORBIDDEN
        when (parts[0]) {
            "repo" -> if (parts.size == 2) return repoAction(p, id, READ)
            "run" -> if (parts.size == 2 || (parts.size >= 4 && parts[2] == "log")) {
                val repoId = repos.repoIdOfRun(id) ?: return NOT_FOUND
                return repoAction(p, repoId, READ)
            }
            "agentbuild" -> if (parts.size == 2) {
                val repoId = repos.repoIdOfAgentBuild(id) ?: return NOT_FOUND
                return repoAction(p, repoId, READ)
            }
        }
        return FORBIDDEN
    }
}

fun parseId(s: String): Long? = s.toLongOrNull()
