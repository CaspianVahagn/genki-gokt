package genki.sentinel.api

import genki.sentinel.store.ROLE_MAINTAINER
import genki.sentinel.store.ROLE_VIEWER
import genki.sentinel.vault.validSecretName
import kotlin.test.*

private const val VALUE = "sup3r-s3cret-VALUE-xyz"

// One row of the permission matrix: the expected status for admin, maintainer, viewer, non-member (a user without any membership).
private class SecretsRow(val method: String, val path: String, val body: String?, val admin: Int, val maintainer: Int, val viewer: Int, val outsider: Int)

// {repo} {sid} (a global secret) {other} (a secret scoped to another repo) are replaced by the fixture's ids.
private val SECRETS_MATRIX = listOf(
    SecretsRow("PUT", "/api/secrets/new-one", "{\"value\":\"v\"}", 200, 403, 403, 403),
    SecretsRow("PUT", "/api/secrets/new-two", "{\"value\":\"v\",\"repoId\":{repo}}", 200, 403, 403, 403),
    SecretsRow("GET", "/api/secrets", null, 200, 403, 403, 403),
    SecretsRow("DELETE", "/api/secrets/api-token", null, 204, 403, 403, 403),
    SecretsRow("GET", "/api/audit", null, 200, 403, 403, 403),
    SecretsRow("GET", "/api/repos/{repo}/secret-bindings", null, 200, 200, 403, 404),
    SecretsRow("GET", "/api/repos/{repo}/secrets", null, 200, 200, 403, 404),
    SecretsRow("PUT", "/api/repos/{repo}/secret-bindings/api-token", null, 200, 200, 403, 404),
    SecretsRow("DELETE", "/api/repos/{repo}/secret-bindings/api-token", null, 204, 204, 403, 404),
    SecretsRow("GET", "/api/data/hosts/prod", null, 200, 200, 200, 200),
    SecretsRow("PUT", "/api/data/hosts/prod", "{\"value\":\"new\"}", 200, 403, 403, 403),
    SecretsRow("DELETE", "/api/data/hosts/prod", null, 204, 403, 403, 403),
    SecretsRow("GET", "/api/data", null, 200, 200, 200, 200),
    SecretsRow("GET", "/api/repos/{repo}/data/hosts/prod", null, 200, 200, 200, 404),
    SecretsRow("PUT", "/api/repos/{repo}/data/hosts/prod", "{\"value\":\"new\"}", 200, 200, 403, 404),
    SecretsRow("DELETE", "/api/repos/{repo}/data/hosts/prod", null, 204, 204, 403, 404),
    SecretsRow("GET", "/api/repos/{repo}/data", null, 200, 200, 200, 404),
)

private class SecretsFixture(
    val env: ApiEnv,
    val repoId: Long,
    val otherRepoId: Long,
    val secretId: Long,
    val otherSecretId: Long,
    val admin: String,
    val maintainer: String,
    val viewer: String,
    val outsider: String,
)

private fun makeSecretsFixture(env: ApiEnv): SecretsFixture {
    val admin = env.userWithToken("root", true)
    val maint = env.userWithToken("maint", false)
    val viewer = env.userWithToken("view", false)
    val outsider = env.userWithToken("outsider", false)
    val repo = env.repos.create("demo", "https://example.com/demo.git")
    val other = env.repos.create("other", "https://example.com/other.git")
    env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
    env.members.set(repo.id, viewer.first, ROLE_VIEWER)
    val s = env.vault.put("api-token", null, VALUE)
    val o = env.vault.put("other-only", other.id, VALUE)
    return SecretsFixture(env, repo.id, other.id, s.id, o.id, admin.second, maint.second, viewer.second, outsider.second)
}

// The state every row starts from: the global secret bound to the repo, hosts/prod set globally and for the repo.
private fun reset(f: SecretsFixture) {
    f.env.secrets.bind(f.repoId, f.secretId)
    f.env.data.put(null, "hosts/prod", "global.example")
    f.env.data.put(f.repoId, "hosts/prod", "repo.example")
}

private fun expand(f: SecretsFixture, s: String): String =
    s.replace("{repo}", f.repoId.toString()).replace("{sid}", f.secretId.toString()).replace("{other}", f.otherSecretId.toString())

