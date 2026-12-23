package genki.tui

// A one-line text input for forms (Login, StartRun). Immutable: press returns the next field, like the other screen states of genki.tui.
// Only the editing of a line is here: the cursor is always at the end. mask draws one bullet per rune (passwords).
// Not the Bubbles textinput: that is a stateful tea.Model that needs the Update/View plumbing for a blinking cursor and
// word jumps, which these forms do not use. A key name is the Headless/keystroke() name: "a", "space", "backspace", ...
data class TextField(val value: String = "", val mask: Boolean = false) {
    fun press(k: String): TextField {
        if (k == "backspace") return TextField(dropLastRune(value), mask)
        if (k == "space") return TextField(value + " ", mask)
        if (k.runeCount() == 1) return TextField(value + k, mask)
        return this
    }

    // A bracketed paste (spec 09 Paste): the text is one insert at the end, as the keys of a typed text would be, not a key press.
    fun paste(t: String): TextField = TextField(value + t, mask)

    // The text as drawn; the focused field ends with the cursor block.
    fun shown(focused: Boolean): String {
        var out = ""
        if (mask) {
            for (c in value) out += "•"
        } else {
            out = value
        }
        return if (focused) out + "▌" else out
    }
}
