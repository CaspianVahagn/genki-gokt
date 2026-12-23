package genki.dsl

import genki.protocol.*
import go.net.listen
import go.os.getenv
import go.os.mkdirTemp
import go.os.removeAll
import go.os.setenv
import gokotlin.sync.WaitGroup
import kotlin.test.*

// Socket host tests (spec 03). A fake host listens on a temp Unix socket; the agent is runAgent with GENKI_SOCKET set.
// Serial: GENKI_SOCKET is process-wide. Each test sets it and clears it again.

// Accepts one agent connection and runs script on it in a goroutine (joined through wg). The socket is removed afterwards.
fun startFakeHost(path: String, wg: WaitGroup, script: (NdjsonReader, NdjsonWriter) -> Unit) {
    val ln = listen("unix", path)
    wg.add(1)
    go {
        val conn = ln.accept()
        try {
            script(NdjsonReader(conn), NdjsonWriter(conn))
        } catch (e: Exception) {
            // the test assertions see what is missing
        } finally {
            conn.close()
        }
        ln.close()
        wg.done()
    }
}

// Runs the agent against the fake host at path. GENKI_SOCKET is cleared afterwards.
fun runAgentViaSocket(path: String, args: List<String>, p: Pipeline): Int {
    setenv("GENKI_SOCKET", path)
    try {
        return runAgent(args, p)
    } finally {
        setenv("GENKI_SOCKET", "")
    }
}

// Answers the Hello with a Welcome for workspace ws.
fun welcomeFor(reader: NdjsonReader, writer: NdjsonWriter, ws: String): Boolean {
    val hello = reader.next()
    if (hello !is Hello) return false
    writer.write(Welcome("run-test", mapOf(), ws, listOf()))
    return true
}

@Test
fun socketHandshakeEventsConcurrentRequestsAndRunEnd() {
    val ws = dslTempWorkspace()
    val path = ws + "/run.sock"
    val wg = WaitGroup()
    val seen = mutableListOf<Message>()
    val requestIds = mutableListOf<Long>()
    startFakeHost(path, wg) { reader, writer ->
        if (!welcomeFor(reader, writer, ws)) return@startFakeHost
        val pending = mutableListOf<Request>()
        while (true) {
            val m = reader.next() ?: break
            seen.add(m)
            if (m is Request) {
                requestIds.add(m.id)
                pending.add(m)
                if (pending.size == 2) {
                    // Answer the second request first: the agent must match responses by id.
                    writer.write(Response(pending[1].id, true, "v-" + pending[1].name, ""))
                    writer.write(Response(pending[0].id, true, "v-" + pending[0].name, ""))
                }
            }
            if (m is RunEnd) break
        }
    }
    val p = definePipeline("sock") {
        stage("setup") { sh("echo setup") }
        parallel {
            stage("left") { sh("echo " + secret("LEFT")) }
            stage("right") { sh("echo " + secret("RIGHT")) }
        }
    }
    val code = runAgentViaSocket(path, listOf("--no-docker", "--workspace", ws), p)
    wg.wait()
    removeAll(ws)
    assertEquals(0, code)
    assertEquals(2, requestIds.size)
    assertTrue(requestIds[0] != requestIds[1], "request ids must differ")
    assertEquals(RunEnd("succeeded"), seen[seen.size - 1])
    assertTrue(startIndex(seen, "setup") < endIndex(seen, "setup"))
    assertTrue(endIndex(seen, "setup") < startIndex(seen, "left"))
    assertTrue(endIndex(seen, "left") >= 0 && endIndex(seen, "right") >= 0)
    // the secret values never reach the events
    for (m in seen) {
        if (m is Log) assertFalse(m.line.contains("v-LEFT") || m.line.contains("v-RIGHT"), "leaked: " + m.line)
    }
}

@Test
fun rejectedHandshakeExits3() {
    val ws = dslTempWorkspace()
    val path = ws + "/run.sock"
    val wg = WaitGroup()
    startFakeHost(path, wg) { reader, writer ->
        reader.next()
        writer.write(Reject("protocol 9 not supported"))
    }
    val p = definePipeline("sock") { stage("a") { sh("echo never") } }
    val code = runAgentViaSocket(path, listOf("--no-docker", "--workspace", ws), p)
    wg.wait()
    removeAll(ws)
    assertEquals(3, code)
}

@Test
fun cancelFromHostEndsRunCancelledWithExit2() {
    val ws = dslTempWorkspace()
    val path = ws + "/run.sock"
    val wg = WaitGroup()
    val seen = mutableListOf<Message>()
    startFakeHost(path, wg) { reader, writer ->
        if (!welcomeFor(reader, writer, ws)) return@startFakeHost
        var sent = false
        while (true) {
            val m = reader.next() ?: break
            seen.add(m)
            if (m is StageStart && m.stage == "slow" && !sent) {
                sent = true
                writer.write(Cancel("user asked"))
            }
            if (m is RunEnd) break
        }
    }
    val p = definePipeline("sock") { stage("slow") { sh("sleep 20") } }
    val code = runAgentViaSocket(path, listOf("--no-docker", "--workspace", ws), p)
    wg.wait()
    removeAll(ws)
    assertEquals(2, code)
    assertEquals("cancelled", stageStatuses(seen)["slow"])
    assertEquals(RunEnd("cancelled"), seen[seen.size - 1])
}

@Test
fun socketClosedMidRunExits3() {
    val ws = dslTempWorkspace()
    val path = ws + "/run.sock"
    val wg = WaitGroup()
    startFakeHost(path, wg) { reader, writer ->
        if (!welcomeFor(reader, writer, ws)) return@startFakeHost
        while (true) {
            val m = reader.next() ?: break
            if (m is StageStart && m.stage == "slow") break
        }
        // returning closes the socket while stage slow is running
    }
    val p = definePipeline("sock") { stage("slow") { sh("sleep 20") } }
    val code = runAgentViaSocket(path, listOf("--no-docker", "--workspace", ws), p)
    wg.wait()
    removeAll(ws)
    assertEquals(3, code)
}

@Test
fun badStageSelectionExits3BeforeDialling() {
    // The socket does not exist: the bad --only must be reported before any connect attempt.
    val p = definePipeline("sock") { stage("a") { sh("echo a") } }
    assertEquals(3, runAgentViaSocket("/nonexistent/run.sock", listOf("--only", "nope"), p))
    assertEquals(3, runAgentViaSocket("/nonexistent/run.sock", listOf("--param", "zone=eu"), p))
}
