package genki.dsl

import genki.dsl.docker.TEST_IMAGE
import genki.dsl.docker.dockerForTest
import genki.protocol.*
import go.context.background
import go.os.FileMode
import go.os.ModePerm
import go.os.mkdirAll
import go.os.removeAll
import go.os.symlink
import go.path.filepath.join
import gokotlin.concurrent.*
import gokotlin.fs.writeText
import go.time.sleep
import kotlin.test.*

// dockerBuild (P10-03, spec 02): the image of a Dockerfile, built by the daemon's classic builder. Integration: skips (prints "skipped") when
// Docker is unreachable. Every image a test builds has its own tag and is removed at the end.

// Whether the image tag exists on the daemon (after the test removed it: false).
private fun imageExists(tag: String): Boolean {
    val d = dockerForTest(background()) ?: return false
    val has = d.hasImage(tag)
    d.close()
    return has
}

// Removes the tag, ignoring a missing image or no daemon: the cleanup of a test.
private fun removeTag(tag: String) {
    val d = dockerForTest(background()) ?: return
    try {
        d.removeImage(tag)
    } catch (e: Exception) {
        // not built
    }
    d.close()
}

// A build context on the host: a Dockerfile, a file, an executable script and a symlink.
private fun makeContext(dir: String, dockerfile: String) {
    mkdirAll(dir, ModePerm)
    writeText(join(dir, "Dockerfile"), dockerfile)
    writeText(join(dir, "a.txt"), "a")
    writeText(join(dir, "run.sh"), "#!/bin/sh\necho run\n", FileMode("755".toInt(8)))
    symlink("a.txt", join(dir, "link"))
}

@Test
fun builtImageRunsInTheNextDockerBlockWithBuildArgsAndTheSecondBuildUsesTheCache() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val tag = "genki-test-build-args:local"
    val ws = dslTempWorkspace()
    val img = join(ws, "img")
    makeContext(img, "FROM " + TEST_IMAGE + "\nARG GREETING=none\nRUN echo \"greeting=\$GREETING\" > /greeting.txt\n")
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("build") {
        stage("assets") {
            dockerBuild(tag, "img", buildArgs = mapOf("GREETING" to "hello"))
            docker(tag) { got.add(execOutput("cat", "/greeting.txt")) }
        }
        stage("again") {
            dockerBuild(tag, "img", buildArgs = mapOf("GREETING" to "hello"))
        }
    }
    try {
        val status = execute(p, host, RunOptions(workspace = ws, runId = "test-build-args"))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Succeeded, status, "errors: " + logLines(msgs, "assets", "error") + logLines(msgs, "again", "error"))
        assertEquals("greeting=hello", got[0])
        assertTrue(logLines(msgs, "again", "stdout").any { it.contains("Using cache") }, "second build uses the cache: " + logLines(msgs, "again", "stdout"))
        assertEquals("docker build -t " + tag + " img", stepCmd(msgs, "assets"))
    } finally {
        removeTag(tag)
    }
    assertFalse(imageExists(tag), "the test removed its image")
}

// The command of the first step of a stage.
private fun stepCmd(msgs: List<Message>, stage: String): String {
    for (m in msgs) {
        if (m is StepStart && m.stage == stage) return m.cmd
    }
    return ""
}

@Test
fun aFailingRunFailsTheStageWithItsOutputAndNoImage() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val tag = "genki-test-build-fail:local"
    val ws = dslTempWorkspace()
    makeContext(join(ws, "bad"), "FROM " + TEST_IMAGE + "\nRUN echo building-marker && exit 3\n")
    val host = FakeHost()
    val p = definePipeline("fail") {
        stage("bad") { dockerBuild(tag, "bad") }
    }
    try {
        val status = execute(p, host, RunOptions(workspace = ws, runId = "test-build-fail"))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Failed, status)
        assertTrue(logLines(msgs, "bad", "stdout").any { it.contains("building-marker") }, "output: " + logLines(msgs, "bad", "stdout"))
        assertTrue(logLines(msgs, "bad", "error")[0].contains("returned a non-zero code: 3"), "error: " + logLines(msgs, "bad", "error"))
    } finally {
        removeTag(tag)
    }
    assertFalse(imageExists(tag), "no image with the tag after a failed build")
}

@Test
fun dockerignoreIsHonouredAndModesAndSymlinksAreKept() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val tag = "genki-test-build-ctx:local"
    val ws = dslTempWorkspace()
    val ctx = join(ws, "ctx")
    makeContext(ctx, "FROM " + TEST_IMAGE + "\nCOPY . /ctx/\n")
    writeText(join(ctx, "skip.txt"), "skipped")
    writeText(join(ctx, "x.log"), "dropped")
    writeText(join(ctx, "keep.log"), "kept")
    writeText(join(ctx, ".dockerignore"), "skip.txt\n*.log\n!keep.log\n")
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("ctx") {
        stage("ctx") {
            dockerBuild(tag, "ctx")
            docker(tag) {
                got.add(execOutput("sh", "-c", "ls -A /ctx | sort | tr '\\n' ' '"))
                got.add(execOutput("sh", "-c", "test -x /ctx/run.sh && echo executable"))
                got.add(execOutput("readlink", "/ctx/link"))
            }
        }
    }
    try {
        val status = execute(p, host, RunOptions(workspace = ws, runId = "test-build-ctx"))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Succeeded, status, "errors: " + logLines(msgs, "ctx", "error"))
        assertEquals(".dockerignore Dockerfile a.txt keep.log link run.sh", got[0].trim())
        assertEquals("executable", got[1])
        assertEquals("a.txt", got[2])
    } finally {
        removeTag(tag)
    }
}

