package genki.tui

import go.github.com.charmbracelet.x.ansi.stringWidth
import go.github.com.charmbracelet.x.ansi.truncate

// Panels: bordered boxes of an exact size, joined side by side and stacked into a grid (spec 09, "Panels and theme", P8).
// Drawn here, not with Lip Gloss layout: every line of a panel has exactly its width (display width, ANSI aware), so a frame
// never has more lines than rows or a line wider than the terminal. Under NO_COLOR the borders are drawn and nothing is coloured.

// The display width of s: escape sequences take no room, wide runes take two columns.
fun dispWidth(s: String): Int = stringWidth(s)

// SGR reset, written after a cut styled line so its colour does not run into the border.
const val SGR_RESET = "\u001b[m"

// s cut to w columns (ending in … when cut) and padded with spaces to exactly w.
fun fitLine(s: String, w: Int): String {
    if (w <= 0) return ""
    var out = s
    var dw = dispWidth(s)
    if (dw > w) {
        out = truncate(s, w, "…")
        if (out.contains("\u001b")) out += SGR_RESET
        dw = dispWidth(out)
    }
    return if (dw < w) out + spaces(w - dw) else out
}

// n copies of the string c.
fun repeatStr(c: String, n: Int): String {
    val sb = StringBuilder()
    for (i in 0 until n) sb.append(c)
    return sb.toString()
}

private fun borderStyle(focused: Boolean) = style { fg(if (focused) Palette.iris else Palette.border) }

// The first visible index of a window of `rows` rows over `total` lines that keeps `sel` inside it, starting from `top`.
fun scrollTop(top: Int, sel: Int, rows: Int, total: Int): Int {
    if (rows <= 0 || total <= rows) return 0
    var t = top
    if (sel < t) t = sel
    if (sel >= t + rows) t = sel - rows + 1
    if (t > total - rows) t = total - rows
    if (t < 0) t = 0
    return t
}

// The rows of the scrollbar thumb: a window of `rows` rows from `first` over `total` lines. Empty when everything fits.
fun thumbRows(rows: Int, first: Int, total: Int): Pair<Int, Int> {
    if (total <= rows || rows <= 0) return Pair(-1, -1)
    var size = rows * rows / total
    if (size < 1) size = 1
    val room = rows - size
    val maxFirst = total - rows
    var f = first
    if (f > maxFirst) f = maxFirst
    if (f < 0) f = 0
    val pos = if (maxFirst == 0) 0 else (room * f + maxFirst / 2) / maxFirst
    return Pair(pos, pos + size - 1)
}

// A panel of exactly w columns and h lines (h >= 2): a rounded border with the title in the top edge, the body lines cut and
// padded to the inner width, empty rows below them. When scrollTotal is more than the inner rows the right edge carries a
// scrollbar (the thumb from scrollFirst) and the bottom edge `first-last/total` (or footer when it is given).
// The body must already be the visible window: the caller picks the lines, the panel only clips them.
fun panel(
    title: String,
    body: List<String>,
    w: Int,
    h: Int,
    focused: Boolean = false,
    scrollFirst: Int = 0,
    scrollTotal: Int = 0,
    footer: String = "",
): List<String> {
    val width = if (w < 6) 6 else w
    val rows = if (h < 2) 0 else h - 2
    val inner = width - 4
    val bs = borderStyle(focused)
    val out = mutableListOf<String>()
    // top edge: ╭─ title ───╮
    val t = if (title == "") "" else fitTitle(title, width - 6)
    val titleText = if (t == "") "" else " " + text(t, style { fg(if (focused) Palette.iris else Palette.title); bold() }) + " "
    val topFill = width - 3 - dispWidth(titleText)
    out.add(text("╭─", bs) + titleText + text(repeatStr("─", if (topFill < 0) 0 else topFill) + "╮", bs))
    val (thumbA, thumbB) = thumbRows(rows, scrollFirst, scrollTotal)
    for (r in 0 until rows) {
        val line = if (r < body.size) body[r] else ""
        val right = if (r >= thumbA && r <= thumbB) text("┃", style { fg(Palette.iris) }) else text("│", bs)
        out.add(text("│", bs) + " " + fitLine(line, inner) + " " + right)
    }
    // bottom edge: ╰─── footer ─╯
    var foot = footer
    if (foot == "" && scrollTotal > rows && rows > 0) {
        val last = if (scrollFirst + rows > scrollTotal) scrollTotal else scrollFirst + rows
        foot = (scrollFirst + 1).toString() + "-" + last.toString() + "/" + scrollTotal.toString()
    }
    val footText = if (foot == "") "" else " " + fitTitle(foot, width - 6) + " "
    val botFill = width - 3 - dispWidth(footText)
    if (h >= 2) out.add(text("╰" + repeatStr("─", if (botFill < 0) 0 else botFill), bs) + text(footText, style { fg(Palette.subtle) }) + text("─╯", bs))
    if (h == 1) return listOf(out[0])
    return out
}

