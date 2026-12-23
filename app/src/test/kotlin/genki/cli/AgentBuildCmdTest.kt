package genki.cli

import genki.protocol.Log
import genki.protocol.Message
import genki.protocol.RunEnd
import genki.sentinel.api.AgentDto
import genki.sentinel.api.AgentLogDto
import genki.sentinel.api.BuildAgentRequest
import genki.sentinel.api.RepoDto
import go.encoding.json.unmarshal
import go.io.readAll
import go.net.http.httptest.Server
import go.net.http.httptest.newServer
import go.net.http.newServeMux
import go.os.mkdirTemp
import go.os.removeAll
import go.os.setenv
import go.os.unsetenv
import gokotlin.concurrent.*
import gokotlin.http.get
import gokotlin.http.json
import gokotlin.http.post
import kotlin.test.*

// `genki agent build <repo> [--ref r]` (P9-02, P9-05) against an httptest Sentinel: a Ready build answers at once (200), the exit code
// follows the status over REST, and followBuild prints the lines the feed did not deliver. The live feed itself needs a WebSocket server:
// the tests give followBuild a canned feed instead.

class BuildSent {
    val log = mutableListOf<String>()
    var logStatus = "Failed"
}

fun buildSentinel(s: BuildSent): Server {
    val mux = newServeMux()
    mux.get("/api/repos") { w, r -> w.json(listOf(RepoDto(id = 7, name = "hello", url = "file:///x", defaultBranch = "main", agentSource = "build"))) }
    mux.post("/api/repos/{id}/agents/build") { w, r ->
        val req = BuildAgentRequest()
        unmarshal(readAll(r.body), req)
        s.log.add("POST build ref=" + req.ref)
        if (req.ref == "ready") {
            w.json(AgentDto(id = 11, repoId = 7, source = "build", status = "Ready"), 200)
        } else {
            w.json(AgentDto(id = 12, repoId = 7, source = "build", status = "Building"), 202)
        }
    }
    mux.get("/api/repos/{id}/agents/{bid}/log") { w, r ->
        s.log.add("GET log " + r.pathValue("bid"))
        w.json(AgentLogDto(agentId = 12, status = s.logStatus, error = if (s.logStatus == "Failed") "compile error" else "", log = "line0\nline1\nline2\n"))
    }
    return newServer(mux)
}

fun withBuildSentinel(block: (BuildSent, Server) -> Unit) {
    val home = mkdirTemp("", "genki-build-home-")
    val s = BuildSent()
    val srv = buildSentinel(s)
    try {
        setenv("HOME", home)
        unsetenv("GENKI_URL")
        setenv("GENKI_TOKEN", "gk_build")
        setenv("GENKI_URL", srv.url)
        block(s, srv)
    } finally {
        unsetenv("GENKI_TOKEN")
        unsetenv("GENKI_URL")
        srv.close()
        removeAll(home)
    }
}

@Test
fun agentBuildReadyAnswerExitsZeroAtOnce() {
    withBuildSentinel { s, srv ->
        assertEquals(0, agentCommand(listOf("build", "hello", "--ref", "ready")))
        assertEquals(listOf("POST build ref=ready"), s.log, "no log is followed for a Ready build")
    }
}

@Test
fun agentBuildBadArgumentsExitTwo() {
    withBuildSentinel { s, srv ->
        assertEquals(2, agentCommand(listOf("build")))
        assertEquals(2, agentCommand(listOf("build", "hello", "--ref")))
        assertEquals(2, agentCommand(listOf("build", "hello", "--frobnicate")))
        assertEquals(2, agentCommand(listOf("build", "a", "b")))
        assertEquals(0, s.log.size)
    }
}

@Test
fun followBuildPrintsWhatTheFeedMissedAndExitsOnTheRESTStatus() {
    withBuildSentinel { s, srv ->
        val api = HttpApi(srv.url, "gk_build")
        // the feed saw line1 only (it started late); the whole log has three lines
        val events = Chan<Message>(16)
        events.send(Log("build", "stdout", "line1", false))
        events.send(Log("status", "Failed", "", false))
        events.send(RunEnd("Failed"))
        val out = mutableListOf<String>()
        assertEquals(1, followBuild(api, 7, 12, RunFeed(events, { }), { line -> out.add(line) }))
        assertEquals(listOf("line1", "status Failed", "line2", "build #12 Failed, compile error"), out)
    }
}

@Test
fun followBuildWithNoLiveLinesPrintsTheWholeLogAndExitsZeroForReady() {
    withBuildSentinel { s, srv ->
        s.logStatus = "Ready"
        val api = HttpApi(srv.url, "gk_build")
        val events = Chan<Message>(4)
        events.send(RunEnd("Ready"))
        val out = mutableListOf<String>()
        assertEquals(0, followBuild(api, 7, 12, RunFeed(events, { }), { line -> out.add(line) }))
        assertEquals(listOf("line0", "line1", "line2", "build #12 Ready"), out)
    }
}
