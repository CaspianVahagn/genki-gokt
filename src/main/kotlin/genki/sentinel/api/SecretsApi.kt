package genki.sentinel.api

import genki.sentinel.auth.Principal
import genki.sentinel.auth.WRITE
import genki.sentinel.auth.parseId
import genki.sentinel.store.AuditEvent
import genki.sentinel.store.SecretMeta
import genki.sentinel.vault.VaultException
import genki.sentinel.vault.validSecretName
import go.net.http.ResponseWriter
import go.net.http.ServeMux
import gokotlin.GoTags
import gokotlin.http.*

// /api/secrets, /api/repos/{id}/secret-bindings, /api/audit. Spec: docs/spec/06-vault.md, 07-users-auth.md (matrix), 08-api-realtime.md.
// A secret value goes in (PUT) and never comes out: no DTO has a value field.
const val MAX_SECRET_BYTES = 65536

@GoTags("json")
data class SecretDto(
    val id: Long = 0,
    val name: String = "",
    val scope: String = "",
    val repoId: Long? = null,
    val kekVersion: Long = 0,
    val updatedAt: Long = 0,
)

// value is nullable only to tell "missing" from "empty"; repoId set = a repo-scoped secret.
@GoTags("json")
data class PutSecretRequest(val value: String? = null, val repoId: Long? = null)

@GoTags("json")
data class BindableSecretDto(val name: String = "", val scope: String = "", val repoId: Long? = null, val updatedAt: Long = 0, val bound: Boolean = false)

@GoTags("json")
data class AuditDto(
    val id: Long = 0,
    val actor: String = "",
    val action: String = "",
    val secretId: Long? = null,
    val secretName: String = "",
    val repoId: Long? = null,
    val outcome: String = "",
    val at: Long = 0,
)

fun toSecretDto(m: SecretMeta): SecretDto =
    SecretDto(m.id, m.name, if (m.scopeRepoId == null) "global" else "repo", m.scopeRepoId, m.kekVersion, m.updatedAt)

fun toAuditDto(e: AuditEvent): AuditDto = AuditDto(e.id, e.actor, e.action, e.secretId, e.secretName, e.repoId, e.outcome, e.at)

fun actorOf(p: Principal): String = "user:" + p.username

// ?repoId= on DELETE: null = global; sets bad to true after answering 400.
private fun repoIdParam(w: ResponseWriter, r: go.net.http.Request): Pair<Long?, Boolean> {
    val raw = r.query("repoId") ?: ""
    if (raw == "") return Pair(null, true)
    val id = parseId(raw)
    if (id == null) {
        writeError(w, 400, "bad_request", "repoId must be a number")
        return Pair(null, false)
    }
    return Pair(id, true)
}

fun ServeMux.secretsRoutes(deps: ApiDeps, svc: ApiServices) {
    val secrets = svc.secrets!!
    val audit = svc.audit!!
    put("/api/secrets/{name}") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null && allowed(w, svc.authz.adminOnly(p))) {
                val vault = svc.vault
                val req = PutSecretRequest()
                val name = r.pathValue("name")
                if (vault == null) {
                    writeError(w, 503, "vault_unavailable", "the vault is not available")
                } else if (readJson(w, r, req)) {
                    val value = req.value
                    val scope = req.repoId
                    if (!validSecretName(name)) {
                        writeError(w, 400, "bad_request", "secret name must match ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
                    } else if (value == null || value == "" || value.length > MAX_SECRET_BYTES) {
                        writeError(w, 400, "bad_request", "value is required (1 to 65536 bytes)")
                    } else if (scope != null && svc.repos.get(scope) == null) {
                        writeError(w, 404, "not_found", "no such repo")
                    } else {
                        try {
                            val meta = vault.put(name, scope, value)
                            audit.append(actorOf(p), "secret.put", meta.id, name, scope, "ok")
                            w.json(toSecretDto(meta))
                        } catch (e: VaultException) {
                            writeError(w, 400, "bad_request", "invalid secret")
                        }
                    }
                }
            }
        }
    }
    get("/api/secrets") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null && allowed(w, svc.authz.adminOnly(p))) {
                val page = pageParams(w, r)
                if (page != null) {
                    val out = mutableListOf<SecretDto>()
                    for (m in secrets.list(page.limit, page.before)) out.add(toSecretDto(m))
                    w.json(out)
                }
            }
        }
    }
    delete("/api/secrets/{name}") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null && allowed(w, svc.authz.adminOnly(p))) {
                val (scope, ok) = repoIdParam(w, r)
                if (ok) {
                    val name = r.pathValue("name")
                    if (secrets.delete(name, scope)) {
                        audit.append(actorOf(p), "secret.delete", null, name, scope, "ok")
                        w.status(204)
                    } else {
                        writeError(w, 404, "not_found", "no such secret")
                    }
                }
            }
        }
    }
    get("/api/repos/{id}/secret-bindings") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { _, repo ->
                val out = mutableListOf<SecretDto>()
                for (m in secrets.boundList(repo.id)) out.add(toSecretDto(m))
                w.json(out)
            }
        }
    }
    get("/api/repos/{id}/secrets") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { _, repo ->
                val out = mutableListOf<BindableSecretDto>()
                for ((m, bound) in secrets.bindable(repo.id)) {
                    out.add(BindableSecretDto(m.name, if (m.scopeRepoId == null) "global" else "repo", m.scopeRepoId, m.updatedAt, bound))
                }
                w.json(out)
            }
        }
    }
    put("/api/repos/{id}/secret-bindings/{name}") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { p, repo ->
                // by name: this repo's scoped secret first, then the global one; another repo's scoped secret is answered like a missing one
                val secret = secrets.bindableByName(repo.id, r.pathValue("name"))
                if (secret == null) {
                    writeError(w, 404, "not_found", "no such secret")
                } else {
                    secrets.bind(repo.id, secret.id)
                    audit.append(actorOf(p), "secret.bind", secret.id, secret.name, repo.id, "ok")
                    w.json(toSecretDto(secret))
                }
            }
        }
    }
    delete("/api/repos/{id}/secret-bindings/{name}") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { p, repo ->
                val secret = secrets.boundFor(repo.id, r.pathValue("name"))
                if (secret == null || !secrets.unbind(repo.id, secret.id)) {
                    writeError(w, 404, "not_found", "no such binding")
                } else {
                    audit.append(actorOf(p), "secret.unbind", secret.id, secret.name, repo.id, "ok")
                    w.status(204)
                }
            }
        }
    }
    get("/api/audit") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null && allowed(w, svc.authz.adminOnly(p))) {
                val page = pageParams(w, r)
                if (page != null) {
                    val out = mutableListOf<AuditDto>()
                    for (e in audit.list(page.limit, page.before)) out.add(toAuditDto(e))
                    w.json(out)
                }
            }
        }
    }
}
