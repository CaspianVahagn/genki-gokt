package genki.tui

import genki.protocol.Message
import go.charm.land.bubbletea.v2.Cmd
import go.charm.land.bubbletea.v2.WindowSizeMsg
import go.time.Millisecond
import go.time.now
import go.github.com.charmbracelet.x.ansi.cut

// The RunView screen (spec 09, "RunView layout") as a tuiApp. State and reducer: RunViewState.kt. Keys: RunViewKeys.kt.
// Graph: Graph.kt. Plain output: PlainPrinter.kt. This file is the wiring and the frame.

// Builds the run view. onCancel runs on c and ctrl+c; the caller cancels the run. onAnswer(requestId, approve) runs on y / n while an input prompt is open. Messages come in as protocol Messages.
// pump (optional) is the message source of a live run (eventBatchCmd): it is started with the clock, and started again after each
// MessageBatch while the run is going, so one pump command is in flight at a time. A run that has no pump is driven by the caller's messages.
fun runView(initial: RunViewState, onCancel: () -> Unit, pump: (() -> Cmd?)? = null, onAnswer: (Long, Boolean) -> Unit = { _, _ -> }): TuiModel {
    return tuiApp(initial) {
        start { s -> if (pump == null) clockCmd(s) else batch(clockCmd(s), pump()) }
        onKey { s, k -> handleKey(s, k, onCancel, onAnswer) }
        on<WindowSizeMsg> { s, m -> Pair(withSize(s, m.width, m.height), none()) }
        on<ClockTick> { s, m -> Pair(withClock(s, m.nowMs), clockCmd(s)) }
        on<Message> { s, m -> Pair(reduce(s, m), none()) }
        // One frame's messages (one MessageBatch per pump call); the logs of a run are copied once per stage.
        on<MessageBatch> { s, m ->
            val next = reduceAll(s, m.messages)
            Pair(next, if (pump == null || next.runStatus != "") none() else pump())
        }
        render { s -> renderRunView(s) }
    }
}

// The pump of a live run (P2-03): waits for the next protocol message, then takes whatever else is already queued, without
// blocking, and returns the lot as one MessageBatch. Runs in Bubble Tea's goroutine (cmd guards the exceptions).
fun eventBatchCmd(events: Chan<Message>): Cmd? = cmd { receiveBatch(events) }

// Waits for the next message of events, then takes whatever else is already queued, without blocking: one frame's batch.
fun receiveBatch(events: Chan<Message>): MessageBatch {
    val batch = mutableListOf<Message>()
    batch.add(events.receive())
    var more = true
    while (more) {
        select {
            onReceive(events) { m -> batch.add(m) }
            default { more = false }
        }
    }
    return MessageBatch(batch.toList())
}

// Re-arms the clock while the run is going: one ClockTick every 250 ms (spinner and durations).
fun clockCmd(s: RunViewState): Cmd? {
    if (s.runStatus != "") return none()
    return after(Millisecond * 250) { ClockTick(now().unixMilli()) }
}

// The stages panel is drawn from this width on, left of the logs (spec 09 RunView layout, P8).
const val STAGES_PANEL_MIN_WIDTH = 120
const val STAGES_PANEL_WIDTH = 28

// Rows of the RunView frame (spec 09 RunView layout): graphRows and logRows are the inner rows of the pipeline and log panels.
data class RunViewLayout(val graphRows: Int, val logRows: Int, val stagesPanel: Boolean, val hintLines: Int)

// Rows the graph needs: one per stage in the vertical list, one per grid row otherwise, 1 for the waiting line.
fun graphContentRows(s: RunViewState): Int = graphLines(s)

