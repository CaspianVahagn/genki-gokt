package genki.sentinel.api

import genki.sentinel.auth.hashPassword
import genki.sentinel.store.User
import go.net.http.ServeMux
import gokotlin.GoTags
import gokotlin.http.*

// /api/users: admin only. A user never carries its password hash out of the store layer.
@GoTags("json")
data class UserDto(val id: Long = 0, val username: String = "", val isAdmin: Boolean = false, val disabled: Boolean = false, val createdAt: Long = 0)

@GoTags("json")
data class CreateUserRequest(val username: String = "", val password: String = "", val isAdmin: Boolean = false)

@GoTags("json")
data class PatchUserRequest(val isAdmin: Boolean? = null, val disabled: Boolean? = null, val password: String? = null)

fun toUserDto(u: User): UserDto = UserDto(u.id, u.username, u.isAdmin, u.disabled, u.createdAt)

fun ServeMux.usersRoutes(deps: ApiDeps, svc: ApiServices) {
    get("/api/users") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null && allowed(w, svc.authz.adminOnly(p))) {
                val page = pageParams(w, r)
                if (page != null) {
                    val out = mutableListOf<UserDto>()
                    for (u in svc.users.list(page.limit, page.before)) out.add(toUserDto(u))
                    w.json(out)
                }
            }
        }
    }
    post("/api/users") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null && allowed(w, svc.authz.adminOnly(p))) {
                val req = CreateUserRequest()
                if (readJson(w, r, req)) {
                    if (req.username.trim() == "" || req.password == "") {
                        writeError(w, 400, "bad_request", "username and password are required")
                    } else if (svc.users.byUsername(req.username) != null) {
                        writeError(w, 409, "conflict", "username taken")
                    } else {
                        w.json(toUserDto(svc.users.create(req.username.trim(), hashPassword(req.password), req.isAdmin)), 201)
                    }
                }
            }
        }
    }
    patch("/api/users/{id}") { w, r ->
        guarded(w) {
            val p = requireUser(w, r, deps)
            if (p != null && allowed(w, svc.authz.adminOnly(p))) {
                val id = pathId(r, "id")
                val user = if (id == null) null else svc.users.byId(id)
                if (user == null) {
                    writeError(w, 404, "not_found", "no such user")
                } else {
                    val req = PatchUserRequest()
                    if (readJson(w, r, req)) {
                        val pw = req.password
                        if (pw != null && pw == "") {
                            writeError(w, 400, "bad_request", "password must not be empty")
                        } else {
                            val admin = req.isAdmin
                            if (admin != null) svc.users.setAdmin(user.id, admin)
                            val disabled = req.disabled
                            if (disabled != null) svc.users.setDisabled(user.id, disabled)
                            if (pw != null) svc.users.setPasswordHash(user.id, hashPassword(pw))
                            w.json(toUserDto(svc.users.byId(user.id)!!))
                        }
                    }
                }
            }
        }
    }
}