// A title or footer cut to w columns (plain text: it is styled by the panel).
fun fitTitle(s: String, w: Int): String {
    if (w <= 0) return ""
    return if (dispWidth(s) <= w) s else truncate(s, w, "…")
}

// Blocks of lines side by side: line i of the result is line i of each block, in order. Every block must have the same number of
// lines and lines of one width (panel() gives both); a shorter block is padded with empty lines of its first line's width.
fun hjoin(blocks: List<List<String>>): List<String> {
    var n = 0
    for (b in blocks) if (b.size > n) n = b.size
    val out = mutableListOf<String>()
    for (i in 0 until n) {
        val sb = StringBuilder()
        for (b in blocks) {
            if (i < b.size) {
                sb.append(b[i])
            } else if (b.isNotEmpty()) {
                sb.append(spaces(dispWidth(b[0])))
            }
        }
        out.add(sb.toString())
    }
    return out
}

// Splits total into parts by weight; each part gets at least min (when there is room), the rest goes to the parts by weight.
fun splitSizes(total: Int, weights: List<Int>, min: Int): List<Int> {
    val n = weights.size
    if (n == 0) return listOf()
    var sum = 0
    for (x in weights) sum += x
    val out = mutableListOf<Int>()
    var used = 0
    for (i in 0 until n) {
        var v = if (sum == 0) total / n else total * weights[i] / sum
        if (v < min) v = min
        out.add(v)
        used += v
    }
    // Rounding: give or take the difference on the largest part.
    var big = 0
    for (i in 0 until n) if (out[i] > out[big]) big = i
    out[big] = out[big] + (total - used)
    if (out[big] < 0) out[big] = 0
    return out
}

// A bar of w columns for fraction f (0..1+): ━ done in iris (gold when over 1), ─ left in highlightMed. Plain under NO_COLOR.
fun progressBar(f: Double, w: Int): String {
    if (w <= 0) return ""
    val over = f > 1.0
    val clamped = if (f < 0.0) 0.0 else if (f > 1.0) 1.0 else f
    var done = (clamped * w.toDouble() + 0.5).toInt()
    if (done > w) done = w
    return text(repeatStr("━", done), style { fg(if (over) Palette.gold else Palette.iris) }) +
        text(repeatStr("─", w - done), style { fg(Palette.highlightMed) })
}

// "63%" of an elapsed time over an expected one; "+0:12 over avg" when it ran longer.
fun progressLabel(elapsedMs: Long, avgMs: Long): String {
    if (avgMs <= 0L) return ""
    if (elapsedMs > avgMs) return "+" + fmtDur(elapsedMs - avgMs) + " over avg"
    return (elapsedMs * 100L / avgMs).toString() + "%"
}

// The bar and its label in exactly w columns ("━━━━──── 63% avg 2:10"); "" when there is no average or no room.
fun progressWithLabel(elapsedMs: Long, avgMs: Long, w: Int): String {
    if (avgMs <= 0L || w < 12) return ""
    val label = " " + progressLabel(elapsedMs, avgMs) + " avg " + fmtDur(avgMs)
    val barW = w - dispWidth(label)
    if (barW < 6) return ""
    val f = elapsedMs.toDouble() / avgMs.toDouble()
    return progressBar(f, barW) + text(label, style { fg(Palette.subtle) })
}

