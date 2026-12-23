package genki.tui

import genki.protocol.StageNode

// The pipeline graph of the RunView. Spec: docs/spec/09-tui.md, "Pipeline graph rendering".
// Layout: columns = sequence depth, rows = parallel branches. Connectors (─ ┬ └ ┘ │) join the cards.
// Below GRAPH_MIN_WIDTH columns the graph is a vertical list.

const val GRAPH_MIN_WIDTH = 100

// Frames of the spinner of a running stage (driven by the clock, 250 ms per frame).
val SPINNER_FRAMES = listOf("◐", "◓", "◑", "◒")

// A stage on the grid. col and row are 0-based.
data class GraphCell(val name: String, val col: Int, val row: Int)

// A connector from the card at (gapCol, fromRow) to the card at (gapCol + 1, toRow).
data class GraphLink(val gapCol: Int, val fromRow: Int, val toRow: Int)

// A laid-out (sub)graph: its cells and links relative to its own top left corner, and its size in columns and rows.
data class Grid(val cells: List<GraphCell>, val cols: Int, val rows: Int, val links: List<GraphLink> = listOf())

// Rows of the cells in one column, sorted.
fun colRows(g: Grid, col: Int): List<Int> {
    val out = mutableListOf<Int>()
    for (c in g.cells) {
        if (c.col == col && !out.contains(c.row)) out.add(c.row)
    }
    return out.sorted()
}

// Links between the exits of one child and the entries of the next: a fork (one exit, many entries) and a join
// (many exits, one entry) connect every row; two equal-sized sides are paired row by row.
fun pairLinks(from: List<Int>, to: List<Int>, gapCol: Int): List<GraphLink> {
    val out = mutableListOf<GraphLink>()
    if (from.size == 1) {
        for (t in to) out.add(GraphLink(gapCol, from[0], t))
    } else if (to.size == 1) {
        for (f in from) out.add(GraphLink(gapCol, f, to[0]))
    } else {
        val k = if (from.size < to.size) from.size else to.size
        for (i in 0 until k) out.add(GraphLink(gapCol, from[i], to[i]))
    }
    return out
}

// Lays out one node. A sequence puts its children side by side and links each child to the next;
// a parallel node stacks its children, each branch on its own rows.
fun layoutNode(n: StageNode): Grid {
    if (n.children.isEmpty()) {
        if (isContainer(n.name) || n.name == "") return Grid(listOf(), 0, 0)
        return Grid(listOf(GraphCell(n.name, 0, 0)), 1, 1)
    }
    val cells = mutableListOf<GraphCell>()
    val links = mutableListOf<GraphLink>()
    var cols = 0
    var rows = 0
    var exits = listOf<Int>()
    for (c in n.children) {
        val g = layoutNode(c)
        if (g.cols == 0) continue
        if (n.parallel) {
            for (cell in g.cells) cells.add(GraphCell(cell.name, cell.col, cell.row + rows))
            for (l in g.links) links.add(GraphLink(l.gapCol, l.fromRow + rows, l.toRow + rows))
            rows += g.rows
            if (g.cols > cols) cols = g.cols
        } else {
            for (cell in g.cells) cells.add(GraphCell(cell.name, cell.col + cols, cell.row))
            for (l in g.links) links.add(GraphLink(l.gapCol + cols, l.fromRow, l.toRow))
            links.addAll(pairLinks(exits, colRows(g, 0), cols - 1))
            exits = colRows(g, g.cols - 1)
            cols += g.cols
            if (g.rows > rows) rows = g.rows
        }
    }
    return Grid(cells, cols, rows, links)
}

// The grid of the whole run: the graph, then each stage only the events named, as one more column (no links).
fun layoutRun(s: RunViewState): Grid {
    val g = layoutNode(s.graph)
    val names = leafNames(s.graph)
    val cells = mutableListOf<GraphCell>()
    cells.addAll(g.cells)
    var cols = g.cols
    var rows = g.rows
    for (st in s.stages) {
        if (!names.contains(st.name)) {
            cells.add(GraphCell(st.name, cols, 0))
            cols++
            if (rows < 1) rows = 1
        }
    }
    return Grid(cells, cols, rows, g.links)
}

// Lines the graph takes: one per stage in the vertical list, one per grid row otherwise.
fun graphLines(s: RunViewState): Int {
    if (s.stages.isEmpty()) return 1
    if (s.width < GRAPH_MIN_WIDTH) return s.stages.size
    return layoutRun(s).rows
}

// Durations are m:ss as in the spec layout (0:21, 1:23).
fun fmtDur(ms: Long): String {
    val sec = if (ms < 0L) 0L else ms / 1000L
    val m = sec / 60L
    val r = sec % 60L
    return m.toString() + ":" + (if (r < 10L) "0" else "") + r.toString()
}

// The icon of a stage: a spinner frame while it runs, the status icon otherwise.
fun stageIcon(st: StageView, clockMs: Long): String {
    if (st.status == Status.RUNNING) return SPINNER_FRAMES[((clockMs / 250L) % 4L).toInt()]
    return statusIcon(st.status)
}

// The duration on a stage card: the running time while it runs, the reported one once it ends, none before it starts.
fun stageDuration(st: StageView, clockMs: Long): String = when (st.status) {
    Status.PENDING -> ""
    Status.RUNNING -> fmtDur(clockMs - st.startedMs)
    else -> fmtDur(st.durationMs)
}

