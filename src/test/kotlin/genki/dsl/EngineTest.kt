package genki.dsl

import genki.protocol.*
import go.os.ModePerm
import go.context.background
import gokotlin.concurrent.withCancel
import go.os.readFile
import go.sync.Mutex
import go.os.mkdirAll
import go.os.mkdirTemp
import go.os.removeAll
import go.os.writeFile
import kotlin.test.*

// In-memory Host: records every event in order (mutex-guarded: stages emit from goroutines) and answers requests from a map keyed "kind:name".
class FakeHost(private val answers: Map<String, String> = mapOf()) : Host {
    private val mu = Mutex()
    private val msgs = mutableListOf<Message>()
    private val masks = mutableListOf<String>()

    override fun emit(m: Message) {
        mu.lock()
        msgs.add(m)
        mu.unlock()
    }

    override fun request(kind: String, name: String, args: Map<String, String>): String {
        return answers[kind + ":" + name] ?: throw GenkiRequestError("not found: " + kind + " " + name)
    }

    override fun addMask(value: String) {
        mu.lock()
        masks.add(value)
        mu.unlock()
    }

    fun messages(): List<Message> {
        mu.lock()
        val copy = msgs.toList()
        mu.unlock()
        return copy
    }

    fun masked(): List<String> {
        mu.lock()
        val copy = masks.toList()
        mu.unlock()
        return copy
    }
}

// Temp workspace for a test; the caller removes it.
fun dslTempWorkspace(): String = mkdirTemp("", "genki-dsl-")

fun stageStatuses(msgs: List<Message>): Map<String, String> {
    val out = mutableMapOf<String, String>()
    for (m in msgs) {
        if (m is StageEnd) out[m.stage] = m.status
    }
    return out
}

fun runStatusOf(msgs: List<Message>): String {
    var s = ""
    for (m in msgs) {
        if (m is RunEnd) s = m.status
    }
    return s
}

// Index of the StageStart / StageEnd of stage, or -1.
fun startIndex(msgs: List<Message>, stage: String): Int {
    for (i in 0 until msgs.size) {
        val m = msgs[i]
        if (m is StageStart && m.stage == stage) return i
    }
    return -1
}

fun endIndex(msgs: List<Message>, stage: String): Int {
    for (i in 0 until msgs.size) {
        val m = msgs[i]
        if (m is StageEnd && m.stage == stage) return i
    }
    return -1
}

fun logLines(msgs: List<Message>, stage: String, stream: String): List<String> {
    val out = mutableListOf<String>()
    for (m in msgs) {
        if (m is Log && m.stage == stage && m.stream == stream) out.add(m.line)
    }
    return out
}

fun stepStarts(msgs: List<Message>, stage: String): Int {
    var n = 0
    for (m in msgs) {
        if (m is StepStart && m.stage == stage) n += 1
    }
    return n
}

@Test
fun sequenceAndParallelRunInOrderAndSucceed() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") {
        stage("test") { sh("echo test") }
        parallel {
            stage("lint") { sh("echo lint") }
            stage("build") { sh("echo build") }
        }
        stage("deploy") { sh("echo deploy") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals("succeeded", runStatusOf(msgs))
    val st = stageStatuses(msgs)
    assertEquals("succeeded", st["test"])
    assertEquals("succeeded", st["lint"])
    assertEquals("succeeded", st["build"])
    assertEquals("succeeded", st["deploy"])
    // test ends before the parallel block starts; deploy starts after both branches end
    assertTrue(endIndex(msgs, "test") < startIndex(msgs, "lint"), "test before lint")
    assertTrue(endIndex(msgs, "lint") < startIndex(msgs, "deploy"), "lint before deploy")
    assertTrue(endIndex(msgs, "build") < startIndex(msgs, "deploy"), "build before deploy")
    assertEquals(RunEnd("succeeded"), msgs[msgs.size - 1])
}

