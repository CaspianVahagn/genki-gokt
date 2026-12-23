package genki.tui

import genki.protocol.Hello
import genki.protocol.Log
import genki.protocol.Message
import genki.protocol.Request
import genki.protocol.Response
import genki.protocol.RunEnd
import genki.protocol.StageEnd
import genki.protocol.StageNode
import genki.protocol.StageStart
import genki.protocol.StepStart
import go.charm.land.bubbletea.v2.WindowSizeMsg
import kotlin.test.*

// Tests of the RunView (P2-02). Spec: docs/spec/09-tui.md. Reducer and layout are tested directly; the screen through Headless.

// test -> [lint, build]: the graph of the ticket's acceptance criteria.
fun lintBuildGraph(): StageNode = StageNode(
    "sequence",
    listOf(
        StageNode("test"),
        StageNode("parallel", listOf(StageNode("lint"), StageNode("build")), true),
    ),
    false,
)

fun lintBuildHello(): Hello = Hello(pipeline = "api", graph = lintBuildGraph())

fun wide(w: Int, h: Int): WindowSizeMsg {
    val m = WindowSizeMsg()
    m.width = w
    m.height = h
    return m
}

// The line of a frame that contains part, or "" when none does.
fun lineWith(frame: String, part: String): String {
    for (l in frame.split("\n")) {
        if (l.contains(part)) return l
    }
    return ""
}

fun lineIndexWith(frame: String, part: String): Int {
    val lines = frame.split("\n")
    for (i in 0 until lines.size) {
        if (lines[i].contains(part)) return i
    }
    return -1
}

// Log lines L01..Ln for one stage; the numbers are zero padded so "L1" does not match "L10".
fun logLines(stage: String, from: Int, to: Int, stream: String): List<Message> {
    val out = mutableListOf<Message>()
    for (i in from..to) {
        val n = if (i < 10) "0" + i.toString() else i.toString()
        out.add(Log(stage, stream, "L" + n, false))
    }
    return out
}

@Test
fun runViewReducerGivesStatusesAndDurationsForAScriptedRun() {
    var s = RunViewState()
    s = reduce(s, lintBuildHello())
    assertEquals(listOf("test", "lint", "build"), s.stages.map { it.name })
    assertEquals("test", s.focus)
    assertEquals(Status.PENDING, s.stages[0].status)

    s = withClock(s, 1000)
    s = reduce(s, StageStart("test"))
    assertEquals(Status.RUNNING, s.stages[0].status)
    s = withClock(s, 22000)
    s = reduce(s, StageEnd("test", "succeeded", 21000))
    assertEquals(Status.SUCCEEDED, s.stages[0].status)
    assertEquals(21000L, s.stages[0].durationMs)

    s = reduce(s, StageStart("build"))
    s = withClock(s, 23000)
    assertEquals(Status.RUNNING, stageNamed(s, "build")!!.status)
    assertEquals("0:01", stageDuration(stageNamed(s, "build")!!, s.clockMs))
    s = reduce(s, StageEnd("build", "failed", 45000))
    assertEquals(Status.FAILED, stageNamed(s, "build")!!.status)
    assertEquals("0:45", stageDuration(stageNamed(s, "build")!!, s.clockMs))

    s = reduce(s, RunEnd("failed"))
    assertEquals("failed", s.runStatus)
}

@Test
fun runViewReducerKeepsEachStageLogAndCountsLines() {
    var s = reduce(RunViewState(), lintBuildHello())
    s = reduce(s, Log("build", "stdout", "compiling", false))
    s = reduce(s, Log("build", "stderr", "warning: x", false))
    s = reduce(s, Log("lint", "stdout", "ok", false))
    val build = stageNamed(s, "build")!!
    assertEquals(2, build.total)
    assertEquals(listOf(1, 2), build.logs.map { it.number })
    assertEquals("warning: x", build.logs[1].line)
    assertEquals(1, stageNamed(s, "lint")!!.total)
}

