package genki.host

import genki.dsl.Pipeline
import genki.dsl.definePipeline
import genki.dsl.runAgent
import genki.protocol.*
import go.net.dial
import go.os.ModePerm
import go.os.mkdirAll
import go.os.mkdirTemp
import go.os.removeAll
import go.os.setenv
import go.os.writeFile
import go.context.background
import go.time.Millisecond
import go.time.sleep
import gokotlin.concurrent.*
import gokotlin.sync.WaitGroup
import kotlin.test.*

// Host side of the run socket (P2-01). The agent is runAgent in-process with GENKI_SOCKET set to the host's socket; the
// protocol-level cases (wrong version, agent closing mid-run, a secret logged by an agent that does not mask) use a raw client.
// Serial: GENKI_SOCKET is process-wide.

fun hostTempWorkspace(): String = mkdirTemp("", "genki-host-test-")

// Writes <ws>/.genki/<rel> with content, creating directories.
fun hostWriteWorkspaceFile(ws: String, rel: String, content: String) {
    val full = ws + "/.genki/" + rel
    val slash = full.lastIndexOf("/")
    mkdirAll(full.substring(0, slash), ModePerm)
    writeFile(full, content.toByteArray(), ModePerm)
}

// Runs the agent in-process against the host socket at path. GENKI_SOCKET is cleared afterwards.
fun hostRunAgent(path: String, args: List<String>, p: Pipeline): Int {
    setenv("GENKI_SOCKET", path)
    try {
        return runAgent(args, p)
    } finally {
        setenv("GENKI_SOCKET", "")
    }
}

// Runs the agent in a goroutine and serves the host in the caller. The agent's exit code is appended to agentCode.
fun hostServeWithAgent(host: RunHost, agentArgs: List<String>, p: Pipeline, agentCode: MutableList<Int>): HostResult {
    val wg = WaitGroup()
    wg.add(1)
    go {
        agentCode.add(hostRunAgent(host.socketPath, agentArgs, p))
        wg.done()
    }
    val result = host.serve(background())
    wg.wait()
    return result
}

// Index of the StageStart (end = false) or StageEnd (end = true) of stage in seen, or -1.
fun hostEventIndex(seen: List<Message>, stage: String, end: Boolean): Int {
    for (i in seen.indices) {
        val m = seen[i]
        if (end && m is StageEnd && m.stage == stage) return i
        if (!end && m is StageStart && m.stage == stage) return i
    }
    return -1
}

fun hostStatusOf(seen: List<Message>, stage: String): String {
    for (m in seen) {
        if (m is StageEnd && m.stage == stage) return m.status
    }
    return ""
}

@Test
fun runHostHandshakeEventsAndSecretRequest() {
    val ws = hostTempWorkspace()
    hostWriteWorkspaceFile(ws, "secrets.local.env", "# deploy\nDEPLOY_KEY=s3cr3t-value\n")
    val seen = mutableListOf<Message>()
    val host = RunHost(RunConfig("run-1", mapOf(), ws, listOf()), LocalRequestHandler(ws, false), { m -> seen.add(m) })
    val p = definePipeline("host") {
        stage("setup") { sh("echo setup") }
        stage("deploy") {
            val k = secret("DEPLOY_KEY")
            sh("echo deploy " + k)
        }
    }
    val agentCode = mutableListOf<Int>()
    val result = hostServeWithAgent(host, listOf("--no-docker", "--workspace", ws), p, agentCode)
    removeAll(ws)
    assertEquals(0, agentCode[0])
    assertEquals(HostResult("succeeded", false, ""), result)
    assertEquals(RunEnd("succeeded"), seen[seen.size - 1])
    // events arrive in order: setup runs to its end before deploy starts
    assertTrue(hostEventIndex(seen, "setup", false) >= 0)
    assertTrue(hostEventIndex(seen, "setup", true) > hostEventIndex(seen, "setup", false))
    assertTrue(hostEventIndex(seen, "deploy", false) > hostEventIndex(seen, "setup", true))
    assertEquals("succeeded", hostStatusOf(seen, "deploy"))
    // the secret value is masked in every log line, and a masked line is there
    var masked = false
    for (m in seen) {
        if (m is Log) {
            assertFalse(m.line.contains("s3cr3t-value"), "leaked: " + m.line)
            if (m.line.contains("***")) masked = true
        }
    }
    assertTrue(masked, "no masked log line")
}

