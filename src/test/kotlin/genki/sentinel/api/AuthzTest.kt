package genki.sentinel.api

import genki.sentinel.auth.ALLOW
import genki.sentinel.auth.Authz
import genki.sentinel.auth.FORBIDDEN
import genki.sentinel.auth.NOT_FOUND
import genki.sentinel.auth.Principal
import genki.sentinel.store.ROLE_MAINTAINER
import genki.sentinel.store.ROLE_VIEWER
import go.context.background
import go.github.com.coder.websocket.*
import go.net.http.Header
import gokotlin.concurrent.seconds
import gokotlin.concurrent.withTimeout
import kotlin.test.*

// One row of the permission matrix: a request and the expected status for each caller (admin, maintainer, viewer, non-member).
// {repo} / {user} are replaced by the ids of the fixture. Rows that change state run admin last, so the others still see the repo.
private class Row(val method: String, val path: String, val body: String?, val admin: Int, val maintainer: Int, val viewer: Int, val outsider: Int)

private val MATRIX = listOf(
    Row("GET", "/api/me", null, 200, 200, 200, 200),
    Row("GET", "/api/repos", null, 200, 200, 200, 200),
    Row("GET", "/api/repos/{repo}", null, 200, 200, 200, 404),
    Row("GET", "/api/repos/{repo}/members", null, 200, 403, 403, 404),
    Row("PUT", "/api/repos/{repo}/members/{user}", "{\"role\":\"viewer\"}", 200, 403, 403, 404),
    Row("DELETE", "/api/repos/{repo}/members/{user}", null, 204, 403, 403, 404),
    Row("PATCH", "/api/repos/{repo}", "{\"url\":\"https://example.com/changed.git\"}", 200, 403, 403, 404),
    Row("GET", "/api/users", null, 200, 403, 403, 403),
    Row("PATCH", "/api/users/{user}", "{\"disabled\":false}", 200, 403, 403, 403),
    Row("POST", "/api/users", "{\"username\":\"new-{n}\",\"password\":\"pw\"}", 201, 403, 403, 403),
    Row("POST", "/api/repos", "{\"name\":\"new-{n}\",\"url\":\"https://example.com/n.git\"}", 201, 403, 403, 403),
    Row("DELETE", "/api/repos/{repo}", null, 204, 403, 403, 404),
)

private class Fixture(val env: ApiEnv, val repoId: Long, val targetUser: Long, val admin: String, val maintainer: String, val viewer: String, val outsider: String)

private fun makeFixture(env: ApiEnv): Fixture {
    val admin = env.userWithToken("root", true)
    val maint = env.userWithToken("maint", false)
    val viewer = env.userWithToken("view", false)
    val outsider = env.userWithToken("outsider", false)
    val target = env.users.create("target", "x")
    val repo = env.repos.create("demo", "https://example.com/demo.git")
    env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
    env.members.set(repo.id, viewer.first, ROLE_VIEWER)
    env.members.set(repo.id, target.id, ROLE_VIEWER)
    return Fixture(env, repo.id, target.id, admin.second, maint.second, viewer.second, outsider.second)
}

@Test
fun permissionMatrixOverUsersReposAndMembers() {
    var n = 0
    for (row in MATRIX) {
        // a fresh database per row: rows may delete things
        withApi { env ->
            val f = makeFixture(env)
            val callers = listOf(
                Pair("viewer", f.viewer) to row.viewer,
                Pair("maintainer", f.maintainer) to row.maintainer,
                Pair("outsider", f.outsider) to row.outsider,
                Pair("admin", f.admin) to row.admin, // last: it is the one that may change state
            )
            for ((who, want) in callers) {
                n++
                val path = row.path.replace("{repo}", f.repoId.toString()).replace("{user}", f.targetUser.toString())
                val body = row.body?.replace("{n}", n.toString())
                val r = call(row.method, env.url + path, who.second, body)
                assertEquals(want, r.status, row.method + " " + row.path + " as " + who.first + ": " + r.body)
            }
        }
    }
}

