package genki.sentinel.api

import genki.sentinel.auth.ALLOW
import genki.sentinel.auth.READ
import genki.sentinel.auth.WRITE
import genki.sentinel.store.LatestRun
import genki.sentinel.store.Repo
import genki.sentinel.auth.ROLE_ADMIN
import genki.sentinel.store.ROLE_MAINTAINER
import genki.sentinel.store.ROLE_VIEWER
import genki.sentinel.vault.validSecretName
import go.net.http.ResponseWriter
import go.net.http.ServeMux
import gokotlin.GoTags
import gokotlin.http.*

// /api/repos and /api/repos/{id}/members. Authorization: genki.sentinel.auth.Authz (spec 07).
@GoTags("json")
data class RepoDto(
    val id: Long = 0,
    val name: String = "",
    val url: String = "",
    val defaultBranch: String = "",
    val pipelineDir: String = "",
    val agentSource: String = "",
    val pinnedAgentId: Long? = null,
    val allowConcurrent: Boolean = false,
    val runTimeoutS: Long = 0,
    val keepFailedWorkspace: Boolean = false,
    // The caller's role in this repo: "admin", "maintainer" or "viewer" (spec 07, 08). The TUI hides the keys the role may not use.
    val role: String = "",
    // The newest run of the repo (null: none yet), in the same answer so a list needs no request per repo.
    val latestRun: LatestRunDto? = null,
    // The name of the vault secret git uses for this repo (spec 06), for admins only; "" = none.
    val gitCredentialSecret: String = "",
)

@GoTags("json")
data class LatestRunDto(val id: Long = 0, val number: Long = 0, val status: String = "")

@GoTags("json")
data class CreateRepoRequest(
    val name: String = "",
    val url: String = "",
    val defaultBranch: String = "main",
    val agentSource: String = "build",
    val allowConcurrent: Boolean = false,
    val runTimeoutS: Long = 3600,
    val gitCredentialSecret: String = "",
)

@GoTags("json")
data class PatchRepoRequest(
    val name: String? = null,
    val url: String? = null,
    val defaultBranch: String? = null,
    val agentSource: String? = null,
    val allowConcurrent: Boolean? = null,
    val runTimeoutS: Long? = null,
    // "" removes the credential, null leaves it.
    val gitCredentialSecret: String? = null,
)

@GoTags("json")
data class MemberDto(val userId: Long = 0, val username: String = "", val role: String = "")

@GoTags("json")
data class PutMemberRequest(val role: String = "")

// The repo.updated event on topic "repos". Every authenticated client may subscribe to "repos", so the payload names no repo data:
// clients refetch through the (filtered) REST list.
@GoTags("json")
data class RepoEvent(val id: Long = 0, val op: String = "")

fun toRepoDto(r: Repo, role: String = "", latest: LatestRun? = null): RepoDto = RepoDto(
    r.id, r.name, r.url, r.defaultBranch, r.pipelineDir, r.agentSource, r.pinnedAgentId,
    r.allowConcurrent, r.runTimeoutS, r.keepFailedWorkspace, role, if (latest == null) null else LatestRunDto(latest.id, latest.number, latest.status),
    if (role == ROLE_ADMIN) (r.gitCredentialSecret ?: "") else "",
)

fun publishRepo(hub: Hub, id: Long, op: String) {
    hub.publish("repos", "repo.updated", encodeFrame(RepoEvent(id, op)))
}

fun validCredentialName(s: String): Boolean = s == "" || validSecretName(s)

fun validAgentSource(s: String): Boolean = s == "build" || s == "upload"