@Test
fun runHostRejectsProtocolMismatch() {
    val ws = hostTempWorkspace()
    val seen = mutableListOf<Message>()
    val host = RunHost(RunConfig("run-2", mapOf(), ws, listOf()), LocalRequestHandler(ws, false), { m -> seen.add(m) })
    val reply = mutableListOf<Message>()
    val wg = WaitGroup()
    wg.add(1)
    go {
        // A raw agent with the wrong protocol version: Reject comes back, then the connection is closed.
        val conn = dial("unix", host.socketPath)
        val writer = NdjsonWriter(conn)
        val reader = NdjsonReader(conn)
        writer.write(Hello(9, "raw", "test", StageNode()))
        val m = reader.next()
        if (m != null) reply.add(m)
        conn.close()
        wg.done()
    }
    val result = host.serve(background())
    wg.wait()
    removeAll(ws)
    assertEquals("rejected", result.status)
    assertFalse(result.lost)
    assertTrue(result.reason.contains("protocol 9"), "reason: " + result.reason)
    assertEquals(1, reply.size)
    assertTrue(reply[0] is Reject, "reply: " + reply)
    assertTrue(seen.isEmpty(), "no event before welcome: " + seen)
}

@Test
fun runHostCancelEndsRunCancelled() {
    val ws = hostTempWorkspace()
    val seen = mutableListOf<Message>()
    val started = Chan<Boolean>(1)
    val host = RunHost(RunConfig("run-3", mapOf(), ws, listOf()), LocalRequestHandler(ws, false), { m ->
        seen.add(m)
        if (m is StageStart && m.stage == "slow") started.send(true)
    })
    // Cancel once the sleeping stage has started; the host sends Cancel from its own goroutine.
    go {
        started.receive()
        host.cancel("test")
    }
    val p = definePipeline("host") { stage("slow") { sh("sleep 5") } }
    val agentCode = mutableListOf<Int>()
    val result = hostServeWithAgent(host, listOf("--no-docker", "--workspace", ws), p, agentCode)
    removeAll(ws)
    assertEquals(2, agentCode[0])
    assertEquals(HostResult("cancelled", false, ""), result)
    assertEquals("cancelled", hostStatusOf(seen, "slow"))
    assertEquals(RunEnd("cancelled"), seen[seen.size - 1])
}

@Test
fun runHostLostWhenAgentClosesMidRun() {
    val ws = hostTempWorkspace()
    val seen = mutableListOf<Message>()
    val host = RunHost(RunConfig("run-4", mapOf(), ws, listOf()), LocalRequestHandler(ws, false), { m -> seen.add(m) })
    val wg = WaitGroup()
    wg.add(1)
    go {
        // Hello, Welcome, one event, then the socket closes before run.end.
        val conn = dial("unix", host.socketPath)
        val writer = NdjsonWriter(conn)
        val reader = NdjsonReader(conn)
        writer.write(Hello())
        reader.next()
        writer.write(StageStart("slow"))
        conn.close()
        wg.done()
    }
    val result = host.serve(background())
    wg.wait()
    removeAll(ws)
    assertTrue(result.lost)
    assertEquals("errored", result.status)
    // Hello (the graph) is forwarded first, then the event the agent sent before it closed the socket.
    assertEquals(2, seen.size)
    assertTrue(seen[0] is Hello, "first event: " + seen[0])
    assertEquals(StageStart("slow"), seen[1])
}

@Test
fun runHostMasksSecretInLogEventsWhenAgentDoesNot() {
    // The agent is a raw client that prints the secret without masking it: the host must mask the Log it forwards.
    val ws = hostTempWorkspace()
    hostWriteWorkspaceFile(ws, "secrets.local.env", "DEPLOY_KEY=s3cr3t-value\n")
    val seen = mutableListOf<Message>()
    val answered = mutableListOf<String>()
    val host = RunHost(RunConfig("run-5", mapOf(), ws, listOf()), LocalRequestHandler(ws, false), { m -> seen.add(m) })
    val wg = WaitGroup()
    wg.add(1)
    go {
        val conn = dial("unix", host.socketPath)
        val writer = NdjsonWriter(conn)
        val reader = NdjsonReader(conn)
        writer.write(Hello())
        reader.next()
        writer.write(Request(1, "secret", "DEPLOY_KEY", mapOf()))
        val resp = reader.next()
        if (resp is Response) answered.add(resp.value)
        writer.write(Log("deploy", "stdout", "agent printed s3cr3t-value", false))
        writer.write(RunEnd("succeeded"))
        conn.close()
        wg.done()
    }
    val result = host.serve(background())
    wg.wait()
    removeAll(ws)
    assertEquals(listOf("s3cr3t-value"), answered)
    assertEquals("succeeded", result.status)
    for (m in seen) {
        assertFalse(m.toString().contains("s3cr3t-value"), "leaked in event: " + m)
    }
    assertTrue(seen.any { it is Log && it.line == "agent printed ***" }, "events: " + seen)
}

