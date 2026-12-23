package genki.tui

import go.charm.land.lipgloss.v2.Left
import go.charm.land.lipgloss.v2.Style
import go.charm.land.lipgloss.v2.Top
import go.charm.land.lipgloss.v2.color
import go.charm.land.lipgloss.v2.joinHorizontal
import go.charm.land.lipgloss.v2.joinVertical
import go.charm.land.lipgloss.v2.newStyle
import go.charm.land.lipgloss.v2.roundedBorder
import go.image.color.Color

// View builders over Lip Gloss v2. Spec: docs/spec/09-tui.md (DSL layering: view builders; Pipeline graph rendering: icons).

// Rose Pine main (https://rosepinetheme.com/palette), spec 09 "Panels and theme". The first block is the palette, the second the roles the screens use.
object Palette {
    val base: Color = color("#191724")
    val surface: Color = color("#1f1d2e")
    val overlay: Color = color("#26233a")
    val muted: Color = color("#6e6a86")
    val subtle: Color = color("#908caa")
    val text: Color = color("#e0def4")
    val love: Color = color("#eb6f92")
    val gold: Color = color("#f6c177")
    val rose: Color = color("#ebbcba")
    val pine: Color = color("#31748f")
    val foam: Color = color("#9ccfd8")
    val iris: Color = color("#c4a7e7")
    val highlightLow: Color = color("#21202e")
    val highlightMed: Color = color("#403d52")
    val highlightHigh: Color = color("#524f67")

    val accent: Color = iris
    val info: Color = pine
    val success: Color = foam
    val warning: Color = gold
    val error: Color = love
    val title: Color = rose
    val border: Color = highlightHigh
}

// Collects the Lip Gloss calls of a `style { }` block so it reads as a list of properties.
class StyleScope(var s: Style) {
    fun fg(c: Color) { s = s.foreground(c) }
    fun bold() { s = s.bold(true) }
    fun italic() { s = s.italic(true) }
    fun bg(c: Color) { s = s.background(c) }
}

inline fun style(block: StyleScope.() -> Unit): Style {
    val sc = StyleScope(newStyle())
    sc.block()
    return sc.s
}

// Styled text, or the plain string under NO_COLOR (Lip Gloss is not called, so no escape sequence is written).
fun text(s: String, st: Style?): String {
    if (st == null || Theme.noColor()) return s
    return st.render(s)
}

// Stacks the parts top to bottom, left aligned.
fun column(vararg parts: String): String = joinVertical(Left, *parts)

// Puts the parts side by side, top aligned.
fun row(vararg parts: String): String = joinHorizontal(Top, *parts)

// A rounded box with title as its first line. Under NO_COLOR only the border characters are drawn.
fun box(title: String, body: String): String {
    val st = if (Theme.noColor()) newStyle().border(roundedBorder()) else newStyle().border(roundedBorder()).padding(0, 1)
    return st.render(title + "\n" + body)
}

// The key hints line of a screen, e.g. keyHints("tab stage", "q back").
fun keyHints(vararg hints: String): String = text(hints.joinToString("  "), style { fg(Palette.muted) })

// The hints packed into lines of at most width runes (spec 09: works at 80x24): a hint is never split, a line break goes between two hints.
fun fitHints(width: Int, hints: List<String>): String {
    val lines = mutableListOf<String>()
    var cur = ""
    for (h in hints) {
        if (cur == "") {
            cur = h
        } else if (cur.runeCount() + 2 + h.runeCount() <= width) {
            cur += "  " + h
        } else {
            lines.add(cur)
            cur = h
        }
    }
    if (cur != "") lines.add(cur)
    return lines.joinToString("\n") { l -> text(l, style { fg(Palette.muted) }) }
}

fun keyHintsAt(width: Int, vararg hints: String): String = fitHints(width, hints.toList())

