package genki.cli

import genki.sentinel.api.AgentDto
import genki.sentinel.api.AgentLogDto
import genki.sentinel.api.CreateTriggerRequest
import genki.sentinel.api.RepoDto
import genki.sentinel.api.TriggerDto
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
import gokotlin.http.post
import gokotlin.http.status
import kotlin.test.*

// `genki trigger` and `genki agent builds|log` (P5-03) against an httptest Sentinel: what reaches the API and the exit codes.

class TriggerCalls {
    val log = mutableListOf<String>()
}

fun triggerSentinel(calls: TriggerCalls): Server {
    val mux = newServeMux()
    mux.get("/api/repos") { w, r -> w.json(listOf(RepoDto(id = 7, name = "hello", defaultBranch = "main"))) }
    mux.post("/api/repos/{id}/triggers") { w, r ->
        val req = CreateTriggerRequest()
        unmarshal(readAll(r.body), req)
        var p = ""
        val m = req.params ?: mapOf()
        for (k in m.keys.sorted()) p += k + "=" + (m[k] ?: "") + ";"
        calls.log.add("POST " + r.pathValue("id") + " " + req.kind + "|" + req.spec + "|" + req.intervalS.toString() + "|" + p)
        if (req.kind == "poll" && req.intervalS < 30L) {
            writeError(w, 400, "bad_request", "intervalS must be at least 30 seconds for a poll trigger")
        } else {
            w.json(TriggerDto(id = 4, repoId = 7, kind = req.kind, spec = req.spec, intervalS = req.intervalS, params = m, enabled = true), 201)
        }
    }
    mux.get("/api/repos/{id}/triggers") { w, r ->
        calls.log.add("GET triggers " + r.pathValue("id"))
        w.json(listOf(TriggerDto(id = 4, repoId = 7, kind = "poll", spec = "main", intervalS = 60, enabled = true, lastError = "boom")))
    }
    mux.delete("/api/repos/{id}/triggers/{tid}") { w, r ->
        calls.log.add("DELETE " + r.pathValue("id") + " " + r.pathValue("tid"))
        if (r.pathValue("tid") == "99") writeError(w, 404, "not_found", "no such trigger") else w.status(204)
    }
    mux.get("/api/repos/{id}/agents") { w, r ->
        w.json(listOf(AgentDto(id = 3, repoId = 7, source = "build", status = "Failed", treeSha256 = "abcdef0123", error = "Pipeline.kt:1:1: error: x")))
    }
    mux.get("/api/repos/{id}/agents/{agentId}/log") { w, r ->
        if (r.pathValue("agentId") == "3") w.json(AgentLogDto(3, "Failed", "Pipeline.kt:1:1: error: x", false, "line one\nPipeline.kt:1:1: error: x\n")) else writeError(w, 404, "not_found", "no such built agent")
    }
    return newServer(mux)
}

fun withTriggerSentinel(block: (TriggerCalls) -> Unit) {
    val home = mkdirTemp("", "genki-trig-home-")
    val calls = TriggerCalls()
    val srv = triggerSentinel(calls)
    try {
        setenv("HOME", home)
        writeCredentials(Credentials(srv.url, "gk_trig_token", "root"))
        block(calls)
    } finally {
        srv.close()
        removeAll(home)
    }
}

@Test
fun triggerAddSendsPollAndCronWithTheirParts() {
    withTriggerSentinel { calls ->
        assertEquals(0, triggerCommand(listOf("add", "hello", "poll", "release/*", "--interval", "120", "--param", "env=prod", "--param=who=ci")))
        assertEquals(0, triggerCommand(listOf("add", "hello", "poll", "main")))
        assertEquals(0, triggerCommand(listOf("add", "hello", "cron", "*/5 * * * *", "--param", "a=b=c")))
        assertEquals(
            listOf("POST 7 poll|release/*|120|env=prod;who=ci;", "POST 7 poll|main|60|", "POST 7 cron|*/5 * * * *|0|a=b=c;"),
            calls.log,
        )
    }
}

@Test
fun triggerListRmAndTheServersRefusalsAreExitCodes() {
    withTriggerSentinel { calls ->
        assertEquals(0, triggerCommand(listOf("list", "hello")))
        assertEquals(0, triggerCommand(listOf("rm", "hello", "4")))
        assertEquals(listOf("GET triggers 7", "DELETE 7 4"), calls.log)
        assertEquals(1, triggerCommand(listOf("rm", "hello", "99")), "404 from the server")
        assertEquals(1, triggerCommand(listOf("add", "hello", "poll", "main", "--interval", "5")), "400 from the server")
        assertEquals(1, triggerCommand(listOf("list", "nope")), "no such repo")
    }
}

@Test
fun triggerUsageMistakesAreExit2AndSendNothing() {
    withTriggerSentinel { calls ->
        assertEquals(2, triggerCommand(listOf()))
        assertEquals(2, triggerCommand(listOf("add", "hello", "poll")))
        assertEquals(2, triggerCommand(listOf("add", "hello", "git", "main")))
        assertEquals(2, triggerCommand(listOf("add", "hello", "cron", "* * * * *", "--interval", "30")))
        assertEquals(2, triggerCommand(listOf("add", "hello", "poll", "main", "--interval", "soon")))
        assertEquals(2, triggerCommand(listOf("add", "hello", "poll", "main", "--param", "novalue")))
        assertEquals(2, triggerCommand(listOf("add", "hello", "poll", "main", "--bogus")))
        assertEquals(2, triggerCommand(listOf("rm", "hello", "four")))
        assertEquals(2, triggerCommand(listOf("list", "hello", "extra")))
        assertEquals(2, triggerCommand(listOf("list", "hello", "--param", "a=b")))
        assertEquals(0, calls.log.size, "nothing reached the API")
    }
}

@Test
fun agentBuildsAndLogReadTheBuilds() {
    withTriggerSentinel { calls ->
        assertEquals(0, agentCommand(listOf("builds", "hello")))
        assertEquals(0, agentCommand(listOf("log", "hello", "3")))
        assertEquals(1, agentCommand(listOf("log", "hello", "8")), "no such build")
        assertEquals(2, agentCommand(listOf("log", "hello")))
        assertEquals(2, agentCommand(listOf("log", "hello", "x")))
        assertEquals(2, agentCommand(listOf("builds")))
        assertEquals(2, agentCommand(listOf("frobnicate")))
    }
}

@Test
fun withoutCredentialsTriggerAndAgentLogSayToLogIn() {
    val home = mkdirTemp("", "genki-trig-home-")
    try {
        setenv("HOME", home)
        assertEquals(1, triggerCommand(listOf("list", "hello")))
        assertEquals(1, agentCommand(listOf("builds", "hello")))
    } finally {
        removeAll(home)
    }
}
