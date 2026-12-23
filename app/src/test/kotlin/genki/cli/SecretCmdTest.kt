package genki.cli

import genki.sentinel.api.DataDto
import genki.sentinel.api.PutDataRequest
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
import gokotlin.http.delete
import gokotlin.http.get
import gokotlin.http.json
import gokotlin.http.status
import gokotlin.http.put
import kotlin.test.*

// `genki secret` and `genki data` (P4-04) against an httptest Sentinel: what reaches the API, the exit codes, and that the value
// never comes from or goes to anything but stdin and the request body. HOME is a temp dir with credentials, as for `genki login`.

class SecretCalls {
    val log = mutableListOf<String>()
    val values = mutableListOf<String>()
}

fun cmdSentinel(calls: SecretCalls): Server {
    val mux = newServeMux()
    mux.get("/api/repos") { w, r -> w.json(listOf(RepoDto(id = 7, name = "hello", defaultBranch = "main"))) }
    mux.put("/api/secrets/{name}") { w, r ->
        val req = PutSecretRequest()
        unmarshal(readAll(r.body), req)
        calls.log.add("PUT secret " + r.pathValue("name") + " repo=" + (if (req.repoId == null) "-" else req.repoId.toString()))
        calls.values.add(req.value ?: "")
        if (r.header.get("Authorization") != "Bearer gk_cmd_token") {
            writeError(w, 401, "unauthorized", "invalid token")
        } else if (r.pathValue("name") == "forbidden") {
            writeError(w, 403, "forbidden", "admin only")
        } else {
            w.json(SecretDto(id = 1, name = r.pathValue("name"), scope = "global", kekVersion = 1))
        }
    }
    mux.get("/api/secrets") { w, r -> w.json(listOf(SecretDto(id = 1, name = "DEMO_TOKEN", scope = "global", kekVersion = 2), SecretDto(id = 2, name = "KEY", scope = "repo", repoId = 7, kekVersion = 1))) }
    mux.put("/api/repos/{id}/secret-bindings/{name}") { w, r ->
        calls.log.add("PUT bind " + r.pathValue("id") + " " + r.pathValue("name"))
        w.json(SecretDto(id = 1, name = r.pathValue("name"), scope = "global"))
    }
    mux.delete("/api/repos/{id}/secret-bindings/{name}") { w, r ->
        calls.log.add("DELETE bind " + r.pathValue("id") + " " + r.pathValue("name"))
        w.status(204)
    }
    mux.put("/api/data/{key...}") { w, r ->
        val req = PutDataRequest()
        unmarshal(readAll(r.body), req)
        calls.log.add("PUT data " + r.pathValue("key"))
        calls.values.add(req.value ?: "")
        w.json(DataDto(r.pathValue("key"), req.value ?: "", "global"))
    }
    mux.put("/api/repos/{id}/data/{key...}") { w, r ->
        val req = PutDataRequest()
        unmarshal(readAll(r.body), req)
        calls.log.add("PUT repo " + r.pathValue("id") + " data " + r.pathValue("key"))
        w.json(DataDto(r.pathValue("key"), req.value ?: "", "repo", 7))
    }
    mux.get("/api/data/{key...}") { w, r ->
        if (r.pathValue("key") == "hosts/prod") w.json(DataDto("hosts/prod", "prod.example.org", "global")) else writeError(w, 404, "not_found", "no such data key")
    }
    return newServer(mux)
}

fun withCmdSentinel(block: (SecretCalls) -> Unit) {
    val home = mkdirTemp("", "genki-cmd-home-")
    val calls = SecretCalls()
    val srv = cmdSentinel(calls)
    try {
        setenv("HOME", home)
        writeCredentials(Credentials(srv.url, "gk_cmd_token", "root"))
        block(calls)
    } finally {
        srv.close()
        removeAll(home)
    }
}