@Test
fun runViewRingBufferKeepsTheLast10kLines() {
    var s = reduce(RunViewState(), StageStart("build"))
    for (i in 1..10005) {
        s = reduce(s, Log("build", "stdout", "n" + i.toString(), false))
    }
    val st = stageNamed(s, "build")!!
    assertEquals(LOG_CAP, st.logs.size)
    assertEquals(10005, st.total)
    assertEquals(6, st.logs[0].number)
    assertEquals(10005, st.logs[st.logs.size - 1].number)
}

// 50k lines in frames of 500: the last 10k are kept, numbering is right, and every earlier state is unchanged.
@Test
fun runViewBatchedLogsKeepTheLast10kLines() {
    val start = reduce(RunViewState(), StageStart("build"))
    var s = start
    for (b in 0 until 100) {
        val msgs = mutableListOf<Message>()
        for (i in 1..500) msgs.add(Log("build", "stdout", "n" + (b * 500 + i).toString(), false))
        val before = s
        s = reduceAll(s, msgs)
        assertEquals(b * 500, stageNamed(before, "build")!!.total, "the previous state must not change")
    }
    val st = stageNamed(s, "build")!!
    assertEquals(50000, st.total)
    assertEquals(LOG_CAP, st.logs.size)
    assertEquals(40001, st.logs[0].number)
    assertEquals("n40001", st.logs[0].line)
    assertEquals(50000, st.logs[st.logs.size - 1].number)
    assertEquals("n50000", st.logs[st.logs.size - 1].line)
    assertEquals(0, stageNamed(start, "build")!!.total, "the first state must not change")
}

// One batch bigger than the cap keeps only its last LOG_CAP lines; a batch with stage events applies them in order.
@Test
fun runViewBatchLargerThanTheCapAndMixedMessages() {
    val msgs = mutableListOf<Message>()
    msgs.add(StageStart("build"))
    for (i in 1..12000) msgs.add(Log("build", "stdout", "n" + i.toString(), false))
    msgs.add(StageEnd("build", "succeeded", 5000))
    val s = reduceAll(RunViewState(), msgs)
    val st = stageNamed(s, "build")!!
    assertEquals(12000, st.total)
    assertEquals(LOG_CAP, st.logs.size)
    assertEquals(2001, st.logs[0].number)
    assertEquals(12000, st.logs[st.logs.size - 1].number)
    assertEquals(Status.SUCCEEDED, st.status)
    assertEquals(5000L, st.durationMs)
}

// The same frame through the screen: one MessageBatch, the last lines show in the pane.
@Test
fun runViewMessageBatchShowsTheLatestLines() {
    val h = Headless(runView(RunViewState(height = 15), { }))
    h.send(Hello(pipeline = "api", graph = StageNode("build")))
    h.send(MessageBatch(logLines("build", 1, 30, "stdout")))
    val f = h.frame()
    assertTrue(f.contains("L30"), f)
    assertFalse(f.contains("L01"), f)
    assertTrue(f.contains("30 lines"), f)
}

@Test
fun runViewReducerLeavesThePreviousStateUnchanged() {
    val before = reduce(RunViewState(), lintBuildHello())
    val after = reduce(before, StageStart("lint"))
    assertEquals(Status.PENDING, stageNamed(before, "lint")!!.status)
    assertEquals(Status.RUNNING, stageNamed(after, "lint")!!.status)
}

@Test
fun runViewStageOnlyInEventsIsAppendedAfterTheGraph() {
    var s = reduce(RunViewState(), lintBuildHello())
    s = reduce(s, StageStart("post.always"))
    assertEquals(listOf("test", "lint", "build", "post.always"), s.stages.map { it.name })
    val frame = renderGraph(s.copy(width = 120))
    assertTrue(frame.contains("post.always"), frame)
}

@Test
fun runViewLayoutPutsParallelBranchesOnTwoRows() {
    val g = layoutRun(reduce(RunViewState(), lintBuildHello()))
    assertEquals(2, g.cols)
    assertEquals(2, g.rows)
    assertEquals(0, cellAt(g, 0, 0)!!.row)
    assertEquals("lint", cellAt(g, 1, 0)!!.name)
    assertEquals("build", cellAt(g, 1, 1)!!.name)
}

