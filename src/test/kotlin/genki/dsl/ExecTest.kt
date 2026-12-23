package genki.dsl

import genki.protocol.*
import go.context.background
import go.os.ModePerm
import go.os.mkdirAll
import go.os.removeAll
import go.os.mkdirTemp
import go.path.filepath.join
import gokotlin.concurrent.*
import go.time.sleep
import kotlin.test.*

// exec / execOutput without a shell (P10-01, spec 02 Stage execution). The host side: the same rules run with --no-docker, which needs no
// daemon. The container side is ExecDockerTest.kt.

// The argument list that the quoting and the masking must keep unchanged.
val TRICKY_ARGS = listOf("a b", "it's", "say \"hi\"", "\$HOME", "*", "x\ny", "")

// The stdout of printf "<%s>" for the arguments: each one between < and >, so an empty or a spaced one is visible.
fun wrapped(args: List<String>): String {
    var out = ""
    for (a in args) out += "<" + a + ">"
    return out
}

@Test
fun execPassesArgumentsUnchangedOnTheHost() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("args") {
        stage("args") {
            got.add(execOutput(listOf("printf", "<%s>") + TRICKY_ARGS))
            got.add(execOutput("printf", "<%s>", "a b", "it's"))
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals(wrapped(TRICKY_ARGS), got[0])
    assertEquals("<a b><it's>", got[1])
}

@Test
fun execOutputIsNotLoggedAndDropsTrailingLineBreaks() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("out") {
        stage("out") {
            got.add(execOutput("printf", "one\\ntwo\\n\\n"))
            exec("echo", "logged")
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals("one\ntwo", got[0])
    val out = logLines(msgs, "out", "stdout")
    assertFalse(out.contains("one"), "execOutput stdout is not logged: " + out)
    assertTrue(out.contains("logged"), "exec stdout is logged: " + out)
}

@Test
fun stepCommandIsQuotedForAShellAndSecretsAreMasked() {
    val ws = dslTempWorkspace()
    val host = FakeHost(mapOf("secret:tok" to "S3CRET-VALUE"))
    val p = definePipeline("masked") {
        stage("m") {
            val s = secret("tok")
            exec("printf", "%s", "a b", s)
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    val starts = mutableListOf<String>()
    for (m in msgs) {
        if (m is StepStart) starts.add(m.cmd)
    }
    assertEquals(listOf("printf %s 'a b' '***'"), starts)
    for (line in logLines(msgs, "m", "stdout") + logLines(msgs, "m", "host")) {
        assertFalse(line.contains("S3CRET"), "secret in log: " + line)
    }
    assertTrue(logLines(msgs, "m", "host").contains("\$ printf %s 'a b' '***'"), "echoed: " + logLines(msgs, "m", "host"))
}

@Test
fun shellLineQuotesWhatNeedsIt() {
    assertEquals("echo", shellLine(listOf("echo")))
    assertEquals("'a b' 'it'\\''s' 'x\\ny' '' a=b/c:d,e+f%g@h", shellLine(listOf("a b", "it's", "x\ny", "", "a=b/c:d,e+f%g@h")))
    assertEquals("'\$HOME' '*' 'say \"hi\"'", shellLine(listOf("\$HOME", "*", "say \"hi\"")))
    assertEquals("'x\\ry'", shellLine(listOf("x\ry")))
}

@Test
fun execUsesDirAndEnvOfTheStep() {
    val ws = dslTempWorkspace()
    val sub = join(ws, "sub")
    mkdirAll(sub, ModePerm)
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("dir") {
        stage("d") {
            got.add(execOutput("pwd", dir = "sub"))
            got.add(execOutput("printenv", "FOO", env = mapOf("FOO" to "bar")))
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertTrue(got[0].endsWith("/sub"), "pwd: " + got[0])
    assertEquals("bar", got[1])
}

@Test
fun blockDefaultsOnTheHostAreTheStepsDefaultsAndStepEnvWins() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("block") {
        stage("b") {
            docker("unused:image") {
                env("FOO", "block")
                workdir("/workspace")
                got.add(execOutput("printenv", "FOO", env = mapOf("FOO" to "step")))
                got.add(execOutput("printenv", "FOO"))
            }
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals("step", got[0])
    assertEquals("block", got[1])
}

@Test
fun userIsIgnoredOnTheHostWithALogLine() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("u") {
        stage("u") {
            docker("unused:image") {
                user("1000:1000")
                exec("true")
            }
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertTrue(logLines(msgs, "u", "host").contains("user 1000:1000 is ignored with --no-docker"), "log: " + logLines(msgs, "u", "host"))
}

@Test
fun workdirUserAndEmptyCommandAfterTheRightPlaceThrow() {
    val cases = listOf(
        Triple("w", "workdir(\"/workspace\") must come before the first", definePipeline("w") {
            stage("w") {
                docker("unused:image") {
                    sh("true")
                    workdir("/workspace")
                }
            }
        }),
        Triple("u", "user(\"1000\") must come before the first", definePipeline("u") {
            stage("u") {
                docker("unused:image") {
                    exec("true")
                    user("1000")
                }
            }
        }),
        Triple("e", "exec needs a command", definePipeline("e") {
            stage("e") { exec() }
        }),
    )
    for (c in cases) {
        val ws = dslTempWorkspace()
        val host = FakeHost()
        val status = execute(c.third, host, RunOptions(workspace = ws, noDocker = true))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Failed, status)
        val errs = errorLines(msgs, c.first)
        assertTrue(errs.isNotEmpty() && errs[0].startsWith(c.second), c.first + ": " + errs)
    }
}

// The error lines of a stage (the message of a failed stage, stream "error").
fun errorLines(msgs: List<Message>, stage: String): List<String> = logLines(msgs, stage, "error")

@Test
fun aMissingHostCommandFailsTheStepAndNamesIt() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("missing") {
        stage("nf") { exec("genki-no-such-command-xyz", "arg") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    assertTrue(errorLines(msgs, "nf")[0].startsWith("step 1 exited with 127"), "nf: " + errorLines(msgs, "nf"))
    assertTrue(logLines(msgs, "nf", "stderr").any { it.contains("genki-no-such-command-xyz") }, "stderr: " + logLines(msgs, "nf", "stderr"))
    var code = -2
    for (m in msgs) {
        if (m is StepEnd) code = m.exitCode
    }
    assertEquals(127, code)
}

@Test
fun aNonZeroExecOutputFailsTheStep() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("exit") {
        stage("x") { execOutput("sh", "-c", "echo partial; exit 4") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    assertTrue(errorLines(msgs, "x")[0].startsWith("step 1 exited with 4"), "x: " + errorLines(msgs, "x"))
}

@Test
fun execOutputOverTheCapFailsTheStep() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("cap") {
        stage("c") { execOutput("head", "-c", "11000000", "/dev/zero") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    assertTrue(errorLines(msgs, "c")[0].contains("over 10 MiB"), "error: " + errorLines(msgs, "c"))
}

@Test
fun aCancelEndsTheStepAndTheStageIsCancelled() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val (ctx, cancel) = background().withCancel()
    go {
        sleep(1.seconds)
        cancel()
    }
    val p = definePipeline("cancel") {
        stage("s") { execOutput("sleep", "20") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true), ctx)
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Cancelled, status)
    assertEquals("cancelled", stageStatuses(msgs)["s"])
    assertEquals(1, stepStarts(msgs, "s"))
    var ended = 0
    for (m in msgs) {
        if (m is StepEnd) ended += 1
    }
    assertEquals(1, ended, "the step ends even when cancelled")
}

@Test
fun aSecretInStderrAndInAReturnedValueIsMasked() {
    val ws = dslTempWorkspace()
    val host = FakeHost(mapOf("secret:tok" to "S3CRET-VALUE"))
    val p = definePipeline("leak") {
        stage("l") {
            val s = secret("tok")
            exec("sh", "-c", "echo " + s + " >&2")
            val back = execOutput("printf", "%s", s)
            sh("echo " + back)
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertTrue(logLines(msgs, "l", "stderr").contains("***"), "stderr: " + logLines(msgs, "l", "stderr"))
    for (m in msgs) {
        if (m is Log) assertFalse(m.line.contains("S3CRET"), "log: " + m.line)
        if (m is StepStart) assertFalse(m.cmd.contains("S3CRET"), "step.start: " + m.cmd)
    }
}

@Test
fun workspaceInWorkdirAndDirIsTheWorkspaceWithNoDocker() {
    val ws = dslTempWorkspace()
    mkdirAll(join(ws, "sub"), ModePerm)
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("ws") {
        stage("w") {
            docker("unused:image") {
                workdir("/workspace/sub")
                got.add(execOutput("pwd"))
                got.add(execOutput("pwd", dir = "/workspace"))
            }
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertTrue(got[0].endsWith("/sub"), "workdir: " + got[0])
    assertTrue(got[1].endsWith(ws), "dir /workspace: " + got[1] + " in " + ws)
}

// Review finding 1: a relative dir on the host is joined to the workspace, not to a mapped "/workspace" (which put ../x at /x).
@Test
fun aRelativeDirOfAHostStepIsRelativeToTheWorkspace() {
    val ws = dslTempWorkspace()
    val sib = mkdirTemp("", "genki-sib-")
    val name = sib.substring(sib.lastIndexOf("/") + 1)
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("sib") {
        stage("s") { got.add(execOutput("pwd", dir = "../" + name)) }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    removeAll(sib)
    assertEquals(RunStatus.Succeeded, status)
    assertTrue(got[0].endsWith("/" + name), "pwd: " + got[0])
}

// Review finding 2: under --no-docker a container directory of a docker { } block outside /workspace is refused, and nothing runs.
@Test
fun aContainerDirectoryOutsideTheWorkspaceIsRefusedWithNoDocker() {
    val cases = listOf("/app", "/tmp/y", "/workspace/../etc")
    for (c0 in cases) {
        val c = if (c0 == "/workspace/../etc") "/etc" else c0
        val ws = dslTempWorkspace()
        val host = FakeHost()
        val p = definePipeline("cdir") {
            stage("c") {
                docker("unused:image") {
                    workdir(c0)
                    exec("true")
                }
            }
        }
        val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Failed, status, c)
        assertEquals(0, stepStarts(msgs, "c"), "no step runs for " + c)
        assertTrue(errorLines(msgs, "c")[0].contains("not in the workspace") && errorLines(msgs, "c")[0].contains(c), c + ": " + errorLines(msgs, "c"))
    }
}