@Test
fun permissionMatrixOverSecretsBindingsDataAndAudit() {
    for (row in SECRETS_MATRIX) {
        withApi { env ->
            val f = makeSecretsFixture(env)
            val callers = listOf(
                Pair("viewer", f.viewer) to row.viewer,
                Pair("maintainer", f.maintainer) to row.maintainer,
                Pair("outsider", f.outsider) to row.outsider,
                Pair("admin", f.admin) to row.admin, // last: it is the one that may change state
            )
            for ((who, want) in callers) {
                reset(f)
                val r = call(row.method, env.url + expand(f, row.path), who.second, row.body?.let { expand(f, it) })
                assertEquals(want, r.status, row.method + " " + row.path + " as " + who.first + ": " + r.body)
            }
        }
    }
}

@Test
fun noTokenIs401OnEveryRow() = withApi { env ->
    val f = makeSecretsFixture(env)
    for (row in SECRETS_MATRIX) {
        val r = call(row.method, env.url + expand(f, row.path), null, row.body?.let { expand(f, it) })
        assertEquals(401, r.status, row.method + " " + row.path)
    }
}

@Test
fun bindingAnotherReposSecretIsRefused() = withApi { env ->
    val f = makeSecretsFixture(env)
    val b = env.url + "/api/repos/" + f.repoId + "/secret-bindings/"
    // "other-only" is scoped to the other repo: not bindable here, not even by an admin; answered like a missing secret
    for (token in listOf(f.admin, f.maintainer)) {
        assertEquals(404, call("PUT", b + "other-only", token, null).status)
    }
    assertEquals(0, env.secrets.boundList(f.repoId).size)
    assertEquals(404, call("PUT", b + "no-such-secret", f.maintainer, null).status)
    // the other repo's maintainer-visible list does not name it either
    val list = call("GET", env.url + "/api/repos/" + f.repoId + "/secrets", f.maintainer, null)
    assertEquals(200, list.status)
    assertFalse(list.body.contains("other-only"), list.body)
    assertTrue(list.body.contains("\"name\":\"api-token\""), list.body)
    assertTrue(list.body.contains("\"bound\":false"), list.body)
    // its own repo's scoped secret can be bound, by name; the scoped one wins over a global one of the same name
    val own = env.vault.put("own-only", f.repoId, VALUE)
    assertEquals(200, call("PUT", b + "own-only", f.maintainer, null).status)
    val both = env.vault.put("api-token", f.repoId, VALUE)
    assertEquals(200, call("PUT", b + "api-token", f.maintainer, null).status)
    assertEquals(both.id, env.secrets.boundFor(f.repoId, "api-token")!!.id)
    assertEquals(own.id, env.secrets.boundFor(f.repoId, "own-only")!!.id)
    val after = call("GET", env.url + "/api/repos/" + f.repoId + "/secrets", f.maintainer, null)
    assertTrue(after.body.contains("\"bound\":true"), after.body)
    // unbind by name, and what is not bound
    assertEquals(204, call("DELETE", b + "own-only", f.maintainer, null).status)
    assertEquals(404, call("DELETE", b + "own-only", f.maintainer, null).status)
    assertEquals(404, call("DELETE", b + "other-only", f.maintainer, null).status)
}