@Test
fun failingStepFailsStageSkipsRestAndRunsFailurePost() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") {
        stage("build") { sh("exit 3") }
        stage("after") { sh("echo never") }
        post {
            success { sh("echo post-success") }
            failure { sh("echo post-failure") }
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    val st = stageStatuses(msgs)
    assertEquals("failed", st["build"])
    assertEquals("skipped", st["after"])
    assertEquals(0, stepStarts(msgs, "after"))
    assertEquals("succeeded", st["post.failure"])
    assertNull(st["post.success"], "post.success must not run after a failure")
    assertEquals("failed", runStatusOf(msgs))
    assertTrue(logLines(msgs, "post.failure", "stdout").contains("post-failure"))
}

@Test
fun stepExitCodeIsEmitted() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") { stage("build") { sh("exit 3") } }
    execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    var code = -99
    for (m in msgs) {
        if (m is StepEnd) code = m.exitCode
    }
    assertEquals(3, code)
}

@Test
fun parallelFailFastCancelsSleepingSibling() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") {
        parallel {
            stage("slow") { sh("sleep 20") }
            stage("bad") { sh("exit 1") }
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    val st = stageStatuses(msgs)
    assertEquals("failed", st["bad"])
    assertEquals("cancelled", st["slow"])
    assertEquals("failed", runStatusOf(msgs))
}

@Test
fun onlyIfFalseSkipsStageAndRunContinues() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") {
        stage("gate") {
            onlyIf { false }
            sh("exit 9")
        }
        stage("next") { sh("echo next") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    val st = stageStatuses(msgs)
    assertEquals("skipped", st["gate"])
    assertEquals("succeeded", st["next"])
    assertEquals(0, stepStarts(msgs, "gate"))
}

@Test
fun onlyRunsOnlyTheNamedStage() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") {
        stage("test") { sh("echo test") }
        stage("build") { sh("echo build") }
        stage("deploy") { sh("echo deploy") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true, only = "build"))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    val st = stageStatuses(msgs)
    assertEquals("skipped", st["test"])
    assertEquals("succeeded", st["build"])
    assertEquals("skipped", st["deploy"])
    assertEquals(0, stepStarts(msgs, "test"))
}

@Test
fun fromSkipsEarlierStages() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") {
        stage("test") { sh("echo test") }
        parallel {
            stage("lint") { sh("echo lint") }
            stage("build") { sh("echo build") }
        }
        stage("deploy") { sh("echo deploy") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true, from = "deploy"))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    val st = stageStatuses(msgs)
    assertEquals("skipped", st["test"])
    assertEquals("skipped", st["lint"])
    assertEquals("skipped", st["build"])
    assertEquals("succeeded", st["deploy"])
}

@Test
fun unknownOnlyStageIsRejectedBeforeAnyEvent() {
    val host = FakeHost()
    val p = definePipeline("demo") { stage("a") { sh("echo a") } }
    assertFailsWith<PipelineException> { execute(p, host, RunOptions(workspace = "/tmp", noDocker = true, only = "zzz")) }
    assertEquals(0, host.messages().size)
}

@Test
fun duplicateStageNamesFailInPhaseOne() {
    assertFailsWith<PipelineException> {
        definePipeline("demo") {
            stage("build") { sh("echo a") }
            parallel {
                stage("build") { sh("echo b") }
            }
        }
    }
}

@Test
fun bodyExceptionFailsStageWithMessage() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") {
        stage("boom") { throw Exception("kaboom in body") }
        stage("after") { sh("echo never") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    assertEquals("failed", stageStatuses(msgs)["boom"])
    assertEquals("skipped", stageStatuses(msgs)["after"])
    assertTrue(logLines(msgs, "boom", "error")[0].startsWith("kaboom in body (at genki/dsl/EngineTest.kt:"), "error log: " + logLines(msgs, "boom", "error"))
}

