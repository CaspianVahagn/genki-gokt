package genki.cli

import genki.protocol.Log
import genki.protocol.Message
import genki.protocol.Request
import genki.protocol.Response
import genki.protocol.RunEnd
import genki.protocol.RunMeta
import genki.protocol.StageStart
import genki.sentinel.DEFAULT_URL
import genki.sentinel.api.RepoDto
import genki.sentinel.api.writeError
import genki.sentinel.runs.RunDto
import genki.sentinel.runs.RunSnapshot
import go.context.background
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

// `genki run` (P9-05) against an httptest Sentinel, and followRun on a canned feed (a Chan filled before the call: the feed never blocks).
// The exit codes come from the run's status over REST. HOME is a temp dir; GENKI_TOKEN and GENKI_URL are unset again after each test.

class RunSent {
    val log = mutableListOf<String>()

    // The statuses GET .../runs/:n answers, one per poll (the last one repeats).
    var statuses = mutableListOf("Succeeded")
    var runError = ""
    var polls = 0
    var pollsFail = false
    var startRefused = false
    var expectToken = "gk_run"
}

fun runSentinel(s: RunSent): Server {
    val mux = newServeMux()
    mux.get("/api/repos") { w, r -> w.json(listOf(RepoDto(id = 7, name = "hello", url = "file:///x", defaultBranch = "main", agentSource = "build"))) }
    mux.post("/api/repos/{id}/runs") { w, r ->
        s.log.add("POST run " + r.pathValue("id"))
        if (r.header.get("Authorization") != "Bearer " + s.expectToken) {
            writeError(w, 401, "unauthorized", "invalid token")
        } else if (s.startRefused) {
            writeError(w, 409, "repo_busy", "the repo is paused")
        } else {
            w.json(RunDto(id = 3, repoId = 7, number = 5, status = "Queued", ref = "main"), 201)
        }
    }
    mux.get("/api/repos/{id}/runs/{n}") { w, r ->
        s.polls += 1
        s.log.add("GET run " + r.pathValue("n"))
        if (s.pollsFail) {
            writeError(w, 500, "internal", "boom")
        } else {
            var i = s.polls - 1
            if (i >= s.statuses.size) i = s.statuses.size - 1
            w.json(RunSnapshot(run = RunDto(id = 3, repoId = 7, number = 5, status = s.statuses[i], error = s.runError)))
        }
    }
    return newServer(mux)
}

// The run and its repo as the start answers them, the feed of the test is filled by the test.
fun cmdRepo(): RepoDto = RepoDto(id = 7, name = "hello", url = "file:///x", defaultBranch = "main", agentSource = "build")
fun cmdRun(): RunDto = RunDto(id = 3, repoId = 7, number = 5, status = "Running", ref = "main")

fun withRunSent(block: (RunSent, Server) -> Unit) {
    val home = mkdirTemp("", "genki-run-home-")
    val s = RunSent()
    val srv = runSentinel(s)
    try {
        setenv("HOME", home)
        unsetenv("GENKI_URL")
        setenv("GENKI_TOKEN", "gk_run")
        setenv("GENKI_URL", srv.url)
        block(s, srv)
    } finally {
        unsetenv("GENKI_TOKEN")
        unsetenv("GENKI_URL")
        srv.close()
        removeAll(home)
    }
}

// A feed with the given messages already in its channel.
fun cannedFeed(msgs: List<Message>): RunFeed {
    val ch = Chan<Message>(64)
    for (m in msgs) ch.send(m)
    return RunFeed(ch, { })
}

@Test
fun runFollowSucceededPrintsLinesAndExitsZero() {
    withRunSent { s, srv ->
        s.statuses = mutableListOf("Succeeded")
        val api = HttpApi(srv.url, "gk_run")
        val feed = cannedFeed(listOf(
            StageStart("build"),
            Log("build", "stdout", "hello", false),
            RunMeta(status = "Preparing", agentBuildId = 9),
            RunMeta(status = "Running", agentBuildId = 9),
            Request(4, "input", "deploy to prod?", mapOf("stage" to "deploy")),
            Response(4, true, "approved", ""),
            RunEnd("succeeded"),
        ))
        val out = mutableListOf<String>()
        assertEquals(0, followRun(api, cmdRepo(), cmdRun(), feed, background(), 10L, { line -> out.add(line) }))
        assertEquals(listOf(
            "build started",
            "[build] hello",
            "building agent (build 9)",
            "waiting for approval: deploy to prod? (answer it in genki tui)",
            "run #5 Succeeded",
        ), out)
        assertEquals(listOf("GET run 5"), s.log)
    }
}

@Test
fun runFollowFailedAndCancelledExitOneWithTheError() {
    withRunSent { s, srv ->
        val api = HttpApi(srv.url, "gk_run")
        s.statuses = mutableListOf("Failed")
        s.runError = "stage build exited 2"
        val out = mutableListOf<String>()
        assertEquals(1, followRun(api, cmdRepo(), cmdRun(), cannedFeed(listOf(RunEnd("failed"))), background(), 10L, { line -> out.add(line) }))
        assertEquals(listOf("run #5 Failed: stage build exited 2"), out)
        s.statuses = mutableListOf("Cancelled")
        s.runError = ""
        val out2 = mutableListOf<String>()
        assertEquals(1, followRun(api, cmdRepo(), cmdRun(), cannedFeed(listOf(RunEnd("cancelled"))), background(), 10L, { line -> out2.add(line) }))
        assertEquals(listOf("run #5 Cancelled"), out2)
    }
}

