package genki.dsl

import genki.protocol.*
import go.os.removeAll
import kotlin.test.*

// A failing stage body logs `<message> (at <file>:<line>)` with the pipeline's own position (spec 02, Stage execution). The bodies below are
// "pipeline code" (a test source, not src/main/kotlin/genki/), so their lines are the positions. Keep the THROW_* lines in sync with the file.

const val THROW_LINE = 15
const val HELPER_LINE = 21
const val SH_LINE = 17

private fun failing(case: String) = definePipeline("pos") {
    if (case == "throw") stage("throw") { error("boom") }
    if (case == "index") stage("index") { pick(listOf(1, 2), 5) }
    if (case == "sh") stage("sh") { sh("exit 3") }
}

private fun pick(l: List<Int>, i: Int): Int =
    l[i]

private fun errorLine(msgs: List<Message>, stage: String): String {
    val l = logLines(msgs, stage, "error")
    assertEquals(1, l.size, "error lines of " + stage + ": " + l)
    return l[0]
}

@Test
fun aFailingStageNamesThePipelinePosition() {
    val msgs = mutableListOf<Message>()
    for (case in listOf("throw", "index", "sh")) {
        val ws = dslTempWorkspace()
        val host = FakeHost()
        execute(failing(case), host, RunOptions(workspace = ws, noDocker = true))
        msgs.addAll(host.messages())
        removeAll(ws)
    }
    // a throw: the throw
    assertEquals("boom (at genki/dsl/PanicPositionTest.kt:" + THROW_LINE.toString() + ")", errorLine(msgs, "throw"))
    // a Go runtime panic: the line that panicked, not the stage lambda that called it
    assertTrue(errorLine(msgs, "index").endsWith("(at genki/dsl/PanicPositionTest.kt:" + HELPER_LINE.toString() + ")"), errorLine(msgs, "index"))
    // a failing step: the sh call of the pipeline, not the DSL code that threw
    assertEquals("step 1 exited with 3 (at genki/dsl/PanicPositionTest.kt:" + SH_LINE.toString() + ")", errorLine(msgs, "sh"))
}

// The traces below are the shapes of stackTraceToString() seen in a pipeline project built against the library (gokt v0.7.0-alpha).
@Test
fun pipelinePositionSkipsLibraryFrames() {
    val trace = "StepFailed: step 1 exited with 3\n" +
        "\tat dsl.(*StageScope).EndStep (/home/u/genki/src/main/kotlin/genki/dsl/StageScope.kt:89)\n" +
        "\tat dsl.(*StageScope).Sh (/home/u/genki/src/main/kotlin/genki/dsl/StageScope.kt:61)\n" +
        "\tat main.main (/w/.genki/gen/cmd/agent/src/main/kotlin/Pipeline.kt:10)\n" +
        "\tat dsl.RunBody (/home/u/genki/src/main/kotlin/genki/dsl/Engine.kt:172)"
    assertEquals("Pipeline.kt:10", pipelinePosition(trace))
}

@Test
fun pipelinePositionKeepsSubdirectoriesAndStopsAtTheCause() {
    assertEquals("ci/Steps.kt:7", pipelinePosition("X: y\n\tat main.F (/w/.genki/src/main/kotlin/ci/Steps.kt:7)"))
    val libraryOnly = "X: y\n\tat dsl.RunBody (/g/src/main/kotlin/genki/dsl/Engine.kt:172)\nCaused by: Z: w\n\tat main.main (/w/src/main/kotlin/Pipeline.kt:3)"
    assertNull(pipelinePosition(libraryOnly))
    assertNull(pipelinePosition("X: no frames"))
    assertEquals("Main.kt:4", pipelinePosition("X: y\n\tat main.main (Main.kt:4)"))
}

@Test
fun withPositionLeavesTheMessageAloneWithoutOne() {
    assertEquals("boom", withPosition("boom", null))
    assertEquals("boom (at Pipeline.kt:3)", withPosition("boom", "Pipeline.kt:3"))
}
