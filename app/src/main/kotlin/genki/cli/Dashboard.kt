package genki.cli

import genki.sentinel.api.AgentDto
import genki.sentinel.plugins.PluginStatus
import genki.sentinel.runs.RunDto
import genki.tui.Palette
import genki.tui.after
import genki.tui.cmd
import genki.tui.fmtDur
import genki.tui.hjoin
import genki.tui.none
import genki.tui.panel
import genki.tui.progressBar
import genki.tui.quit
import genki.tui.scrollTop
import genki.tui.splitSizes
import genki.tui.style
import genki.tui.tableLines
import genki.tui.text
import go.charm.land.bubbletea.v2.Cmd
import go.time.Millisecond
import go.time.now
import go.time.unixMilli

// The Dashboard (P8, spec 09 "Dashboard"): the home screen after Connect and Login. Jobs (active runs), Sentinel (counts, plugins),
// Repos (history strip), Agents (builds of all repos) and Recent runs, in a grid of panels. Polled every 2 s while it is open.

// What the Dashboard shows besides s.repos. nowMs is the time of the last refresh (the elapsed times are measured against it).
data class DashData(
    val runs: List<RunDto> = listOf(),
    val agents: List<AgentDto> = listOf(),
    val plugins: List<PluginStatus> = listOf(),
    val nowMs: Long = 0,
    val loaded: Boolean = false,
)

// The panels that take the focus, in tab order.
const val P_JOBS = 0
const val P_REPOS = 1
const val P_AGENTS = 2
const val P_RECENT = 3
const val DASH_PANELS = 4

const val DASH_RUNS = 50
const val DASH_AGENTS = 20
const val DASH_POLL_MS = 2000L

// warning: what could not be loaded besides the repos (an older Sentinel without GET /api/runs, a refused plugin list), "" when all came.
class DashLoaded(val poll: Long, val rows: List<RepoRow>, val data: DashData, val warning: String = "")
class DashFailed(val poll: Long, val text: String)
class DashTick(val poll: Long)

val ACTIVE_STATUSES = listOf("Queued", "Preparing", "Running", "WaitingInput")

fun isActiveRun(status: String): Boolean = ACTIVE_STATUSES.contains(status)

// One refresh: repos, the runs and agents of all repos, the plugins for an admin. A 401 opens Login; a failure of the repos keeps the
// last data (DashFailed); a failure of one of the other lists leaves it empty and says so (the panels of the rest still fill).
fun loadDashCmd(env: TuiEnv, poll: Long, admin: Boolean): Cmd? = cmd {
    try {
        val rows = env.api.repos()
        val missing = mutableListOf<String>()
        var runs: List<RunDto> = listOf()
        var agents: List<AgentDto> = listOf()
        var plugins: List<PluginStatus> = listOf()
        try {
            runs = env.api.allRuns(DASH_RUNS)
        } catch (e: Exception) {
            missing.add("runs (" + (e.message ?: "failed") + ")")
        }
        try {
            agents = env.api.allAgents(DASH_AGENTS)
        } catch (e: Exception) {
            missing.add("agents (" + (e.message ?: "failed") + ")")
        }
        if (admin) {
            try {
                plugins = env.api.plugins()
            } catch (e: Exception) {
                missing.add("plugins (" + (e.message ?: "failed") + ")")
            }
        }
        val warning = if (missing.isEmpty()) "" else "not loaded: " + missing.joinToString(", ")
        DashLoaded(poll, rows, DashData(runs, agents, plugins, now().unixMilli(), true), warning)
    } catch (e: ApiError) {
        if (e.status == 401) NeedLogin("not logged in: " + (e.message ?: "")) else DashFailed(poll, e.message ?: "refresh failed")
    } catch (e: Exception) {
        DashFailed(poll, e.message ?: "refresh failed")
    }
}

// The next refresh, DASH_POLL_MS after this one, when polling is on (env.pollMs > 0; the tests turn it off).
fun dashNextCmd(env: TuiEnv, poll: Long): Cmd? {
    if (env.pollMs <= 0L) return none()
    return after(Millisecond * env.pollMs) { DashTick(poll) }
}

// Opens the Dashboard: a new poll chain (the old one stops at its next tick) and an immediate refresh.
fun openDashboard(env: TuiEnv, s: TuiState): Pair<TuiState, Cmd?> {
    env.dashPoll = env.dashPoll + 1
    return Pair(s.copy(screen = Screen.DASHBOARD, notice = "", busy = if (s.dash.loaded) "" else "loading…", confirmDelete = false), loadDashCmd(env, env.dashPoll, s.admin))
}

