package genki.sentinel.api

import genki.sentinel.auth.READ
import genki.sentinel.auth.WRITE
import genki.sentinel.store.DataEntry
import go.net.http.ResponseWriter
import go.net.http.ServeMux
import go.regexp.mustCompile
import gokotlin.GoTags
import gokotlin.http.*

// /api/data[/{key...}] and /api/repos/{id}/data[/{key...}]. Spec: docs/spec/06-vault.md (Data store), 08-api-realtime.md.
// Global: any user reads (not a repo token), admins write. Repo: viewers read, maintainers write. Data is plain text; a run reads repo over global (DataRepo.resolve).
const val MAX_DATA_KEY = 256

@GoTags("json")
data class DataDto(val key: String = "", val value: String = "", val scope: String = "", val repoId: Long? = null)

@GoTags("json")
data class PutDataRequest(val value: String? = null)

private val KEY_RE = mustCompile("^[A-Za-z0-9][A-Za-z0-9._/-]*\$")

// "hosts/prod": letters, digits, . _ - and / ; no leading or trailing /, no empty segment, no "..". A real ../ or // segment never gets here:
// the mux cleans the path and redirects (308 for PUT/DELETE) before any handler runs, so only the cleaned key is ever stored.
fun validDataKey(key: String): Boolean {
    if (key.length > MAX_DATA_KEY || !KEY_RE.matchString(key)) return false
    if (key.endsWith("/") || key.contains("//") || key.contains("..")) return false
    return true
}

fun toDataDto(e: DataEntry): DataDto = DataDto(e.key, e.value, if (e.scopeRepoId == null) "global" else "repo", e.scopeRepoId)

private fun ServeMux.dataGroup(base: String, deps: ApiDeps, svc: ApiServices, repoScoped: Boolean) {
    val data = svc.data!!
    // block(principal-checked scope, repoId): runs after the authorization of the scope.
    fun scoped(w: ResponseWriter, r: go.net.http.Request, write: Boolean, block: (Long?) -> Unit) {
        if (repoScoped) {
            withRepo(w, r, deps, svc, write, false) { _, repo ->
                block(repo.id)
            }
        } else {
            val p = requireUser(w, r, deps)
            if (p != null && allowed(w, if (write) svc.authz.adminOnly(p) else svc.authz.globalRead(p))) block(null)
        }
    }
    get(base) { w, r ->
        guarded(w) {
            scoped(w, r, READ) { scope ->
                val page = pageParams(w, r)
                if (page != null) {
                    val out = mutableListOf<DataDto>()
                    for (e in data.list(scope, page.limit, page.before)) out.add(toDataDto(e))
                    w.json(out)
                }
            }
        }
    }
    get(base + "/{key...}") { w, r ->
        guarded(w) {
            scoped(w, r, READ) { scope ->
                val key = r.pathValue("key")
                val value = if (validDataKey(key)) data.get(scope, key) else null
                if (value == null) {
                    writeError(w, 404, "not_found", "no such data key")
                } else {
                    w.json(DataDto(key, value, if (scope == null) "global" else "repo", scope))
                }
            }
        }
    }
    put(base + "/{key...}") { w, r ->
        guarded(w) {
            scoped(w, r, WRITE) { scope ->
                val key = r.pathValue("key")
                val req = PutDataRequest()
                if (!validDataKey(key)) {
                    writeError(w, 400, "bad_request", "invalid data key (letters, digits, . _ - and /; no .., no leading /)")
                } else if (readJson(w, r, req)) {
                    val value = req.value
                    if (value == null) {
                        writeError(w, 400, "bad_request", "value is required")
                    } else {
                        data.put(scope, key, value)
                        w.json(DataDto(key, value, if (scope == null) "global" else "repo", scope))
                    }
                }
            }
        }
    }
    delete(base + "/{key...}") { w, r ->
        guarded(w) {
            scoped(w, r, WRITE) { scope ->
                val key = r.pathValue("key")
                if (!validDataKey(key) || !data.delete(scope, key)) {
                    writeError(w, 404, "not_found", "no such data key")
                } else {
                    w.status(204)
                }
            }
        }
    }
}

fun ServeMux.dataRoutes(deps: ApiDeps, svc: ApiServices) {
    dataGroup("/api/data", deps, svc, false)
    dataGroup("/api/repos/{id}/data", deps, svc, true)
}