@Test
fun runHostMissingSecretFailsStage() {
    // No secrets file: the handler's error becomes ok=false, the stage fails, the run fails with exit 1.
    val ws = hostTempWorkspace()
    val seen = mutableListOf<Message>()
    val host = RunHost(RunConfig("run-6", mapOf(), ws, listOf()), LocalRequestHandler(ws, false), { m -> seen.add(m) })
    val p = definePipeline("host") { stage("deploy") { secret("NOPE") } }
    val agentCode = mutableListOf<Int>()
    val result = hostServeWithAgent(host, listOf("--no-docker", "--workspace", ws), p, agentCode)
    removeAll(ws)
    assertEquals(1, agentCode[0])
    assertEquals(HostResult("failed", false, ""), result)
    assertEquals("failed", hostStatusOf(seen, "deploy"))
}



// ---- `input` on a local run (P4-04): auto-approve, the asker of the RunView, and the plain-mode rejection, each with its note

@Test
fun localRequestHandlerInputFollowsAutoApproveThenTheAskerThenRejects() {
    val ws = hostTempWorkspace()
    val notes = mutableListOf<String>()
    val asked = mutableListOf<String>()
    // GENKI_AUTO_APPROVE=1: approved without asking, and the note says why
    val auto = LocalRequestHandler(ws, true, { p, s -> asked.add(p + "@" + s); false }, { n -> notes.add(n) })
    assertEquals("approved", auto.handle("input", "deploy?", mapOf("stage" to "ship")))
    assertEquals(0, asked.size)
    assertTrue(notes[0].contains("deploy?") && notes[0].contains("auto-approved") && notes[0].contains("GENKI_AUTO_APPROVE=1"), notes[0])

    // the asker (the RunView) decides, and gets the prompt and the stage
    var answer = true
    val ask = LocalRequestHandler(ws, false, { p, s -> asked.add(p + "@" + s); answer }, { n -> notes.add(n) })
    assertEquals("approved", ask.handle("input", "go?", mapOf("stage" to "ship")))
    assertEquals(listOf("go?@ship"), asked)
    answer = false
    val e = assertFails { ask.handle("input", "go?", mapOf("stage" to "ship")) }
    assertTrue((e.message ?: "").contains("input rejected"), e.message)

    // no asker (plain mode): rejected, with the reason in the note and in the error the stage fails with
    notes.clear()
    val plain = LocalRequestHandler(ws, false, null, { n -> notes.add(n) })
    val e2 = assertFails { plain.handle("input", "deploy?", mapOf()) }
    assertTrue((e2.message ?: "").contains("GENKI_AUTO_APPROVE=1"), e2.message)
    assertTrue(notes[0].contains("rejected") && notes[0].contains("no terminal"), notes[0])
    removeAll(ws)
}

@Test
fun runHostBlocksAnInputUntilTheAskerAnswers() {
    val ws = hostTempWorkspace()
    val seen = mutableListOf<Message>()
    val release = Chan<Boolean>(1)
    val host = RunHost(
        RunConfig("run-in", mapOf(), ws, listOf()),
        LocalRequestHandler(ws, false, { _, _ -> release.receive() }, { _ -> }),
        { m -> seen.add(m) },
    )
    val p = definePipeline("host") {
        stage("ship") {
            input("deploy?")
            sh("echo shipped")
        }
    }
    go {
        // approve a little later: the stage has to wait for it
        sleep(Millisecond * 150)
        release.send(true)
    }
    val agentCode = mutableListOf<Int>()
    val result = hostServeWithAgent(host, listOf("--no-docker", "--workspace", ws), p, agentCode)
    removeAll(ws)
    assertEquals(HostResult("succeeded", false, ""), result)
    assertEquals("succeeded", hostStatusOf(seen, "ship"))
}

@Test
fun runHostRejectedInputFailsTheStage() {
    val ws = hostTempWorkspace()
    val seen = mutableListOf<Message>()
    val host = RunHost(RunConfig("run-in2", mapOf(), ws, listOf()), LocalRequestHandler(ws, false, { _, _ -> false }, { _ -> }), { m -> seen.add(m) })
    val p = definePipeline("host") {
        stage("ship") {
            input("deploy?")
            sh("echo shipped")
        }
    }
    val agentCode = mutableListOf<Int>()
    val result = hostServeWithAgent(host, listOf("--no-docker", "--workspace", ws), p, agentCode)
    removeAll(ws)
    assertEquals("failed", result.status)
    assertEquals("failed", hostStatusOf(seen, "ship"))
}
