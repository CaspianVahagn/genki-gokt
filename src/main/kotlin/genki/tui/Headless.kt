package genki.tui

import go.charm.land.bubbletea.v2.Cmd
import go.charm.land.bubbletea.v2.KeyBackspace
import go.charm.land.bubbletea.v2.KeyDown
import go.charm.land.bubbletea.v2.KeyEnter
import go.charm.land.bubbletea.v2.KeyEsc
import go.charm.land.bubbletea.v2.KeyPgDown
import go.charm.land.bubbletea.v2.KeyPgUp
import go.charm.land.bubbletea.v2.KeyPressMsg
import go.charm.land.bubbletea.v2.KeyTab
import go.charm.land.bubbletea.v2.KeyUp
import go.charm.land.bubbletea.v2.ModCtrl
import go.charm.land.bubbletea.v2.ModShift
import go.github.com.charmbracelet.x.ansi.strip

// Headless driver: messages go straight to update(), frames come from view(). No tea.Program and no TTY.
// Used by the tests (and by anything that wants frames without a terminal).
class Headless(val model: TuiModel) {
    // Sends one message and returns the command Bubble Tea would run for it (null when none).
    fun send(msg: Any): Cmd? = model.update(msg).second

    // Sends key presses by name, e.g. press("j", "j", "k"); command results are not run.
    fun press(vararg keys: String) {
        for (k in keys) model.update(key(k))
    }

    // The current frame as plain text: escape sequences are stripped, so a frame does not depend on the colour profile.
    fun frame(): String = strip(model.view().content)
}

// A key press as the terminal reader delivers it: key("j"), key("enter"), key("tab"), key("shift+tab"), key("ctrl+c").
// Named keys carry their Bubble Tea code (keystroke() reads the code of a non-printable key); a single character keeps its text.
fun key(name: String): KeyPressMsg {
    val k = KeyPressMsg()
    when (name) {
        "enter" -> { k.code = KeyEnter }
        "tab" -> { k.code = KeyTab }
        "shift+tab" -> {
            k.code = KeyTab
            k.mod = ModShift
        }
        "esc" -> { k.code = KeyEsc }
        "backspace" -> { k.code = KeyBackspace }
        "space" -> {
            k.code = ' '
            k.text = " "
        }
        "up" -> { k.code = KeyUp }
        "down" -> { k.code = KeyDown }
        "pgup" -> { k.code = KeyPgUp }
        "pgdown" -> { k.code = KeyPgDown }
        "ctrl+c" -> {
            k.code = 'c'
            k.mod = ModCtrl
        }
        else -> {
            k.code = name[0]
            k.text = name
        }
    }
    return k
}

// A typed capital (or shifted symbol) as a terminal delivers it: code = the base key, mod = shift, text = the character. keystroke() names it "shift+t".
fun shiftKey(ch: String): KeyPressMsg {
    val k = KeyPressMsg()
    k.code = ch.lowercase()[0]
    k.mod = ModShift
    k.text = ch
    return k
}