// The one place the frame's rows are counted: the render and the scroll keys use it. The log panel takes what is left (at least 3);
// a short terminal takes rows from the graph first.
fun runLayout(s: RunViewState): RunViewLayout {
    val hints = fitHints(s.width, runViewHintList(s)).split("\n").size
    var maxG = (s.height - 9) / 2
    if (maxG < 3) maxG = 3
    var g = graphContentRows(s)
    if (g > maxG) g = maxG
    if (g < 1) g = 1
    val fixed = 1 + 2 + 2 + replayHeight(s) + (if (s.inputs.isEmpty()) 0 else 1) + 1 + hints
    var logs = s.height - fixed - g
    if (logs < 3 && g > 1) {
        g -= 3 - logs
        if (g < 1) g = 1
        logs = s.height - fixed - g
    }
    if (logs < 3) logs = 3
    return RunViewLayout(g, logs, s.width >= STAGES_PANEL_MIN_WIDTH, hints)
}

// One frame (spec 09 RunView layout): top bar, pipeline panel, [stages panel |] log panel, replay, prompt bar, status row, key hints.
fun renderRunView(s: RunViewState): String {
    val l = runLayout(s)
    val parts = mutableListOf<String>()
    parts.add(runTopBar(s))
    parts.addAll(pipelinePanel(s, l.graphRows))
    val logW = if (l.stagesPanel) s.width - STAGES_PANEL_WIDTH else s.width
    val logs = logPanel(s, logW, l.logRows)
    if (l.stagesPanel) parts.addAll(hjoin(listOf(stagesPanel(s, STAGES_PANEL_WIDTH, l.logRows + 2), logs))) else parts.addAll(logs)
    if (s.showReplay && s.runStatus != "") parts.addAll(replayLines(s))
    if (s.inputs.isNotEmpty()) parts.add(promptBar(s))
    parts.add(fitLine(s.statusLine, s.width).trimEnd())
    parts.add(runViewHints(s))
    return parts.joinToString("\n")
}

// The header line with the run's progress bar right-aligned (spec 09 Panels: the average of the repo's last succeeded runs; none without one).
fun runTopBar(s: RunViewState): String {
    val left = headerLine(s)
    var room = s.width - dispWidth(left) - 3
    if (room > 50) room = 50
    var right = ""
    if (s.avgMs > 0L) {
        val over = s.runStatus != "" || isFinalApiStatus(s.liveStatus)
        right = if (over) text("avg " + fmtDur(s.avgMs), style { fg(Palette.muted) }) else progressWithLabel(elapsedMs(s), s.avgMs, room)
    }
    return topBar(left, right, s.width)
}

// The pipeline panel: the graph (the list below GRAPH_MIN_WIDTH) scrolled so that the focused stage is inside it.
fun pipelinePanel(s: RunViewState, rows: Int): List<String> {
    val w = s.width
    val inner = w - 4
    val h = rows + 2
    if (s.stages.isEmpty()) return panel("Pipeline", listOf(text("waiting for the pipeline graph", style { fg(Palette.muted) })), w, h)
    val title = "Pipeline ─ " + s.stages.size.toString() + " stages"
    if (w < GRAPH_MIN_WIDTH) {
        val lines = renderList(s)
        val top = scrollTop(0, focusIndex(s), rows, lines.size)
        return panel(title, window(lines, top, rows), w, h, false, top, lines.size)
    }
    val d = drawGrid(s, layoutRun(s))
    val off = graphOffset(d, inner)
    val top = scrollTop(0, d.focusRow, rows, d.lines.size)
    val body = mutableListOf<String>()
    for (line in window(d.lines, top, rows)) body.add(if (d.width > inner) cut(line, off, off + inner) else line)
    var t = title
    if (off > 0) t += " ◂"
    if (d.width > off + inner) t += " ▸"
    return panel(t, body, w, h, false, top, d.lines.size)
}

// The first column of the graph in a panel of `inner` columns: 0 when it fits, else the focused card in the middle (clamped to the ends).
fun graphOffset(d: DrawnGraph, inner: Int): Int {
    if (d.width <= inner) return 0
    var off = d.focusX - (inner - (d.focusEnd - d.focusX)) / 2
    if (off > d.width - inner) off = d.width - inner
    if (off < 0) off = 0
    return off
}