@Test
fun cancelEndsTheBuildAndTheStageIsCancelled() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val tag = "genki-test-build-cancel:local"
    val ws = dslTempWorkspace()
    makeContext(join(ws, "slow"), "FROM " + TEST_IMAGE + "\nRUN sleep 30\n")
    val host = FakeHost()
    val (ctx, cancel) = background().withCancel()
    go {
        sleep(3.seconds)
        cancel()
    }
    val p = definePipeline("cancel") {
        stage("slow") { dockerBuild(tag, "slow") }
    }
    try {
        val status = execute(p, host, RunOptions(workspace = ws, runId = "test-build-cancel"), ctx)
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Cancelled, status)
        assertEquals("cancelled", stageStatuses(msgs)["slow"])
    } finally {
        removeTag(tag)
    }
}

@Test
fun aSecretInTheBuildOutputIsMasked() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val tag = "genki-test-build-secret:local"
    val ws = dslTempWorkspace()
    val host = FakeHost(mapOf("secret:tok" to "S3CRET-BUILD"))
    val p = definePipeline("sec") {
        stage("sec") {
            val s = secret("tok")
            makeContextIn(workspace.path("img"), "FROM " + TEST_IMAGE + "\nRUN echo " + s + "\n")
            dockerBuild(tag, "img")
        }
    }
    try {
        val status = execute(p, host, RunOptions(workspace = ws, runId = "test-build-secret"))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Succeeded, status)
        for (m in msgs) {
            if (m is Log) assertFalse(m.line.contains("S3CRET"), "log: " + m.line)
            if (m is StepStart) assertFalse(m.cmd.contains("S3CRET"), "step.start: " + m.cmd)
        }
        assertTrue(logLines(msgs, "sec", "stdout").any { it.contains("***") }, "masked output: " + logLines(msgs, "sec", "stdout"))
    } finally {
        removeTag(tag)
    }
}

// makeContext for a directory that the pipeline computed (a Dockerfile only).
private fun makeContextIn(dir: String, dockerfile: String) {
    mkdirAll(dir, ModePerm)
    writeText(join(dir, "Dockerfile"), dockerfile)
}

@Test
fun aBuildKitDockerfileFailsWithTheMessageThatSaysSo() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val tag = "genki-test-build-mount:local"
    val ws = dslTempWorkspace()
    makeContext(join(ws, "mount"), "FROM " + TEST_IMAGE + "\nRUN --mount=type=cache,target=/c echo hi\n")
    val host = FakeHost()
    val p = definePipeline("mount") {
        stage("mount") { dockerBuild(tag, "mount") }
    }
    try {
        val status = execute(p, host, RunOptions(workspace = ws, runId = "test-build-mount"))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Failed, status)
        assertTrue(logLines(msgs, "mount", "error")[0].contains("needs BuildKit"), "error: " + logLines(msgs, "mount", "error"))
    } finally {
        removeTag(tag)
    }
}

@Test
fun aDirectoryOutsideTheWorkspaceIsRefusedAndNoDockerSkipsTheBuild() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("refuse") {
        stage("refuse") { dockerBuild("genki-test-never:local", "../elsewhere") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    assertEquals(RunStatus.Failed, status)
    assertTrue(logLines(msgs, "refuse", "error")[0].startsWith("path outside the workspace"), "error: " + logLines(msgs, "refuse", "error"))

    val host2 = FakeHost()
    val p2 = definePipeline("skip") {
        stage("skip") { dockerBuild("genki-test-never:local", "img") }
    }
    val status2 = execute(p2, host2, RunOptions(workspace = ws, noDocker = true))
    val msgs2 = host2.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status2)
    assertTrue(logLines(msgs2, "skip", "host").contains("dockerBuild genki-test-never:local skipped with --no-docker"), "log: " + logLines(msgs2, "skip", "host"))
    assertEquals(0, stepStarts(msgs2, "skip"))
}