@Test
fun noTokenIs401OnEveryMatrixRow() {
    withApi { env ->
        val f = makeFixture(env)
        for (row in MATRIX) {
            val path = row.path.replace("{repo}", f.repoId.toString()).replace("{user}", f.targetUser.toString())
            assertEquals(401, call(row.method, env.url + path, null, null).status, row.method + " " + row.path)
        }
    }
}

@Test
fun nonMemberSeesTheSame404ForExistingAndMissingRepo() {
    withApi { env ->
        val f = makeFixture(env)
        val existing = call("GET", env.url + "/api/repos/" + f.repoId, f.outsider, null)
        val missing = call("GET", env.url + "/api/repos/9999", f.outsider, null)
        val garbage = call("GET", env.url + "/api/repos/abc", f.outsider, null)
        assertEquals(404, existing.status)
        assertEquals(404, missing.status)
        assertEquals(404, garbage.status)
        assertEquals(existing.body, missing.body)
        assertEquals(existing.body, garbage.body)
        assertEquals(404, call("GET", env.url + "/api/repos/9999", f.admin, null).status)
    }
}

@Test
fun repoListShowsOnlyMemberRepos() {
    withApi { env ->
        val f = makeFixture(env)
        env.repos.create("hidden", "https://example.com/hidden.git")
        val admin = call("GET", env.url + "/api/repos", f.admin, null).body
        assertTrue(admin.contains("\"name\":\"demo\"") && admin.contains("\"name\":\"hidden\""), admin)
        val viewer = call("GET", env.url + "/api/repos", f.viewer, null).body
        assertTrue(viewer.contains("\"name\":\"demo\""), viewer)
        assertFalse(viewer.contains("hidden"), viewer)
        assertEquals("[]\n", call("GET", env.url + "/api/repos", f.outsider, null).body)
    }
}

@Test
fun listCursorPagesNewestFirst() {
    withApi { env ->
        val f = makeFixture(env)
        for (i in 1..5) env.repos.create("r" + i, "https://example.com/r.git")
        val first = call("GET", env.url + "/api/repos?limit=2", f.admin, null)
        assertTrue(first.body.contains("\"name\":\"r5\"") && first.body.contains("\"name\":\"r4\""), first.body)
        assertFalse(first.body.contains("\"name\":\"r3\""), first.body)
        val before = idOf(first.body.substring(first.body.indexOf("\"name\":\"r4\"") - 30))
        val second = call("GET", env.url + "/api/repos?limit=2&before=" + before, f.admin, null)
        assertTrue(second.body.contains("\"name\":\"r3\"") && second.body.contains("\"name\":\"r2\""), second.body)
        assertFalse(second.body.contains("\"name\":\"r4\""), second.body)
        assertEquals(400, call("GET", env.url + "/api/repos?limit=x", f.admin, null).status)
    }
}