// lines[top, top + n).
fun window(lines: List<String>, top: Int, n: Int): List<String> {
    val out = mutableListOf<String>()
    var i = top
    while (i < lines.size && i < top + n) {
        out.add(lines[i])
        i++
    }
    return out
}

// The stages panel: all stages, then one row per stage (icon, name, duration, lines); the focused row highlighted.
fun stagesPanel(s: RunViewState, w: Int, h: Int): List<String> {
    val inner = w - 4
    val rows = mutableListOf<String>()
    rows.add("≡ all stages " + padLeft(s.all.total.toString(), inner - 13))
    for (st in s.stages) {
        val dur = stageDuration(st, s.clockMs)
        rows.add(stageIcon(st, s.clockMs) + " " + fitLine(st.name, inner - 14) + " " + padLeft(dur, 5) + " " + padLeft(st.total.toString(), 5))
    }
    val sel = if (s.focus == ALL_STAGES) 0 else focusIndex(s) + 1
    val top = scrollTop(0, sel, h - 2, rows.size)
    val body = mutableListOf<String>()
    var i = top
    while (i < rows.size && i < top + h - 2) {
        body.add(if (i == sel) selectedRow(rows[i], inner) else colorIcons(rows[i]))
        i++
    }
    return panel("Stages", body, w, h, false, top, rows.size)
}

// The log panel: the lines of the focused stage (or of all stages), a scrollbar and the shown range in the bottom edge.
fun logPanel(s: RunViewState, w: Int, rows: Int): List<String> {
    val st = focusedStage(s) ?: return panel("Logs", listOf(text("no stage yet", style { fg(Palette.muted) })), w, rows + 2, true)
    val all = filterStream(st.logs, s.streamFilter)
    return panel(logTitle(s), logPaneLines(s), w, rows + 2, true, visibleStart(s, all), all.size)
}

// The input prompt bar (spec 09): "⏸ deploy?  y approve  n reject". After the key it reads "answering…" until the Response closes it.
fun promptBar(s: RunViewState): String {
    val p = pendingInput(s) ?: s.inputs[0]
    val more = if (s.inputs.size > 1) " (+" + (s.inputs.size - 1).toString() + " more)" else ""
    val tail = if (p.sent) "answering…" else if (s.canWrite) "y approve  n reject" else "waiting for a maintainer"
    return text("⏸ " + p.prompt + more + "  " + tail, style { fg(Palette.warning); bold() })
}

fun headerLine(s: RunViewState): String {
    val name = if (s.pipeline == "") "run" else s.pipeline
    var used = (name + " ─ " + headerState(s) + " " + fmtDur(elapsedMs(s))).runeCount()
    var line = text(name, style { bold() }) + " ─ " + headerState(s) + " " + fmtDur(elapsedMs(s))
    // The ref and short commit of a Sentinel run (spec 09 layout: `main@3f2c1a`), when they fit.
    if (s.liveStatus != "" && s.ref != "") {
        val sha = if (s.commitSha.length > 7) s.commitSha.substring(0, 7) else s.commitSha
        val at = if (sha == "") s.ref else s.ref + "@" + sha
        if (used + 3 + at.runeCount() <= s.width) {
            line += " ─ " + text(at, style { fg(Palette.subtle) })
            used += 3 + at.runeCount()
        }
    }
    // The reason of a run that ended in error, cut to what is left of the line.
    if (s.runError != "" && s.runStatus != "" && s.liveStatus != "" && s.width - used - 3 >= 10) {
        line += " ─ " + text(firstRunes(s.runError, s.width - used - 3), style { fg(Palette.error) })
    }
    return line
}

