package genki.tui

import genki.protocol.Hello
import genki.protocol.Log
import genki.protocol.Message
import genki.protocol.RunEnd
import genki.protocol.StageEnd
import genki.protocol.StageStart
import genki.protocol.StepEnd
import genki.protocol.StepStart

// Plain printer for --plain, NO_COLOR and non-TTY: one line per event, the same messages as the RunView. Spec: docs/spec/09-tui.md, "Constraints".

// The plain line of one message, or null when it prints nothing.
fun plainLine(m: Message): String? = when (m) {
    is Hello -> "pipeline " + m.pipeline
    is StageStart -> m.stage + " started"
    is StageEnd -> m.stage + " " + statusIcon(toStatus(m.status)) + " " + fmtDur(m.durationMs)
    // StepStart prints nothing: the engine echoes the command as a "$ cmd" Log line right after it (StageScope.beginStep), which prints.
    is StepStart -> null
    is StepEnd -> "[" + m.stage + "] step " + m.step.toString() + " exit " + m.exitCode.toString()
    is Log -> "[" + m.stage + "] " + m.line
    is RunEnd -> "run " + m.status
    else -> null
}

// Sends each plain line to sink (stdout in the CLI, a list in the tests).
class PlainPrinter(private val sink: (String) -> Unit) {
    fun print(m: Message) {
        val line = plainLine(m)
        if (line != null) sink(line)
    }
}