@Test
fun secretSetSendsTheValueFromStdinInTheBodyOnly() {
    withCmdSentinel { calls ->
        assertEquals(0, secretCommandWith(listOf("set", "DEMO_TOKEN", "--value-stdin"), { "s3cr3t/+?" }))
        assertEquals(0, secretCommandWith(listOf("set", "KEY", "--repo", "hello", "--value-stdin"), { "v2" }))
        assertEquals(listOf("PUT secret DEMO_TOKEN repo=-", "PUT secret KEY repo=7"), calls.log)
        assertEquals(listOf("s3cr3t/+?", "v2"), calls.values)
    }
}

@Test
fun secretSetRefusesAValueOnTheCommandLineAndNeedsTheStdinFlag() {
    withCmdSentinel { calls ->
        assertEquals(2, secretCommandWith(listOf("set", "X", "--value", "hunter2"), { "unused" }))
        assertEquals(2, secretCommandWith(listOf("set", "X", "--value=hunter2"), { "unused" }))
        assertEquals(2, secretCommandWith(listOf("set", "X"), { "unused" }), "no --value-stdin: usage")
        assertEquals(2, secretCommandWith(listOf("set", "--value-stdin"), { "unused" }), "no name")
        assertEquals(2, secretCommandWith(listOf("bind", "hello"), { "" }))
        assertEquals(2, secretCommandWith(listOf("frobnicate"), { "" }))
        assertEquals(0, calls.log.size, "nothing reached the API")
        // an empty stdin stores nothing
        assertEquals(1, secretCommandWith(listOf("set", "X", "--value-stdin"), { "" }))
        assertEquals(0, calls.log.size)
    }
}

@Test
fun secretBindUnbindListAndErrors() {
    withCmdSentinel { calls ->
        assertEquals(0, secretCommandWith(listOf("bind", "hello", "DEMO_TOKEN"), { "" }))
        assertEquals(0, secretCommandWith(listOf("unbind", "hello", "DEMO_TOKEN"), { "" }))
        assertEquals(listOf("PUT bind 7 DEMO_TOKEN", "DELETE bind 7 DEMO_TOKEN"), calls.log)
        assertEquals(0, secretCommandWith(listOf("list"), { "" }))
        // an unknown repo and an API refusal are exit 1
        assertEquals(1, secretCommandWith(listOf("bind", "nope", "DEMO_TOKEN"), { "" }))
        assertEquals(1, secretCommandWith(listOf("set", "forbidden", "--value-stdin"), { "v" }))
    }
}

@Test
fun dataSetAndGetUseTheGlobalOrTheRepoScope() {
    withCmdSentinel { calls ->
        assertEquals(0, dataCommandWith(listOf("set", "hosts/prod", "--value-stdin"), { "prod.example.org" }))
        assertEquals(0, dataCommandWith(listOf("set", "region", "--repo", "hello", "--value-stdin"), { "eu" }))
        assertEquals(listOf("PUT data hosts/prod", "PUT repo 7 data region"), calls.log)
        assertEquals(0, dataCommandWith(listOf("get", "hosts/prod"), { "" }))
        assertEquals(1, dataCommandWith(listOf("get", "missing"), { "" }))
        assertEquals(2, dataCommandWith(listOf("set", "k"), { "" }))
        assertEquals(2, dataCommandWith(listOf("get", "k", "--value-stdin"), { "" }))
    }
}

@Test
fun withoutCredentialsTheCommandsSayToLogIn() {
    val home = mkdirTemp("", "genki-cmd-home-")
    try {
        setenv("HOME", home)
        assertEquals(1, secretCommandWith(listOf("list"), { "" }))
        assertEquals(1, dataCommandWith(listOf("get", "k"), { "" }))
    } finally {
        removeAll(home)
    }
}

@Test
fun parseCmdArgsSeparatesPositionalsAndFlags() {
    val a = parseCmdArgs(listOf("NAME", "--repo", "r", "--value-stdin"))
    assertEquals(listOf("NAME"), a.positional)
    assertEquals("r", a.repo)
    assertTrue(a.valueStdin)
    assertEquals("r2", parseCmdArgs(listOf("--repo=r2")).repo)
    assertFails { parseCmdArgs(listOf("--repo")) }
}
