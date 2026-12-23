package genki.tui

import genki.protocol.Hello
import genki.protocol.Log
import genki.protocol.Message
import genki.protocol.Request
import genki.protocol.RunMeta
import genki.protocol.Response
import genki.protocol.RunEnd
import genki.protocol.StageEnd
import genki.protocol.StageNode
import genki.protocol.StageStart

// RunView state and reducer. Spec: docs/spec/09-tui.md ("RunView layout", "Log management"), docs/spec/03 (messages).
// Pure: the reducer never reads the clock. Times come in through ClockTick, so the tests are deterministic.

// The ring buffer keeps the last 10k lines of each stage (spec 09, "Log management").
const val LOG_CAP = 10000

// number is the 1-based line number within its stage; it keeps counting after the ring buffer drops old lines.
// stage is set on the lines of the all-stages view only (the stage the line came from).
data class LogLine(val number: Int, val stream: String, val line: String, val cont: Boolean, val stage: String = "")

// The focus of the all-stages log view (spec 09 RunView layout, P8): `a` shows the lines of every stage in arrival order.
const val ALL_STAGES = "*"


// One stage of the run. startedMs is the clock time of StageStart; durationMs is the value StageEnd reports.
data class StageView(
    val name: String,
    val status: Status = Status.PENDING,
    val startedMs: Long = 0,
    val durationMs: Long = 0,
    val total: Int = 0,
    val logs: List<LogLine> = listOf(),
)

// An open input request (spec 03 `input`, spec 09 prompt bar). id is the Request id of the message that opened it. sent: the answer is on its way
// (y/n were pressed), so the bar stops offering the keys until the Response (or a failed post) comes.
data class InputPrompt(val id: Long, val stage: String, val prompt: String, val sent: Boolean = false)

// The whole screen. Immutable: every handler returns a new copy (spec 09, DSL target shape).
// width and height are the terminal size (WindowSizeMsg); the graph switches to a list below GRAPH_MIN_WIDTH.
data class RunViewState(
    val pipeline: String = "",
    val graph: StageNode = StageNode(),
    val stages: List<StageView> = listOf(),
    val runStatus: String = "",
    val clockMs: Long = 0,
    val runStartMs: Long = 0,
    val focus: String = "",
    val follow: Boolean = true,
    val wrap: Boolean = false,
    val streamFilter: String = "all",
    val anchor: Int = 1,
    val unseen: Int = 0,
    val query: String = "",
    val searching: Boolean = false,
    val matchLine: Int = 0,
    val inputs: List<InputPrompt> = listOf(),
    val width: Int = 100,
    val height: Int = 24,
    // The run of a Sentinel (RunMeta, spec 09 RunView header): liveStatus is the API status ("" = a local run, whose header reads Running until the end),
    // times are unix ms (0 = not yet), runEndMs the clock at RunEnd (a local run, or the Sentinel's finishedAt missing).
    val liveStatus: String = "",
    val runError: String = "",
    val agentBuildId: Long = 0,
    val startedAt: Long = 0,
    val finishedAt: Long = 0,
    val runEndMs: Long = 0,
    // The replay line (spec 04 Constraints): ref, commit and params of the run; r toggles the line on a finished Sentinel run.
    val ref: String = "",
    val commitSha: String = "",
    val params: Map<String, String> = mapOf(),
    val showReplay: Boolean = false,
    // false: the caller is a viewer (spec 07): c, y and n are not offered and not acted on.
    val canWrite: Boolean = true,
    // P8: the expected duration of the run (average of the repo's last succeeded runs, 0 = unknown: no progress bar), the lines of
    // every stage in arrival order (the all-stages view), the focus `a` returns to, and the status row the TUI fills (notice, agent build).
    val avgMs: Long = 0,
    val all: StageView = StageView(ALL_STAGES),
    val prevFocus: String = "",
    val statusLine: String = "",
)

// Time from the outside. The tuiApp wiring re-arms it every 250 ms while the run is going.
data class ClockTick(val nowMs: Long)

// Wire stage status (spec 02, wireStageStatus) to the view status. Unknown values read as Pending.
fun toStatus(wire: String): Status = when (wire) {
    "running" -> Status.RUNNING
    "waiting_input" -> Status.WAITING_INPUT
    "succeeded" -> Status.SUCCEEDED
    "failed" -> Status.FAILED
    "skipped" -> Status.SKIPPED
    "cancelled" -> Status.CANCELLED
    else -> Status.PENDING
}