@Test
fun missingRequestFailsStage() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") { stage("deploy") { secret("NOPE") } }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    assertEquals("failed", stageStatuses(msgs)["deploy"])
    assertTrue(logLines(msgs, "deploy", "error")[0].contains("not found"))
}

@Test
fun stderrLinesAreTaggedAsStderr() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") { stage("out") { sh("echo to-out; echo to-err >&2") } }
    execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(listOf("to-out"), logLines(msgs, "out", "stdout"))
    assertEquals(listOf("to-err"), logLines(msgs, "out", "stderr"))
}

@Test
fun cancelledContextCancelsEveryStage() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val (ctx, cancel) = background().withCancel()
    cancel()
    val p = definePipeline("demo") {
        stage("a") { sh("echo a") }
        stage("b") { sh("echo b") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true), ctx)
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Cancelled, status)
    assertEquals("cancelled", stageStatuses(msgs)["a"])
    assertEquals("cancelled", stageStatuses(msgs)["b"])
    assertEquals("cancelled", runStatusOf(msgs))
}

@Test
fun archiveCopiesFileAndEmitsSha256() {
    val ws = dslTempWorkspace()
    mkdirAll(ws + "/out", ModePerm)
    writeFile(ws + "/out/app", "hello".toByteArray(), ModePerm)
    val host = FakeHost()
    val p = definePipeline("demo") { stage("build") { archive("out/app") } }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    val copied = readFile(ws + "/.genki/out/out/app").decodeToString()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals("hello", copied)
    var art: ArtifactMsg? = null
    for (m in msgs) {
        if (m is ArtifactMsg) art = m
    }
    val a = art!!
    assertEquals("out/app", a.path)
    assertEquals(5L, a.size)
    assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", a.sha256)
}

@Test
fun manyParallelBranchesAllRecorded() {
    val host = FakeHost()
    val ws = dslTempWorkspace()
    val p = definePipeline("demo") {
        parallel {
            for (i in 0..7) {
                stage("s" + i) { sh("echo " + i) }
            }
        }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertEquals(8, stageStatuses(msgs).size)
}

// P8 (spec 02 `sequence { }`): a branch of several stages inside parallel runs in order; describe nests it as a sequence node.
@Test
fun sequenceInsideParallelIsABranchThatRunsInOrder() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") {
        parallel {
            sequence {
                stage("a1") { sh("echo a1") }
                stage("a2") { sh("echo a2") }
                stage("a3") { sh("echo a3") }
            }
            stage("b1") { sh("echo b1") }
        }
        stage("z") { sh("echo z") }
    }
    val g = describe(p.root)
    assertEquals("parallel", g.children[0].name)
    assertEquals("sequence", g.children[0].children[0].name)
    assertEquals(listOf("a1", "a2", "a3"), g.children[0].children[0].children.map { it.name })
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    assertEquals(RunStatus.Succeeded, status)
    assertTrue(endIndex(msgs, "a1") < startIndex(msgs, "a2") && endIndex(msgs, "a2") < startIndex(msgs, "a3"), "a1, a2, a3 in order")
    assertTrue(endIndex(msgs, "a3") < startIndex(msgs, "z") && endIndex(msgs, "b1") < startIndex(msgs, "z"), "z after both branches")
}

// A failing stage ends its branch (the rest Skipped), the run fails and the stage after the join is Skipped.
@Test
fun aFailureInASequenceBranchSkipsTheRestOfIt() {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    val p = definePipeline("demo") {
        parallel {
            sequence {
                stage("a1") { sh("exit 2") }
                stage("a2") { sh("echo never") }
            }
            stage("b1") { sh("echo b1") }
        }
        stage("z") { sh("echo z") }
    }
    val status = execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val st = stageStatuses(host.messages())
    removeAll(ws)
    assertEquals(RunStatus.Failed, status)
    assertEquals("failed", st["a1"])
    assertEquals("skipped", st["a2"])
    assertEquals("skipped", st["z"])
}