// The runs of the Jobs panel: the active ones, oldest first (the queue order).
fun dashJobs(s: TuiState): List<RunDto> = s.dash.runs.filter { r -> isActiveRun(r.status) }.reversed()

fun repoName(s: TuiState, repoId: Long): String {
    for (r in s.repos) if (r.repo.id == repoId) return r.repo.name
    return "repo " + repoId.toString()
}

// The average duration of the last finished Succeeded runs (up to 20, newest first in the list), without the run `exclude`; 0 when there is none.
fun averageRunMs(runs: List<RunDto>, exclude: Long): Long {
    var sum = 0L
    var n = 0L
    for (r in runs) {
        if (n >= 20L) break
        if (r.id == exclude || r.status != "Succeeded" || r.startedAt <= 0L || r.finishedAt <= r.startedAt) continue
        sum += r.finishedAt - r.startedAt
        n++
    }
    return if (n == 0L) 0L else sum / n
}

fun repoRuns(s: TuiState, repoId: Long): List<RunDto> = s.dash.runs.filter { r -> r.repoId == repoId }

fun dashCount(s: TuiState, panel: Int): Int = when (panel) {
    P_JOBS -> dashJobs(s).size
    P_REPOS -> s.repos.size
    P_AGENTS -> s.dash.agents.size
    else -> s.dash.runs.size
}

fun dashSelOf(s: TuiState, panel: Int): Int = if (panel < s.dashSel.size) s.dashSel[panel] else 0

fun withDashSel(s: TuiState, panel: Int, v: Int): TuiState {
    val out = s.dashSel.toMutableList()
    while (out.size <= panel) out.add(0)
    out[panel] = v
    return s.copy(dashSel = out.toList())
}

// The panels a narrow terminal shows (no Agents below 100 columns, spec 09).
fun dashPanelsShown(s: TuiState): List<Int> = if (s.width >= 100) listOf(P_JOBS, P_REPOS, P_AGENTS, P_RECENT) else listOf(P_JOBS, P_REPOS, P_RECENT)

fun dashboardKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "q" || k == "ctrl+c") return Pair(s, quit())
    if (k == "r") return Pair(s.copy(notice = ""), loadDashCmd(env, env.dashPoll, s.admin))
    val shown = dashPanelsShown(s)
    if (k == "tab" || k == "shift+tab") {
        var idx = shown.indexOf(s.dashFocus)
        if (idx < 0) idx = 0
        val n = shown.size
        val next = shown[((idx + (if (k == "tab") 1 else -1)) % n + n) % n]
        return Pair(s.copy(dashFocus = next), none())
    }
    val p = s.dashFocus
    if (k == "enter") return openDashSelection(env, s)
    return Pair(withDashSel(s, p, moveSel(dashSelOf(s, p), dashCount(s, p), k)), none())
}

// enter on the focused panel: a job or run opens the RunView, a repo its Runs, an agent its build log; q comes back here.
fun openDashSelection(env: TuiEnv, s: TuiState): Pair<TuiState, Cmd?> {
    val p = s.dashFocus
    val sel = dashSelOf(s, p)
    if (p == P_JOBS || p == P_RECENT) {
        val list = if (p == P_JOBS) dashJobs(s) else s.dash.runs
        if (sel >= list.size) return Pair(s, none())
        val run = list[sel]
        val repo = repoById(s, run.repoId) ?: return Pair(s.copy(notice = "repo " + run.repoId.toString() + " is not listed"), none())
        env.dashPoll = env.dashPoll + 1
        return openRun(env, s.copy(repo = repo, rvBack = Screen.DASHBOARD), run)
    }
    if (p == P_REPOS) {
        if (sel >= s.repos.size) return Pair(s, none())
        val repo = s.repos[sel].repo
        env.dashPoll = env.dashPoll + 1
        return Pair(s.copy(screen = Screen.RUNS, repo = repo, runs = listOf(), runSel = 0, busy = "loading runs…", notice = ""), loadRunsCmd(env, repo.id))
    }
    if (sel >= s.dash.agents.size) return Pair(s, none())
    val b = s.dash.agents[sel]
    val repo = repoById(s, b.repoId) ?: return Pair(s, none())
    env.dashPoll = env.dashPoll + 1
    return openBuildLog(env, s.copy(repo = repo), b, Screen.DASHBOARD)
}

fun repoById(s: TuiState, id: Long): genki.sentinel.api.RepoDto? {
    for (r in s.repos) if (r.repo.id == id) return r.repo
    return null
}

