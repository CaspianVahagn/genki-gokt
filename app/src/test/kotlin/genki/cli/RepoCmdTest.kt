package genki.cli

import genki.sentinel.api.CreateRepoRequest
import genki.sentinel.api.PatchRepoRequest
import genki.sentinel.api.PutSecretRequest
import genki.sentinel.api.RepoDto
import genki.sentinel.api.SecretDto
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
import gokotlin.http.get
import gokotlin.http.json
import gokotlin.http.patch
import gokotlin.http.post
import gokotlin.http.put
import kotlin.test.*

// `genki repo add` and `genki repo list` (P9-05) against an httptest Sentinel: the order of the requests, where the credential goes, the
// exit codes. The credential text reaches the API only as the secret's value; it never comes from an argument.

class RepoSent {
    val log = mutableListOf<String>()
    val values = mutableListOf<String>()
    var secretStatus = 200
    var patchStatus = 200
}

fun repoSentinel(s: RepoSent): Server {
    val mux = newServeMux()
    mux.get("/api/repos") { w, r -> w.json(listOf(RepoDto(id = 7, name = "hello", url = "file:///x", defaultBranch = "main", agentSource = "build"))) }
    mux.post("/api/repos") { w, r ->
        val req = CreateRepoRequest()
        unmarshal(readAll(r.body), req)
        s.log.add("POST repo " + req.name + " branch=" + req.defaultBranch + " source=" + req.agentSource + " cred=" + req.gitCredentialSecret)
        w.json(RepoDto(id = 9, name = req.name, url = req.url, defaultBranch = req.defaultBranch, agentSource = req.agentSource), 201)
    }
    mux.put("/api/secrets/{name}") { w, r ->
        val req = PutSecretRequest()
        unmarshal(readAll(r.body), req)
        s.log.add("PUT secret " + r.pathValue("name") + " repo=" + (if (req.repoId == null) "-" else req.repoId.toString()))
        s.values.add(req.value ?: "")
        if (s.secretStatus != 200) {
            writeError(w, 503, "vault_locked", "the vault is locked")
        } else {
            w.json(SecretDto(id = 1, name = r.pathValue("name"), scope = "repo", repoId = 9, kekVersion = 1))
        }
    }
    mux.patch("/api/repos/{id}") { w, r ->
        val req = PatchRepoRequest()
        unmarshal(readAll(r.body), req)
        s.log.add("PATCH repo " + r.pathValue("id") + " cred=" + (req.gitCredentialSecret ?: "-"))
        if (s.patchStatus != 200) {
            writeError(w, 500, "internal", "boom")
        } else {
            w.json(RepoDto(id = 9, name = "hello2", url = "file:///x", defaultBranch = "main", agentSource = "build", gitCredentialSecret = req.gitCredentialSecret ?: ""))
        }
    }
    return newServer(mux)
}

fun withRepoSentinel(block: (RepoSent) -> Unit) {
    val home = mkdirTemp("", "genki-repo-home-")
    val s = RepoSent()
    val srv = repoSentinel(s)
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
fun repoAddWithCredentialStdinCreatesThenStoresAndLinksTheSecret() {
    withRepoSentinel { s ->
        assertEquals(0, repoCommandWith(listOf("add", "hello", "file:///x", "--credential-stdin"), { "tok123\n" }))
        assertEquals(listOf(
            "POST repo hello branch=main source=build cred=",
            "PUT secret GIT_CREDENTIAL repo=9",
            "PATCH repo 9 cred=GIT_CREDENTIAL",
        ), s.log)
        assertEquals(listOf("tok123"), s.values, "one line break is not part of the token")
    }
}

@Test
fun repoAddKeepsTheFinalLineBreakOfAnSshKey() {
    withRepoSentinel { s ->
        val key = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\n"
        assertEquals(0, repoCommandWith(listOf("add", "keyed", "ssh://git@host/x.git", "--credential-stdin", "--branch", "dev", "--agent-source", "upload"), { key }))
        assertEquals("POST repo keyed branch=dev source=upload cred=", s.log[0])
        assertEquals(key, s.values[0])
    }
}

@Test
fun repoAddWithCredentialSecretNamesItInTheCreate() {
    withRepoSentinel { s ->
        assertEquals(0, repoCommandWith(listOf("add", "hello2", "file:///x", "--credential-secret", "DEPLOY_TOKEN"), { "unused" }))
        assertEquals(listOf("POST repo hello2 branch=main source=build cred=DEPLOY_TOKEN"), s.log)
    }
}

@Test
fun repoAddFailureAfterTheCreateSaysWhatIsLeftAndExitsOne() {
    withRepoSentinel { s ->
        s.secretStatus = 503
        assertEquals(1, repoCommandWith(listOf("add", "hello", "file:///x", "--credential-stdin"), { "tok\n" }))
        assertEquals(listOf("POST repo hello branch=main source=build cred=", "PUT secret GIT_CREDENTIAL repo=9"), s.log, "no link after a failed store")
    }
    withRepoSentinel { s ->
        s.patchStatus = 500
        assertEquals(1, repoCommandWith(listOf("add", "hello", "file:///x", "--credential-stdin"), { "tok\n" }))
        assertEquals(3, s.log.size)
    }
}

@Test
fun repoAddRefusesBadArgumentsAndAnEmptyCredentialBeforeCreating() {
    withRepoSentinel { s ->
        assertEquals(2, repoCommandWith(listOf("add", "hello", "file:///x", "--credential", "tok"), { "unused" }), "no credential argument")
        assertEquals(2, repoCommandWith(listOf("add", "hello", "file:///x", "--credential=tok"), { "unused" }))
        assertEquals(2, repoCommandWith(listOf("add", "hello", "file:///x", "--credential-stdin", "--credential-secret", "X"), { "tok" }), "both credential flags")
        assertEquals(2, repoCommandWith(listOf("add", "hello", "file:///x", "--agent-source", "pull"), { "unused" }))
        assertEquals(2, repoCommandWith(listOf("add", "hello"), { "unused" }), "no url")
        assertEquals(2, repoCommandWith(listOf("add", "hello", "file:///x", "--frobnicate"), { "unused" }))
        assertEquals(2, repoCommandWith(listOf("list", "extra"), { "unused" }))
        assertEquals(2, repoCommandWith(listOf("remove", "hello"), { "unused" }))
        assertEquals(2, repoCommandWith(listOf("add", "hello", "file:///x", "--credential-stdin"), { "\n" }), "empty credential")
        assertEquals(0, s.log.size, "nothing was created")
    }
}

@Test
fun repoListReadsTheVisibleRepos() {
    withRepoSentinel { s ->
        assertEquals(0, repoCommandWith(listOf("list"), { "unused" }))
    }
}
