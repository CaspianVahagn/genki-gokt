package genki.tui

import go.charm.land.bubbletea.v2.Cmd
import go.time.Duration

// Effects: the commands a handler returns. Spec: docs/spec/09-tui.md, DSL layering (effects: cmd, every, batch, quit).
// Every command body runs inside Bubble Tea's goroutine, so it is guarded: an exception becomes an ErrorMsg, never a panic.

// Delivered to TuiModel.update when a command body threw. The model shows it in the error banner.
class ErrorMsg(val text: String)

// No command (Go nil).
fun none(): Cmd? = null

// Quits the program.
fun quit(): Cmd? = { go.charm.land.bubbletea.v2.quit() }

// Runs block off the update loop; the value it returns is delivered as a message (null delivers nothing).
fun cmd(block: () -> Any?): Cmd? = { guardMsg(block) }

// Delivers the message block returns after d, once. Use it again from the handler to repeat.
fun after(d: Duration, block: () -> Any?): Cmd? = go.charm.land.bubbletea.v2.tick(d) { _ -> guardMsg(block) }

// Delivers the message block returns every d, aligned to the clock (tea.Every).
fun every(d: Duration, block: () -> Any?): Cmd? = go.charm.land.bubbletea.v2.every(d) { _ -> guardMsg(block) }

// Runs the commands together (tea.Batch). none() (null) is allowed: tea.Batch drops nil commands.
fun batch(vararg cmds: Cmd?): Cmd? = go.charm.land.bubbletea.v2.batch(*cmds)

// Runs block and returns its message, or an ErrorMsg when it throws.
fun guardMsg(block: () -> Any?): Any? {
    try {
        return block()
    } catch (e: Exception) {
        return ErrorMsg(errorText(e))
    }
}

fun errorText(e: Exception): String = "error: " + (e.message ?: "")