fun isContainer(name: String): Boolean = name == "sequence" || name == "parallel"

// Stage names of a graph, in order. sequence and parallel nodes are containers, not stages.
fun leafNames(n: StageNode): List<String> {
    if (n.children.isEmpty()) {
        if (isContainer(n.name) || n.name == "") return listOf()
        return listOf(n.name)
    }
    val out = mutableListOf<String>()
    for (c in n.children) out.addAll(leafNames(c))
    return out
}

fun stageNamed(s: RunViewState, name: String): StageView? {
    for (st in s.stages) {
        if (st.name == name) return st
    }
    return null
}

// Applies f to the stage called name. A name the graph does not have is appended (spec 02: post.* stages, skipped stages).
fun updateStage(s: RunViewState, name: String, f: (StageView) -> StageView): RunViewState {
    val out = mutableListOf<StageView>()
    var found = false
    for (st in s.stages) {
        if (st.name == name) {
            out.add(f(st))
            found = true
        } else {
            out.add(st)
        }
    }
    if (!found) out.add(f(StageView(name)))
    return s.copy(stages = out)
}

// The stage the log pane shows: the focused one, or the first stage while no focus is set.
fun focusedStage(s: RunViewState): StageView? {
    if (s.focus == ALL_STAGES) return s.all
    val st = stageNamed(s, s.focus)
    if (st != null) return st
    return if (s.stages.isEmpty()) null else s.stages[0]
}

// One frame's worth of protocol messages (sent by the wiring once per frame, spec 09 "60 fps cap").
data class MessageBatch(val messages: List<Message> = listOf())

// The focus defaults to the first stage once there is one.
fun ensureFocus(s: RunViewState): RunViewState {
    if (s.focus == "" && s.stages.isNotEmpty()) return s.copy(focus = s.stages[0].name)
    return s
}

// The reducer: one protocol message in, the next state out.
fun reduce(s: RunViewState, m: Message): RunViewState = ensureFocus(applyMessage(s, m))

// A batch of messages, in order. A run of consecutive Log messages is applied with one copy per stage (appendLogs),
// so a frame of 500 lines costs one copy of the ring buffer, not 500. Same result as reduce() over the list.
fun reduceAll(s: RunViewState, ms: List<Message>): RunViewState {
    var cur = s
    var pending = mutableListOf<Log>()
    for (m in ms) {
        if (m is Log) {
            pending.add(m)
        } else {
            if (pending.isNotEmpty()) {
                cur = applyLogRun(cur, pending)
                pending = mutableListOf()
            }
            cur = applyMessage(cur, m)
        }
    }
    if (pending.isNotEmpty()) cur = applyLogRun(cur, pending)
    return ensureFocus(cur)
}

private fun applyMessage(s: RunViewState, m: Message): RunViewState = when (m) {
    is Hello -> onHello(s, m)
    is StageStart -> updateStage(s, m.stage) { st -> st.copy(status = Status.RUNNING, startedMs = s.clockMs, durationMs = 0) }
    is StageEnd -> updateStage(s, m.stage) { st -> st.copy(status = toStatus(m.status), durationMs = m.durationMs) }
    is Log -> applyLogRun(s, listOf(m))
    is RunEnd -> s.copy(runStatus = m.status, runEndMs = s.clockMs)
    is RunMeta -> s.copy(
        liveStatus = m.status, runError = m.error, agentBuildId = m.agentBuildId, startedAt = m.startedAt, finishedAt = m.finishedAt,
        ref = m.ref, commitSha = m.commitSha, params = m.params,
    )
    // An `input` Request opens the prompt bar, the Response with its id closes it (the host that blocks sends both: genki local, the WebSocket source).
    is Request -> onRequest(s, m)
    is Response -> onResponse(s, m)
    // StepStart and StepEnd do not change the screen yet. Welcome and the rest are not for the run view.
    else -> s
}

// Only kind == "input" is shown. The stage that asks (args["stage"]) shows WaitingInput (⏸) while its request is open.
private fun onRequest(s: RunViewState, m: Request): RunViewState {
    if (m.kind != "input") return s
    val stage = m.args["stage"] ?: ""
    val rest = s.inputs.filter { p -> p.id != m.id }
    var next = s.copy(inputs = rest + listOf(InputPrompt(m.id, stage, m.name)))
    if (stage != "" && stageNamed(next, stage) != null) {
        next = updateStage(next, stage) { st -> if (st.status == Status.RUNNING) st.copy(status = Status.WAITING_INPUT) else st }
    }
    return next
}