@Test
fun runViewFrameShowsTheGraphWithStatusIcons() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(lintBuildHello())
    h.send(ClockTick(1000))
    h.send(StageStart("test"))
    h.send(ClockTick(22000))
    h.send(StageEnd("test", "succeeded", 21000))
    h.send(StageStart("lint"))
    h.send(StageEnd("lint", "succeeded", 9000))
    h.send(StageStart("build"))
    h.send(ClockTick(23000))
    val frame = h.frame()
    assertTrue(frame.contains("✓ test 0:21"), frame)
    assertTrue(frame.contains("✓ lint 0:09"), frame)
    assertTrue(frame.contains("◐ build 0:01"), frame)
}

@Test
fun runViewFrameDrawsAParallelBranchOnTwoRows() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(lintBuildHello())
    h.send(ClockTick(1000))
    h.send(StageStart("test"))
    h.send(StageEnd("test", "succeeded", 21000))
    h.send(StageStart("lint"))
    h.send(StageEnd("lint", "succeeded", 9000))
    h.send(StageStart("build"))
    val frame = h.frame()
    val lintRow = lineIndexWith(frame, "lint 0:09")
    val buildRow = lineIndexWith(frame, "build")
    assertTrue(lintRow >= 0 && buildRow >= 0, frame)
    assertEquals(lintRow + 1, buildRow, frame)
    assertTrue(lineWith(frame, "test 0:21").contains("─ ✓ lint"), frame)
}

@Test
fun runViewAtWidth80RendersAVerticalList() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(lintBuildHello())
    h.send(StageStart("test"))
    h.send(StageEnd("test", "succeeded", 21000))
    h.send(wide(80, 24))
    val frame = h.frame()
    assertTrue(lineWith(frame, "test 0:21").contains("│ ▸ ✓ test 0:21"), frame)
    assertFalse(frame.contains("─ ✓"), "no side by side cards in the list: " + frame)
    assertTrue(lineIndexWith(frame, "lint") > lineIndexWith(frame, "test"), frame)
}

@Test
fun runViewFollowOffHoldsTheViewAndCountsNewLines() {
    val h = Headless(runView(RunViewState(height = 15), { }))
    h.send(Hello(pipeline = "api", graph = StageNode("build")))
    for (m in logLines("build", 1, 20, "stdout")) h.send(m)
    assertTrue(h.frame().contains("L20"), h.frame())
    assertFalse(h.frame().contains("L13"), "tail of 7 rows expected: " + h.frame())

    h.press("f")
    h.send(Log("build", "stdout", "L21", false))
    h.send(Log("build", "stdout", "L22", false))
    val held = h.frame()
    assertTrue(held.contains("2 new lines"), held)
    assertTrue(held.contains("L14"), "view held at L14: " + held)
    assertFalse(held.contains("L22"), "new lines must not scroll a held view: " + held)

    h.press("f")
    val followed = h.frame()
    assertTrue(followed.contains("L22"), followed)
    assertFalse(followed.contains("new lines"), followed)
}

@Test
fun runViewSearchIsCaseInsensitiveAndNJumpsBetweenMatches() {
    val h = Headless(runView(RunViewState(height = 15), { }))
    h.send(Hello(pipeline = "api", graph = StageNode("build")))
    for (m in logLines("build", 1, 30, "stdout")) h.send(m)
    h.send(Log("build", "stdout", "found the Needle here", false))
    for (m in logLines("build", 31, 40, "stdout")) h.send(m)
    h.send(Log("build", "stdout", "needle again", false))
    h.press("/", "N", "E", "E", "D", "L", "E", "enter")
    val first = h.frame()
    assertTrue(first.contains("Needle here"), first)
    assertFalse(first.contains("L01"), first)
    assertTrue(first.contains("2 matches"), first)

    h.press("n")
    assertTrue(h.frame().contains("needle again"), h.frame())
    h.press("N")
    assertTrue(h.frame().contains("Needle here"), h.frame())
}