@Test
fun runFeedThatGaveUpDoesNotReportAFailedRun() {
    withRunSent { s, srv ->
        // the live feed gave up (RunEnd failed) while the run went on: the status over REST decides
        s.statuses = mutableListOf("Running", "Running", "Succeeded")
        val api = HttpApi(srv.url, "gk_run")
        val out = mutableListOf<String>()
        assertEquals(0, followRun(api, cmdRepo(), cmdRun(), cannedFeed(listOf(RunEnd("failed"))), background(), 1L, { line -> out.add(line) }))
        assertEquals(1, out.filter { line -> line == "live log lost, waiting for the run to end" }.size, "said once")
        assertEquals("run #5 Succeeded", out[out.size - 1])
        assertEquals(3, s.polls)
    }
}

@Test
fun runPollsFailingTwentyTimesInARowCannotTell() {
    withRunSent { s, srv ->
        s.pollsFail = true
        val api = HttpApi(srv.url, "gk_run")
        val out = mutableListOf<String>()
        assertEquals(1, followRun(api, cmdRepo(), cmdRun(), cannedFeed(listOf(RunEnd("failed"))), background(), 1L, { line -> out.add(line) }))
        assertEquals(RUN_POLL_GIVE_UP, s.polls)
        assertEquals("cannot tell how the run ended", out[out.size - 1])
    }
}

@Test
fun runCtrlCStopsFollowingAndLeavesTheRunRunning() {
    withRunSent { s, srv ->
        val api = HttpApi(srv.url, "gk_run")
        val (ctx, cancel) = background().withCancel()
        cancel()
        var stopped = 0
        val out = mutableListOf<String>()
        val feed = RunFeed(Chan<Message>(8), { stopped += 1 })
        assertEquals(1, followRun(api, cmdRepo(), cmdRun(), feed, ctx, 10L, { line -> out.add(line) }))
        assertEquals(1, stopped, "the feed is stopped")
        assertEquals(listOf("stopped following, run #5 goes on"), out)
        assertEquals(0, s.polls, "no cancel, no status ask")
    }
}

@Test
fun runStartsExitsZeroWithDetach() {
    withRunSent { s, srv ->
        assertEquals(0, runCommand(listOf("hello", "--ref", "main", "--param", "greeting=servus", "--detach")))
        assertEquals(listOf("POST run 7"), s.log, "the start only")
    }
}

@Test
fun runRefusedStartExitsOne() {
    withRunSent { s, srv ->
        s.startRefused = true
        assertEquals(1, runCommand(listOf("hello")))
        assertEquals(listOf("POST run 7"), s.log)
        assertEquals(1, runCommand(listOf("nosuchrepo")), "no repo of that name")
    }
}

@Test
fun runBadArgumentsExitTwoWithoutAnyRequest() {
    withRunSent { s, srv ->
        assertEquals(2, runCommand(listOf()))
        assertEquals(2, runCommand(listOf("hello", "--param", "novalue")))
        assertEquals(2, runCommand(listOf("hello", "--param=", "--detach")))
        assertEquals(2, runCommand(listOf("a", "b")))
        assertEquals(2, runCommand(listOf("hello", "--ref")))
        assertEquals(2, runCommand(listOf("hello", "--frobnicate")))
        assertEquals(0, s.log.size, "nothing reached the API")
    }
}

@Test
fun runGenkiTokenWinsOverTheFileAndIsNeverSentToTheFilesUrl() {
    withRunSent { s, srv ->
        // the file has another URL (a closed port) and another token: neither is used
        writeCredentials(Credentials("http://127.0.0.1:1", "gk_file_token", "root"))
        assertEquals(0, runCommand(listOf("hello", "--detach")))
        assertEquals(listOf("POST run 7"), s.log)
        // GENKI_URL alone (no token) is ignored: the file is used
        unsetenv("GENKI_TOKEN")
        assertEquals("http://127.0.0.1:1", cliCredentials()?.url ?: "")
        setenv("GENKI_TOKEN", "gk_run")
        // GENKI_URL with a trailing slash is cut; without GENKI_URL the default URL is used, never the file's
        setenv("GENKI_URL", srv.url + "/")
        assertEquals(srv.url, cliCredentials()?.url ?: "")
        unsetenv("GENKI_URL")
        assertEquals(DEFAULT_URL, cliCredentials()?.url ?: "")
        assertEquals("gk_run", cliCredentials()?.token ?: "")
    }
}

@Test
fun runWithoutAnyCredentialsExitsOne() {
    withRunSent { s, srv ->
        unsetenv("GENKI_TOKEN")
        unsetenv("GENKI_URL")
        assertEquals(1, runCommand(listOf("hello")))
        assertEquals(0, s.log.size)
    }
}