// The colour of a status icon of the tables (✓ ✗ ● ⏸ ○ ⊘ ◐), or null for any other text.
fun iconColor(icon: String) = when (icon) {
    "✓" -> Palette.success
    "✗" -> Palette.error
    "●", "◐", "◓", "◑", "◒" -> Palette.accent
    "⏸" -> Palette.warning
    "○", "⤼" -> Palette.muted
    "⊘" -> Palette.subtle
    else -> null
}

// A plain line with each status icon in its colour (the cells of the tables). Plain under NO_COLOR.
fun colorIcons(line: String): String {
    if (Theme.noColor()) return line
    val sb = StringBuilder()
    for (c in line) {
        val ch = c.toString()
        val col = iconColor(ch)
        if (col == null) sb.append(ch) else sb.append(text(ch, style { fg(col) }))
    }
    return sb.toString()
}

// The selected row of a list inside a panel: the overlay background over the whole inner width, iris and bold. Under NO_COLOR
// the line as it is (the caller's ▸ marker shows the selection).
fun selectedRow(line: String, w: Int): String {
    val plain = fitLine(line, w)
    if (Theme.noColor()) return plain
    return text(plain, style { fg(Palette.iris); bg(Palette.overlay); bold() })
}

// A table as panel lines: the header (subtle) and the rows, columns padded to their widest cell, the selected row highlighted.
// Only rows [top, top + rows) are returned (the panel window); the header is always first.
fun tableLines(headers: List<String>, rows: List<List<String>>, selected: Int, w: Int, top: Int, visible: Int): List<String> {
    val widths = mutableListOf<Int>()
    for (h in headers) widths.add(dispWidth(h))
    for (r in rows) {
        for (i in 0 until headers.size) {
            val cw = if (i < r.size) dispWidth(r[i]) else 0
            if (cw > widths[i]) widths[i] = cw
        }
    }
    val out = mutableListOf<String>()
    out.add(text(fitLine("  " + tableRowW(headers, widths), w), style { fg(Palette.subtle); bold() }))
    if (rows.isEmpty()) out.add(text("  (none)", style { fg(Palette.muted) }))
    var i = top
    while (i < rows.size && i < top + visible) {
        // fitLine, not cutTo: a cell may be styled (the history strip, a progress bar), cutTo would count its escape sequences
        val line = fitLine((if (i == selected) "▸ " else "  ") + tableRowW(rows[i], widths), w)
        out.add(if (i == selected) selectedRow(line, w) else colorIcons(line))
        i++
    }
    return out
}

private fun tableRowW(cells: List<String>, widths: List<Int>): String {
    val sb = StringBuilder()
    for (i in 0 until widths.size) {
        val c = if (i < cells.size) cells[i] else ""
        sb.append(c)
        if (i < widths.size - 1) sb.append(spaces(widths[i] - dispWidth(c) + 2))
    }
    return sb.toString()
}

// The menu bar of the screens (spec 09 Menu): " 1 Dashboard   2 Repos   3 Secrets", the open item highlighted.
fun menuBar(items: List<String>, active: Int, w: Int): String {
    val sb = StringBuilder()
    for (i in 0 until items.size) {
        val label = " " + (i + 1).toString() + " " + items[i] + " "
        if (i == active) {
            sb.append(if (Theme.noColor()) "[" + label.trim() + "]" else text(label, style { fg(Palette.base); bg(Palette.iris); bold() }))
        } else {
            sb.append(text(label, style { fg(Palette.subtle) }))
        }
        sb.append(" ")
    }
    return fitLine(sb.toString(), w)
}

// A top bar: left text, right text right-aligned in w columns (the right side is dropped when it does not fit).
fun topBar(left: String, right: String, w: Int): String {
    val lw = dispWidth(left)
    val rw = dispWidth(right)
    if (right == "" || lw + 1 + rw > w) return fitLine(left, w)
    return left + spaces(w - lw - rw) + right
}