// ---- frame

// The body of the Dashboard: exactly h lines of panels (spec 09 Dashboard layout).
fun dashboardBody(s: TuiState, h: Int): List<String> {
    val w = s.width
    if (w >= 100) {
        val heights = splitSizes(h, listOf(3, 3, 4), 3)
        val leftW = w * 3 / 5
        val out = mutableListOf<String>()
        out.addAll(hjoin(listOf(jobsPanel(s, leftW, heights[0]), sentinelPanel(s, w - leftW, heights[0]))))
        val halfW = w / 2
        out.addAll(hjoin(listOf(reposDashPanel(s, halfW, heights[1]), agentsPanel(s, w - halfW, heights[1]))))
        out.addAll(recentPanel(s, w, heights[2]))
        return out
    }
    val heights = splitSizes(h, listOf(3, 3, 4), 3)
    val out = mutableListOf<String>()
    out.addAll(jobsPanel(s, w, heights[0]))
    out.addAll(reposDashPanel(s, w, heights[1]))
    out.addAll(recentPanel(s, w, heights[2]))
    return out
}

// A table in a panel: the header, the window of rows around the selection, the range in the bottom edge when it does not fit.
fun tablePanel(title: String, headers: List<String>, rows: List<List<String>>, sel: Int, w: Int, h: Int, focused: Boolean, showSel: Boolean = true): List<String> {
    val inner = w - 4
    val visible = if (h - 3 < 1) 1 else h - 3
    val top = scrollTop(0, sel, visible, rows.size)
    val body = tableLines(headers, rows, if (showSel) sel else -1, inner, top, visible)
    val last = if (top + visible > rows.size) rows.size else top + visible
    val footer = if (rows.size > visible) (top + 1).toString() + "-" + last.toString() + "/" + rows.size.toString() else ""
    return panel(title, body, w, h, focused, top, if (rows.size > visible) rows.size + 1 else 0, footer)
}

fun runElapsed(s: TuiState, r: RunDto): Long {
    if (r.startedAt <= 0L) return 0L
    val end = if (r.finishedAt > 0L) r.finishedAt else s.dash.nowMs
    return if (end > r.startedAt) end - r.startedAt else 0L
}

fun jobsPanel(s: TuiState, w: Int, h: Int): List<String> {
    val jobs = dashJobs(s)
    val barW = if (w >= 70) 14 else 8
    val rows = mutableListOf<List<String>>()
    for (r in jobs) {
        val avg = averageRunMs(repoRuns(s, r.repoId), r.id)
        val el = runElapsed(s, r)
        val bar = if (avg > 0L && r.status != "Queued") progressBar(el.toDouble() / avg.toDouble(), barW) + " " + genki.tui.progressLabel(el, avg) else ""
        rows.add(listOf(runIcon(r.status) + " " + repoName(s, r.repoId) + " #" + r.number.toString(), r.status, if (r.status == "Queued") "-" else fmtDur(el), bar))
    }
    val title = "Jobs ─ " + jobs.size.toString() + " active"
    if (jobs.isEmpty()) return panel(title, listOf(text("no run is going", style { fg(Palette.muted) })), w, h, s.dashFocus == P_JOBS)
    return tablePanel(title, listOf("Run", "Status", "Time", "Progress"), rows, dashSelOf(s, P_JOBS), w, h, s.dashFocus == P_JOBS)
}

fun sentinelPanel(s: TuiState, w: Int, h: Int): List<String> {
    val runs = s.dash.runs
    var running = 0
    var waiting = 0
    var queued = 0
    var finished = 0
    var ok = 0
    for (r in runs) {
        when (r.status) {
            "Running", "Preparing" -> running++
            "WaitingInput" -> waiting++
            "Queued" -> queued++
            else -> {
                finished++
                if (r.status == "Succeeded") ok++
            }
        }
    }
    val label = style { fg(Palette.subtle) }
    val lines = mutableListOf<String>()
    lines.add(text("user ", label) + s.user + (if (s.admin) text(" (admin)", style { fg(Palette.iris) }) else ""))
    lines.add(text("repos ", label) + s.repos.size.toString() + text("  runs ", label) + runs.size.toString() + text("  success ", label) +
        (if (finished == 0) "-" else pct(ok, finished)))
    lines.add(text("● ", style { fg(Palette.iris) }) + running.toString() + " running  " + text("⏸ ", style { fg(Palette.gold) }) + waiting.toString() +
        " waiting  " + text("○ ", style { fg(Palette.muted) }) + queued.toString() + " queued")
    if (s.admin) {
        if (s.dash.plugins.isEmpty()) lines.add(text("plugins ", label) + "none")
        for (p in s.dash.plugins) {
            val col = if (p.state == "Running") Palette.foam else if (p.state == "Disabled") Palette.love else Palette.gold
            lines.add(text("◆ ", style { fg(col) }) + p.name + " " + text(p.state, style { fg(col) }) + (if (p.error != "") " " + p.error else ""))
        }
    }
    if (s.dash.nowMs > 0L) lines.add(text("updated " + fmtClock(s.dash.nowMs), style { fg(Palette.muted) }))
    val rows = h - 2
    val shown = if (lines.size > rows) lines.subList(0, if (rows < 0) 0 else rows) else lines
    return panel("Sentinel", shown, w, h, false, 0, if (lines.size > rows) lines.size else 0)
}

