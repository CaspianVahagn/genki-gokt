package genki.tui

import genki.protocol.Hello
import genki.protocol.Log
import genki.protocol.RunEnd
import genki.protocol.StageEnd
import genki.protocol.StageNode
import genki.protocol.StageStart
import go.charm.land.bubbletea.v2.WindowSizeMsg
import go.github.com.charmbracelet.x.ansi.strip
import go.os.getenv
import go.os.setenv
import go.os.unsetenv
import kotlin.test.*

// P8: panels (exact size, clipping, scrollbar), the progress bar, and the RunView of a very long pipeline (21 stages, two
// branches of 10 and 2 stages) at 80x24, 120x34 and 160x40. Spec: docs/spec/09-tui.md (Panels and theme, RunView layout).

fun leaf(n: String): StageNode = StageNode(n)

fun seqOf(vararg names: String): StageNode = StageNode("sequence", names.map { leaf(it) }, false)

// The graph of examples/long: checkout, deps, compile, then [10-stage test branch | lint, docs], then 6 release stages.
fun longGraph(): StageNode = StageNode(
    "sequence",
    listOf(
        leaf("checkout"), leaf("deps"), leaf("compile"),
        StageNode(
            "parallel",
            listOf(
                seqOf("unit", "integration", "contract", "e2e-setup", "e2e-chrome", "e2e-firefox", "perf", "security-scan", "sbom", "coverage"),
                seqOf("lint", "docs"),
            ),
            true,
        ),
        leaf("package"), leaf("sign"), leaf("publish"), leaf("smoke-test"), leaf("deploy-staging"), leaf("notify"),
    ),
    false,
)

fun sizedMsg(w: Int, h: Int): WindowSizeMsg {
    val m = WindowSizeMsg()
    m.width = w
    m.height = h
    return m
}

// A long run in progress: the first 8 stages done, e2e-chrome running with 300 lines, lint and docs done.
fun longRun(w: Int, h: Int, avgMs: Long = 0): Headless {
    val hd = Headless(runView(RunViewState(avgMs = avgMs), { }))
    hd.send(sizedMsg(w, h))
    hd.send(ClockTick(1_000_000))
    hd.send(Hello(pipeline = "release #31", graph = longGraph()))
    for (n in listOf("checkout", "deps", "compile", "unit", "integration", "contract", "e2e-setup", "lint", "docs")) {
        hd.send(StageStart(n))
        hd.send(Log(n, "stdout", n + ": step 1"))
        hd.send(StageEnd(n, "succeeded", 12_000))
    }
    hd.send(StageStart("e2e-chrome"))
    for (i in 1..300) hd.send(Log("e2e-chrome", if (i % 50 == 0) "stderr" else "stdout", "chrome spec " + i.toString() + " passed " + "x".repeat(i % 120)))
    hd.send(ClockTick(1_090_000))
    return hd
}

fun assertFits(frame: String, w: Int, h: Int) {
    val lines = strip(frame).split("\n")
    for (l in lines) assertTrue(dispWidth(l) <= w, "line of " + dispWidth(l).toString() + " columns at " + w.toString() + "x" + h.toString() + ": " + l)
    assertTrue(lines.size <= h, lines.size.toString() + " lines at " + w.toString() + "x" + h.toString() + ":\n" + strip(frame))
}

@Test
fun aPanelHasExactlyItsSizeAndClipsItsLines() {
    val p = panel("Title", listOf("short", "a line that is far too long for the panel", "third"), 20, 4)
    assertEquals(4, p.size)
    for (l in p) assertEquals(20, dispWidth(l), strip(l))
    assertTrue(strip(p[0]).startsWith("╭─ Title ─"), strip(p[0]))
    assertTrue(strip(p[2]).contains("…"), strip(p[2]))
    // more lines than rows: a scrollbar thumb and the range in the bottom edge
    val q = panel("Logs", listOf("a", "b"), 20, 4, false, 10, 40)
    assertTrue(strip(q[3]).contains("11-12/40"), strip(q[3]))
    assertTrue(strip(q[1]).endsWith("┃") || strip(q[2]).endsWith("┃"), strip(q[1]) + strip(q[2]))
}

@Test
fun theProgressBarFollowsTheAverage() {
    assertEquals("", progressWithLabel(1000, 0, 40))
    val half = strip(progressWithLabel(60_000, 120_000, 40))
    assertEquals(40, dispWidth(half), half)
    assertTrue(half.contains("50%") && half.contains("avg 2:00") && half.contains("━") && half.contains("─"), half)
    val over = strip(progressWithLabel(130_000, 120_000, 40))
    assertTrue(over.contains("+0:10 over avg") && !over.contains("─"), over)
}

@Test
fun aLongPipelineFitsEveryTerminalSize() {
    unsetenv("NO_COLOR")
    for (size in listOf(Pair(80, 24), Pair(100, 30), Pair(120, 34), Pair(160, 40))) {
        val h = longRun(size.first, size.second, 150_000)
        assertFits(h.model.view().content, size.first, size.second)
        h.press("a")
        assertFits(h.model.view().content, size.first, size.second)
        if (getenv("GENKI_SHOW_FRAMES") != "") println(h.frame())
    }
}

@Test
fun theGraphScrollsToTheFocusedStage() {
    val h = longRun(120, 34)
    // the focus is the first stage: the graph starts at the left edge and says there is more to the right
    var f = h.frame()
    assertTrue(f.contains("checkout") && f.contains("▸") && !f.contains("Pipeline ─ 21 stages ◂"), f)
    // tab to the last stage: the right end is visible, the left is scrolled away
    h.press("shift+tab")
    f = h.frame()
    val graph = f.split("\n").subList(0, 5).joinToString("\n")
    assertTrue(graph.contains("notify") && graph.contains("◂") && !graph.contains("checkout"), f)
}

@Test
fun theAllStagesViewShowsEveryStageInArrivalOrder() {
    val h = longRun(120, 34)
    h.press("a")
    val f = h.frame()
    assertTrue(f.contains("all stages ─ stdout+stderr ─ 309 lines"), f)
    assertTrue(f.contains("e2e-chrome") && f.contains("chrome spec 300 passed"), f)
    // tab leaves it for the first stage, a again goes back to where it came from
    h.press("a")
    h.press("a")
    h.press("tab")
    assertTrue(h.frame().contains("checkout ─ stdout+stderr ─ 1 lines"), h.frame())
}

@Test
fun theFirstRunHasNoProgressBar() {
    val noAvg = firstLine(longRun(120, 34).frame())
    assertFalse(noAvg.contains("━") || noAvg.contains("avg"), noAvg)
    val withAvg = firstLine(longRun(120, 34, 180_000).frame())
    assertTrue(withAvg.contains("50% avg 3:00"), withAvg)
}

@Test
fun noColorRunViewHasNoEscapes() {
    setenv("NO_COLOR", "1")
    try {
        val h = longRun(80, 24, 100_000)
        val c = h.model.view().content
        assertFalse(c.contains("\u001b"), c)
        assertFits(c, 80, 24)
    } finally {
        unsetenv("NO_COLOR")
    }
}
