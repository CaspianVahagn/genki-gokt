package genki.dsl

import genki.dsl.docker.TEST_IMAGE
import genki.dsl.docker.dockerForTest
import go.context.background
import go.os.ModePerm
import go.os.mkdirAll
import go.os.mkdirTemp
import go.os.removeAll
import go.path.filepath.join
import gokotlin.concurrent.*
import go.time.sleep
import kotlin.test.*

// Integration: exec / execOutput and the block's workdir / user / env in docker { } against the local daemon (P10-01). Skips (prints
// "skipped") when Docker is unreachable. The host side is ExecTest.kt.

// Runs a pipeline in the container and returns its messages; the container of the run is checked to be gone afterwards.
private fun runInDocker(run: String, ws: String, p: Pipeline, ctx: go.context.Context = background()): Pair<RunStatus, List<genki.protocol.Message>> {
    val host = FakeHost()
    val status = execute(p, host, RunOptions(workspace = ws, runId = run), ctx)
    val msgs = host.messages()
    val d = dockerForTest(background())!!
    val left = d.containersWithLabel("genki.run", run).size
    d.close()
    assertEquals(0, left, "containers of run " + run + " left behind")
    return Pair(status, msgs)
}

@Test
fun execArgumentsArriveUnchangedInTheContainer() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val ws = dslTempWorkspace()
    val got = mutableListOf<String>()
    val p = definePipeline("dargs") {
        stage("args") {
            docker(TEST_IMAGE) {
                got.add(execOutput(listOf("printf", "<%s>") + TRICKY_ARGS))
                got.add(execOutput("printf", "<%s>", "a b", "it's"))
            }
        }
    }
    val (status, _) = runInDocker("test-exec-args", ws, p)
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals(wrapped(TRICKY_ARGS), got[0])
    assertEquals("<a b><it's>", got[1])
}

@Test
fun workdirUserDirAndEnvOfAStepAndTheBlock() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val ws = dslTempWorkspace()
    mkdirAll(join(ws, "sub", "rt"), ModePerm)
    val got = mutableListOf<String>()
    val p = definePipeline("dblock") {
        stage("blk") {
            docker(TEST_IMAGE) {
                env("FOO", "block")
                user("1000:1000")
                workdir("/workspace/sub")
                got.add(execOutput("pwd"))
                got.add(execOutput("pwd", dir = "rt"))
                got.add(execOutput("id", "-u"))
                got.add(execOutput("id", "-u", user = "0"))
                got.add(execOutput("printenv", "FOO", env = mapOf("FOO" to "step")))
                got.add(execOutput("printenv", "FOO"))
                got.add(execOutput("id", "-u"))
            }
        }
    }
    val (status, _) = runInDocker("test-exec-block", ws, p)
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals("/workspace/sub", got[0])
    assertEquals("/workspace/sub/rt", got[1])
    assertEquals("1000", got[2])
    assertEquals("0", got[3])
    assertEquals("step", got[4])
    assertEquals("block", got[5])
    assertEquals("1000", got[6], "the next step has the block's user again")
}

@Test
fun aNonZeroExecOutputFailsTheStepInTheContainer() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val ws = dslTempWorkspace()
    val p = definePipeline("dexit") {
        stage("x") {
            docker(TEST_IMAGE) {
                execOutput("sh", "-c", "echo partial; exit 4")
            }
        }
    }
    val (status, msgs) = runInDocker("test-exec-exit", ws, p)
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    assertTrue(logLines(msgs, "x", "error")[0].startsWith("step 1 exited with 4"), "error: " + logLines(msgs, "x", "error"))
}

@Test
fun execOutputOverTheCapFailsTheStepInTheContainer() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val ws = dslTempWorkspace()
    val p = definePipeline("dcap") {
        stage("c") {
            docker(TEST_IMAGE) {
                execOutput("head", "-c", "11000000", "/dev/zero")
            }
        }
    }
    val (status, msgs) = runInDocker("test-exec-cap", ws, p)
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    assertTrue(logLines(msgs, "c", "error")[0].contains("over 10 MiB"), "error: " + logLines(msgs, "c", "error"))
}

@Test
fun aMissingCommandInTheContainerFailsTheStepAndNamesIt() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val ws = dslTempWorkspace()
    val p = definePipeline("dmissing") {
        stage("nf") {
            docker(TEST_IMAGE) {
                exec("genki-no-such-command-xyz")
            }
        }
    }
    val (status, msgs) = runInDocker("test-exec-missing", ws, p)
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    var code = -2
    for (m in msgs) {
        if (m is genki.protocol.StepEnd) code = m.exitCode
    }
    assertEquals(127, code)
    val named = msgs.filter { it is genki.protocol.Log && it.line.contains("genki-no-such-command-xyz") }
    assertTrue(named.isNotEmpty(), "the log names the command")
}

@Test
fun aSecretInAnArgumentIsMaskedInTheContainer() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val ws = dslTempWorkspace()
    val host = FakeHost(mapOf("secret:tok" to "S3CRET-VALUE"))
    val p = definePipeline("dsecret") {
        stage("m") {
            val s = secret("tok")
            docker(TEST_IMAGE) {
                exec("printf", "%s", s)
            }
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, runId = "test-exec-secret"))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    for (m in msgs) {
        if (m is genki.protocol.StepStart) assertFalse(m.cmd.contains("S3CRET"), "step.start: " + m.cmd)
    }
    for (line in logLines(msgs, "m", "genki") + logLines(msgs, "m", "stdout")) {
        assertFalse(line.contains("S3CRET"), "log: " + line)
    }
    assertTrue(logLines(msgs, "m", "stdout").contains("***"), "stdout: " + logLines(msgs, "m", "stdout"))
}

@Test
fun aCancelEndsTheContainerStepAndTheStageIsCancelled() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val ws = dslTempWorkspace()
    val (ctx, cancel) = background().withCancel()
    go {
        sleep(2.seconds)
        cancel()
    }
    val p = definePipeline("dcancel") {
        stage("s") {
            docker(TEST_IMAGE) {
                execOutput("sleep", "30")
            }
        }
    }
    val (status, msgs) = runInDocker("test-exec-cancel", ws, p, ctx)
    removeAll(ws)
    assertEquals(RunStatus.Cancelled, status)
    assertEquals("cancelled", stageStatuses(msgs)["s"])
}
