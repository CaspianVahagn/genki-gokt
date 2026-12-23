package genki.sentinel.api

import genki.sentinel.auth.READ
import genki.sentinel.auth.WRITE
import genki.sentinel.auth.parseId
import genki.sentinel.runs.LogPage
import genki.sentinel.runs.RunDto
import genki.sentinel.runs.RunException
import genki.sentinel.runs.toRunDto
import genki.sentinel.store.Repo
import genki.sentinel.store.Run
import go.net.http.ResponseWriter
import go.net.http.ServeMux
import gokotlin.GoTags
import gokotlin.http.*

// /api/repos/{id}/runs. Spec: docs/spec/08-api-realtime.md (Runs resources), docs/spec/07-users-auth.md: start, cancel and rerun need
// maintainer (write), list, read and logs viewer (read).
@GoTags("json")
data class StartRunRequest(val ref: String = "", val params: Map<String, String> = mapOf())

// approve is required: a body without it is a 400, never a silent rejection.
@GoTags("json")
data class InputAnswerRequest(val approve: Boolean? = null)

const val DEFAULT_LOG_LIMIT = 1000L
const val MAX_LOG_LIMIT = 5000L

fun ServeMux.runsRoutes(deps: ApiDeps, svc: ApiServices) {
    val runs = svc.runs ?: return
    post("/api/repos/{id}/runs") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false, true) { p, repo ->
                val req = StartRunRequest()
                // An empty body is a start with the defaults.
                if (r.contentLength == 0L || readJson(w, r, req)) {
                    try {
                        w.json(toRunDto(runs.start(repo, req.ref, req.params, p.userId)), 201)
                    } catch (e: RunException) {
                        writeError(w, e.status, e.code, e.detail)
                    }
                }
            }
        }
    }
    get("/api/repos/{id}/runs") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, READ, false) { _, repo ->
                val page = pageParams(w, r)
                if (page != null) {
                    val out = mutableListOf<RunDto>()
                    for (x in runs.list(repo.id, page.limit, page.before)) out.add(toRunDto(x))
                    w.json(out)
                }
            }
        }
    }
    get("/api/repos/{id}/runs/{n}") { w, r ->
        guarded(w) {
            withRun(w, r, deps, svc, READ) { _, run ->
                w.json(runs.snapshot(run.id))
            }
        }
    }
    get("/api/repos/{id}/runs/{n}/stages/{name}/log") { w, r ->
        guarded(w) {
            withRun(w, r, deps, svc, READ) { _, run ->
                val q = r.url.query()
                val from = if (q.get("from") == "") 0L else parseId(q.get("from"))
                val lim = if (q.get("limit") == "") DEFAULT_LOG_LIMIT else parseId(q.get("limit"))
                if (from == null || from < 0 || lim == null || lim < 1) {
                    writeError(w, 400, "bad_request", "from must be 0 or more, limit positive")
                } else {
                    val name = r.pathValue("name")
                    val lines = runs.logLines(run.id, name, from, if (lim > MAX_LOG_LIMIT) MAX_LOG_LIMIT else lim)
                    if (lines == null) writeError(w, 404, "not_found", "no such stage") else w.json(LogPage(name, lines))
                }
            }
        }
    }
    post("/api/repos/{id}/runs/{n}/cancel") { w, r ->
        guarded(w) {
            withRun(w, r, deps, svc, WRITE, true) { _, run ->
                try {
                    w.json(toRunDto(runs.cancel(run)))
                } catch (e: RunException) {
                    writeError(w, e.status, e.code, e.detail)
                }
            }
        }
    }
    post("/api/repos/{id}/runs/{n}/input/{reqId}") { w, r ->
        guarded(w) {
            withRun(w, r, deps, svc, WRITE) { p, run ->
                val req = InputAnswerRequest()
                val reqId = pathId(r, "reqId")
                if (reqId == null) {
                    writeError(w, 404, "not_found", "no such input request")
                } else if (readJson(w, r, req)) {
                    val approve = req.approve
                    if (approve == null) {
                        writeError(w, 400, "bad_request", "approve (true or false) is required")
                    } else {
                        try {
                            w.json(runs.answerInput(run, reqId, approve, p.userId))
                        } catch (e: RunException) {
                            writeError(w, e.status, e.code, e.detail)
                        }
                    }
                }
            }
        }
    }
    post("/api/repos/{id}/runs/{n}/rerun") { w, r ->
        guarded(w) {
            withRun(w, r, deps, svc, WRITE, true) { p, run ->
                val repo = svc.repos.get(run.repoId)
                if (repo == null) {
                    writeError(w, 404, "not_found", "not found")
                } else {
                    try {
                        w.json(toRunDto(runs.rerun(repo, run, p.userId)), 201)
                    } catch (e: RunException) {
                        writeError(w, e.status, e.code, e.detail)
                    }
                }
            }
        }
    }
}

// withRepo, then the run with the number {n} of that repo (404 when there is none).
fun withRun(
    w: ResponseWriter,
    r: go.net.http.Request,
    deps: ApiDeps,
    svc: ApiServices,
    write: Boolean,
    runAction: Boolean = false,
    block: (genki.sentinel.auth.Principal, Run) -> Unit,
) {
    withRepo(w, r, deps, svc, write, false, runAction) { p, repo ->
        val n = pathId(r, "n")
        val run = if (n == null) null else svc.runs!!.get(repo.id, n)
        if (run == null) writeError(w, 404, "not_found", "no such run") else block(p, run)
    }
}