@Test
fun runViewEJumpsToTheNextStderrLine() {
    val h = Headless(runView(RunViewState(height = 15), { }))
    h.send(Hello(pipeline = "api", graph = StageNode("build")))
    for (m in logLines("build", 1, 3, "stdout")) h.send(m)
    h.send(Log("build", "stderr", "boom at line four", false))
    for (m in logLines("build", 4, 20, "stdout")) h.send(m)
    h.press("e")
    val frame = h.frame()
    assertTrue(frame.contains("boom at line four"), frame)
    assertFalse(frame.contains("L01"), frame)
}

@Test
fun runViewCCallsOnCancel() {
    var cancelled = false
    val h = Headless(runView(RunViewState(), { cancelled = true }))
    h.press("x")
    assertFalse(cancelled)
    h.press("c")
    assertTrue(cancelled)
}

@Test
fun runViewTabMovesFocusToTheNextStage() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(lintBuildHello())
    h.send(Log("lint", "stdout", "linting", false))
    assertTrue(lineWith(h.frame(), "stdout+stderr").contains("test"), h.frame())
    h.press("tab")
    assertTrue(lineWith(h.frame(), "stdout+stderr").contains("lint"), h.frame())
    h.press("shift+tab")
    assertTrue(lineWith(h.frame(), "stdout+stderr").contains("test"), h.frame())
}

// Graph connectors (spec 09): a fork (┬ at the split, └ on the lower branch) and a join (┬ on the top branch, ┘ on the lower one).
@Test
fun runViewGraphDrawsForkAndJoinConnectors() {
    val graph = StageNode(
        "sequence",
        listOf(
            StageNode("test"),
            StageNode("parallel", listOf(StageNode("lint"), StageNode("build")), true),
            StageNode("package"),
        ),
        false,
    )
    val h = Headless(runView(RunViewState(), { }))
    h.send(Hello(pipeline = "api", graph = graph))
    val frame = h.frame()
    assertTrue(frame.contains("┬"), frame)
    assertTrue(frame.contains("└─"), frame)
    assertTrue(frame.contains("┘"), frame)
    val lintRow = lineIndexWith(frame, "lint")
    assertTrue(lineWith(frame, "test").contains("─┬─"), frame)
    assertEquals(lintRow + 1, lineIndexWith(frame, "build"), frame)
    assertTrue(lineWith(frame, "build").contains("─┘"), frame)
}

// up / down move one line and pgup / pgdown one page; moving down to the tail turns follow back on.
@Test
fun runViewArrowKeysScrollAHeldView() {
    val h = Headless(runView(RunViewState(height = 15), { }))
    h.send(Hello(pipeline = "api", graph = StageNode("build")))
    for (m in logLines("build", 1, 30, "stdout")) h.send(m)
    assertTrue(h.frame().contains("L30"), h.frame())
    h.press("up")
    var f = h.frame()
    assertTrue(f.contains("L23") && !f.contains("L30"), "one line up from the tail L24 (view L23..L29): " + f)
    assertTrue(f.contains("held"), f)
    h.press("pgup")
    f = h.frame()
    assertTrue(f.contains("L16") && !f.contains("L23"), "one page (7 rows) up: " + f)
    h.press("pgdown")
    h.press("down")
    f = h.frame()
    assertTrue(f.contains("L24") && f.contains("L30"), "down to the tail: " + f)
    assertTrue(f.contains("follow ●"), "reaching the tail turns follow on: " + f)
}

@Test
fun runViewExceptionInCancelShowsTheBannerWithoutPanicking() {
    val h = Headless(runView(RunViewState(), { throw IllegalStateException("cancel refused") }))
    h.press("c")
    assertTrue(h.frame().contains("cancel refused"), h.frame())
}

