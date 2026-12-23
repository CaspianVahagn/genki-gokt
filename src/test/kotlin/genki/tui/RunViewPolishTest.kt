package genki.tui

import genki.protocol.Hello
import genki.protocol.Log
import genki.protocol.Request
import genki.protocol.RunEnd
import genki.protocol.RunMeta
import genki.protocol.StageNode
import genki.protocol.StageStart
import kotlin.test.*

// P7-01: the RunView header shows the run's real status and a timer that starts at startedAt and stops at finishedAt; a viewer has no maintainer keys;
// the replay line of a finished Sentinel run; the 80x24 and 120x40 renderings. Spec: docs/spec/09-tui.md (RunView layout, Constraints).

fun firstLine(frame: String): String = frame.split("\n")[0]

// A Sentinel run as the WebSocket source delivers it: the first message is always a RunMeta.
fun metaOf(status: String, started: Long = 0, finished: Long = 0, build: Long = 0, error: String = "", params: Map<String, String> = mapOf()): RunMeta =
    RunMeta(status, error, build, started, finished, "main", "3f2c1a9d77e0", params)

@Test
fun theHeaderShowsQueuedPreparingWaitingRunningAndAFrozenFinalDuration() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(Hello(pipeline = "api #7", graph = lintBuildGraph()))
    // Queued: no startedAt, the timer reads 0:00 whatever the clock says
    h.send(metaOf("Queued"))
    h.send(ClockTick(5_000_000))
    assertTrue(firstLine(h.frame()).contains("api #7 ─ Queued 0:00 ─ main@3f2c1a9"), h.frame())
    // Preparing while an agent is being built, 10 s after startedAt
    h.send(metaOf("Preparing", started = 4_990_000, build = 4))
    h.send(ClockTick(5_000_000))
    assertTrue(firstLine(h.frame()).contains("Preparing (building agent) 0:10"), h.frame())
    // Preparing without a build
    h.send(metaOf("Preparing", started = 4_990_000))
    assertTrue(firstLine(h.frame()).contains("Preparing 0:10") && !h.frame().contains("building agent ("), h.frame())
    // Running, then WaitingInput
    h.send(metaOf("Running", started = 4_940_000))
    h.send(ClockTick(5_000_000))
    assertTrue(firstLine(h.frame()).contains("Running 1:00"), h.frame())
    h.send(metaOf("WaitingInput", started = 4_940_000))
    assertTrue(firstLine(h.frame()).contains("WaitingInput 1:00"), h.frame())
    // Succeeded: the duration is finishedAt - startedAt and does not move with the clock
    h.send(metaOf("Succeeded", started = 4_940_000, finished = 4_982_000))
    h.send(RunEnd("succeeded"))
    h.send(ClockTick(9_000_000))
    assertTrue(firstLine(h.frame()).contains("Succeeded 0:42"), h.frame())
    h.send(ClockTick(9_500_000))
    assertTrue(firstLine(h.frame()).contains("Succeeded 0:42"), h.frame())
}

@Test
fun theHeaderNamesErroredAndTimedOutAndShowsTheReason() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(Hello(pipeline = "api #8", graph = lintBuildGraph()))
    h.send(metaOf("Errored", started = 0, finished = 5_000, error = "invalid params: unknown params: foo"))
    h.send(RunEnd("failed"))
    val l = firstLine(h.frame())
    assertTrue(l.contains("Errored 0:00") && l.contains("invalid params: unknown params: foo"), l)
    h.send(metaOf("TimedOut", started = 1_000, finished = 61_000))
    assertTrue(firstLine(h.frame()).contains("TimedOut 1:00"), h.frame())
}

@Test
fun aLocalRunReadsRunningUntilTheEndAndThenFreezesItsDuration() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(Hello(pipeline = "demo", graph = lintBuildGraph()))
    h.send(ClockTick(1_000))
    h.send(ClockTick(61_000))
    assertTrue(firstLine(h.frame()).contains("demo ─ Running 1:00"), h.frame())
    h.send(RunEnd("succeeded"))
    h.send(ClockTick(500_000))
    assertTrue(firstLine(h.frame()).contains("demo ─ Succeeded 1:00"), h.frame())
}

@Test
fun aViewerHasNoCancelKeyAndCannotAnswerAnInput() {
    var cancelled = 0
    val answers = mutableListOf<String>()
    val h = Headless(runView(RunViewState(canWrite = false), { cancelled += 1 }, null, { id, ok -> answers.add(id.toString() + ok.toString()) }))
    h.send(Hello(pipeline = "api #7", graph = lintBuildGraph()))
    h.send(metaOf("Running", started = 1_000))
    assertFalse(h.frame().contains("c cancel"), h.frame())
    h.press("c")
    assertEquals(0, cancelled)
    // an open request: the bar offers no keys, y and n do nothing
    h.send(StageStart("test"))
    h.send(Request(5, "input", "deploy?", mapOf("stage" to "test")))
    assertTrue(h.frame().contains("deploy?  waiting for a maintainer") && !h.frame().contains("y approve"), h.frame())
    h.press("y")
    h.press("n")
    assertEquals(listOf<String>(), answers)
    // ctrl+c leaves the screen for a viewer
    assertNotNull(h.send(key("ctrl+c")))
    assertEquals(0, cancelled)

    // a maintainer sees the same screen with the keys
    val m = Headless(runView(RunViewState(canWrite = true), { cancelled += 1 }, null, { id, ok -> answers.add(id.toString() + ok.toString()) }))
    m.send(Hello(pipeline = "api #7", graph = lintBuildGraph()))
    m.send(StageStart("test"))
    m.send(Request(5, "input", "deploy?", mapOf("stage" to "test")))
    assertTrue(m.frame().contains("c cancel") && m.frame().contains("y approve  n reject"), m.frame())
    m.press("y")
    assertEquals(listOf("5true"), answers)
}

