package genki.cli

import genki.sentinel.api.CreateRepoTokenRequest
import genki.sentinel.api.CreatedRepoTokenDto
import genki.sentinel.api.RepoDto
import genki.sentinel.api.RepoTokenDto
import genki.sentinel.api.writeError
import go.encoding.json.unmarshal
import go.io.readAll
import go.net.http.httptest.Server
import go.net.http.httptest.newServer
import go.net.http.newServeMux
import go.os.mkdirTemp
import go.os.removeAll
import go.os.setenv
import go.os.unsetenv
import gokotlin.http.delete
import gokotlin.http.get
import gokotlin.http.json
import gokotlin.http.post
import gokotlin.http.status
import kotlin.test.*

// `genki token create|list|revoke` (P9-05) against an httptest Sentinel: the request of each, the default expiry, the exit codes.
// The token itself is only in the create answer; the test does not look at stdout (the command prints it there and nothing else).

class TokenSent {
    val log = mutableListOf<String>()
}

fun tokenSentinel(s: TokenSent): Server {
    val mux = newServeMux()
    mux.get("/api/repos") { w, r -> w.json(listOf(RepoDto(id = 7, name = "hello", url = "file:///x", defaultBranch = "main", agentSource = "build"))) }
    mux.post("/api/repos/{id}/tokens") { w, r ->
        val req = CreateRepoTokenRequest()
        unmarshal(readAll(r.body), req)
        s.log.add("POST token " + req.label + " days=" + (req.expiresInDays?.toString() ?: "-"))
        w.json(CreatedRepoTokenDto(id = 4, repoId = 7, label = req.label, user = "root", expiresAt = null, token = "gk_repo_plain"), 201)
    }
    mux.get("/api/repos/{id}/tokens") { w, r ->
        s.log.add("GET tokens " + r.pathValue("id"))
        w.json(listOf(RepoTokenDto(id = 4, repoId = 7, label = "ci", user = "root")))
    }
    mux.delete("/api/repos/{id}/tokens/{tid}") { w, r ->
        if (r.pathValue("tid") == "99") {
            writeError(w, 404, "not_found", "no such token")
        } else {
            s.log.add("DELETE token " + r.pathValue("tid"))
            w.status(204)
        }
    }
    return newServer(mux)
}

fun withTokenSentinel(block: (TokenSent) -> Unit) {
    val home = mkdirTemp("", "genki-token-home-")
    val s = TokenSent()
    val srv = tokenSentinel(s)
    try {
        setenv("HOME", home)
        unsetenv("GENKI_TOKEN")
        unsetenv("GENKI_URL")
        writeCredentials(Credentials(srv.url, "gk_cmd_token", "root"))
        block(s)
    } finally {
        srv.close()
        removeAll(home)
    }
}

@Test
fun tokenCreateSendsTheLabelAndTheExpiry() {
    withTokenSentinel { s ->
        assertEquals(0, tokenCommand(listOf("create", "hello", "--label", "ci")))
        assertEquals(0, tokenCommand(listOf("create", "hello", "--label=nightly", "--expires-days", "0")))
        assertEquals(0, tokenCommand(listOf("create", "hello", "--label", "short", "--expires-days=30")))
        assertEquals(listOf("POST token ci days=90", "POST token nightly days=0", "POST token short days=30"), s.log)
    }
}

@Test
fun tokenBadArgumentsExitTwoWithoutARequest() {
    withTokenSentinel { s ->
        assertEquals(2, tokenCommand(listOf("create", "hello")), "no label")
        assertEquals(2, tokenCommand(listOf("create", "hello", "--label", "ci", "--expires-days", "3651")))
        assertEquals(2, tokenCommand(listOf("create", "hello", "--label", "ci", "--expires-days", "soon")))
        assertEquals(2, tokenCommand(listOf("create", "hello", "--label", "")))
        assertEquals(2, tokenCommand(listOf("list", "hello", "--label", "ci")))
        assertEquals(2, tokenCommand(listOf("revoke", "hello", "x")))
        assertEquals(2, tokenCommand(listOf("revoke", "hello")))
        assertEquals(2, tokenCommand(listOf("frobnicate", "hello")))
        assertEquals(0, s.log.size, "nothing reached the API")
    }
}

@Test
fun tokenListAndRevoke() {
    withTokenSentinel { s ->
        assertEquals(0, tokenCommand(listOf("list", "hello")))
        assertEquals(0, tokenCommand(listOf("revoke", "hello", "4")))
        assertEquals(1, tokenCommand(listOf("revoke", "hello", "99")), "not a token of the repo")
        assertEquals(1, tokenCommand(listOf("list", "nosuchrepo")))
        assertEquals(listOf("GET tokens 7", "DELETE token 4"), s.log)
    }
}