// P2-03: the pump takes the queued messages as one batch, and is re-armed after each batch until the run ends.
@Test
fun runViewPumpBatchesQueuedMessagesAndStopsAtRunEnd() {
    val ch = Chan<Message>(8)
    ch.send(StageStart("test"))
    ch.send(Log("test", "stdout", "L01", false))
    val first = eventBatchCmd(ch)!!()
    // assertTrue's contract smart-casts first to MessageBatch (no extra `is` check needed)
    assertTrue(first is MessageBatch)
    assertEquals(2, first.messages.size)
    // a batch that ends the run does not re-arm the pump; one that does not end it does
    val h = Headless(runView(RunViewState(), { }, { eventBatchCmd(ch) }))
    val rearmed = h.send(MessageBatch(listOf(StageStart("test"))))
    assertTrue(rearmed != null, "pump not re-armed")
    val ended = h.send(MessageBatch(listOf(RunEnd("succeeded"))))
    assertTrue(ended == null, "pump re-armed after run end")
}

// P2-03: a run that starts before the first clock tick shows elapsed time from that tick, not from the epoch.
@Test
fun runViewClockAnchorsRunningStagesAtTheFirstTick() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(Hello(pipeline = "api", graph = lintBuildGraph()))
    h.send(StageStart("test"))
    h.send(ClockTick(1_000_000))
    h.send(ClockTick(1_002_000))
    assertTrue(h.frame().contains("Running 0:02"), h.frame())
    assertFalse(h.frame().contains("Running 16"), h.frame())
}

// P2-03: ctrl+c cancels a running run (like c); after the end it leaves the screen (like q).
@Test
fun runViewCtrlCCancelsARunningRun() {
    var cancelled = 0
    val h = Headless(runView(RunViewState(), { cancelled += 1 }))
    h.press("ctrl+c")
    assertEquals(1, cancelled)
    h.send(MessageBatch(listOf(RunEnd("cancelled"))))
    assertNotNull(h.send(key("ctrl+c")))
    assertEquals(1, cancelled)
}

@Test
fun runViewPlainPrinterPrintsOneLinePerEvent() {
    val out = mutableListOf<String>()
    val p = PlainPrinter { line -> out.add(line) }
    p.print(Hello(pipeline = "api", graph = lintBuildGraph()))
    p.print(StageStart("test"))
    p.print(StepStart("test", 1, "go test ./..."))
    p.print(Log("test", "stdout", "\$ go test ./...", false))
    p.print(StageEnd("test", "succeeded", 21000))
    p.print(StageStart("build"))
    p.print(Request(1, "secret", "token", mapOf()))
    p.print(Log("build", "stderr", "boom", false))
    p.print(StageEnd("build", "failed", 45000))
    p.print(RunEnd("failed"))
    assertEquals(
        listOf(
            "pipeline api",
            "test started",
            "[test] $ go test ./...",
            "test ✓ 0:21",
            "build started",
            "[build] boom",
            "build ✗ 0:45",
            "run failed",
        ),
        out,
    )
}

// ---- the input prompt (P4-04): the protocol Request(input) opens the bar, the Response with its id closes it

fun inputRequest(id: Long, prompt: String, stage: String): Request = Request(id, "input", prompt, mapOf("stage" to stage))

@Test
fun runViewInputRequestShowsThePromptBarAndTheStageWaitsForInput() {
    val answers = mutableListOf<String>()
    val h = Headless(runView(RunViewState(), { }, null, { id, approve -> answers.add(id.toString() + ":" + approve.toString()) }))
    h.send(lintBuildHello())
    h.send(ClockTick(1000))
    h.send(StageStart("test"))
    assertFalse(h.frame().contains("y approve"))
    h.send(inputRequest(3, "deploy?", "test"))
    var frame = h.frame()
    assertTrue(frame.contains("⏸ deploy?  y approve  n reject"), frame)
    assertTrue(frame.contains("⏸ test"), "the stage shows WaitingInput: " + frame)

    // y answers once; the bar then waits for the Response
    h.press("y")
    assertEquals(listOf("3:true"), answers)
    frame = h.frame()
    assertTrue(frame.contains("⏸ deploy?  answering…") && !frame.contains("y approve"), frame)
    h.press("y", "n")
    assertEquals(1, answers.size, "one answer per request")

    h.send(Response(3, true, "approved", ""))
    frame = h.frame()
    assertFalse(frame.contains("⏸ deploy?"), frame)
    assertTrue(frame.contains("● test") || frame.contains("◐ test"), "the stage runs again: " + frame)
}