@Test
fun repoCrudValidationAndConflicts() {
    withApi { env ->
        val f = makeFixture(env)
        val created = call("POST", env.url + "/api/repos", f.admin, "{\"name\":\"fresh\",\"url\":\"u\",\"agentSource\":\"upload\",\"runTimeoutS\":60}")
        assertEquals(201, created.status, created.body)
        assertTrue(created.body.contains("\"agentSource\":\"upload\"") && created.body.contains("\"runTimeoutS\":60"), created.body)
        assertTrue(created.body.contains("\"defaultBranch\":\"main\""), created.body)
        assertEquals(409, call("POST", env.url + "/api/repos", f.admin, "{\"name\":\"fresh\",\"url\":\"u\"}").status)
        assertEquals(400, call("POST", env.url + "/api/repos", f.admin, "{\"name\":\"\",\"url\":\"u\"}").status)
        assertEquals(400, call("POST", env.url + "/api/repos", f.admin, "{\"name\":\"x\",\"url\":\"u\",\"agentSource\":\"magic\"}").status)
        val id = idOf(created.body)
        val patched = call("PATCH", env.url + "/api/repos/" + id, f.admin, "{\"allowConcurrent\":true,\"defaultBranch\":\"dev\"}")
        assertEquals(200, patched.status, patched.body)
        assertTrue(patched.body.contains("\"allowConcurrent\":true") && patched.body.contains("\"defaultBranch\":\"dev\""), patched.body)
        assertTrue(patched.body.contains("\"name\":\"fresh\""), "absent fields stay")
        assertEquals(409, call("PATCH", env.url + "/api/repos/" + id, f.admin, "{\"name\":\"demo\"}").status)
        // gitCredentialSecret (spec 06): a secret name, set and removed by PATCH, kept by a PATCH without it
        assertEquals(400, call("PATCH", env.url + "/api/repos/" + id, f.admin, "{\"gitCredentialSecret\":\"user:tok en\"}").status)
        val cred = "\"gitCredentialSecret\":\"GIT_TOKEN\""
        assertTrue(call("PATCH", env.url + "/api/repos/" + id, f.admin, "{" + cred + "}").body.contains(cred))
        assertTrue(call("PATCH", env.url + "/api/repos/" + id, f.admin, "{\"runTimeoutS\":61}").body.contains(cred))
        assertTrue(call("PATCH", env.url + "/api/repos/" + id, f.admin, "{\"gitCredentialSecret\":\"\"}").body.contains("\"gitCredentialSecret\":\"\""))
        assertEquals(204, call("DELETE", env.url + "/api/repos/" + id, f.admin, null).status)
        assertEquals(404, call("GET", env.url + "/api/repos/" + id, f.admin, null).status)
    }
}

@Test
fun memberRoutesValidateRoleAndUser() {
    withApi { env ->
        val f = makeFixture(env)
        val base = env.url + "/api/repos/" + f.repoId + "/members/"
        assertEquals(400, call("PUT", base + f.targetUser, f.admin, "{\"role\":\"owner\"}").status)
        assertEquals(404, call("PUT", base + "9999", f.admin, "{\"role\":\"viewer\"}").status)
        assertEquals(200, call("PUT", base + f.targetUser, f.admin, "{\"role\":\"maintainer\"}").status)
        assertEquals(ROLE_MAINTAINER, env.members.roleOf(f.repoId, f.targetUser))
        val list = call("GET", env.url + "/api/repos/" + f.repoId + "/members", f.admin, null)
        assertTrue(list.body.contains("\"username\":\"target\"") && list.body.contains("\"role\":\"maintainer\""), list.body)
        assertEquals(204, call("DELETE", base + f.targetUser, f.admin, null).status)
        assertEquals(404, call("DELETE", base + f.targetUser, f.admin, null).status)
    }
}

@Test
fun topicAuthorizationTable() {
    withApi { env ->
        val f = makeFixture(env)
        val authz = Authz(env.repos, env.members)
        val maint = env.users.byUsername("maint")!!
        val view = env.users.byUsername("view")!!
        val out = env.users.byUsername("outsider")!!
        val root = env.users.byUsername("root")!!
        val pMaint = Principal(maint.id, maint.username, false)
        val pView = Principal(view.id, view.username, false)
        val pOut = Principal(out.id, out.username, false)
        val pAdmin = Principal(root.id, root.username, true)
        val rid = f.repoId
        assertEquals(ALLOW, authz.topic(pOut, "repos"))
        assertEquals(ALLOW, authz.topic(pView, "repo:" + rid))
        assertEquals(ALLOW, authz.topic(pMaint, "repo:" + rid))
        assertEquals(NOT_FOUND, authz.topic(pOut, "repo:" + rid))
        assertEquals(NOT_FOUND, authz.topic(pOut, "repo:9999"))
        assertEquals(ALLOW, authz.topic(pAdmin, "repo:9999"))
        assertEquals(FORBIDDEN, authz.topic(pView, "repo:abc"))
        assertEquals(FORBIDDEN, authz.topic(pView, "nonsense"))
        assertEquals(FORBIDDEN, authz.topic(pView, "repos:1"))
        assertEquals(NOT_FOUND, authz.topic(pView, "run:1"), "no such run")
        // a real run in the repo
        env.store.db.exec("INSERT INTO run (repo_id, number, status, queued_at) VALUES (?, 1, 'queued', 0)", rid)
        val runId = env.repos.repoIdOfRun(1)
        assertEquals(rid, runId)
        assertEquals(ALLOW, authz.topic(pView, "run:1"))
        assertEquals(ALLOW, authz.topic(pView, "run:1:log:build"))
        assertEquals(NOT_FOUND, authz.topic(pOut, "run:1"))
        assertEquals(NOT_FOUND, authz.topic(pOut, "run:1:log:build"))
        assertEquals(FORBIDDEN, authz.topic(pView, "run:1:other:x"))
    }
}