// A stage card, "✓ test 0:21". Plain when styled is false (its width is measured on the plain text).
// focused: the stage the log panel shows; its name is highlighted (overlay background, bold, P8). Same width either way.
fun cardText(st: StageView, clockMs: Long, styled: Boolean, focused: Boolean = false): String {
    val icon = stageIcon(st, clockMs)
    val shownIcon = if (styled) styledIcon(icon, st.status) else icon
    val dur = stageDuration(st, clockMs)
    val shownDur = if (dur == "") "" else " " + (if (styled) text(dur, style { fg(Palette.subtle) }) else dur)
    val name = if (styled && focused) text(st.name, style { fg(Palette.iris); bg(Palette.overlay); bold() }) else st.name
    return shownIcon + " " + name + shownDur
}

fun spaces(n: Int): String {
    var out = ""
    for (i in 0 until n) out += " "
    return out
}

fun cellAt(g: Grid, col: Int, row: Int): GraphCell? {
    for (c in g.cells) {
        if (c.col == col && c.row == row) return c
    }
    return null
}

fun stageForCell(s: RunViewState, cell: GraphCell): StageView = stageNamed(s, cell.name) ?: StageView(cell.name)

// The junction glyph of one row of a gap: l / r = a horizontal line to the left / right, u / d = the vertical line goes up / down.
fun junction(l: Boolean, r: Boolean, u: Boolean, d: Boolean): String {
    if (u && d) {
        if (l && r) return "┼"
        if (l) return "┤"
        if (r) return "├"
        return "│"
    }
    if (u) {
        if (l && r) return "┴"
        if (l) return "┘"
        if (r) return "└"
        return "│"
    }
    if (d) {
        if (l && r) return "┬"
        if (l) return "┐"
        if (r) return "┌"
        return "│"
    }
    if (l || r) return "─"
    return " "
}

// The 3-character gap between two columns, one per grid row, drawn from the links that cross it.
// The vertical line spans the rows from the highest to the lowest linked row. Each row gets a junction glyph.
fun gapTexts(links: List<GraphLink>, rows: Int): List<String> {
    var lo = rows
    var hi = -1
    for (l in links) {
        val a = if (l.fromRow < l.toRow) l.fromRow else l.toRow
        val b = if (l.fromRow < l.toRow) l.toRow else l.fromRow
        if (a < lo) lo = a
        if (b > hi) hi = b
    }
    val out = mutableListOf<String>()
    for (r in 0 until rows) {
        var left = false
        var right = false
        for (l in links) {
            if (l.fromRow == r) left = true
            if (l.toRow == r) right = true
        }
        val inSpan = hi >= 0 && r >= lo && r <= hi
        val up = inSpan && r > lo
        val down = inSpan && r < hi
        val j = junction(left, right, up, down)
        if (j == " ") {
            out.add("   ")
        } else {
            out.add((if (left) "─" else " ") + j + (if (right) "─" else " "))
        }
    }
    return out
}

// The grid as lines of cards, with the connectors between them (fork ┬ └, join ┘ ┐, straight ─).
fun renderGrid(s: RunViewState, g: Grid): List<String> = drawGrid(s, g).lines

// A drawn graph: its lines, their plain width, and where the focused card is (row, first and end column) for the panel's scrolling.
data class DrawnGraph(val lines: List<String>, val width: Int, val focusRow: Int, val focusX: Int, val focusEnd: Int)

fun drawGrid(s: RunViewState, g: Grid): DrawnGraph {
    val colW = mutableListOf<Int>()
    for (c in 0 until g.cols) colW.add(0)
    for (cell in g.cells) {
        val w = cardText(stageForCell(s, cell), s.clockMs, false).runeCount()
        if (w > colW[cell.col]) colW[cell.col] = w
    }
    val gaps = mutableListOf<List<String>>()
    for (c in 0 until g.cols - 1) {
        val at = mutableListOf<GraphLink>()
        for (l in g.links) {
            if (l.gapCol == c) at.add(l)
        }
        gaps.add(gapTexts(at, g.rows))
    }
    val lines = mutableListOf<String>()
    var focusRow = 0
    var focusX = 0
    var focusEnd = 0
    var total = 0
    for (r in 0 until g.rows) {
        var line = ""
        var x = 0
        for (c in 0 until g.cols) {
            val here = cellAt(g, c, r)
            if (here == null) {
                line += spaces(colW[c])
            } else {
                val st = stageForCell(s, here)
                val plainW = cardText(st, s.clockMs, false).runeCount()
                val focused = st.name == s.focus
                if (focused) {
                    focusRow = r
                    focusX = x
                    focusEnd = x + plainW
                }
                line += cardText(st, s.clockMs, true, focused) + spaces(colW[c] - plainW)
            }
            x += colW[c]
            if (c < g.cols - 1) {
                line += " " + gaps[c][r] + " "
                x += 5
            }
        }
        if (x > total) total = x
        lines.add(line)
    }
    return DrawnGraph(lines, total, focusRow, focusX, focusEnd)
}

// The vertical list used below GRAPH_MIN_WIDTH: one card per line, in graph order.
fun renderList(s: RunViewState): List<String> {
    val lines = mutableListOf<String>()
    for (st in s.stages) lines.add((if (st.name == s.focus) "▸ " else "  ") + cardText(st, s.clockMs, true, st.name == s.focus))
    return lines
}

// The index of the focused stage in graph order (0 when the all-stages view or no stage is focused).
fun focusIndex(s: RunViewState): Int {
    for (i in 0 until s.stages.size) if (s.stages[i].name == s.focus) return i
    return 0
}

// The pipeline graph, as the RunView draws it.
fun renderGraph(s: RunViewState): String {
    if (s.stages.isEmpty()) return text("waiting for the pipeline graph", style { fg(Palette.muted) })
    val lines = if (s.width < GRAPH_MIN_WIDTH) renderList(s) else renderGrid(s, layoutRun(s))
    return lines.joinToString("\n")
}