@Test
fun runViewNRejectsWhileARequestIsOpenAndStaysNextMatchOtherwise() {
    val answers = mutableListOf<String>()
    val h = Headless(runView(RunViewState(height = 15), { }, null, { id, approve -> answers.add(id.toString() + ":" + approve.toString()) }))
    h.send(lintBuildHello())
    h.send(StageStart("test"))
    h.press("n")
    assertEquals(0, answers.size, "no request open: n is next match")
    h.send(inputRequest(1, "ship?", "test"))
    h.press("n")
    assertEquals(listOf("1:false"), answers)
}

@Test
fun runViewSeveralRequestsAreAnsweredInTheirOrder() {
    var s = reduceAll(RunViewState(), listOf(lintBuildHello(), StageStart("test"), StageStart("lint"), inputRequest(1, "a?", "test"), inputRequest(2, "b?", "lint")))
    assertTrue(promptBar(s).contains("a?") && promptBar(s).contains("(+1 more)"))
    val answers = mutableListOf<Long>()
    s = handleKey(s, "y", { }, { id, _ -> answers.add(id) }).first
    assertEquals(listOf(1L), answers)
    assertTrue(promptBar(s).contains("b?"), "the next one is offered: " + promptBar(s))
    s = handleKey(s, "n", { }, { id, _ -> answers.add(id) }).first
    assertEquals(listOf(1L, 2L), answers)
    // a request the stage had no row for does not invent one, and an unknown Response changes nothing
    val t = reduce(s, Response(99, true, "", ""))
    assertEquals(s.inputs, t.inputs)
    val u = reduce(RunViewState(), inputRequest(5, "x?", "ghost"))
    assertEquals(0, u.stages.size)
    assertEquals(1, u.inputs.size)
    // only kind input is shown
    assertEquals(0, reduce(RunViewState(), Request(1, "secret", "TOKEN", mapOf())).inputs.size)
}

@Test
fun runViewClosedRequestWithoutAnswerCallbackIsHarmless() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(lintBuildHello())
    h.send(inputRequest(1, "x?", "test"))
    h.press("y")
    h.send(Response(1, false, "rejected", ""))
    assertFalse(h.frame().contains("x?"))
}

@Test
fun keyNameTurnsShiftedCharactersIntoTheCharacterTheyType() {
    assertEquals("T", keyName(shiftKey("T")))
    assertEquals("N", keyName(shiftKey("N")))
    assertEquals("_", keyName(shiftKey("_")))
    assertEquals("j", keyName(key("j")))
    assertEquals("enter", keyName(key("enter")))
    assertEquals("shift+tab", keyName(key("shift+tab")), "a named key keeps its name")
    assertEquals("ctrl+c", keyName(key("ctrl+c")))
}

@Test
fun runViewShiftNGoesToThePreviousMatch() {
    val h = Headless(runView(RunViewState(height = 15), { }))
    h.send(Hello(pipeline = "p", graph = StageNode("sequence", listOf(StageNode("build")), false)))
    h.send(StageStart("build"))
    h.send(Log("build", "stdout", "alpha one", false))
    h.send(Log("build", "stdout", "beta", false))
    h.send(Log("build", "stdout", "alpha two", false))
    h.press("/", "a", "l", "p", "h", "a", "enter")
    h.press("n")
    assertTrue(h.frame().contains("alpha two"), h.frame())
    h.model.update(shiftKey("N"))
    val f = h.frame()
    assertTrue(f.contains("alpha one") && f.contains("held"), f)
}