// Review finding 3: the BuildKit hint is decided by the daemon's message, not by the text of the Dockerfile: a shift and a commented --mount
// are plain failures.
@Test
fun aShiftOrACommentedMountIsNotReportedAsBuildKit() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val cases = listOf(
        Pair("shift", "FROM " + TEST_IMAGE + "\nRUN echo \$((1<<3)) && exit 3\n"),
        Pair("comment", "FROM " + TEST_IMAGE + "\n# RUN --mount=type=cache,target=/c echo hi\nRUN exit 4\n"),
    )
    for (c in cases) {
        val ws = dslTempWorkspace()
        makeContext(join(ws, "img"), c.second)
        val host = FakeHost()
        val p = definePipeline("hint") {
            stage("hint") { dockerBuild("genki-test-build-" + c.first + ":local", "img") }
        }
        val status = execute(p, host, RunOptions(workspace = ws, runId = "test-build-hint"))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Failed, status, c.first)
        assertFalse(errorLines(msgs, "hint")[0].contains("BuildKit"), c.first + ": " + errorLines(msgs, "hint"))
        removeTag("genki-test-build-" + c.first + ":local")
    }
}

// Review finding 4: the Dockerfile is sent even when its directory is ignored, and its siblings there are not.
@Test
fun aDockerfileInAnIgnoredDirectoryIsSentAndItsSiblingsAreNot() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val tag = "genki-test-build-ignored:local"
    val ws = dslTempWorkspace()
    val ctx = join(ws, "ctx")
    mkdirAll(join(ctx, "docker"), ModePerm)
    writeText(join(ctx, "docker", "Dockerfile"), "FROM " + TEST_IMAGE + "\nCOPY . /all/\nRUN echo built > /built.txt\n")
    writeText(join(ctx, "docker", "other.txt"), "other")
    writeText(join(ctx, "a.txt"), "a")
    writeText(join(ctx, ".dockerignore"), "docker\n")
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("ign") {
        stage("ign") {
            dockerBuild(tag, "ctx", dockerfile = "docker/Dockerfile")
            docker(tag) {
                got.add(execOutput("sh", "-c", "ls -A /all | sort | tr '\\n' ' '"))
                got.add(execOutput("cat", "/built.txt"))
                got.add(execOutput("sh", "-c", "ls -A /all/docker | tr '\\n' ' '"))
            }
        }
    }
    try {
        val status = execute(p, host, RunOptions(workspace = ws, runId = "test-build-ignored"))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Succeeded, status, "errors: " + logLines(msgs, "ign", "error"))
        assertEquals(".dockerignore a.txt docker", got[0].trim())
        assertEquals("built", got[1].trim())
        // The Dockerfile was sent (the build found it); COPY applies the same .dockerignore, so the ignored directory is copied empty
        assertEquals("", got[2].trim(), "the ignored directory's files, the Dockerfile included, are not copied; its siblings are not sent")
    } finally {
        removeTag(tag)
    }
}

// Review finding 4 (second case): "./Dockerfile" is the Dockerfile, so it is sent even when .dockerignore ignores everything.
@Test
fun aDotSlashDockerfileIsSentWhenEverythingElseIsIgnored() {
    val probe = dockerForTest(background()) ?: return
    probe.close()
    val tag = "genki-test-build-dotslash:local"
    val ws = dslTempWorkspace()
    val ctx = join(ws, "ctx")
    makeContext(ctx, "FROM " + TEST_IMAGE + "\nRUN echo ok > /ok.txt\n")
    writeText(join(ctx, ".dockerignore"), "*\n")
    val host = FakeHost()
    val got = mutableListOf<String>()
    val p = definePipeline("dot") {
        stage("dot") {
            dockerBuild(tag, "ctx", dockerfile = "./Dockerfile")
            docker(tag) { got.add(execOutput("cat", "/ok.txt")) }
        }
    }
    try {
        val status = execute(p, host, RunOptions(workspace = ws, runId = "test-build-dotslash"))
        val msgs = host.messages()
        removeAll(ws)
        assertEquals(RunStatus.Succeeded, status, "errors: " + logLines(msgs, "dot", "error"))
        assertEquals("ok", got[0])
    } finally {
        removeTag(tag)
    }
}

// Review finding 3, the decision itself: by the daemon's words and a heredoc on a COPY or ADD line only; an unreachable daemon, a RUN heredoc
// and a shift are never "BuildKit".
@Test
fun theBuildKitHintFollowsTheDaemonsWordsOnly() {
    val mount = "the --mount option requires BuildKit. Refer to https://docs.docker.com/go/buildkit/"
    assertTrue(buildFailure(mount, "FROM x\nRUN --mount=type=cache,target=/c echo hi\n").startsWith("the Dockerfile needs BuildKit"))
    val heredoc = "COPY failed: no source files were specified"
    assertTrue(buildFailure(heredoc, "FROM x\nCOPY <<EOF /x.txt\nhi\nEOF\n").contains("needs BuildKit"))
    assertEquals(heredoc, buildFailure(heredoc, "FROM x\nRUN cat <<EOF\nhi\nEOF\n"))
    val connect = "Cannot connect to the Docker daemon at unix:///var/run/docker.sock"
    assertEquals(connect, buildFailure(connect, "FROM x\nCOPY <<EOF /x.txt\nhi\nEOF\nRUN --mount=type=cache,target=/c true\n"))
    val shift = "The command '/bin/sh -c echo \$((1<<3)) && exit 3' returned a non-zero code: 3"
    assertEquals(shift, buildFailure(shift, "FROM x\nRUN echo \$((1<<3)) && exit 3\n"))
}
