package genki.sentinel.api

import genki.sentinel.auth.ALLOW
import genki.sentinel.auth.Principal
import genki.sentinel.auth.READ
import genki.sentinel.runs.RunDto
import genki.sentinel.runs.toRunDto
import go.net.http.ServeMux
import gokotlin.http.*

// GET /api/runs and GET /api/agents (P8, the TUI Dashboard): the runs and agent builds of every repo the caller may see, newest first,
// one query each. Spec: docs/spec/08-api-realtime.md. An admin sees all repos, anybody else the repos they are a member of.
fun ServeMux.overviewRoutes(deps: ApiDeps, svc: ApiServices) {
    get("/api/runs") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null) {
                val page = pageParams(w, r)
                val runRepo = svc.runRepo
                if (page != null) {
                    val out = mutableListOf<RunDto>()
                    if (runRepo != null) {
                        for (x in runRepo.pageOfRepos(visibleRepoIds(svc, p), page.limit, page.before)) out.add(toRunDto(x))
                    }
                    w.json(out)
                }
            }
        }
    }
    get("/api/agents") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null) {
                val page = pageParams(w, r)
                if (page != null) {
                    val out = mutableListOf<AgentDto>()
                    for (b in svc.agents.listOfRepos(visibleRepoIds(svc, p), page.limit, page.before)) out.add(toAgentDto(b))
                    w.json(out)
                }
            }
        }
    }
}

// The repos a caller may see: null for an admin (all of them), else the repos they are a member of (any role).
// A repo token sees its repo only, and nothing once its owner may not.
fun visibleRepoIds(svc: ApiServices, p: Principal): List<Long>? {
    val tokenRepo = p.tokenRepoId
    if (tokenRepo != null) return if (svc.authz.repoAction(p, tokenRepo, READ) == ALLOW) listOf(tokenRepo) else listOf()
    if (p.isAdmin) return null
    return svc.members.rolesOf(p.userId).keys.toList().sorted()
}