@Test
fun aFinishedSentinelRunOffersAReplayLineThatRToggles() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(Hello(pipeline = "api #7", graph = lintBuildGraph()))
    h.send(metaOf("Running", started = 1_000, params = mapOf("env" to "prod", "msg" to "hello world")))
    // not offered while the run is going, `r` does nothing
    assertFalse(h.frame().contains("r replay"), h.frame())
    h.press("r")
    assertFalse(h.frame().contains("genki local"), h.frame())
    h.send(metaOf("Failed", started = 1_000, finished = 9_000, params = mapOf("env" to "prod", "msg" to "hello world")))
    h.send(RunEnd("failed"))
    assertTrue(h.frame().contains("r replay") && !h.frame().contains("c cancel"), h.frame())
    assertFalse(h.frame().contains("genki local"), h.frame())
    h.press("r")
    val f = h.frame()
    assertTrue(f.contains("replay: genki local <dir> --param env=prod --param 'msg=hello world'"), f)
    assertTrue(f.contains("at main@3f2c1a9 (check it out in <dir> first)"), f)
    assertTrue(f.contains("r hide replay"), f)
    h.press("r")
    assertFalse(h.frame().contains("genki local"), h.frame())
}

@Test
fun shellQuoteKeepsPlainWordsAndQuotesTheRest() {
    assertEquals("env=prod", shellQuote("env=prod"))
    assertEquals("'a b'", shellQuote("a b"))
    assertEquals("'it'\\''s'", shellQuote("it's"))
    assertEquals("''", shellQuote(""))
}

// A pipeline with enough stages to need a list at 80 columns and a graph at 120.
fun bigGraph(): StageNode = StageNode(
    "sequence",
    listOf(
        StageNode("checkout"),
        StageNode("parallel", listOf(StageNode("lint"), StageNode("unit-tests"), StageNode("integration")), true),
        StageNode("package"),
        StageNode("deploy-staging"),
        StageNode("smoke"),
    ),
    false,
)

fun widthOf(line: String): Int = line.runeCount()

// Spec 09 Constraints: no line wider than the terminal, no more lines than rows, at 80x24 (a list) and at 120x34 / 120x40 (the graph).
@Test
fun theRunViewFitsAt80x24And120x34And120x40() {
    val sizes = listOf(Pair(80, 24), Pair(120, 34), Pair(120, 40))
    for ((w, hgt) in sizes) {
        val h = Headless(runView(RunViewState(canWrite = true), { }))
        h.send(wide(w, hgt))
        h.send(Hello(pipeline = "a-rather-long-service-name #1234", graph = bigGraph()))
        h.send(metaOf("WaitingInput", started = 1_000, build = 0))
        h.send(StageStart("checkout"))
        h.send(Request(5, "input", "deploy to production?", mapOf("stage" to "checkout")))
        for (i in 1..100) h.send(Log("checkout", if (i % 7 == 0) "stderr" else "stdout", "line " + i.toString() + " " + "x".repeat(150), false))
        val lines = h.frame().split("\n")
        for (l in lines) assertTrue(widthOf(l) <= w, "width " + w.toString() + ": " + l.runeCount().toString() + " " + l)
        assertTrue(lines.size <= hgt, w.toString() + "x" + hgt.toString() + " has " + lines.size.toString() + " lines:\n" + h.frame())
        // the hints are all there, wrapped when they do not fit
        assertTrue(h.frame().contains("q back") && h.frame().contains("tab stage"), h.frame())
        // the stage names are whole (nothing that matters is cut)
        assertTrue(h.frame().contains("integration") && h.frame().contains("deploy-staging"), h.frame())
        if (w < GRAPH_MIN_WIDTH) assertFalse(h.frame().contains("─ ✓"), "a list below 100 columns")
    }
}

@Test
fun theFinishedRunViewFitsWithTheReplayLine() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(wide(80, 24))
    h.send(Hello(pipeline = "api #7", graph = bigGraph()))
    h.send(metaOf("Failed", started = 1_000, finished = 9_000, params = mapOf("environment" to "production-eu-west", "version" to "1.2.3-rc1")))
    h.send(RunEnd("failed"))
    h.press("r")
    val lines = h.frame().split("\n")
    assertTrue(lines.size <= 24, h.frame())
    for (l in lines) assertTrue(widthOf(l) <= 80, l)
}
