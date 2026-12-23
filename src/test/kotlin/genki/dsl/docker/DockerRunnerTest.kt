package genki.dsl.docker

import go.context.Context
import go.context.background
import go.context.withCancel
import go.os.mkdirTemp
import go.os.removeAll
import go.time.Millisecond
import go.time.sleep
import kotlin.test.*

// Integration tests against the local Docker daemon. They print "skipped" and return when Docker is unreachable.
// Image: alpine:3 (docs/spec/02-pipeline-dsl.md#stage-execution).

@Test
fun execDemuxesStdoutStderrAndExitCode() {
    val ctx = background()
    val d = dockerForTest(ctx) ?: return
    d.ensureImage(TEST_IMAGE)
    val ws = mkdirTemp("", "genki-ws-")
    val run = "test-demux"
    val c = d.startContainer(TEST_IMAGE, ws, listOf(), stageLabels(run, "build"))
    try {
        val lines = mutableListOf<String>()
        val code = d.exec(c, listOf("sh", "-c", "echo out; echo err >&2; exit 3")) { stream, line ->
            lines.add(stream + ":" + line)
        }
        assertEquals(3, code)
        assertTrue(lines.contains("stdout:out"), "lines: " + lines)
        assertTrue(lines.contains("stderr:err"), "lines: " + lines)
        assertEquals(2, lines.size)
    } finally {
        d.remove(c)
        removeAll(ws)
        d.close()
    }
}

@Test
fun twoExecsShareWorkspace() {
    val ctx = background()
    val d = dockerForTest(ctx) ?: return
    d.ensureImage(TEST_IMAGE)
    val ws = mkdirTemp("", "genki-ws-")
    val run = "test-shared"
    val c = d.startContainer(TEST_IMAGE, ws, listOf(), stageLabels(run, "build"))
    try {
        assertEquals(0, d.exec(c, listOf("touch", "/workspace/x")) { _, _ -> })
        val lines = mutableListOf<String>()
        assertEquals(0, d.exec(c, listOf("ls", "/workspace/x")) { _, line -> lines.add(line) })
        assertEquals(listOf("/workspace/x"), lines)
    } finally {
        d.remove(c)
        removeAll(ws)
        d.close()
    }
}

@Test
fun removeDeletesContainerByLabel() {
    val ctx = background()
    val d = dockerForTest(ctx) ?: return
    d.ensureImage(TEST_IMAGE)
    val ws = mkdirTemp("", "genki-ws-")
    val run = "test-remove"
    val c = d.startContainer(TEST_IMAGE, ws, listOf(), stageLabels(run, "build"))
    try {
        assertEquals(1, d.containersWithLabel("genki.run", run).size)
        d.remove(c)
        assertEquals(0, d.containersWithLabel("genki.run", run).size)
    } finally {
        removeAll(ws)
        d.close()
    }
}

@Test
fun cancelRemovesContainer() {
    val (cctx, cancel) = withCancel(background())
    val d = dockerForTest(cctx) ?: run { cancel(); return }
    d.ensureImage(TEST_IMAGE)
    val ws = mkdirTemp("", "genki-ws-")
    val run = "test-cancel"
    d.startContainer(TEST_IMAGE, ws, listOf(), stageLabels(run, "build"))
    try {
        assertEquals(1, d.containersWithLabel("genki.run", run).size)
        cancel()
        // The watcher goroutine removes the container asynchronously; poll for up to ~10 s.
        var left = 1
        for (i in 0..50) {
            left = d.containersWithLabel("genki.run", run).size
            if (left == 0) break
            sleep(Millisecond * 200)
        }
        assertEquals(0, left)
    } finally {
        removeAll(ws)
        d.close()
    }
}

@Test
fun exceptionInOnLineDoesNotEscapeIntoGo() {
    val ctx = background()
    val d = dockerForTest(ctx) ?: return
    d.ensureImage(TEST_IMAGE)
    val ws = mkdirTemp("", "genki-ws-")
    val run = "test-callback"
    val c = d.startContainer(TEST_IMAGE, ws, listOf(), stageLabels(run, "build"))
    try {
        val code = d.exec(c, listOf("sh", "-c", "echo a; echo b; exit 4")) { _, _ ->
            throw Exception("boom in onLine")
        }
        assertEquals(4, code)
    } finally {
        d.remove(c)
        removeAll(ws)
        d.close()
    }
}

// A killed orphan is reaped by the container's init, so a step that waits for it to end does not hang.
@Test
fun killedOrphanIsReaped() {
    val ctx = background()
    val d = dockerForTest(ctx) ?: return
    d.ensureImage(TEST_IMAGE)
    val ws = mkdirTemp("", "genki-ws-")
    val c = d.startContainer(TEST_IMAGE, ws, listOf(), stageLabels("test-reap", "build"))
    try {
        assertEquals(0, d.exec(c, listOf("sh", "-c", "sleep 60 > /dev/null 2>&1 & echo \$! > /tmp/pid")) { _, _ -> })
        val wait = "p=\$(cat /tmp/pid); kill -9 \$p; for i in 1 2 3 4 5 6 7 8 9 10; do [ -d /proc/\$p ] || exit 0; sleep 0.2; done; exit 1"
        assertEquals(0, d.exec(c, listOf("sh", "-c", wait)) { _, _ -> }, "the killed process is still in /proc")
    } finally {
        d.remove(c)
        removeAll(ws)
        d.close()
    }
}