@Test
fun noResponseBodyContainsASecretValue() = withApi { env ->
    val f = makeSecretsFixture(env)
    val value = "zz-never-return-me-9d41"
    val bodies = mutableListOf<String>()
    fun seen(r: HttpReply, want: Int): HttpReply {
        assertEquals(want, r.status, r.body)
        bodies.add(r.body)
        return r
    }
    seen(call("PUT", env.url + "/api/secrets/live-token", f.admin, "{\"value\":\"" + value + "\"}"), 200)
    seen(call("PUT", env.url + "/api/secrets/live-token", f.admin, "{\"value\":\"" + value + "\"}"), 200) // replace
    seen(call("PUT", env.url + "/api/secrets/live-scoped", f.admin, "{\"value\":\"" + value + "\",\"repoId\":" + f.repoId + "}"), 200)
    seen(call("PUT", env.url + "/api/secrets/Bad Name", f.admin, "{\"value\":\"" + value + "\"}"), 400)
    seen(call("PUT", env.url + "/api/secrets/live-token", f.admin, "{\"value\":\"" + value + "\""), 400) // broken JSON
    seen(call("PUT", env.url + "/api/secrets/live-token", f.maintainer, "{\"value\":\"" + value + "\"}"), 403)
    seen(call("GET", env.url + "/api/secrets", f.admin, null), 200)
    seen(call("GET", env.url + "/api/secrets?limit=1", f.admin, null), 200)
    seen(call("PUT", env.url + "/api/repos/" + f.repoId + "/secret-bindings/live-token", f.maintainer, null), 200)
    seen(call("GET", env.url + "/api/repos/" + f.repoId + "/secret-bindings", f.maintainer, null), 200)
    seen(call("GET", env.url + "/api/repos/" + f.repoId + "/secrets", f.maintainer, null), 200)
    seen(call("PUT", env.url + "/api/repos/" + f.repoId + "/secret-bindings/nope", f.maintainer, null), 404)
    seen(call("DELETE", env.url + "/api/repos/" + f.repoId + "/secret-bindings/live-token", f.maintainer, null), 204)
    seen(call("GET", env.url + "/api/audit", f.admin, null), 200)
    seen(call("GET", env.url + "/api/health", null, null), 200)
    seen(call("DELETE", env.url + "/api/secrets/live-token", f.admin, null), 204)
    seen(call("DELETE", env.url + "/api/secrets/live-token", f.admin, null), 404)
    seen(call("GET", env.url + "/api/audit", f.admin, null), 200)

    val masterKey = go.os.readFile(env.dir + "/master.key").decodeToString().trim()
    assertTrue(bodies.size > 10)
    for (b in bodies) {
        assertFalse(b.contains(value), "a response contains the secret value: " + b)
        assertFalse(b.contains(VALUE), "a response contains a fixture secret value: " + b)
        assertFalse(b.contains(masterKey), "a response contains the master key")
        assertFalse(b.contains("\"value\""), "a secrets route has a value field: " + b)
    }
    // and the value is really stored: the vault still decrypts the fixture secret
    assertEquals(VALUE, env.vault.reveal(f.secretId))
}

@Test
fun putListAndDeleteSecretMetadata() = withApi { env ->
    val f = makeSecretsFixture(env)
    val url = env.url + "/api/secrets/"
    assertEquals(400, call("PUT", url + "has space", f.admin, "{\"value\":\"v\"}").status)
    assertEquals(400, call("PUT", url + "-lead", f.admin, "{\"value\":\"v\"}").status)
    assertEquals(400, call("PUT", url + "ok-name", f.admin, "{}").status) // no value
    assertEquals(400, call("PUT", url + "ok-name", f.admin, "{\"value\":\"\"}").status)
    assertEquals(400, call("PUT", url + "ok-name", f.admin, "not json").status)
    assertEquals(404, call("PUT", url + "ok-name", f.admin, "{\"value\":\"v\",\"repoId\":9999}").status)
    assertEquals(400, call("DELETE", url + "api-token?repoId=x", f.admin, null).status)

    val made = call("PUT", url + "ok-name", f.admin, "{\"value\":\"v\"}")
    assertEquals(200, made.status)
    assertTrue(made.body.contains("\"name\":\"ok-name\""), made.body)
    assertTrue(made.body.contains("\"scope\":\"global\""), made.body)
    assertTrue(made.body.contains("\"kekVersion\":1"), made.body)
    assertTrue(made.body.contains("\"updatedAt\":"), made.body)
    val scoped = call("PUT", url + "ok-name", f.admin, "{\"value\":\"v2\",\"repoId\":" + f.repoId + "}")
    assertTrue(scoped.body.contains("\"scope\":\"repo\""), scoped.body)
    assertTrue(idOf(scoped.body) != idOf(made.body)) // same name, another scope
    assertEquals(idOf(made.body), idOf(call("PUT", url + "ok-name", f.admin, "{\"value\":\"v3\"}").body)) // replace keeps the id
    assertEquals("v3", env.vault.reveal(idOf(made.body)))

    val list = call("GET", env.url + "/api/secrets", f.admin, null)
    assertEquals(200, list.status)
    assertEquals(4, list.body.split("\"name\":").size - 1, list.body) // api-token, other-only, ok-name x2
    val page = call("GET", env.url + "/api/secrets?limit=1", f.admin, null)
    assertEquals(1, page.body.split("\"name\":").size - 1, page.body)
    assertEquals(400, call("GET", env.url + "/api/secrets?limit=0", f.admin, null).status)

    // delete: the scope chooses the secret
    assertEquals(204, call("DELETE", url + "ok-name?repoId=" + f.repoId, f.admin, null).status)
    assertEquals(404, call("DELETE", url + "ok-name?repoId=" + f.repoId, f.admin, null).status)
    assertEquals(204, call("DELETE", url + "ok-name", f.admin, null).status)
    assertNull(env.secrets.get("ok-name", null))
}