// The request is answered (or timed out, or cancelled): the bar goes, the stage goes back to Running when it has no other open request.
private fun onResponse(s: RunViewState, m: Response): RunViewState {
    val closing = s.inputs.filter { p -> p.id == m.id }
    if (closing.isEmpty()) return s
    val rest = s.inputs.filter { p -> p.id != m.id }
    var next = s.copy(inputs = rest)
    val stage = closing[0].stage
    if (stage != "" && stageNamed(next, stage) != null && rest.none { p -> p.stage == stage }) {
        next = updateStage(next, stage) { st -> if (st.status == Status.WAITING_INPUT) st.copy(status = Status.RUNNING) else st }
    }
    return next
}

// The first open request that has not been answered yet: the one y / n act on.
fun pendingInput(s: RunViewState): InputPrompt? {
    for (p in s.inputs) {
        if (!p.sent) return p
    }
    return null
}

// y or n was pressed for request id: the bar shows "answering" until the Response comes.
fun markSent(s: RunViewState, id: Long): RunViewState = s.copy(inputs = s.inputs.map { p -> if (p.id == id) p.copy(sent = true) else p })

// The answer could not be posted: the keys are offered again.
fun unsendInputs(s: RunViewState): RunViewState = s.copy(inputs = s.inputs.map { p -> p.copy(sent = false) })

// The graph gives the stage order; stages the events name but the graph does not have follow it.
private fun onHello(s: RunViewState, m: Hello): RunViewState {
    val names = leafNames(m.graph)
    val ordered = mutableListOf<StageView>()
    for (n in names) {
        val st = stageNamed(s, n)
        ordered.add(st ?: StageView(n))
    }
    for (st in s.stages) {
        if (!names.contains(st.name)) ordered.add(st)
    }
    val started = if (s.runStartMs == 0L) s.clockMs else s.runStartMs
    return s.copy(pipeline = m.pipeline, graph = m.graph, stages = ordered, runStartMs = started)
}

// A run of log lines, in arrival order, grouped per stage (first appearance order). While follow is off,
// the lines of the focused stage are counted as new.
fun applyLogRun(s: RunViewState, logs: List<Log>): RunViewState {
    val names = mutableListOf<String>()
    val groups = mutableListOf<MutableList<Log>>()
    for (m in logs) {
        var idx = -1
        for (i in 0 until names.size) {
            if (names[i] == m.stage) idx = i
        }
        if (idx < 0) {
            names.add(m.stage)
            groups.add(mutableListOf(m))
        } else {
            groups[idx].add(m)
        }
    }
    var cur = s
    for (i in 0 until names.size) {
        val name = names[i]
        val group: List<Log> = groups[i]
        cur = updateStage(cur, name) { st -> appendLogs(st, group) }
        if (!cur.follow && name == cur.focus) cur = cur.copy(unseen = cur.unseen + group.size)
    }
    // The all-stages view: the same lines in arrival order, each with its stage.
    cur = cur.copy(all = appendLogs(cur.all, logs, true))
    if (!cur.follow && cur.focus == ALL_STAGES) cur = cur.copy(unseen = cur.unseen + logs.size)
    return cur
}

// Appends a run of lines to one stage with one copy: the kept old tail, then the new lines (only the last LOG_CAP of them).
// Cost O(LOG_CAP + n). Numbers keep counting past the ring buffer. The old StageView is not changed.
fun appendLogs(st: StageView, logs: List<Log>, withStage: Boolean = false): StageView {
    val n = logs.size
    val fresh = if (n > LOG_CAP) LOG_CAP else n
    val newFrom = n - fresh
    var keepOld = LOG_CAP - fresh
    if (keepOld > st.logs.size) keepOld = st.logs.size
    val out = mutableListOf<LogLine>()
    for (i in st.logs.size - keepOld until st.logs.size) out.add(st.logs[i])
    var num = st.total
    for (j in 0 until n) {
        num++
        if (j >= newFrom) out.add(LogLine(num, logs[j].stream, logs[j].line, logs[j].cont, if (withStage) logs[j].stage else ""))
    }
    return st.copy(total = st.total + n, logs = out)
}

