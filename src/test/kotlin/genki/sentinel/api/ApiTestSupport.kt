package genki.sentinel.api

import genki.sentinel.auth.hashPassword
import genki.sentinel.auth.newToken
import genki.sentinel.auth.sha256Hex
import genki.sentinel.store.AuditRepo
import genki.sentinel.store.DataRepo
import genki.sentinel.store.MemberRepo
import genki.sentinel.store.RepoRepo
import genki.sentinel.store.SecretRepo
import genki.sentinel.store.Store
import genki.sentinel.store.TokenRepo
import genki.sentinel.store.UserRepo
import genki.sentinel.store.openStore
import genki.sentinel.vault.Vault
import genki.sentinel.vault.bootVault
import go.bytes.newReader
import go.io.readAll
import go.net.http.Client
import go.net.http.newRequest
import go.net.http.httptest.*
import go.os.mkdirTemp
import go.os.removeAll

// Shared by the API tests of this package: a real store (temp dir), the real deps (buildApiDeps) behind an httptest server.
class ApiEnv(val store: Store, val dir: String, val hub: Hub, val srv: Server, val vault: Vault) {
    val users = UserRepo(store)
    val repos = RepoRepo(store)
    val members = MemberRepo(store)
    val tokens = TokenRepo(store)
    val secrets = SecretRepo(store)
    val data = DataRepo(store)
    val audit = AuditRepo(store)
    val url: String = srv.url

    // A user plus a ready token, without the argon2 round of a login (the login path has its own tests).
    fun userWithToken(name: String, isAdmin: Boolean): Pair<Long, String> {
        val u = users.create(name, "x", isAdmin)
        val t = newToken()
        tokens.create(u.id, sha256Hex(t), "test", null)
        return Pair(u.id, t)
    }
}

// GK-017: non-generic block (Unit-returning lambdas)
fun withApi(block: (ApiEnv) -> Unit) {
    val dir = mkdirTemp("", "genki-api-")
    try {
        val store = openStore(dir + "/genki.db")
        val hub = Hub()
        val vault = bootVault(store, dir, "").vault
        val srv = newServer(apiMux(buildApiDeps(store, dir, null, vault), hub))
        try {
            block(ApiEnv(store, dir, hub, srv, vault))
        } finally {
            srv.close()
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}

class HttpReply(val status: Int, val body: String)

// token == null: no Authorization header. body == null: no body.
fun call(method: String, url: String, token: String?, body: String?): HttpReply {
    val req = newRequest(method, url, if (body == null) null else newReader(body.toByteArray()))
    if (token != null) req.header.set("Authorization", "Bearer " + token)
    if (body != null) req.header.set("Content-Type", "application/json")
    val resp = Client().`do`(req)
    val text = readAll(resp.body).decodeToString()
    return HttpReply(resp.statusCode, text)
}

// A raw-bytes POST (the agent upload). token == null: no Authorization header. sha == null: no X-Genki-Sha256 header.
fun callRaw(url: String, token: String?, sha: String?, body: ByteArray): HttpReply {
    val req = newRequest("POST", url, newReader(body))
    if (token != null) req.header.set("Authorization", "Bearer " + token)
    if (sha != null) req.header.set("X-Genki-Sha256", sha)
    req.header.set("Content-Type", "application/octet-stream")
    val resp = Client().`do`(req)
    val text = readAll(resp.body).decodeToString()
    return HttpReply(resp.statusCode, text)
}

fun idOf(json: String): Long {
    val k = json.indexOf("\"id\":")
    var i = k + 5
    var j = i
    while (j < json.length && json[j] >= '0' && json[j] <= '9') j++
    return json.substring(i, j).toLong()
}
