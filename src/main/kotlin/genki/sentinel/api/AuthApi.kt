package genki.sentinel.api

import go.net.http.ServeMux
import gokotlin.GoTags
import gokotlin.http.*

// POST /api/auth/token, GET /api/me. Spec: docs/spec/07-users-auth.md (Login), docs/spec/08-api-realtime.md.
@GoTags("json")
data class TokenRequest(val username: String = "", val password: String = "", val label: String = "")

@GoTags("json")
data class TokenResponse(val token: String = "", val user: String = "", val isAdmin: Boolean = false)

@GoTags("json")
data class MeResponse(val user: String = "", val isAdmin: Boolean = false, val repoId: Long? = null)

fun ServeMux.authRoutes(deps: ApiDeps, svc: ApiServices) {
    post("/api/auth/token") { w, r ->
        guarded(w) {
            if (!setupGate(w, deps)) {
                val req = TokenRequest()
                if (readJson(w, r, req)) {
                    val issued = svc.tokens.login(req.username, req.password, req.label)
                    if (issued == null) {
                        // One answer for unknown user, disabled user and wrong password
                        writeError(w, 401, "unauthorized", "invalid credentials")
                    } else {
                        w.json(TokenResponse(issued.token, issued.user.username, issued.user.isAdmin), 201)
                    }
                }
            }
        }
    }
    get("/api/me") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null) w.json(MeResponse(p.username, p.isAdmin, p.tokenRepoId))
        }
    }
}
