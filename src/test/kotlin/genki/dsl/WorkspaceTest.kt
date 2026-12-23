package genki.dsl

import genki.dsl.docker.TEST_IMAGE
import genki.dsl.docker.dockerForTest
import genki.protocol.*
import go.context.background
import go.os.removeAll
import go.os.ModePerm
import go.os.mkdirAll
import gokotlin.fs.writeText
import kotlin.test.*

// The workspace functions of a stage, log and warn (P10-02, spec 02 "Files and log lines").

@Test
fun workspaceFunctionsWorkOnFilesOfTheWorkspace() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("files") {
        stage("f") {
            workspace.writeText("c.txt", "one")
            workspace.appendText("c.txt", "+two")
            got.add(workspace.readText("c.txt"))
            got.add(workspace.exists("c.txt").toString())
            got.add(workspace.exists("missing.txt").toString())
            got.add(workspace.path("c.txt"))
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals("one+two", got[0])
    assertEquals("true", got[1])
    assertEquals("false", got[2])
    assertTrue(got[3].endsWith("/c.txt") && got[3].startsWith(ws), "path: " + got[3])
}

@Test
fun workspaceRefusesPathsThatLeaveIt() {
    for (kind in listOf("abs", "up", "write", "empty", "glob")) {
        val ws = dslTempWorkspace()
        val host = FakeHost()
        val p = definePipeline("out") {
            stage("o") {
                if (kind == "abs") workspace.readText("/etc/hostname")
                if (kind == "up") workspace.readText("../x.txt")
                if (kind == "write") workspace.writeText("sub/../../x.txt", "no")
                if (kind == "empty") workspace.exists("")
                if (kind == "glob") workspace.glob("../*")
            }
        }
        val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Failed, status, kind)
        assertTrue(errorLines(msgs, "o")[0].startsWith("path outside the workspace"), kind + ": " + errorLines(msgs, "o"))
    }
}

@Test
fun missingFileFailsTheStageAndGlobWithoutMatchIsEmpty() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("glob") {
        stage("g") {
            workspace.writeText("tests_a.txt", "")
            got.add(workspace.glob("nothing/*/go.mod").toString())
            got.add(workspace.glob("tests_*.txt").toString())
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals("[]", got[0])
    assertEquals("[tests_a.txt]", got[1])

    val ws2 = dslTempWorkspace()
    val host2 = FakeHost()
    val p2 = definePipeline("missing") {
        stage("m") { workspace.readText("nope.txt") }
    }
    val status2 = execute(p2, host2, RunOptions(workspace = ws2, noDocker = true))
    val msgs2 = host2.messages()
    removeAll(ws2)
    assertEquals(RunStatus.Failed, status2)
    assertTrue(errorLines(msgs2, "m")[0].contains("nope.txt"), "error: " + errorLines(msgs2, "m"))
}

@Test
fun globIsSortedAndRelativeToTheWorkspace() {
    val ws = dslTempWorkspace()
    val got = mutableListOf<String>()
    val host = FakeHost()
    val p = definePipeline("sorted") {
        stage("s") {
            for (d in listOf("zeta", "alpha", "mid")) {
                workspace.writeText("tests_" + d + ".txt", d)
            }
            got.add(workspace.glob("tests_*.txt").toString())
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals("[tests_alpha.txt, tests_mid.txt, tests_zeta.txt]", got[0])
}

@Test
fun logAndWarnSplitLinesAndMaskSecrets() {
    val ws = dslTempWorkspace()
    val host = FakeHost(mapOf("secret:tok" to "TOPSECRET"))
    val p = definePipeline("logs") {
        stage("l") {
            val s = secret("tok")
            log("first\n" + s)
            warn("careful\nsecond")
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals(listOf("first", "***"), logLines(msgs, "l", "stdout"))
    assertEquals(listOf("WARNING: careful", "WARNING: second"), logLines(msgs, "l", "stderr"))
    for (m in msgs) {
        if (m is Log) assertFalse(m.line.contains("TOPSECRET"), "log: " + m.line)
    }
}

@Test
fun workspaceWorksInsideDockerAndSeesTheContainersWrites() {
    val ctx = background()
    val probe = dockerForTest(ctx) ?: return
    probe.close()
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("dfiles") {
        stage("d") {
            docker(TEST_IMAGE) {
                sh("echo from-container > /workspace/made.txt")
            }
            got.add(workspace.readText("made.txt"))
            log("made " + got[0].trim())
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, runId = "test-workspace-docker"))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals("from-container\n", got[0])
    assertEquals(listOf("made from-container"), logLines(msgs, "d", "stdout"))
}

// Review finding 5: only the pattern is a pattern; a workspace path with [, * or ? in it is a plain directory name.
@Test
fun globOfAWorkspaceWithGlobCharactersInItsPath() {
    val base = dslTempWorkspace()
    val ws = base + "/my[proj]*a?b"
    mkdirAll(ws, ModePerm)
    writeText(ws + "/a.txt", "a")
    writeText(ws + "/b.txt", "b")
    val got = Workspace(ws).glob("*.txt")
    removeAll(base)
    assertEquals(listOf("a.txt", "b.txt"), got)
}
