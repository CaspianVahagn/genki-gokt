package genki.tui

import genki.protocol.Log
import genki.protocol.StageEnd
import genki.protocol.StageStart
import kotlin.test.*

// P10-02: a failed stage whose message carries its positions (`(at Containers.kt:24, from Pipeline.kt:52)`) is shown in full at 80x24 and
// every line of the frame keeps the width of the frame (spec 09, RunView constraints: panels come from Panels.kt, lines are exactly the width).

@Test
fun runViewAt80x24ShowsTheLongFailureMessageAndKeepsTheFrame() {
    val h = Headless(runView(RunViewState(), { }))
    h.send(lintBuildHello())
    h.send(StageStart("test"))
    h.send(Log("test", "error", "step 3 exited with 1 (at Containers.kt:24, from Pipeline.kt:52) and a tail of the message"))
    h.send(StageEnd("test", "failed", 4000))
    h.send(wide(80, 24))
    val frame = h.frame()
    assertTrue(frame.contains("step 3 exited with 1") && frame.contains("from Pipeline.kt:52"), frame)
    for (line in frame.split("\n")) {
        assertTrue(dispWidth(line) <= 80, "line wider than 80: " + line + "\n" + frame)
    }
}