private fun dial(env: ApiEnv, token: String): Conn {
    val header = Header()
    header.set("Authorization", "Bearer " + token)
    val opts = DialOptions()
    opts.httpHeader = header
    val (conn, _) = dial(background(), "ws://" + env.url.substring(7) + "/api/ws", opts)
    return conn!!
}

private fun read(conn: Conn): String {
    val (ctx, cancel) = background().withTimeout(5.seconds)
    try {
        val (_, data) = conn.read(ctx)
        return data.decodeToString()
    } finally {
        cancel()
    }
}

private fun send(conn: Conn, text: String) {
    conn.write(background(), MessageText, text.toByteArray())
}

@Test
fun wsSubscribeUsesTheMatrix() {
    withApi { env ->
        val f = makeFixture(env)
        val out = dial(env, f.outsider)
        val member = dial(env, f.viewer)
        read(out) // hello
        read(member)
        send(out, "{\"type\":\"subscribe\",\"topic\":\"repo:" + f.repoId + "\"}")
        val denied = read(out)
        assertTrue(denied.contains("\"type\":\"error\"") && denied.contains("\"code\":404"), denied)
        send(out, "{\"type\":\"subscribe\",\"topic\":\"repos\"}")
        send(member, "{\"type\":\"subscribe\",\"topic\":\"repo:" + f.repoId + "\"}")
        send(member, "{\"type\":\"subscribe\",\"topic\":\"secret\"}")
        val bad = read(member)
        assertTrue(bad.contains("\"code\":403"), bad) // the first reply is the error of the bad topic: the repo subscribe was accepted silently
        // accepted subscriptions receive events
        env.hub.publish("repo:" + f.repoId, "repo.updated", "{\"id\":1}")
        val got = read(member)
        assertTrue(got.contains("\"topic\":\"repo:" + f.repoId + "\""), got)
        out.close(StatusNormalClosure, "")
        member.close(StatusNormalClosure, "")
    }
}

@Test
fun repoMutationsPublishOnTheReposTopic() {
    withApi { env ->
        val f = makeFixture(env)
        val ws = dial(env, f.outsider) // any authenticated user may subscribe to "repos"
        read(ws)
        send(ws, "{\"type\":\"subscribe\",\"topic\":\"repos\"}")
        send(ws, "{\"type\":\"ping\"}")
        assertTrue(read(ws).contains("pong"))
        val created = call("POST", env.url + "/api/repos", f.admin, "{\"name\":\"evt\",\"url\":\"secret-url\"}")
        val ev = read(ws)
        assertTrue(ev.contains("\"type\":\"repo.updated\"") && ev.contains("\"op\":\"created\""), ev)
        assertFalse(ev.contains("evt") || ev.contains("secret-url"), "the event names no repo data: " + ev)
        call("PATCH", env.url + "/api/repos/" + idOf(created.body), f.admin, "{\"url\":\"u2\"}")
        assertTrue(read(ws).contains("\"op\":\"updated\""))
        call("DELETE", env.url + "/api/repos/" + idOf(created.body), f.admin, null)
        assertTrue(read(ws).contains("\"op\":\"deleted\""))
        ws.close(StatusNormalClosure, "")
    }
}