// The status word of the header (spec 09): Preparing (with "building agent" when the run waits for a build), WaitingInput, Running, Queued and the
// final states as the Sentinel names them (Errored, TimedOut); a local run has no status of its own: Running until the end, then the end's status.
fun headerState(s: RunViewState): String {
    if (s.liveStatus != "" && isFinalApiStatus(s.liveStatus)) return s.liveStatus
    if (s.runStatus != "") return statusLabel(toStatus(s.runStatus))
    if (s.liveStatus == "") return "Running"
    if (s.liveStatus == "Preparing" && s.agentBuildId > 0L) return "Preparing (building agent)"
    return s.liveStatus
}

// The replay command of a finished Sentinel run (spec 04 Constraints): the params of the run, as `genki local <dir> --param k=v ...`, and where
// the run was (ref and short commit). `genki local` runs the working tree of <dir>, so the line says which commit to have checked out.
// A command longer than the terminal continues on the next line after a backslash, so the lines can be copied as they are.
fun replayText(s: RunViewState): List<String> {
    val words = mutableListOf("genki local <dir>")
    for (k in s.params.keys.toList().sorted()) words.add("--param " + shellQuote(k + "=" + (s.params[k] ?: "")))
    val lines = mutableListOf<String>()
    var cur = "replay: "
    var empty = true
    for (w in words) {
        val add = (if (empty) "" else " ") + w
        if (!empty && cur.runeCount() + add.runeCount() + 2 > s.width) {
            lines.add(cur + " \\")
            cur = "        " + w
        } else {
            cur += add
        }
        empty = false
    }
    lines.add(cur)
    val sha = if (s.commitSha.length > 7) s.commitSha.substring(0, 7) else s.commitSha
    val at = if (sha == "") s.ref else s.ref + "@" + sha
    lines.add("        at " + at + " (check it out in <dir> first)")
    return lines
}

fun replayLines(s: RunViewState): List<String> {
    val raw = replayText(s)
    val out = mutableListOf<String>()
    for (i in 0 until raw.size) out.add(text(raw[i], style { fg(if (i == raw.size - 1) Palette.muted else Palette.info) }))
    return out
}

// The rows the replay line takes (0 when it is not shown).
fun replayHeight(s: RunViewState): Int = if (s.showReplay && s.runStatus != "") replayText(s).size else 0

// A word for a shell command line: as it is when plain, else in single quotes.
fun shellQuote(w: String): String {
    var plain = w != ""
    for (c in w) {
        val ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '=' || c == '.' || c == '_' || c == '-' || c == '/' || c == ':' || c == ','
        if (!ok) plain = false
    }
    return if (plain) w else "'" + w.replace("'", "'\\''") + "'"
}

// The key hints of the RunView: what the caller may do now. A viewer has no cancel; a finished Sentinel run offers the replay line.
fun runViewHints(s: RunViewState): String = fitHints(s.width, runViewHintList(s))

fun runViewHintList(s: RunViewState): List<String> {
    val hints = mutableListOf("tab stage", if (s.focus == ALL_STAGES) "a one stage" else "a all stages", "f follow", "/ search", "n/N next", "e errors", "w wrap")
    if (s.runStatus == "" && s.canWrite) hints.add("c cancel")
    if (s.runStatus != "" && s.liveStatus != "") hints.add(if (s.showReplay) "r hide replay" else "r replay")
    hints.add("q back")
    return hints
}

fun logHeader(s: RunViewState): String = text(logTitle(s), style { fg(Palette.subtle) })

// The title of the log panel: stage (or "all stages"), stream filter, line count, follow, new lines, search.
fun logTitle(s: RunViewState): String {
    val st = focusedStage(s) ?: return "no stage yet"
    val parts = mutableListOf<String>()
    parts.add(if (s.focus == ALL_STAGES) "all stages" else st.name)
    parts.add(if (s.streamFilter == "all") "stdout+stderr" else s.streamFilter)
    parts.add(st.total.toString() + " lines")
    parts.add(if (s.follow) "follow ●" else "held")
    if (!s.follow && s.unseen > 0) parts.add(s.unseen.toString() + " new lines")
    if (s.searching) {
        parts.add("/" + s.query + "▌")
    } else if (s.query != "") {
        parts.add("/" + s.query + " " + matchNumbers(s).size.toString() + " matches")
    }
    return parts.joinToString(" ─ ")
}