// The first tick anchors the run start and the start of a running stage: Hello and StageStart can come before the first tick,
// when clockMs is still 0 (the durations would read as the time since the epoch).
fun withClock(s: RunViewState, nowMs: Long): RunViewState {
    val started = if (s.runStartMs == 0L) nowMs else s.runStartMs
    val stages = s.stages.map { st -> if (st.startedMs == 0L && st.status == Status.RUNNING) st.copy(startedMs = nowMs) else st }
    return s.copy(clockMs = nowMs, runStartMs = started, stages = stages)
}

// The statuses a run of a Sentinel ends in (spec 04); the header shows them as they are.
fun isFinalApiStatus(status: String): Boolean =
    status == "Succeeded" || status == "Failed" || status == "Cancelled" || status == "Errored" || status == "TimedOut"

// The time the header shows (spec 09): a Sentinel run counts from startedAt (0 while Queued) and stops at finishedAt; a local run counts from its first
// tick and stops at RunEnd. The clock is the one ClockTick sets, so the value is a pure function of the state.
fun elapsedMs(s: RunViewState): Long {
    val end = if (s.finishedAt > 0L) s.finishedAt else if (s.runEndMs > 0L) s.runEndMs else s.clockMs
    if (s.liveStatus == "") return if (end > s.runStartMs) end - s.runStartMs else 0L
    if (s.startedAt <= 0L) return 0L
    return if (end > s.startedAt) end - s.startedAt else 0L
}

// True when the run is over for the screen: the end was seen, or a Sentinel says it finished.
fun runIsOver(s: RunViewState): Boolean = s.runStatus != ""

fun withSize(s: RunViewState, width: Int, height: Int): RunViewState = s.copy(width = width, height = height)

// Lines of one stream (stream filter: all, stdout, stderr, genki). "all" keeps every line.
fun filterStream(lines: List<LogLine>, filter: String): List<LogLine> {
    if (filter == "all") return lines
    val out = mutableListOf<LogLine>()
    for (l in lines) {
        if (l.stream == filter) out.add(l)
    }
    return out
}

// Rows of the log pane: the inner rows of the log panel (runLayout, RunView.kt).
fun logRows(s: RunViewState): Int = runLayout(s).logRows

// The anchor that shows the last rows of st, where follow puts the view.
fun tailAnchor(st: StageView, rows: Int): Int {
    val top = st.total - rows + 1
    return if (top < 1) 1 else top
}

// The lines the log pane shows: the tail when follow is on, else the rows from the anchor (held).
fun visibleLogs(s: RunViewState, st: StageView): List<LogLine> {
    val all = filterStream(st.logs, s.streamFilter)
    val rows = logRows(s)
    val start = visibleStart(s, all)
    val out = mutableListOf<LogLine>()
    var i = start
    while (i < all.size && out.size < rows) {
        out.add(all[i])
        i++
    }
    return out
}

// The index in `all` (the filtered lines of the focused stage) of the first line the log pane shows.
fun visibleStart(s: RunViewState, all: List<LogLine>): Int {
    val rows = logRows(s)
    var start = 0
    if (s.follow) {
        start = if (all.size > rows) all.size - rows else 0
    } else {
        while (start < all.size && all[start].number < s.anchor) start++
    }
    return start
}

// Line numbers of the focused stage that contain the query (case-insensitive substring, stream filter applied).
fun matchNumbers(s: RunViewState): List<Int> {
    val out = mutableListOf<Int>()
    val st = focusedStage(s) ?: return out
    val q = s.query.lowercase()
    if (q == "") return out
    for (l in filterStream(st.logs, s.streamFilter)) {
        if (l.line.lowercase().contains(q)) out.add(l.number)
    }
    return out
}

// Line numbers of the focused stage on stderr or error (the lines `e` jumps to).
fun errorNumbers(st: StageView): List<Int> {
    val out = mutableListOf<Int>()
    for (l in st.logs) {
        if (l.stream == "stderr" || l.stream == "error") out.add(l.number)
    }
    return out
}

// The first number after `after`, wrapping to the first. nums must not be empty.
fun pickNext(nums: List<Int>, after: Int): Int {
    for (n in nums) {
        if (n > after) return n
    }
    return nums[0]
}

// The last number before `before`, wrapping to the last. nums must not be empty.
fun pickPrev(nums: List<Int>, before: Int): Int {
    var i = nums.size - 1
    while (i >= 0) {
        if (nums[i] < before) return nums[i]
        i--
    }
    return nums[nums.size - 1]
}
