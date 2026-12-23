package genki.dsl

import genki.protocol.*
import go.os.removeAll
import kotlin.test.*

// The position of a failure with its `from` part (P10-02, spec 02, Stage execution): the innermost pipeline frame, and the innermost frame
// of the pipeline's own file inside the stage body when the failure is in another file. PositionHelpers.kt is the other file.

// The lines of PositionHelpers.kt (the innermost frame of a helper's failure) and of this file (the stage or block that calls the helper).
const val HELPER_FAILS_LINE = 9
const val HELPER_INDEX_LINE = 15
const val CALLER_HELPER_LINE = 36
const val CALLER_BLOCK_LINE = 45
const val CALLER_PANIC_LINE = 54
const val SAME_LINE = 91

// This file's path as a failure names it: the same computation pipeline(..) uses for its caller.
fun thisTestFile(): String = pipelineCallerFile(Exception("here").stackTraceToString())

// The first error line of a stage of a run of p (the run is on a temporary workspace).
private fun firstError(p: Pipeline, stage: String): String {
    val ws = dslTempWorkspace()
    val host = FakeHost()
    execute(p, host, RunOptions(workspace = ws, noDocker = true))
    val msgs = host.messages()
    removeAll(ws)
    val errs = errorLines(msgs, stage)
    assertTrue(errs.isNotEmpty(), "no error line for " + stage)
    return errs[0]
}

@Test
fun aHelperOfAnotherFileNamesItAndTheStageCallingIt() {
    val p = definePipeline("h") {
        stage("h") { helperFails("boom") }
    }
    p.sourceFile = thisTestFile()
    assertEquals("boom (at genki/dsl/PositionHelpers.kt:" + HELPER_FAILS_LINE + ", from genki/dsl/FailurePositionTest.kt:" + CALLER_HELPER_LINE + ")", firstError(p, "h"))
}

@Test
fun aLineOfTheBlockNotTheLineOfTheHelperThatOpensIt() {
    val p = definePipeline("blk") {
        stage("blk") { inContainer { exec("sh", "-c", "exit 3") } }
    }
    p.sourceFile = thisTestFile()
    assertEquals("step 1 exited with 3 (at genki/dsl/FailurePositionTest.kt:" + CALLER_BLOCK_LINE + ")", firstError(p, "blk"))
}

@Test
fun aGoPanicInAHelperNamesTheHelperAndTheCall() {
    val p = definePipeline("idx") {
        stage("idx") { helperIndex(5) }
    }
    p.sourceFile = thisTestFile()
    val msg = firstError(p, "idx")
    assertTrue(msg.endsWith("(at genki/dsl/PositionHelpers.kt:" + HELPER_INDEX_LINE + ", from genki/dsl/FailurePositionTest.kt:" + CALLER_PANIC_LINE + ")"), msg)
}

@Test
fun aStageDefinedInAnotherFileNamesOnlyItsOwnFrame() {
    // The body's frames end at the engine's runBody: the test's own frames above it (the call of execute) are not the pipeline's position.
    val p = definePipeline("other") {
        failingHelperStage("other", "boom")
    }
    p.sourceFile = thisTestFile()
    assertEquals("boom (at genki/dsl/PositionHelpers.kt:" + HELPER_FAILS_LINE + ")", firstError(p, "other"))
}

@Test
fun aParallelStageInAnotherFileNamesOnlyItsOwnFrame() {
    val p = definePipeline("par") {
        parallel { failingHelperStage("par", "boom") }
    }
    p.sourceFile = thisTestFile()
    assertEquals("boom (at genki/dsl/PositionHelpers.kt:" + HELPER_FAILS_LINE + ")", firstError(p, "par"))
}

@Test
fun withoutThePipelineFileOnlyTheInnermostFrameIsNamed() {
    val p = definePipeline("nf") {
        stage("nf") { helperFails("boom") }
    }
    assertEquals("boom (at genki/dsl/PositionHelpers.kt:" + HELPER_FAILS_LINE + ")", firstError(p, "nf"))
}

@Test
fun aFailureInThePipelineFileNamesOnlyThatFile() {
    val p = definePipeline("same") {
        stage("same") { error("boom") }
    }
    p.sourceFile = thisTestFile()
    assertEquals("boom (at genki/dsl/FailurePositionTest.kt:" + SAME_LINE + ")", firstError(p, "same"))
}

// Whole paths decide: the same short file name in another directory is not the pipeline's file, and a frame after runBody is not in the body.
@Test
fun failurePositionComparesWholePathsAndStopsAtRunBody() {
    val trace = "X: boom\n" +
        "\tat main.F (/w/.genki/src/main/kotlin/ci/Containers.kt:24)\n" +
        "\tat main.body (/w/.genki/src/main/kotlin/Pipeline.kt:52)\n" +
        "\tat dsl.RunBody (/g/src/main/kotlin/genki/dsl/Engine.kt:172)\n" +
        "\tat main.main (/w/.genki/src/main/kotlin/Pipeline.kt:10)"
    assertEquals("ci/Containers.kt:24, from Pipeline.kt:52", failurePosition(trace, "/w/.genki/src/main/kotlin/Pipeline.kt"))
    assertEquals("ci/Containers.kt:24", failurePosition(trace, "/other/Pipeline.kt"))
    assertEquals("ci/Containers.kt:24", failurePosition(trace, ""))
    val onlyAfterRunBody = "X: boom\n" +
        "\tat main.F (/w/.genki/src/main/kotlin/ci/Containers.kt:24)\n" +
        "\tat dsl.RunBody (/g/src/main/kotlin/genki/dsl/Engine.kt:172)\n" +
        "\tat main.main (/w/.genki/src/main/kotlin/Pipeline.kt:10)"
    assertEquals("ci/Containers.kt:24", failurePosition(onlyAfterRunBody, "/w/.genki/src/main/kotlin/Pipeline.kt"))
    assertNull(failurePosition("X: y\n\tat dsl.RunBody (/g/src/main/kotlin/genki/dsl/Engine.kt:172)", "/w/Pipeline.kt"))
}