// The log pane: numbered lines of the focused stage. Lines are cut at the width unless wrap is on, then they wrap.
// stderr and error lines are drawn in the error colour.
fun logPaneLines(s: RunViewState): List<String> {
    val st = focusedStage(s) ?: return listOf()
    val l0 = runLayout(s)
    val rows = l0.logRows
    val inner = (if (l0.stagesPanel) s.width - STAGES_PANEL_WIDTH else s.width) - 4
    val digits = st.total.toString().length
    // The all-stages view puts the stage name in front of each line, in the stage's colour.
    val nameW = if (s.focus == ALL_STAGES) stageNameWidth(s) else 0
    val prefixW = digits + 2 + (if (nameW > 0) nameW + 1 else 0)
    val avail = if (inner - prefixW < 10) 10 else inner - prefixW
    val out = mutableListOf<String>()
    for (l in visibleLogs(s, st)) {
        val num = text(padLeft(l.number.toString(), digits), style { fg(Palette.muted) })
        val isErr = l.stream == "stderr" || l.stream == "error"
        val chunks = if (s.wrap) wrapRunes(l.line, avail) else listOf(firstRunes(l.line, avail))
        var first = true
        for (chunk in chunks) {
            var label = if (first) num else spaces(digits)
            if (nameW > 0) label += "  " + (if (first) text(fitLine(l.stage, nameW), style { fg(stageColor(s, l.stage)) }) else spaces(nameW))
            first = false
            val body = if (isErr) text(chunk, style { fg(Palette.error) }) else if (l.stream == "genki") text(chunk, style { fg(Palette.subtle) }) else chunk
            out.add(label + (if (nameW > 0) " " else "  ") + body)
        }
    }
    // Wrapped lines can take more rows than the pane has: follow keeps the tail, held keeps the top.
    while (out.size > rows && s.follow) out.removeAt(0)
    while (out.size > rows) out.removeAt(out.size - 1)
    return out
}

// The width of the stage column of the all-stages view: the longest stage name, at most 14.
fun stageNameWidth(s: RunViewState): Int {
    var w = 4
    for (st in s.stages) if (st.name.runeCount() > w) w = st.name.runeCount()
    return if (w > 14) 14 else w
}

// A stage's colour in the all-stages view, by its place in graph order.
fun stageColor(s: RunViewState, name: String) = STAGE_COLORS[indexOfStage(s, name) % STAGE_COLORS.size]

val STAGE_COLORS = listOf(Palette.foam, Palette.rose, Palette.iris, Palette.gold, Palette.pine, Palette.subtle)

fun indexOfStage(s: RunViewState, name: String): Int {
    for (i in 0 until s.stages.size) if (s.stages[i].name == name) return i
    return 0
}

// The first n runes of s.
fun firstRunes(s: String, n: Int): String {
    if (s.runeCount() <= n) return s
    var out = ""
    var i = 0
    for (c in s) {
        if (i >= n) break
        out += c.toString()
        i++
    }
    return out
}

// s split into pieces of n runes (n >= 1).
fun wrapRunes(s: String, n: Int): List<String> {
    val out = mutableListOf<String>()
    var cur = ""
    var count = 0
    for (c in s) {
        cur += c.toString()
        count++
        if (count == n) {
            out.add(cur)
            cur = ""
            count = 0
        }
    }
    if (count > 0 || out.isEmpty()) out.add(cur)
    return out
}

fun padLeft(s: String, w: Int): String {
    var out = s
    while (out.length < w) out = " " + out
    return out
}
