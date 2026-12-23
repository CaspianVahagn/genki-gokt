package genki.tui

import go.charm.land.bubbletea.v2.Cmd
import go.charm.land.bubbletea.v2.KeyPressMsg
import go.charm.land.bubbletea.v2.Model
import go.charm.land.bubbletea.v2.Msg
import go.charm.land.bubbletea.v2.View
import go.charm.land.bubbletea.v2.newView

// The name a screen sees for a key press: Bubble Tea's keystroke() ("enter", "ctrl+c", "a"), except that a typed capital or shifted symbol, which
// keystroke() names "shift+t", is the character it types ("T", "_"). Without this, fields lose their capitals (a secret name DEMO_TOKEN, a
// password) and RunView's N (previous match) is never seen. Not a gokotlin defect: Bubble Tea names it so, and the Headless key() hid it. shift+tab, shift+enter and the like carry no text and keep their name.
fun keyName(m: KeyPressMsg): String {
    val ks = m.keystroke()
    val t = m.text
    if (ks.startsWith("shift+") && t.runeCount() == 1 && t != " ") return t
    return ks
}

// Layer 1 of genki.tui: an open class that implements tea.Model once. Screens never touch Bubble Tea types.
// A subclass overrides start, onKey, onMessage and render. Spec: docs/spec/09-tui.md (DSL target shape).
// Init, Update and View are Go-invoked, so each one runs inside guard { }: an exception becomes the error banner, never a Go panic.
abstract class TuiModel : Model {
    // The last error. It is drawn above the frame; a key press that is handled without an error clears it.
    var banner: String = ""

    open val altScreen: Boolean = false

    open fun start(): Cmd? = none()
    open fun onKey(key: String): Cmd? = none()
    open fun onMessage(msg: Any?): Cmd? = none()
    abstract fun render(): String

    override fun init(): Cmd? = guardCmd { start() }

    override fun update(p0: Msg): Pair<Model?, Cmd?> {
        val m: Any? = p0
        val c = guardCmd {
            when (m) {
                is KeyPressMsg -> {
                    val next = onKey(keyName(m))
                    banner = ""
                    next
                }
                is ErrorMsg -> {
                    banner = m.text
                    none()
                }
                else -> onMessage(m)
            }
        }
        return Pair(this, c)
    }

    override fun view(): View {
        val body = guardText { render() }
        val frame = if (banner == "") body else text(banner, style { fg(Palette.error); bold() }) + "\n" + body
        val v = newView(frame)
        v.altScreen = altScreen
        return v
    }

    // GK-024: a generic guard<T>(...) member is rejected (ADR-0003: generic member of a class implementing a Go interface).
    // guard { }: runs block; an exception becomes the error banner and no command is returned.
    // Two variants instead of one generic member: a generic member of a class that implements a Go interface is not supported (ADR-0003).
    fun guardCmd(block: () -> Cmd?): Cmd? {
        try {
            return block()
        } catch (e: Exception) {
            banner = errorText(e)
            return none()
        }
    }

    // guard { }: runs block; an exception becomes the error banner and the empty string is returned instead.
    fun guardText(block: () -> String): String {
        try {
            return block()
        } catch (e: Exception) {
            banner = errorText(e)
            return ""
        }
    }
}

// Layer 2: the lambdas of tuiApp. Each handler gets the current state and returns the next state with its command
// (`s.copy(n = s.n + 1) to none()`), so the state is immutable data (spec 09, DSL target shape). Runs inside the model's guard.
class TuiAppBuilder<S> {
    var startFn: (S) -> Cmd? = { s -> none() }
    var keyFn: (S, String) -> Pair<S, Cmd?> = { s, k -> Pair(s, none()) }
    var messageFn: (S, Any) -> Pair<S, Cmd?> = { s, m -> Pair(s, none()) }
    var renderFn: (S) -> String = { s -> "" }

    fun start(f: (S) -> Cmd?) {
        startFn = f
    }

    fun onKey(f: (S, String) -> Pair<S, Cmd?>) {
        keyFn = f
    }

    // Typed handlers, tried in registration order; the first whose type matches wins.
    val typedFns = mutableListOf<(S, Any) -> Pair<S, Cmd?>?>()

    // A handler for messages of type T: `on<LogBatch> { s, m -> ... }` inside tuiApp { }.
    inline fun <reified T> on(noinline f: (S, T) -> Pair<S, Cmd?>) {
        typedFns.add { s, m -> if (m is T) f(s, m) else null }
    }

    // Every message that no typed handler took (key presses excluded).
    fun onMessage(f: (S, Any) -> Pair<S, Cmd?>) {
        messageFn = f
    }

    fun render(f: (S) -> String) {
        renderFn = f
    }
}

// The model of tuiApp: TuiModel over a state of type S. The state field is replaced by the handler's first result.
// If a handler throws, the exception goes to the guard before the assignment, so the previous state stays.
class StateModel<S>(var state: S, val b: TuiAppBuilder<S>) : TuiModel() {
    override fun start(): Cmd? = b.startFn(state)

    override fun onKey(key: String): Cmd? {
        val (next, c) = b.keyFn(state, key)
        state = next
        return c
    }

    // A nil message (Go nil) is not dispatched.
    override fun onMessage(msg: Any?): Cmd? {
        if (msg == null) return none()
        var r: Pair<S, Cmd?>? = null
        for (f in b.typedFns) {
            r = f(state, msg)
            if (r != null) break
        }
        val (next, c) = r ?: b.messageFn(state, msg)
        state = next
        return c
    }

    override fun render(): String = b.renderFn(state)
}

// `tuiApp(Count()) { onKey { s, k -> s.copy(...) to none() }; render { s -> "..." } }`
fun <S> tuiApp(initial: S, block: TuiAppBuilder<S>.() -> Unit): TuiModel {
    val b = TuiAppBuilder<S>()
    b.block()
    return StateModel(initial, b)
}