// A message of any length as lines of at most width runes, in colour st (hard wrap at the width: the text stays whole).
fun wrapText(t: String, width: Int, st: Style?): String {
    val w = if (width < 10) 10 else width
    val lines = mutableListOf<String>()
    for (part in t.split("\n")) lines.addAll(wrapRunes(part, w))
    return lines.joinToString("\n") { l -> text(l, st) }
}

// Stage status of the pipeline graph. Spec: docs/spec/09-tui.md, "Pipeline graph rendering".
enum class Status { PENDING, RUNNING, WAITING_INPUT, SUCCEEDED, FAILED, SKIPPED, CANCELLED }

fun statusIcon(status: Status): String = when (status) {
    Status.PENDING -> "○"
    Status.RUNNING -> "●"
    Status.WAITING_INPUT -> "⏸"
    Status.SUCCEEDED -> Theme.OK
    Status.FAILED -> Theme.FAIL
    Status.SKIPPED -> "⤼"
    Status.CANCELLED -> "⊘"
}

fun statusLabel(status: Status): String = when (status) {
    Status.PENDING -> "Pending"
    Status.RUNNING -> "Running"
    Status.WAITING_INPUT -> "WaitingInput"
    Status.SUCCEEDED -> "Succeeded"
    Status.FAILED -> "Failed"
    Status.SKIPPED -> "Skipped"
    Status.CANCELLED -> "Cancelled"
}

private fun statusStyle(status: Status): Style = when (status) {
    Status.PENDING -> style { fg(Palette.muted) }
    Status.RUNNING -> style { fg(Palette.accent); bold() }
    Status.WAITING_INPUT -> style { fg(Palette.warning) }
    Status.SUCCEEDED -> style { fg(Palette.success); bold() }
    Status.FAILED -> style { fg(Palette.error); bold() }
    Status.SKIPPED -> style { fg(Palette.muted); italic() }
    Status.CANCELLED -> style { fg(Palette.subtle) }
}

// An icon drawn in the colour of a status (plain under NO_COLOR). The RunView passes its own icon (the spinner frame).
fun styledIcon(icon: String, status: Status): String = text(icon, statusStyle(status))

// "○ Pending", "⏸ WaitingInput", ... : the icon and the label of a status, styled (plain under NO_COLOR).
fun badge(status: Status): String = text(statusIcon(status) + " " + statusLabel(status), statusStyle(status))

// A table with a header line and a marker on the selected row, as plain lines: the columns are padded to their widest cell (runes), and a
// line is cut at maxWidth. The selected row is bold. Empty rows: the header and "(none)". Used by the Repos and Runs screens (spec 09).
fun table(headers: List<String>, rows: List<List<String>>, selected: Int, maxWidth: Int): String {
    val widths = mutableListOf<Int>()
    for (h in headers) widths.add(h.runeCount())
    for (r in rows) {
        for (i in 0 until headers.size) {
            val w = if (i < r.size) r[i].runeCount() else 0
            if (w > widths[i]) widths[i] = w
        }
    }
    val lines = mutableListOf<String>()
    lines.add(text(cutTo("  " + tableRow(headers, widths), maxWidth), style { fg(Palette.subtle) }))
    if (rows.isEmpty()) lines.add(text("  (none)", style { fg(Palette.muted) }))
    for (i in 0 until rows.size) {
        val line = cutTo((if (i == selected) "▸ " else "  ") + tableRow(rows[i], widths), maxWidth)
        lines.add(if (i == selected) text(line, style { fg(Palette.accent); bold() }) else line)
    }
    return lines.joinToString("\n")
}

// s cut to width runes; a cut line ends in an ellipsis so it reads as cut.
fun cutTo(s: String, width: Int): String {
    if (s.runeCount() <= width) return s
    return firstRunes(s, width - 1) + "…"
}

private fun tableRow(cells: List<String>, widths: List<Int>): String {
    var out = ""
    for (i in 0 until widths.size) {
        val c = if (i < cells.size) cells[i] else ""
        out += c
        if (i < widths.size - 1) {
            var pad = widths[i] - c.runeCount() + 2
            while (pad > 0) {
                out += " "
                pad--
            }
        }
    }
    return out
}