fun ServeMux.reposRoutes(deps: ApiDeps, svc: ApiServices, hub: Hub) {
    get("/api/repos") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null) {
                val page = pageParams(w, r)
                if (page != null) {
                    val tokenRepo = p.tokenRepoId
                    if (tokenRepo != null) {
                        w.json(tokenRepoList(svc, p, tokenRepo, page.before))
                        return@guarded
                    }
                    // Two more queries for the whole page, whatever its size: the roles of the caller and the newest run of each repo.
                    val list = svc.repos.page(if (p.isAdmin) null else p.userId, page.limit, page.before)
                    val roles = if (p.isAdmin) mapOf() else svc.members.rolesOf(p.userId)
                    val latest = svc.runRepo?.latestPerRepo(list.map { it.id }) ?: mapOf()
                    val out = mutableListOf<RepoDto>()
                    for (x in list) out.add(toRepoDto(x, if (p.isAdmin) ROLE_ADMIN else (roles[x.id] ?: ""), latest[x.id]))
                    w.json(out)
                }
            }
        }
    }
    post("/api/repos") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null && allowed(w, svc.authz.adminOnly(p))) {
                val req = CreateRepoRequest()
                if (readJson(w, r, req)) {
                    val name = req.name.trim()
                    if (name == "" || req.url == "" || !validAgentSource(req.agentSource) || req.runTimeoutS < 1) {
                        writeError(w, 400, "bad_request", "name and url are required, agentSource is build or upload, runTimeoutS positive")
                    } else if (!validCredentialName(req.gitCredentialSecret)) {
                        writeError(w, 400, "bad_request", "gitCredentialSecret is the name of a secret, not its value")
                    } else if (svc.repos.list().any { it.name == name }) {
                        writeError(w, 409, "conflict", "repo name taken")
                    } else {
                        val created = svc.repos.create(name, req.url, req.defaultBranch, req.agentSource, req.allowConcurrent, req.runTimeoutS, if (req.gitCredentialSecret == "") null else req.gitCredentialSecret)
                        publishRepo(hub, created.id, "created")
                        w.json(toRepoDto(created, ROLE_ADMIN), 201)
                    }
                }
            }
        }
    }
    get("/api/repos/{id}") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, READ, false) { p, repo -> w.json(toRepoDto(repo, svc.authz.roleOf(p, repo.id), svc.runRepo?.latestPerRepo(listOf(repo.id))?.get(repo.id))) }
        }
    }
    patch("/api/repos/{id}") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, true) { _, repo ->
                val req = PatchRepoRequest()
                if (readJson(w, r, req)) {
                    val name = (req.name ?: repo.name).trim()
                    val url = req.url ?: repo.url
                    val source = req.agentSource ?: repo.agentSource
                    val timeout = req.runTimeoutS ?: repo.runTimeoutS
                    val credential = req.gitCredentialSecret ?: (repo.gitCredentialSecret ?: "")
                    val clash = svc.repos.list().any { it.name == name && it.id != repo.id }
                    if (name == "" || url == "" || !validAgentSource(source) || timeout < 1) {
                        writeError(w, 400, "bad_request", "name and url must not be empty, agentSource is build or upload, runTimeoutS positive")
                    } else if (!validCredentialName(credential)) {
                        writeError(w, 400, "bad_request", "gitCredentialSecret is the name of a secret, not its value")
                    } else if (clash) {
                        writeError(w, 409, "conflict", "repo name taken")
                    } else {
                        val next = Repo(
                            repo.id, name, url, req.defaultBranch ?: repo.defaultBranch, repo.pipelineDir, source, repo.pinnedAgentId,
                            if (credential == "") null else credential, repo.nextRunNumber, req.allowConcurrent ?: repo.allowConcurrent, timeout, repo.keepFailedWorkspace,
                        )
                        svc.repos.update(next)
                        publishRepo(hub, repo.id, "updated")
                        w.json(toRepoDto(svc.repos.get(repo.id)!!, ROLE_ADMIN))
                    }
                }
            }
        }
    }
    delete("/api/repos/{id}") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, true) { _, repo ->
                svc.repos.delete(repo.id)
                publishRepo(hub, repo.id, "deleted")
                w.status(204)
            }
        }
    }
    get("/api/repos/{id}/members") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, READ, true) { _, repo ->
                val out = mutableListOf<MemberDto>()
                for (m in svc.members.list(repo.id)) out.add(MemberDto(m.userId, m.username, m.role))
                w.json(out)
            }
        }
    }
    put("/api/repos/{id}/members/{userId}") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, true) { _, repo ->
                val uid = pathId(r, "userId")
                val user = if (uid == null) null else svc.users.byId(uid)
                val req = PutMemberRequest()
                if (user == null) {
                    writeError(w, 404, "not_found", "no such user")
                } else if (readJson(w, r, req)) {
                    if (req.role != ROLE_MAINTAINER && req.role != ROLE_VIEWER) {
                        writeError(w, 400, "bad_request", "role must be maintainer or viewer")
                    } else {
                        svc.members.set(repo.id, user.id, req.role)
                        w.json(MemberDto(user.id, user.username, req.role))
                    }
                }
            }
        }
    }
    delete("/api/repos/{id}/members/{userId}") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, true) { _, repo ->
                val uid = pathId(r, "userId")
                if (uid == null || !svc.members.remove(repo.id, uid)) {
                    writeError(w, 404, "not_found", "no such member")
                } else {
                    w.status(204)
                }
            }
        }
    }
}

// GET /repos of a repo token: its repo, or nothing when the owner may not see it any more.
private fun tokenRepoList(svc: ApiServices, p: genki.sentinel.auth.Principal, repoId: Long, before: Long?): List<RepoDto> {
    val out = mutableListOf<RepoDto>()
    if ((before == null || repoId < before) && svc.authz.repoAction(p, repoId, READ) == ALLOW) {
        val repo = svc.repos.get(repoId)
        if (repo != null) out.add(toRepoDto(repo, svc.authz.roleOf(p, repo.id), svc.runRepo?.latestPerRepo(listOf(repo.id))?.get(repo.id)))
    }
    return out
}

// Authenticates, authorizes the action on the repo in the path, loads the repo and runs block. Every failure has been answered.
// adminOnly: the route is for admins (repo settings, members): members get 403, non-members 404. Otherwise write picks viewer vs maintainer.
// runAction: the route starts, cancels or reruns a run (maintainer, and the one write a repo token may do).
fun withRepo(
    w: ResponseWriter,
    r: go.net.http.Request,
    deps: ApiDeps,
    svc: ApiServices,
    write: Boolean,
    adminOnly: Boolean,
    runAction: Boolean = false,
    block: (genki.sentinel.auth.Principal, Repo) -> Unit,
) {
    val p = requireUser(w, r, deps) ?: return
    val id = pathId(r, "id")
    if (id == null) {
        // admins see a missing repo as 404 too; non-admins get the same body as for a repo they cannot see
        writeDenied(w, 404)
        return
    }
    val verdict = if (adminOnly) svc.authz.repoAdminAction(p, id)
    else if (runAction) svc.authz.runAction(p, id)
    else svc.authz.repoAction(p, id, write)
    if (!allowed(w, verdict)) return
    val repo = svc.repos.get(id)
    if (repo == null) {
        writeDenied(w, 404)
        return
    }
    block(p, repo)
}
