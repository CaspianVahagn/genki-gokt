package genki.sentinel.api

import genki.sentinel.auth.READ
import genki.sentinel.auth.WRITE
import genki.sentinel.runs.TriggerService
import genki.sentinel.runs.cronError
import genki.sentinel.runs.cronNext
import genki.sentinel.runs.decodeParams
import genki.sentinel.runs.encodeParams
import genki.sentinel.runs.globError
import genki.sentinel.runs.parseSeen
import genki.sentinel.store.Repo
import genki.sentinel.store.TRIGGER_CRON
import genki.sentinel.store.TRIGGER_POLL
import genki.sentinel.store.Trigger
import go.net.http.ResponseWriter
import go.net.http.ServeMux
import go.time.now
import gokotlin.GoTags
import gokotlin.http.*

// /api/repos/{id}/triggers. Spec: docs/spec/08-api-realtime.md (Triggers), 04 (Trigger details), 07 (matrix: manage triggers = maintainer, read = viewer).
@GoTags("json")
data class TriggerDto(
    val id: Long = 0,
    val repoId: Long = 0,
    val kind: String = "",
    val spec: String = "",
    val intervalS: Long = 0,
    val params: Map<String, String> = mapOf(),
    val enabled: Boolean = true,
    val lastSeen: Map<String, String> = mapOf(),
    val lastError: String = "",
    val nextDueAt: Long = 0,
)

@GoTags("json")
data class CreateTriggerRequest(
    val kind: String = "",
    val spec: String = "",
    val intervalS: Long = 0,
    val params: Map<String, String>? = null,
    val enabled: Boolean? = null,
)

@GoTags("json")
data class PatchTriggerRequest(
    val spec: String? = null,
    val intervalS: Long? = null,
    val params: Map<String, String>? = null,
    val enabled: Boolean? = null,
)

fun toTriggerDto(t: Trigger): TriggerDto =
    TriggerDto(t.id, t.repoId, t.kind, t.spec, t.intervalS, decodeParams(t.paramsJson), t.enabled, parseSeen(t.lastSeenSha), t.lastError, if (t.enabled) t.nextDueAt else 0L)

// null: the spec and interval are valid for the kind, else the 400 message.
private fun invalidTrigger(kind: String, spec: String, intervalS: Long, minS: Long): String? {
    if (kind == TRIGGER_POLL) {
        val g = globError(spec)
        if (g != null) return g
        if (intervalS < minS) return "intervalS must be at least " + minS.toString() + " seconds for a poll trigger"
        return null
    }
    return cronError(spec)
}

// The first due time of an enabled trigger: a poll is due at once (its first poll only records), a cron at its next tick.
private fun firstDue(kind: String, spec: String, enabled: Boolean): Long =
    if (!enabled) 0L else if (kind == TRIGGER_CRON) cronNext(spec, now().unixMilli()) else now().unixMilli()

fun ServeMux.triggersRoutes(deps: ApiDeps, svc: ApiServices) {
    val triggers = svc.triggers ?: return
    val service = svc.triggerService ?: return
    get("/api/repos/{id}/triggers") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, READ, false) { _, repo ->
                val page = pageParams(w, r)
                if (page != null) {
                    val out = mutableListOf<TriggerDto>()
                    for (t in triggers.list(repo.id, page.limit, page.before)) out.add(toTriggerDto(t))
                    w.json(out)
                }
            }
        }
    }
    post("/api/repos/{id}/triggers") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { _, repo ->
                val req = CreateTriggerRequest()
                if (readJson(w, r, req)) {
                    val kind = req.kind
                    val spec = req.spec.trim()
                    if (kind != TRIGGER_POLL && kind != TRIGGER_CRON) {
                        writeError(w, 400, "bad_request", "kind must be poll or cron")
                    } else {
                        val bad = invalidTrigger(kind, spec, req.intervalS, service.pollMinIntervalS)
                        if (bad != null) {
                            writeError(w, 400, "bad_request", bad)
                        } else {
                            val enabled = req.enabled ?: true
                            val t = triggers.create(
                                repo.id, kind, spec, encodeParams(req.params ?: mapOf()), if (kind == TRIGGER_POLL) req.intervalS else 0L,
                                enabled, firstDue(kind, spec, enabled),
                            )
                            service.changed()
                            w.json(toTriggerDto(t), 201)
                        }
                    }
                }
            }
        }
    }
    patch("/api/repos/{id}/triggers/{tid}") { w, r ->
        guarded(w) {
            withTrigger(w, r, deps, svc, WRITE) { _, t ->
                val req = PatchTriggerRequest()
                if (readJson(w, r, req)) {
                    val spec = (req.spec ?: t.spec).trim()
                    val interval = if (t.kind == TRIGGER_POLL) (req.intervalS ?: t.intervalS) else 0L
                    val enabled = req.enabled ?: t.enabled
                    val bad = invalidTrigger(t.kind, spec, interval, service.pollMinIntervalS)
                    if (bad != null) {
                        writeError(w, 400, "bad_request", bad)
                    } else {
                        // A new spec or a trigger switched on again starts from nothing seen: no run per branch that moved meanwhile.
                        val reset = spec != t.spec || (enabled && !t.enabled)
                        val keep = t.kind == TRIGGER_POLL && enabled && t.enabled && !reset && t.nextDueAt > 0L
                        val due = if (keep) t.nextDueAt else firstDue(t.kind, spec, enabled)
                        val params = if (req.params == null) t.paramsJson else encodeParams(req.params)
                        triggers.update(t.id, spec, params, interval, enabled, due, reset)
                        service.changed()
                        w.json(toTriggerDto(triggers.get(t.id)!!))
                    }
                }
            }
        }
    }
    delete("/api/repos/{id}/triggers/{tid}") { w, r ->
        guarded(w) {
            withTrigger(w, r, deps, svc, WRITE) { _, t ->
                triggers.delete(t.id)
                service.changed()
                w.status(204)
            }
        }
    }
}

// withRepo, then the trigger {tid} of that repo (404 for a missing one or one of another repo).
private fun withTrigger(
    w: ResponseWriter,
    r: go.net.http.Request,
    deps: ApiDeps,
    svc: ApiServices,
    write: Boolean,
    block: (genki.sentinel.auth.Principal, Trigger) -> Unit,
) {
    withRepo(w, r, deps, svc, write, false) { p, repo ->
        val tid = pathId(r, "tid")
        val t = if (tid == null) null else svc.triggers!!.get(tid)
        if (t == null || t.repoId != repo.id) writeError(w, 404, "not_found", "no such trigger") else block(p, t)
    }
}