// The history strip of a repo: its last 10 runs in the list, oldest left, one ■ per run in the colour of its status.
fun historyStrip(runs: List<RunDto>): String {
    val last = if (runs.size > 10) runs.subList(0, 10) else runs
    val sb = StringBuilder()
    for (r in last.reversed()) {
        val c = when (r.status) {
            "Succeeded" -> Palette.foam
            "Failed", "Errored", "TimedOut" -> Palette.love
            "Cancelled" -> Palette.subtle
            "WaitingInput" -> Palette.gold
            "Running", "Preparing" -> Palette.iris
            else -> Palette.muted
        }
        sb.append(text("■", style { fg(c) }))
    }
    return sb.toString()
}

fun reposDashPanel(s: TuiState, w: Int, h: Int): List<String> {
    val rows = mutableListOf<List<String>>()
    for (r in s.repos) {
        val runs = repoRuns(s, r.repo.id)
        var fin = 0
        var ok = 0
        for (x in runs) {
            if (!isActiveRun(x.status)) {
                fin++
                if (x.status == "Succeeded") ok++
            }
        }
        val avg = averageRunMs(runs, -1)
        rows.add(listOf(r.repo.name, lastRunCell(r), historyStrip(runs), if (fin == 0) "-" else pct(ok, fin), if (avg == 0L) "-" else fmtDur(avg)))
    }
    return tablePanel("Repos", listOf("Repo", "Last run", "History", "OK", "Avg"), rows, dashSelOf(s, P_REPOS), w, h, s.dashFocus == P_REPOS)
}

fun agentsPanel(s: TuiState, w: Int, h: Int): List<String> {
    val rows = mutableListOf<List<String>>()
    for (b in s.dash.agents) rows.add(listOf("#" + b.id.toString(), repoName(s, b.repoId), buildIcon(b.status) + " " + b.status, b.source, shortSha(b.treeSha256)))
    return tablePanel("Agents", listOf("Build", "Repo", "Status", "Source", "Tree"), rows, dashSelOf(s, P_AGENTS), w, h, s.dashFocus == P_AGENTS)
}

fun recentPanel(s: TuiState, w: Int, h: Int): List<String> {
    val rows = mutableListOf<List<String>>()
    for (r in s.dash.runs) {
        rows.add(listOf(repoName(s, r.repoId) + " #" + r.number.toString(), statusCell(r.status), r.ref, shortSha(r.commitSha), runDurationAt(r, s.dash.nowMs), startedByCell(r)))
    }
    return tablePanel("Recent runs", listOf("Run", "Status", "Ref", "Sha", "Duration", "Started by"), rows, dashSelOf(s, P_RECENT), w, h, s.dashFocus == P_RECENT)
}

// The duration of a run: finished - started, or the time it has been going at nowMs.
fun runDurationAt(r: RunDto, nowMs: Long): String {
    if (r.startedAt > 0L && r.finishedAt >= r.startedAt) return fmtDur(r.finishedAt - r.startedAt)
    if (r.startedAt > 0L && nowMs > r.startedAt) return fmtDur(nowMs - r.startedAt)
    return "-"
}

// The Sentinel line of a narrow Dashboard (no Sentinel panel below 100 columns): counts in the top bar.
fun dashSummary(s: TuiState): String {
    var running = 0
    var waiting = 0
    for (r in s.dash.runs) {
        if (r.status == "Running" || r.status == "Preparing") running++
        if (r.status == "WaitingInput") waiting++
    }
    return running.toString() + " running " + waiting.toString() + " waiting"
}

// ok of n as a rounded percentage, "67%".
fun pct(ok: Int, n: Int): String = ((ok * 100 + n / 2) / n).toString() + "%"