@Test
fun auditRecordsPutBindUnbindDeleteWithTheActor() = withApi { env ->
    val f = makeSecretsFixture(env)
    val put = call("PUT", env.url + "/api/secrets/deploy-key", f.admin, "{\"value\":\"v\"}")
    val id = idOf(put.body)
    assertEquals(200, call("PUT", env.url + "/api/repos/" + f.repoId + "/secret-bindings/deploy-key", f.maintainer, null).status)
    assertEquals(204, call("DELETE", env.url + "/api/repos/" + f.repoId + "/secret-bindings/deploy-key", f.maintainer, null).status)
    assertEquals(id, env.audit.list(50L, null)[1].secretId) // while the secret exists the row points to it
    assertEquals(204, call("DELETE", env.url + "/api/secrets/deploy-key", f.admin, null).status)

    val events = env.audit.list(50L, null)
    assertEquals(listOf("secret.delete", "secret.unbind", "secret.bind", "secret.put"), events.map { it.action }) // newest first
    assertEquals(listOf("user:root", "user:maint", "user:maint", "user:root"), events.map { it.actor })
    assertTrue(events.all { it.secretName == "deploy-key" && it.outcome == "ok" })
    assertTrue(events.all { it.secretId == null }) // the secret is gone (ON DELETE SET NULL), the name stays
    assertEquals(f.repoId, events[1].repoId)
    assertNull(events[3].repoId)

    val r = call("GET", env.url + "/api/audit", f.admin, null)
    assertEquals(200, r.status)
    assertTrue(r.body.contains("\"actor\":\"user:maint\""), r.body)
    assertTrue(r.body.contains("\"action\":\"secret.unbind\""), r.body)
    assertTrue(r.body.contains("\"secretName\":\"deploy-key\""), r.body)
    assertTrue(r.body.contains("\"outcome\":\"ok\""), r.body)
    // cursor: limit 1 is the newest event, before=<its id> is the next one
    val first = call("GET", env.url + "/api/audit?limit=1", f.admin, null)
    assertTrue(first.body.contains("secret.delete"), first.body)
    assertFalse(first.body.contains("secret.unbind"), first.body)
    val next = call("GET", env.url + "/api/audit?limit=1&before=" + events[0].id, f.admin, null)
    assertTrue(next.body.contains("secret.unbind"), next.body)
    // a denied or failed request writes no audit row
    val n = env.audit.list(50L, null).size
    call("PUT", env.url + "/api/secrets/x-y", f.maintainer, "{\"value\":\"v\"}")
    call("PUT", env.url + "/api/secrets/-bad", f.admin, "{\"value\":\"v\"}")
    assertEquals(n, env.audit.list(50L, null).size)
}

@Test
fun dataKeysWithSlashRoundTripAndBadKeysAreRefused() = withApi { env ->
    val f = makeSecretsFixture(env)
    val g = env.url + "/api/data/"
    val put = call("PUT", g + "hosts/prod", f.admin, "{\"value\":\"10.0.0.1\"}")
    assertEquals(200, put.status)
    assertTrue(put.body.contains("\"key\":\"hosts/prod\""), put.body)
    val got = call("GET", g + "hosts/prod", f.viewer, null)
    assertEquals(200, got.status)
    assertTrue(got.body.contains("\"value\":\"10.0.0.1\""), got.body)
    assertTrue(got.body.contains("\"scope\":\"global\""), got.body)
    assertEquals(200, call("PUT", g + "hosts/prod", f.admin, "{\"value\":\"10.0.0.2\"}").status) // replace
    assertTrue(call("GET", g + "hosts/prod", f.outsider, null).body.contains("10.0.0.2"))
    assertEquals(404, call("GET", g + "hosts", f.admin, null).status) // a prefix is not a key
    assertEquals(404, call("GET", g + "nope", f.admin, null).status)
    // a JSON value is plain text too
    assertEquals(200, call("PUT", g + "flags", f.admin, "{\"value\":\"{\\\"a\\\":1}\"}").status)
    assertTrue(call("GET", g + "flags", f.admin, null).body.contains("{\\\"a\\\":1}"))

    for (bad in listOf("a..b", "..x", "x..", "hosts/..prod", "a%20b", "a/", "_x", "a%00b", "a".repeat(300))) {
        val r = call("PUT", g + bad, f.admin, "{\"value\":\"v\"}")
        assertEquals(400, r.status, "key " + bad + ": " + r.body)
    }
    assertEquals(400, call("PUT", g + "ok", f.admin, "{}").status) // no value
    // real ../ and // segments never reach the handler: the mux cleans the path and redirects (308 for PUT, which the client follows),
    // so the key that is stored is the cleaned one and never contains ".."
    assertEquals(200, call("PUT", g + "a/../b", f.admin, "{\"value\":\"v\"}").status)
    assertEquals("v", env.data.get(null, "b"))
    assertNull(env.data.get(null, "a"))
    assertNull(env.data.get(null, "a/../b"))
    assertEquals(200, call("PUT", g + "c//d", f.admin, "{\"value\":\"v\"}").status)
    assertEquals("v", env.data.get(null, "c/d"))
    // a repo key may contain a slash as well, and is not visible in the global scope
    val r = env.url + "/api/repos/" + f.repoId + "/data/"
    assertEquals(200, call("PUT", r + "deploy/targets/eu", f.maintainer, "{\"value\":\"eu-1\"}").status)
    assertEquals(400, call("PUT", r + "x/..y", f.maintainer, "{\"value\":\"v\"}").status)
    assertTrue(call("GET", r + "deploy/targets/eu", f.viewer, null).body.contains("\"scope\":\"repo\""))
    assertEquals(404, call("GET", g + "deploy/targets/eu", f.admin, null).status)
    // the list is paged newest first
    val list = call("GET", env.url + "/api/data", f.viewer, null)
    assertEquals(200, list.status)
    assertTrue(list.body.indexOf("flags") < list.body.indexOf("hosts/prod"), list.body)
    assertEquals(1, call("GET", env.url + "/api/data?limit=1", f.viewer, null).body.split("\"key\":").size - 1)
    assertEquals(204, call("DELETE", g + "hosts/prod", f.admin, null).status)
    assertEquals(404, call("DELETE", g + "hosts/prod", f.admin, null).status)
    assertEquals(404, call("GET", g + "hosts/prod", f.admin, null).status)
}

@Test
fun repoDataOverridesGlobalInTheLookupHelper() = withApi { env ->
    val f = makeSecretsFixture(env)
    val g = env.url + "/api/data/hosts/prod"
    val r = env.url + "/api/repos/" + f.repoId + "/data/hosts/prod"
    call("PUT", g, f.admin, "{\"value\":\"global.example\"}")
    // global only: every repo sees it
    assertEquals("global.example", env.data.resolve(f.repoId, "hosts/prod"))
    assertEquals("global.example", env.data.resolve(f.otherRepoId, "hosts/prod"))
    // the repo entry overrides it for its repo only
    assertEquals(200, call("PUT", r, f.maintainer, "{\"value\":\"repo.example\"}").status)
    assertEquals("repo.example", env.data.resolve(f.repoId, "hosts/prod"))
    assertEquals("global.example", env.data.resolve(f.otherRepoId, "hosts/prod"))
    // the REST read of the repo scope returns the repo's own entry, the global one stays readable
    assertTrue(call("GET", r, f.viewer, null).body.contains("repo.example"))
    assertTrue(call("GET", g, f.viewer, null).body.contains("global.example"))
    // deleting the override falls back to the global entry
    assertEquals(204, call("DELETE", r, f.maintainer, null).status)
    assertEquals("global.example", env.data.resolve(f.repoId, "hosts/prod"))
    assertNull(env.data.resolve(f.repoId, "missing"))
}

@Test
fun secretLookupHelperPrefersTheRepoScopeAndNeedsABinding() = withApi { env ->
    val f = makeSecretsFixture(env)
    val global = env.vault.put("token", null, "g")
    val scoped = env.vault.put("token", f.repoId, "r")
    assertNull(env.secrets.boundFor(f.repoId, "token")) // not bound: no access
    env.secrets.bind(f.repoId, global.id)
    assertEquals(global.id, env.secrets.boundFor(f.repoId, "token")!!.id)
    env.secrets.bind(f.repoId, scoped.id)
    assertEquals(scoped.id, env.secrets.boundFor(f.repoId, "token")!!.id) // repo scope first
    assertNull(env.secrets.boundFor(f.otherRepoId, "token"))
    assertNull(env.secrets.boundFor(f.repoId, "other-only"))
}

@Test
fun healthReportsTheVaultState() = withApi { env ->
    val r = call("GET", env.url + "/api/health", null, null)
    assertTrue(r.body.contains("\"vault\":\"unlocked\""), r.body)
}

@Test
fun secretNamePatternMatchesTheSpec() {
    assertTrue(validSecretName("deploy-key"))
    assertTrue(validSecretName("DEMO_TOKEN"))
    assertFalse(validSecretName("_Deploy"))
}
