package genki.cli

import genki.sentinel.DEFAULT_URL

import genki.protocol.Log
import genki.protocol.Message
import genki.protocol.RunEnd
import genki.sentinel.api.AgentDto
import genki.sentinel.api.AgentLogDto
import genki.sentinel.api.TriggerDto
import genki.sentinel.api.BindableSecretDto
import genki.sentinel.api.RepoDto
import genki.sentinel.api.RepoTokenDto
import genki.sentinel.api.SecretDto
import genki.sentinel.api.TokenResponse
import genki.sentinel.runs.RunDto
import genki.tui.MessageBatch
import genki.tui.Palette
import genki.tui.RunViewState
import genki.tui.TextField
import genki.tui.TuiModel
import genki.tui.after
import genki.tui.batch
import genki.tui.cmd
import genki.tui.diagnosticLine
import genki.tui.firstRunes
import genki.tui.fmtDur
import genki.tui.handleKey
import genki.tui.fitHints
import genki.tui.keyHintsAt
import genki.tui.wrapText
import genki.tui.none
import genki.tui.quit
import genki.tui.receiveBatch
import genki.tui.pendingInput
import genki.tui.reduceAll
import genki.tui.renderRunView
import genki.tui.runTui
import genki.tui.unsendInputs
import genki.tui.style
import genki.tui.table
import genki.tui.text
import genki.tui.tuiApp
import genki.tui.withClock
import genki.tui.withSize
import genki.tui.menuBar
import genki.tui.panel
import genki.tui.topBar
import genki.tui.wrapRunes
import go.charm.land.bubbletea.v2.Cmd
import go.charm.land.bubbletea.v2.PasteMsg
import go.charm.land.bubbletea.v2.WindowSizeMsg
import go.time.Millisecond
import go.time.now
import go.time.unixMilli

// `genki tui` (P3-06, P4-04, P5-03): the screens Connect, Login, Repos, Runs, StartRun, RunView, Secrets (admin), Bindings, Triggers and the agent builds with their log over the REST API and the WebSocket.
// Spec: docs/spec/09-tui.md (Screen navigation). One tuiApp holds the screen as a field of its state; the RunView is the one of
// `genki local` (genki.tui), fed by the WebSocket source (WsSource.kt) instead of the local host.

enum class Screen { DASHBOARD, CONNECT, LOGIN, REPOS, RUNS, START, RUNVIEW, SECRETS, SECRET_ADD, BINDINGS, TRIGGERS, TRIGGER_ADD, BUILDS, BUILDLOG, REPO_FORM, TOKENS, TOKEN_ADD, TOKEN_SHOWN }

const val TUI_USAGE = "usage: genki tui [--url <sentinel url, default " + DEFAULT_URL + ">]\n  the TUI needs a terminal; use `genki local --plain` or the REST API in scripts and CI"

// Immutable screen state; every handler returns the next copy (spec 09, DSL target shape). Secrets: the token lives in creds, which no screen draws.
data class TuiState(
    val screen: Screen = Screen.CONNECT,
    val creds: Credentials = Credentials(),
    val user: String = "",
    val admin: Boolean = false,
    val busy: String = "",
    val notice: String = "",
    val width: Int = 100,
    val height: Int = 24,
    // Login
    val urlField: TextField = TextField(),
    val userField: TextField = TextField(),
    val passField: TextField = TextField("", true),
    val loginFocus: Int = 0,
    // Repos and Runs
    val repos: List<RepoRow> = listOf(),
    val repoSel: Int = 0,
    val repo: RepoDto = RepoDto(),
    val runs: List<RunDto> = listOf(),
    val runSel: Int = 0,
    // StartRun
    val refField: TextField = TextField(),
    val paramsField: TextField = TextField(),
    val startFocus: Int = 0,
    // RunView
    val run: RunDto = RunDto(),
    val rv: RunViewState = RunViewState(),
    // Secrets (admin): metadata rows, the add form (the value field is masked and is the only place the value lives), bindings of a repo.
    val secrets: List<SecretDto> = listOf(),
    val secretSel: Int = 0,
    val confirmDelete: Boolean = false,
    val nameField: TextField = TextField(),
    val valueField: TextField = TextField("", true),
    val scopeField: TextField = TextField(),
    val secretFocus: Int = 0,
    val bindRows: List<BindableSecretDto> = listOf(),
    val bindSel: Int = 0,
    // Triggers of the repo and the add form (kind, spec, interval, params).
    val triggers: List<TriggerDto> = listOf(),
    val trigSel: Int = 0,
    val trigKindField: TextField = TextField(),
    val trigSpecField: TextField = TextField(),
    val trigIntervalField: TextField = TextField(),
    val trigParamsField: TextField = TextField(),
    val trigFocus: Int = 0,
    // Agent builds of the repo and the open build log (back = the screen q returns to).
    val builds: List<AgentDto> = listOf(),
    val buildSel: Int = 0,
    val build: AgentDto = AgentDto(),
    val blLines: List<String> = listOf(),
    val blStatus: String = "",
    val blTruncated: Boolean = false,
    val blTop: Int = 0,
    val blFollow: Boolean = true,
    val blBack: Screen = Screen.BUILDS,
    // P8: the Dashboard (data, focused panel, selection per panel) and the screen q leaves the RunView for.
    val dash: DashData = DashData(),
    val dashFocus: Int = P_JOBS,
    val dashSel: List<Int> = listOf(0, 0, 0, 0),
    val rvBack: Screen = Screen.RUNS,
    // Repo form (P9-03, RepoForm.kt): repoEditing is the repo being edited (null = add). The credential field is masked and holds the only copy of the value.
    val repoEditing: RepoDto? = null,
    val repoNameField: TextField = TextField(),
    val repoUrlField: TextField = TextField(),
    val repoBranchField: TextField = TextField(),
    val repoSourceField: TextField = TextField(),
    val repoCredField: TextField = TextField("", true),
    val repoFocus: Int = 0,
    // Repo tokens (P9-04, RepoTokens.kt): the list of the repo, the add form (label, days) and the created token, drawn once on TOKEN_SHOWN.
    val tokens: List<RepoTokenDto> = listOf(),
    val tokSel: Int = 0,
    val tokLabelField: TextField = TextField(),
    val tokDaysField: TextField = TextField("90"),
    val tokFocus: Int = 0,
    val shownToken: String = "",
    // A submit is on its way (the form or b on Builds): a second submit sends nothing until its answer (RepoForm.kt, RepoTokens.kt).
    val submitting: Boolean = false,
)

// What the handlers share besides the state: the API (replaced after a login), the live feed of the open run and a session counter that
// tells the messages of an old run view from the current one. Only the update goroutine writes feed and session.
class TuiEnv(
    var api: TuiApi,
    val connect: (Credentials) -> TuiApi,
    val login: (String, String, String) -> TokenResponse,
    val save: (Credentials) -> Unit,
    // The Dashboard refresh interval; 0 turns the polling off (the headless tests).
    val pollMs: Long = DASH_POLL_MS,
) {
    // The poll chain of the open Dashboard: a tick of an older chain is dropped.
    var dashPoll: Long = 0

    var feed: RunFeed? = null
    var session: Long = 0

    // The live feed of the open build log; the counter tells its batches from those of a closed view.
    var buildFeed: RunFeed? = null
    var buildSession: Long = 0
}

// The real env: HttpApi, POST /api/auth/token and the credentials file.
fun realTuiEnv(creds: Credentials): TuiEnv = TuiEnv(
    HttpApi(creds.url, creds.token),
    { c -> HttpApi(c.url, c.token) },
    { url, user, pw -> requestToken(url, user, pw, "genki tui") },
    { c -> writeCredentials(c) },
)

// Messages of the commands.
class Connected(val user: String, val admin: Boolean)
class NeedLogin(val reason: String)
class LoggedIn(val creds: Credentials, val user: String, val admin: Boolean)
class ReposLoaded(val rows: List<RepoRow>)
class RunsLoaded(val repoId: Long, val runs: List<RunDto>)
class RunStarted(val run: RunDto)
class SecretsLoaded(val rows: List<SecretDto>)
class BindingsLoaded(val repoId: Long, val rows: List<BindableSecretDto>)
class TriggersLoaded(val repoId: Long, val rows: List<TriggerDto>)
class BuildsLoaded(val repoId: Long, val rows: List<AgentDto>)
class BuildLogLoaded(val buildId: Long, val log: AgentLogDto)
class BuildBatch(val session: Long, val batch: MessageBatch)
class AnswerFailed(val text: String)
class Notice(val text: String)
class Failed(val text: String)
class FeedBatch(val session: Long, val batch: MessageBatch)
class RvTick(val session: Long, val nowMs: Long)
class RunHistory(val session: Long, val avgMs: Long)

// A command that calls the API: a 401 means the token is no good (Login), any other failure becomes Failed (shown on the screen).
fun apiCmd(block: () -> Any?): Cmd? = cmd {
    try {
        block()
    } catch (e: ApiError) {
        if (e.status == 401) NeedLogin("not logged in: " + (e.message ?: "")) else Failed(e.message ?: "request failed")
    } catch (e: Exception) {
        Failed(e.message ?: "request failed")
    }
}

fun connectCmd(env: TuiEnv, creds: Credentials): Cmd? = apiCmd {
    env.api = env.connect(creds)
    val me = env.api.me()
    Connected(me.user, me.isAdmin)
}

fun loadReposCmd(env: TuiEnv): Cmd? = apiCmd { ReposLoaded(env.api.repos()) }

fun loadRunsCmd(env: TuiEnv, repoId: Long): Cmd? = apiCmd { RunsLoaded(repoId, env.api.runs(repoId)) }

fun loadTriggersCmd(env: TuiEnv, repoId: Long): Cmd? = apiCmd { TriggersLoaded(repoId, env.api.triggers(repoId)) }

fun loadBuildsCmd(env: TuiEnv, repoId: Long): Cmd? = apiCmd { BuildsLoaded(repoId, env.api.builds(repoId)) }

fun loadBuildLogCmd(env: TuiEnv, repoId: Long, buildId: Long): Cmd? = apiCmd { BuildLogLoaded(buildId, env.api.buildLog(repoId, buildId)) }

fun buildFeedCmd(feed: RunFeed, session: Long): Cmd? = cmd { BuildBatch(session, receiveBatch(feed.events)) }

fun loadSecretsCmd(env: TuiEnv): Cmd? = apiCmd { SecretsLoaded(env.api.secrets()) }

fun loadBindingsCmd(env: TuiEnv, repoId: Long): Cmd? = apiCmd { BindingsLoaded(repoId, env.api.bindable(repoId)) }

// The pump of the open run: waits for the next messages of the feed. One in flight, started again after each batch.
fun feedCmd(feed: RunFeed, session: Long): Cmd? = cmd { FeedBatch(session, receiveBatch(feed.events)) }

fun rvTickCmd(session: Long): Cmd? = after(Millisecond * 250) { RvTick(session, now().unixMilli()) }

// "k=v k2=v2" -> map; a word without = is an error (the handler's exception becomes the banner and the form stays).
fun parseParamsText(t: String): Map<String, String> {
    val out = mutableMapOf<String, String>()
    for (w in t.split(" ")) {
        if (w == "") continue
        val e = w.indexOf("=")
        if (e <= 0) throw Exception("params are k=v pairs separated by spaces, got: " + w)
        out[w.substring(0, e)] = w.substring(e + 1)
    }
    return out.toMap()
}

fun tuiModel(env: TuiEnv, initial: TuiState): TuiModel = tuiApp(initial) {
    start { s -> if (s.screen == Screen.CONNECT) connectCmd(env, s.creds) else none() }
    onKey { s, k -> onTuiKey(env, s, k) }
    on<WindowSizeMsg> { s, m -> Pair(s.copy(width = m.width, height = m.height, rv = withSize(s.rv, m.width, m.height)), none()) }
    on<Connected> { s, m -> openDashboard(env, s.copy(user = m.user, admin = m.admin)) }
    on<NeedLogin> { s, m -> Pair(toLogin(s, m.reason), none()) }
    on<LoggedIn> { s, m ->
        openDashboard(env, s.copy(creds = m.creds, user = m.user, admin = m.admin, passField = TextField("", true)))
    }
    on<DashLoaded> { s, m ->
        if (m.poll != env.dashPoll || s.screen != Screen.DASHBOARD) {
            Pair(s, none())
        } else {
            Pair(s.copy(repos = m.rows, dash = m.data, busy = "", notice = m.warning, dashSel = clampDashSel(s, m.rows.size, m.data)), dashNextCmd(env, m.poll))
        }
    }
    on<DashFailed> { s, m ->
        if (m.poll != env.dashPoll || s.screen != Screen.DASHBOARD) Pair(s, none()) else Pair(s.copy(busy = "", notice = m.text), dashNextCmd(env, m.poll))
    }
    on<DashTick> { s, m -> if (m.poll != env.dashPoll || s.screen != Screen.DASHBOARD) Pair(s, none()) else Pair(s, loadDashCmd(env, m.poll, s.admin)) }
    on<RunHistory> { s, m -> if (m.session != env.session) Pair(s, none()) else Pair(s.copy(rv = s.rv.copy(avgMs = m.avgMs)), none()) }
    on<ReposLoaded> { s, m -> Pair(s.copy(repos = m.rows, repoSel = clamp(s.repoSel, m.rows.size), busy = ""), none()) }
    on<RunsLoaded> { s, m ->
        if (s.screen == Screen.RUNS && s.repo.id == m.repoId) Pair(s.copy(runs = m.runs, runSel = clamp(s.runSel, m.runs.size), busy = ""), none()) else Pair(s, none())
    }
    on<RunStarted> { s, m -> openRun(env, s.copy(busy = "", rvBack = Screen.RUNS), m.run) }
    on<SecretsLoaded> { s, m ->
        // From the add form: the secret is stored, the form is closed and the value leaves the state.
        val fromForm = s.screen == Screen.SECRET_ADD
        Pair(
            s.copy(
                secrets = m.rows, secretSel = clamp(s.secretSel, m.rows.size), busy = "", confirmDelete = false,
                screen = if (fromForm) Screen.SECRETS else s.screen,
                nameField = if (fromForm) TextField() else s.nameField, valueField = if (fromForm) TextField("", true) else s.valueField,
                scopeField = if (fromForm) TextField() else s.scopeField,
            ),
            none(),
        )
    }
    on<BindingsLoaded> { s, m ->
        if (s.screen == Screen.BINDINGS && s.repo.id == m.repoId) Pair(s.copy(bindRows = m.rows, bindSel = clamp(s.bindSel, m.rows.size), busy = ""), none()) else Pair(s, none())
    }
    on<TriggersLoaded> { s, m ->
        // From the add form: the trigger is stored and the form closes.
        if ((s.screen == Screen.TRIGGERS || s.screen == Screen.TRIGGER_ADD) && s.repo.id == m.repoId) {
            Pair(s.copy(triggers = m.rows, trigSel = clamp(s.trigSel, m.rows.size), busy = "", screen = Screen.TRIGGERS, confirmDelete = false), none())
        } else {
            Pair(s, none())
        }
    }
    on<BuildsLoaded> { s, m ->
        if (s.screen == Screen.BUILDS && s.repo.id == m.repoId) Pair(s.copy(builds = m.rows, buildSel = clamp(s.buildSel, m.rows.size), busy = ""), none()) else Pair(s, none())
    }
    on<BuildLogLoaded> { s, m ->
        // The whole log replaces the lines (also the reload after a final status); it keeps the status the live feed has if that is newer.
        if (s.screen == Screen.BUILDLOG && s.build.id == m.buildId) {
            val lines = splitLog(m.log.log)
            Pair(s.copy(blLines = lines, blStatus = m.log.status, blTruncated = m.log.truncated, busy = "", build = s.build.copy(status = m.log.status, error = m.log.error)), none())
        } else {
            Pair(s, none())
        }
    }
    on<BuildBatch> { s, m ->
        if (m.session != env.buildSession || s.screen != Screen.BUILDLOG) {
            Pair(s, none())
        } else {
            val (next, reload) = reduceBuildLog(s, m.batch.messages)
            val f = env.buildFeed
            val pump = if (f == null || buildIsFinal(next.blStatus)) none() else buildFeedCmd(f, m.session)
            Pair(next, if (reload) batch(pump, loadBuildLogCmd(env, s.repo.id, s.build.id)) else pump)
        }
    }
    on<AnswerFailed> { s, m -> Pair(s.copy(rv = unsendInputs(s.rv), notice = m.text), none()) }
    on<PasteMsg> { s, m -> pasteInto(s, m.content) }
    on<RepoSaved> { s, m -> onRepoSaved(env, s, m) }
    on<BuildStarted> { s, m -> onBuildStarted(env, s, m) }
    on<TokensLoaded> { s, m -> onTokensLoaded(s, m) }
    on<TokenCreated> { s, m -> onTokenCreated(s, m) }
    on<Notice> { s, m -> Pair(s.copy(notice = m.text), none()) }
    on<Failed> { s, m -> Pair(s.copy(busy = "", notice = m.text, submitting = false), none()) }
    on<FeedBatch> { s, m ->
        if (m.session != env.session || !runViewLive(s)) {
            Pair(s, none())
        } else {
            val next = reduceAll(s.rv, m.batch.messages)
            // After the run's end the source has nothing more to say, so the pump stops (the same rule as RunView's own).
            val f = env.feed
            Pair(s.copy(rv = next), if (next.runStatus != "" || f == null) none() else feedCmd(f, m.session))
        }
    }
    on<RvTick> { s, m ->
        if (m.session != env.session || !runViewLive(s)) {
            Pair(s, none())
        } else {
            Pair(s.copy(rv = withClock(s.rv, m.nowMs)), if (s.rv.runStatus == "") rvTickCmd(m.session) else none())
        }
    }
    render { s -> renderTui(s) }
}

// The run view keeps reading its feed while the build log it opened is on top.
fun runViewLive(s: TuiState): Boolean = s.screen == Screen.RUNVIEW || (s.screen == Screen.BUILDLOG && s.blBack == Screen.RUNVIEW)

// The id of the build a run waits for: the run has an agent build, no stage has appeared yet and it has not ended.
fun waitingBuildId(s: TuiState): Long? {
    val id = if (s.rv.agentBuildId > 0L) s.rv.agentBuildId else (s.run.agentBuildId ?: return null)
    if (s.rv.stages.isNotEmpty() || s.rv.runStatus != "") return null
    val status = if (s.rv.liveStatus != "") s.rv.liveStatus else s.run.status
    if (status != "Queued" && status != "Preparing") return null
    return id
}

// A viewer of the repo (spec 07): the maintainer keys are not offered and not sent. An unknown role ("") is not a viewer: the server decides.
fun isViewer(repo: RepoDto): Boolean = repo.role == "viewer"

fun viewerNotice(what: String): String = "viewers cannot " + what + " (maintainer role needed)"

fun clamp(i: Int, n: Int): Int = if (n == 0) 0 else if (i >= n) n - 1 else if (i < 0) 0 else i

fun toLogin(s: TuiState, reason: String): TuiState {
    val url = if (s.urlField.value != "") s.urlField.value else s.creds.url
    return s.copy(
        screen = Screen.LOGIN, busy = "", notice = reason, urlField = TextField(url), loginFocus = if (url == "") 0 else 1,
        passField = TextField("", true), shownToken = "", repoCredField = TextField("", true), submitting = false,
    )
}

// The menu (spec 09, P8): 1 Dashboard, 2 Repos, 3 Secrets (admin) from every list screen; forms, the RunView and the build log keep their keys.
fun menuKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?>? {
    val menuScreens = listOf(Screen.DASHBOARD, Screen.REPOS, Screen.RUNS, Screen.SECRETS, Screen.BINDINGS, Screen.TRIGGERS, Screen.BUILDS, Screen.TOKENS)
    if (!menuScreens.contains(s.screen) || s.confirmDelete) return null
    if (k == "1" && s.screen != Screen.DASHBOARD) return openDashboard(env, s)
    if (k == "2" && s.screen != Screen.REPOS) {
        env.dashPoll = env.dashPoll + 1
        return Pair(s.copy(screen = Screen.REPOS, busy = "loading repos…", notice = ""), loadReposCmd(env))
    }
    if (k == "3" && s.screen != Screen.SECRETS) {
        if (!s.admin) return Pair(s.copy(notice = "secrets are managed by admins"), none())
        env.dashPoll = env.dashPoll + 1
        return Pair(s.copy(screen = Screen.SECRETS, secrets = listOf(), secretSel = 0, confirmDelete = false, busy = "loading secrets…", notice = ""), loadSecretsCmd(env))
    }
    return null
}

// The selections of the Dashboard kept inside the new lists.
fun clampDashSel(s: TuiState, repos: Int, d: DashData): List<Int> {
    val jobs = d.runs.filter { r -> isActiveRun(r.status) }.size
    return listOf(clamp(dashSelOf(s, P_JOBS), jobs), clamp(dashSelOf(s, P_REPOS), repos), clamp(dashSelOf(s, P_AGENTS), d.agents.size), clamp(dashSelOf(s, P_RECENT), d.runs.size))
}

fun onTuiKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> = menuKey(env, s, k) ?: screenKey(env, s, k)

fun screenKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> = when (s.screen) {
    Screen.DASHBOARD -> dashboardKey(env, s, k)
    Screen.CONNECT -> connectKey(env, s, k)
    Screen.LOGIN -> loginKey(env, s, k)
    Screen.REPOS -> reposKey(env, s, k)
    Screen.RUNS -> runsKey(env, s, k)
    Screen.START -> startKey(env, s, k)
    Screen.RUNVIEW -> runViewKey(env, s, k)
    Screen.SECRETS -> secretsKey(env, s, k)
    Screen.SECRET_ADD -> secretAddKey(env, s, k)
    Screen.BINDINGS -> bindingsKey(env, s, k)
    Screen.TRIGGERS -> triggersKey(env, s, k)
    Screen.TRIGGER_ADD -> triggerAddKey(env, s, k)
    Screen.BUILDS -> buildsKey(env, s, k)
    Screen.BUILDLOG -> buildLogKey(env, s, k)
    Screen.REPO_FORM -> repoFormKey(env, s, k)
    Screen.TOKENS -> tokensKey(env, s, k)
    Screen.TOKEN_ADD -> tokenAddKey(env, s, k)
    Screen.TOKEN_SHOWN -> tokenShownKey(env, s, k)
}

fun moveSel(sel: Int, n: Int, k: String): Int {
    if (k == "j" || k == "down") return clamp(sel + 1, n)
    if (k == "k" || k == "up") return clamp(sel - 1, n)
    return sel
}

fun connectKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "q" || k == "ctrl+c") return Pair(s, quit())
    if (k == "r") return Pair(s.copy(busy = "connecting…", notice = ""), connectCmd(env, s.creds))
    if (k == "l") return Pair(toLogin(s, ""), none())
    return Pair(s, none())
}

fun loginKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (k == "tab" || k == "down") return Pair(s.copy(loginFocus = (s.loginFocus + 1) % 3), none())
    if (k == "shift+tab" || k == "up") return Pair(s.copy(loginFocus = (s.loginFocus + 2) % 3), none())
    if (k == "enter") {
        if (s.loginFocus < 2) return Pair(s.copy(loginFocus = s.loginFocus + 1), none())
        val url = s.urlField.value.trimEnd('/')
        val user = s.userField.value
        val pw = s.passField.value
        if (url == "" || user == "" || pw == "") return Pair(s.copy(notice = "url, username and password are required"), none())
        return Pair(s.copy(busy = "logging in…", notice = ""), loginCmd(env, url, user, pw))
    }
    if (s.loginFocus == 0) return Pair(s.copy(urlField = s.urlField.press(k)), none())
    if (s.loginFocus == 1) return Pair(s.copy(userField = s.userField.press(k)), none())
    return Pair(s.copy(passField = s.passField.press(k)), none())
}

// POST /api/auth/token, then the credentials file (0600) and the new API client. The token only travels in the LoggedIn message.
fun loginCmd(env: TuiEnv, url: String, user: String, pw: String): Cmd? = cmd {
    try {
        val t = env.login(url, user, pw)
        val c = Credentials(url, t.token, t.user)
        env.save(c)
        env.api = env.connect(c)
        LoggedIn(c, t.user, t.isAdmin)
    } catch (e: Exception) {
        Failed(e.message ?: "login failed")
    }
}

fun reposKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (k == "q") return openDashboard(env, s)
    if (k == "r") return Pair(s.copy(busy = "loading repos…", notice = ""), loadReposCmd(env))
    if (k == "s") {
        // The server enforces it too (403); the screen just does not open for a user who is not an admin.
        if (!s.admin) return Pair(s.copy(notice = "secrets are managed by admins"), none())
        return Pair(s.copy(screen = Screen.SECRETS, secrets = listOf(), secretSel = 0, confirmDelete = false, busy = "loading secrets…", notice = ""), loadSecretsCmd(env))
    }
    if (k == "b") {
        if (s.repos.isEmpty()) return Pair(s, none())
        val repo = s.repos[s.repoSel].repo
        if (isViewer(repo)) return Pair(s.copy(notice = viewerNotice("bind secrets")), none())
        return Pair(s.copy(screen = Screen.BINDINGS, repo = repo, bindRows = listOf(), bindSel = 0, busy = "loading secrets…", notice = ""), loadBindingsCmd(env, repo.id))
    }
    if (k == "t") {
        if (s.repos.isEmpty()) return Pair(s, none())
        val repo = s.repos[s.repoSel].repo
        return Pair(s.copy(screen = Screen.TRIGGERS, repo = repo, triggers = listOf(), trigSel = 0, confirmDelete = false, busy = "loading triggers…", notice = ""), loadTriggersCmd(env, repo.id))
    }
    if (k == "a") {
        if (s.repos.isEmpty()) return Pair(s, none())
        val repo = s.repos[s.repoSel].repo
        return Pair(s.copy(screen = Screen.BUILDS, repo = repo, builds = listOf(), buildSel = 0, busy = "loading agent builds…", notice = ""), loadBuildsCmd(env, repo.id))
    }
    if (k == "n") {
        // The server enforces it too (403); the form does not open for a user who is not an admin.
        if (!s.admin) return Pair(s.copy(notice = "repos are added by admins"), none())
        return openRepoAdd(s)
    }
    if (k == "e") {
        if (!s.admin) return Pair(s.copy(notice = "repos are edited by admins"), none())
        return openRepoEdit(s)
    }
    if (k == "o") return openTokens(env, s)
    if (k == "enter") {
        if (s.repos.isEmpty()) return Pair(s, none())
        val repo = s.repos[s.repoSel].repo
        return Pair(s.copy(screen = Screen.RUNS, repo = repo, runs = listOf(), runSel = 0, busy = "loading runs…", notice = ""), loadRunsCmd(env, repo.id))
    }
    return Pair(s.copy(repoSel = moveSel(s.repoSel, s.repos.size, k)), none())
}

fun runsKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (k == "q") return Pair(s.copy(screen = Screen.REPOS, notice = "", busy = "loading repos…"), loadReposCmd(env))
    if (k == "r") return Pair(s.copy(busy = "loading runs…", notice = ""), loadRunsCmd(env, s.repo.id))
    if (k == "enter" && s.runs.isNotEmpty()) return openRun(env, s.copy(rvBack = Screen.RUNS), s.runs[s.runSel])
    if (k == "n") {
        if (isViewer(s.repo)) return Pair(s.copy(notice = viewerNotice("start runs")), none())
        return Pair(s.copy(screen = Screen.START, refField = TextField(s.repo.defaultBranch), paramsField = TextField(), startFocus = 0, notice = ""), none())
    }
    if (k == "enter") {
        if (s.runs.isEmpty()) return Pair(s, none())
        return openRun(env, s, s.runs[s.runSel])
    }
    return Pair(s.copy(runSel = moveSel(s.runSel, s.runs.size, k)), none())
}

fun startKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (k == "esc") return Pair(s.copy(screen = Screen.RUNS, notice = "", busy = ""), none())
    if (k == "tab" || k == "down" || k == "shift+tab" || k == "up") return Pair(s.copy(startFocus = 1 - s.startFocus), none())
    if (k == "enter") {
        if (s.startFocus == 0) return Pair(s.copy(startFocus = 1), none())
        // A bad params text throws: the form stays and the banner says why.
        val params = parseParamsText(s.paramsField.value)
        val ref = s.refField.value
        val repoId = s.repo.id
        return Pair(s.copy(busy = "starting run…", notice = ""), apiCmd { RunStarted(env.api.startRun(repoId, ref, params)) })
    }
    if (s.startFocus == 0) return Pair(s.copy(refField = s.refField.press(k)), none())
    return Pair(s.copy(paramsField = s.paramsField.press(k)), none())
}

// Secrets screen (admin): j/k move, a add or replace, d delete (asks y/n), r reload, q back to Repos.
fun secretsKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (s.confirmDelete) {
        val sec = s.secrets[s.secretSel]
        if (k == "y") {
            return Pair(s.copy(confirmDelete = false, busy = "deleting…", notice = ""), apiCmd {
                env.api.deleteSecret(sec.name, sec.repoId)
                SecretsLoaded(env.api.secrets())
            })
        }
        return Pair(s.copy(confirmDelete = false), none())
    }
    if (k == "q") return Pair(s.copy(screen = Screen.REPOS, notice = "", busy = ""), none())
    if (k == "r") return Pair(s.copy(busy = "loading secrets…", notice = ""), loadSecretsCmd(env))
    if (k == "a") {
        return Pair(s.copy(screen = Screen.SECRET_ADD, nameField = TextField(), valueField = TextField("", true), scopeField = TextField(), secretFocus = 0, notice = ""), none())
    }
    if (k == "d") {
        if (s.secrets.isEmpty()) return Pair(s, none())
        return Pair(s.copy(confirmDelete = true, notice = ""), none())
    }
    return Pair(s.copy(secretSel = moveSel(s.secretSel, s.secrets.size, k)), none())
}

// The add / replace form: name, value (masked), scope (a repo name, empty = global). enter moves on and submits on the last field.
fun secretAddKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (k == "esc") return Pair(s.copy(screen = Screen.SECRETS, valueField = TextField("", true), notice = "", busy = ""), none())
    if (k == "tab" || k == "down") return Pair(s.copy(secretFocus = (s.secretFocus + 1) % 3), none())
    if (k == "shift+tab" || k == "up") return Pair(s.copy(secretFocus = (s.secretFocus + 2) % 3), none())
    if (k == "enter") {
        if (s.secretFocus < 2) return Pair(s.copy(secretFocus = s.secretFocus + 1), none())
        val name = s.nameField.value
        val value = s.valueField.value
        if (name == "" || value == "") return Pair(s.copy(notice = "name and value are required"), none())
        var scope: Long? = null
        val scopeName = s.scopeField.value
        if (scopeName != "") {
            for (r in s.repos) {
                if (r.repo.name == scopeName) scope = r.repo.id
            }
            if (scope == null) return Pair(s.copy(notice = "no repo named " + scopeName), none())
        }
        val repoId = scope
        return Pair(s.copy(busy = "saving…", notice = ""), apiCmd {
            env.api.putSecret(name, value, repoId)
            SecretsLoaded(env.api.secrets())
        })
    }
    if (s.secretFocus == 0) return Pair(s.copy(nameField = s.nameField.press(k)), none())
    if (s.secretFocus == 1) return Pair(s.copy(valueField = s.valueField.press(k)), none())
    return Pair(s.copy(scopeField = s.scopeField.press(k)), none())
}

// Bindings of one repo (maintainer): space binds or unbinds the selected secret by name.
fun bindingsKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (k == "q" || k == "esc") return Pair(s.copy(screen = Screen.REPOS, notice = "", busy = ""), none())
    if (k == "r") return Pair(s.copy(busy = "loading secrets…", notice = ""), loadBindingsCmd(env, s.repo.id))
    if (k == "space" || k == "enter") {
        if (s.bindRows.isEmpty()) return Pair(s, none())
        val row = s.bindRows[s.bindSel]
        val repoId = s.repo.id
        return Pair(s.copy(busy = if (row.bound) "unbinding…" else "binding…", notice = ""), apiCmd {
            if (row.bound) env.api.unbind(repoId, row.name) else env.api.bind(repoId, row.name)
            BindingsLoaded(repoId, env.api.bindable(repoId))
        })
    }
    return Pair(s.copy(bindSel = moveSel(s.bindSel, s.bindRows.size, k)), none())
}

// Triggers of one repo: j/k move, a add, space enable / disable, d delete (asks y/n), r reload, q back. The server enforces the roles (403 = notice).
fun triggersKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    val repoId = s.repo.id
    if (s.confirmDelete) {
        val t = s.triggers[s.trigSel]
        if (k == "y") {
            return Pair(s.copy(confirmDelete = false, busy = "deleting…", notice = ""), apiCmd {
                env.api.deleteTrigger(repoId, t.id)
                TriggersLoaded(repoId, env.api.triggers(repoId))
            })
        }
        return Pair(s.copy(confirmDelete = false), none())
    }
    if (k == "q") return Pair(s.copy(screen = Screen.REPOS, notice = "", busy = ""), none())
    if (k == "r") return Pair(s.copy(busy = "loading triggers…", notice = ""), loadTriggersCmd(env, repoId))
    if (isViewer(s.repo) && (k == "a" || k == "space" || k == "enter" || k == "d")) return Pair(s.copy(notice = viewerNotice("change triggers")), none())
    if (k == "a") {
        return Pair(
            s.copy(screen = Screen.TRIGGER_ADD, trigKindField = TextField("poll"), trigSpecField = TextField(s.repo.defaultBranch), trigIntervalField = TextField("60"), trigParamsField = TextField(), trigFocus = 0, notice = ""),
            none(),
        )
    }
    if (k == "space" || k == "enter") {
        if (s.triggers.isEmpty()) return Pair(s, none())
        val t = s.triggers[s.trigSel]
        return Pair(s.copy(busy = if (t.enabled) "disabling…" else "enabling…", notice = ""), apiCmd {
            env.api.setTriggerEnabled(repoId, t.id, !t.enabled)
            TriggersLoaded(repoId, env.api.triggers(repoId))
        })
    }
    if (k == "d") {
        if (s.triggers.isEmpty()) return Pair(s, none())
        return Pair(s.copy(confirmDelete = true, notice = ""), none())
    }
    return Pair(s.copy(trigSel = moveSel(s.trigSel, s.triggers.size, k)), none())
}

// The add form: kind (poll | cron), spec, interval (poll only), params. enter moves on and submits on the last field; a bad value throws
// and the banner says why (the form stays), as does a refusal of the server.
fun triggerAddKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (k == "esc") return Pair(s.copy(screen = Screen.TRIGGERS, notice = "", busy = ""), none())
    if (k == "tab" || k == "down") return Pair(s.copy(trigFocus = (s.trigFocus + 1) % 4), none())
    if (k == "shift+tab" || k == "up") return Pair(s.copy(trigFocus = (s.trigFocus + 3) % 4), none())
    if (k == "enter") {
        if (s.trigFocus < 3) return Pair(s.copy(trigFocus = s.trigFocus + 1), none())
        val kind = s.trigKindField.value
        if (kind != "poll" && kind != "cron") return Pair(s.copy(notice = "kind is poll or cron"), none())
        val spec = s.trigSpecField.value
        if (spec == "") return Pair(s.copy(notice = "spec is required (a branch glob, or a 5-field cron expression)"), none())
        var interval = 0L
        if (kind == "poll") {
            try {
                interval = s.trigIntervalField.value.toLong()
            } catch (e: Exception) {
                return Pair(s.copy(notice = "interval is a number of seconds"), none())
            }
        }
        val params = parseParamsText(s.trigParamsField.value)
        val repoId = s.repo.id
        return Pair(s.copy(busy = "saving…", notice = ""), apiCmd {
            env.api.createTrigger(repoId, kind, spec, interval, params)
            TriggersLoaded(repoId, env.api.triggers(repoId))
        })
    }
    if (s.trigFocus == 0) return Pair(s.copy(trigKindField = s.trigKindField.press(k)), none())
    if (s.trigFocus == 1) return Pair(s.copy(trigSpecField = s.trigSpecField.press(k)), none())
    if (s.trigFocus == 2) return Pair(s.copy(trigIntervalField = s.trigIntervalField.press(k)), none())
    return Pair(s.copy(trigParamsField = s.trigParamsField.press(k)), none())
}

// Agent builds of one repo: j/k move, enter opens the log, r reload, q back.
fun buildsKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (k == "q") return Pair(s.copy(screen = Screen.REPOS, notice = "", busy = ""), none())
    if (k == "r") return Pair(s.copy(busy = "loading agent builds…", notice = ""), loadBuildsCmd(env, s.repo.id))
    if (k == "b") {
        // Build now is the maintainer's key (spec 09): a viewer gets a notice, the server would refuse it too.
        if (isViewer(s.repo)) return Pair(s.copy(notice = viewerNotice("build agents")), none())
        // A build that is being asked for is not asked again: a second b sends nothing until the answer is in.
        if (s.submitting) return Pair(s, none())
        return Pair(s.copy(busy = "starting build…", notice = "", submitting = true), buildNowCmd(env, s.repo))
    }
    if (k == "enter") {
        if (s.builds.isEmpty()) return Pair(s, none())
        return openBuildLog(env, s, s.builds[s.buildSel], Screen.BUILDS)
    }
    return Pair(s.copy(buildSel = moveSel(s.buildSel, s.builds.size, k)), none())
}

// Opens the log of a build: the live feed first (so no line is missed), then the whole log so far. back is where q returns to.
fun openBuildLog(env: TuiEnv, s: TuiState, b: AgentDto, back: Screen): Pair<TuiState, Cmd?> {
    env.buildFeed?.stop()
    env.buildSession = env.buildSession + 1
    val sess = env.buildSession
    var pump: Cmd? = none()
    if (!buildIsFinal(b.status)) {
        val feed = env.api.openBuildFeed(b.id)
        env.buildFeed = feed
        pump = buildFeedCmd(feed, sess)
    } else {
        env.buildFeed = null
    }
    return Pair(
        s.copy(screen = Screen.BUILDLOG, build = b, blLines = listOf(), blStatus = b.status, blTruncated = false, blTop = 0, blFollow = true, blBack = back, busy = "loading build log…", notice = ""),
        batch(pump, loadBuildLogCmd(env, s.repo.id, b.id)),
    )
}

// j/k and pgup/pgdn scroll (and hold the view), f follows the end, q goes back to where the log was opened from.
fun buildLogKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (k == "q" || k == "esc") {
        env.buildFeed?.stop()
        env.buildFeed = null
        env.buildSession = env.buildSession + 1
        val back = s.blBack
        if (back == Screen.DASHBOARD) return openDashboard(env, s.copy(blLines = listOf()))
        return Pair(s.copy(screen = back, blLines = listOf(), notice = "", busy = if (back == Screen.BUILDS) "loading agent builds…" else ""), if (back == Screen.BUILDS) loadBuildsCmd(env, s.repo.id) else none())
    }
    if (k == "f") return Pair(s.copy(blFollow = true), none())
    val page = buildLogRows(s)
    val maxTop = if (s.blLines.size > page) s.blLines.size - page else 0
    val cur = if (s.blFollow) maxTop else s.blTop
    var top = cur
    if (k == "j" || k == "down") top = cur + 1
    if (k == "k" || k == "up") top = cur - 1
    if (k == "pgdown") top = cur + page
    if (k == "pgup") top = cur - page
    if (k == "g" || k == "home") top = 0
    if (top == cur && !(k == "j" || k == "k" || k == "up" || k == "down")) return Pair(s, none())
    if (top < 0) top = 0
    if (top > maxTop) top = maxTop
    return Pair(s.copy(blTop = top, blFollow = top >= maxTop), none())
}


// A log text as lines, without the trailing empty one.
fun splitLog(t: String): List<String> {
    if (t == "") return listOf()
    val parts = t.split("\n")
    return if (parts[parts.size - 1] == "") parts.dropLast(1) else parts
}

const val BUILD_LOG_CAP = 5000

// The messages of the build feed applied to the state; true when the whole log should be loaded again (the build became final).
fun reduceBuildLog(s: TuiState, msgs: List<genki.protocol.Message>): Pair<TuiState, Boolean> {
    var lines = s.blLines
    var status = s.blStatus
    var reload = false
    val added = mutableListOf<String>()
    for (m in msgs) {
        if (m is Log) {
            if (m.stage == "build" || m.stage == "sentinel") added.add(m.line)
            if (m.stage == "status") status = m.stream
        } else if (m is RunEnd) {
            reload = true
        }
    }
    if (added.isNotEmpty()) {
        lines = lines + added
        if (lines.size > BUILD_LOG_CAP) lines = lines.drop(lines.size - BUILD_LOG_CAP)
    }
    return Pair(s.copy(blLines = lines, blStatus = status), reload)
}

// Opens the RunView of a run: the WebSocket feed, the clock and the pump.
fun openRun(env: TuiEnv, s: TuiState, run: RunDto): Pair<TuiState, Cmd?> {
    env.feed?.stop()
    val feed = env.api.openFeed(s.repo, run)
    env.feed = feed
    env.session = env.session + 1
    val sess = env.session
    val t = now().unixMilli()
    // The header starts from what the list knows of the run (the snapshot then brings the current state): Queued reads 0:00, not the time since the view opened.
    val rv = RunViewState(
        pipeline = s.repo.name + " #" + run.number.toString(), clockMs = t, runStartMs = if (run.startedAt > 0L) run.startedAt else t,
        width = s.width, height = s.height,
        liveStatus = run.status, runError = run.error, agentBuildId = run.agentBuildId ?: 0L, startedAt = run.startedAt, finishedAt = run.finishedAt,
        ref = run.ref, commitSha = run.commitSha, params = run.params, canWrite = !isViewer(s.repo),
    )
    // The expected duration (spec 09 Panels): the average of the repo's last succeeded runs, loaded beside the feed.
    val repoId = s.repo.id
    val history = apiCmd { RunHistory(sess, averageRunMs(env.api.runs(repoId), run.id)) }
    return Pair(s.copy(screen = Screen.RUNVIEW, run = run, rv = rv, notice = "", busy = ""), batch(rvTickCmd(sess), feedCmd(feed, sess), history))
}

// q (and ctrl+c after the end) leaves the view and stops the feed; the Runs list is loaded again. c / ctrl+c cancel a run that is going.
// Everything else is the RunView's own key handling (genki.tui). While `/` search is typing, every key belongs to it.
fun runViewKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    val rv = s.rv
    if (!rv.searching) {
        if (k == "q" || (k == "ctrl+c" && (rv.runStatus != "" || !rv.canWrite))) {
            env.feed?.stop()
            env.feed = null
            env.session = env.session + 1
            if (s.rvBack == Screen.DASHBOARD) return openDashboard(env, s.copy(rv = RunViewState()))
            return Pair(s.copy(screen = Screen.RUNS, rv = RunViewState(), busy = "loading runs…", notice = ""), loadRunsCmd(env, s.repo.id))
        }
        val waiting = waitingBuildId(s)
        if (k == "l" && waiting != null) {
            val b = AgentDto(id = waiting, repoId = s.repo.id, status = "Building")
            return openBuildLog(env, s, b, Screen.RUNVIEW)
        }
        if ((k == "c" || k == "ctrl+c") && rv.runStatus == "" && rv.canWrite) {
            val repoId = s.repo.id
            val number = s.run.number
            return Pair(s, apiCmd {
                env.api.cancel(repoId, number)
                Notice("cancel requested")
            })
        }
    }
    // y / n answer an open input request: the post is the command of this key press (the bar goes when the Sentinel says input.answered).
    var post: Cmd? = null
    val repoId = s.repo.id
    val number = s.run.number
    val (next, c) = handleKey(rv, k, { }, { id, approve ->
        post = cmd {
            try {
                env.api.answerInput(repoId, number, id, approve)
                // no message: the bar says "answering…" and goes when the Sentinel publishes input.answered
                null
            } catch (e: Exception) {
                AnswerFailed(e.message ?: "answer failed")
            }
        }
    })
    return Pair(s.copy(rv = next), post ?: c)
}

// Bracketed paste (spec 09 Paste, P9-03): the text goes into the focused field of the form on screen as one insert, never as keys. Only a form
// takes it: any other screen does nothing. Trailing line breaks are cut; a text that still holds a line break or another control character
// (a tab, an ESC) is refused with a notice that does not hold the text.
fun pasteInto(s: TuiState, pasted: String): Pair<TuiState, Cmd?> {
    if (!isFormScreen(s.screen)) return Pair(s, none())
    var t = pasted
    while (t.endsWith("\n") || t.endsWith("\r")) t = t.substring(0, t.length - 1)
    if (hasControl(t)) return Pair(s.copy(notice = "a paste with a line break or a control character inside is refused: a field holds one line of text"), none())
    if (t == "") return Pair(s, none())
    return Pair(pasteTarget(s, t), none())
}

fun isFormScreen(screen: Screen): Boolean =
    screen == Screen.LOGIN || screen == Screen.START || screen == Screen.SECRET_ADD || screen == Screen.TRIGGER_ADD || screen == Screen.REPO_FORM || screen == Screen.TOKEN_ADD

// True when t holds a control character: below U+0020, or U+007F to U+009F.
fun hasControl(t: String): Boolean {
    for (ch in t) {
        if (ch < ' ' || (ch >= '\u007f' && ch <= '\u009f')) return true
    }
    return false
}

// The focused field of the current form gets the text; the screens without a form return s.
fun pasteTarget(s: TuiState, t: String): TuiState {
    if (s.screen == Screen.LOGIN) {
        if (s.loginFocus == 0) return s.copy(urlField = s.urlField.paste(t))
        if (s.loginFocus == 1) return s.copy(userField = s.userField.paste(t))
        return s.copy(passField = s.passField.paste(t))
    }
    if (s.screen == Screen.START) {
        if (s.startFocus == 0) return s.copy(refField = s.refField.paste(t))
        return s.copy(paramsField = s.paramsField.paste(t))
    }
    if (s.screen == Screen.SECRET_ADD) {
        if (s.secretFocus == 0) return s.copy(nameField = s.nameField.paste(t))
        if (s.secretFocus == 1) return s.copy(valueField = s.valueField.paste(t))
        return s.copy(scopeField = s.scopeField.paste(t))
    }
    if (s.screen == Screen.TRIGGER_ADD) {
        if (s.trigFocus == 0) return s.copy(trigKindField = s.trigKindField.paste(t))
        if (s.trigFocus == 1) return s.copy(trigSpecField = s.trigSpecField.paste(t))
        if (s.trigFocus == 2) return s.copy(trigIntervalField = s.trigIntervalField.paste(t))
        return s.copy(trigParamsField = s.trigParamsField.paste(t))
    }
    if (s.screen == Screen.REPO_FORM) return repoFormPaste(s, t)
    if (s.screen == Screen.TOKEN_ADD) return tokenAddPaste(s, t)
    return s
}

// ---- frames

fun errorLine(t: String): String = text(t, style { fg(Palette.error) })

// The notice banner, wrapped to the terminal width (a server message can be long).
fun noticeText(s: TuiState): String = wrapText(s.notice, s.width, style { fg(Palette.error) })

// A help line under a form, wrapped to the terminal width.
fun helpText(s: TuiState, t: String): String = wrapText(t, s.width, style { fg(Palette.muted) })

fun runIcon(status: String): String = when (status) {
    "Succeeded" -> "✓"
    "Failed", "Errored", "TimedOut" -> "✗"
    "Cancelled" -> "⊘"
    "Running", "Preparing" -> "●"
    "WaitingInput" -> "⏸"
    else -> "○"
}

fun statusCell(status: String): String = if (status == "") "-" else runIcon(status) + " " + status

fun shortSha(sha: String): String = if (sha.length > 7) sha.substring(0, 7) else if (sha == "") "-" else sha

fun runDuration(r: RunDto): String {
    if (r.startedAt > 0L && r.finishedAt >= r.startedAt) return fmtDur(r.finishedAt - r.startedAt)
    if (r.startedAt > 0L) return "running"
    return "-"
}

// Who started a run (spec 09 Runs): the trigger kind (poll, cron, plugin:<kind>), else the user id, else "-".
fun startedByCell(r: RunDto): String {
    if (r.triggerKind != "") return r.triggerKind
    if (r.triggerId != null) return "trigger"
    val by = r.startedBy
    return if (by == null) "-" else "user " + by.toString()
}

fun runRow(r: RunDto): List<String> =
    listOf("#" + r.number.toString(), statusCell(r.status), r.ref, shortSha(r.commitSha), runDuration(r), startedByCell(r))

// The Last run cell of the Repos table: the icon, status and number of the newest run.
fun lastRunCell(r: RepoRow): String = if (r.lastStatus == "") "-" else statusCell(r.lastStatus) + (if (r.lastNumber > 0L) " #" + r.lastNumber.toString() else "")

// "global", or the name of the repo a scoped secret belongs to (the id when the repo is not in the list).
fun secretScope(s: TuiState, m: SecretDto): String {
    val id = m.repoId ?: return "global"
    for (r in s.repos) {
        if (r.repo.id == id) return r.repo.name
    }
    return "repo #" + id.toString()
}

fun formLine(label: String, f: TextField, focused: Boolean): String {
    val l = (if (focused) "▸ " else "  ") + label
    var pad = 16 - l.runeCount()
    var out = l
    while (pad > 0) {
        out += " "
        pad--
    }
    return out + f.shown(focused)
}

fun triggerRow(t: TriggerDto): List<String> {
    val every = if (t.kind == "poll") t.intervalS.toString() + " s" else "-"
    val state = if (t.lastError != "") "error: " + t.lastError else if (!t.enabled) "disabled" else "next " + fmtClock(t.nextDueAt)
    return listOf(if (t.enabled) "[x]" else "[ ]", t.kind, t.spec, every, state)
}

fun fmtClock(ms: Long): String = if (ms <= 0L) "-" else unixMilli(ms).format("15:04:05")

fun buildIcon(status: String): String = when (status) {
    "Ready" -> "✓"
    "Failed" -> "✗"
    "Building", "Verifying" -> "●"
    "Retired" -> "⊘"
    else -> "○"
}

fun buildRow(b: AgentDto): List<String> =
    listOf("#" + b.id.toString(), buildIcon(b.status) + " " + b.status, b.source, shortSha(b.treeSha256), firstRunes(b.error, 60))

// ---- frames (P8, spec 09 "Panels and theme"): top bar, menu bar, the panels of the screen, status lines, key hints.

// The menu items: Dashboard and Repos for everybody, Secrets for an admin.
fun menuItems(s: TuiState): List<String> = if (s.admin) listOf("Dashboard", "Repos", "Secrets") else listOf("Dashboard", "Repos")

// The menu item a screen belongs to (-1: no menu bar).
fun menuIndex(screen: Screen): Int = when (screen) {
    Screen.DASHBOARD -> 0
    Screen.REPOS, Screen.RUNS, Screen.BINDINGS, Screen.TRIGGERS, Screen.BUILDS, Screen.TOKENS -> 1
    Screen.SECRETS -> 2
    else -> -1
}

// The top bar: genki ─ where, and who @ which Sentinel on the right.
fun topBarLine(s: TuiState, crumb: String): String {
    val left = text("genki", style { fg(Palette.iris); bold() }) + text(" ─ ", style { fg(Palette.muted) }) + text(crumb, style { fg(Palette.rose); bold() })
    val who = if (s.user == "") s.creds.url else s.user + " @ " + s.creds.url
    return topBar(left, text(who, style { fg(Palette.subtle) }), s.width)
}

// A screen: top bar, menu bar (when the screen has one), the body (exactly the rows that are left), busy and notice lines, extra lines, hints.
fun framed(s: TuiState, crumb: String, hints: List<String>, extra: List<String>, body: (Int) -> List<String>): String {
    val out = mutableListOf<String>()
    out.add(topBarLine(s, crumb))
    val mi = menuIndex(s.screen)
    if (mi >= 0) out.add(menuBar(menuItems(s), mi, s.width))
    val tail = mutableListOf<String>()
    if (s.busy != "") tail.add(text(s.busy, style { fg(Palette.subtle) }))
    if (s.notice != "") tail.addAll(noticeText(s).split("\n"))
    tail.addAll(extra)
    if (hints.isNotEmpty()) tail.addAll(fitHints(s.width, hints).split("\n"))
    var h = s.height - out.size - tail.size
    if (h < 3) h = 3
    out.addAll(body(h))
    out.addAll(tail)
    return out.joinToString("\n")
}

// A form in a panel: the fields, an empty line and the help text, word-wrapped to the inner width.
fun formPanel(title: String, fields: List<String>, help: String, w: Int, h: Int): List<String> {
    val body = mutableListOf<String>()
    body.add("")
    body.addAll(fields)
    if (help != "") {
        body.add("")
        for (l in wordWrap(help, w - 4)) body.add(text(l, style { fg(Palette.muted) }))
    }
    return panel(title, body, w, h, true)
}

// Words packed into lines of at most w runes; a word longer than w is cut into pieces.
fun wordWrap(t: String, w: Int): List<String> {
    val width = if (w < 10) 10 else w
    val out = mutableListOf<String>()
    var cur = ""
    for (word in t.split(" ")) {
        for (piece in wrapRunes(word, width)) {
            if (cur == "") {
                cur = piece
            } else if (cur.runeCount() + 1 + piece.runeCount() <= width) {
                cur += " " + piece
            } else {
                out.add(cur)
                cur = piece
            }
        }
    }
    if (cur != "") out.add(cur)
    return out
}

// The build log: top bar, the build error, the log panel (diagnostics highlighted, scrollbar), busy and notice lines, hints.
fun buildLogHints(s: TuiState): List<String> = listOf("j/k pgup/pgdn scroll", "f follow" + (if (s.blFollow) " ●" else ""), "q back")

// The build error lines above the log panel (wrapped to the width).
fun buildErrorLines(s: TuiState): List<String> = if (s.build.error == "") listOf() else wrapText(s.build.error, s.width, style { fg(Palette.error) }).split("\n")

// Rows of the log panel of the build log (its inner rows): what the frame leaves.
fun buildLogRows(s: TuiState): Int {
    var fixed = 1 + 2 + buildErrorLines(s).size + fitHints(s.width, buildLogHints(s)).split("\n").size
    if (s.busy != "") fixed++
    if (s.notice != "") fixed += noticeText(s).split("\n").size
    val n = s.height - fixed
    return if (n < 3) 3 else n
}

fun renderBuildLog(s: TuiState): String {
    val parts = mutableListOf<String>()
    parts.add(topBarLine(s, s.repo.name + " ─ agent build #" + s.build.id.toString() + " ─ " + buildIcon(s.blStatus) + " " + s.blStatus))
    parts.addAll(buildErrorLines(s))
    val rows = buildLogRows(s)
    val maxTop = if (s.blLines.size > rows) s.blLines.size - rows else 0
    val top = if (s.blFollow) maxTop else s.blTop
    val end = if (top + rows > s.blLines.size) s.blLines.size else top + rows
    val body = mutableListOf<String>()
    for (i in top until end) body.add(diagnosticLine(firstRunes(s.blLines[i], s.width - 4)))
    if (s.blLines.isEmpty() && s.busy == "") body.add(text("(no output yet)", style { fg(Palette.muted) }))
    var title = "build log ─ " + s.blLines.size.toString() + " lines"
    if (s.blTruncated) title += " ─ the start of the log was cut"
    parts.addAll(panel(title, body, s.width, rows + 2, true, top, s.blLines.size))
    if (s.busy != "") parts.add(text(s.busy, style { fg(Palette.subtle) }))
    if (s.notice != "") parts.add(noticeText(s))
    parts.add(fitHints(s.width, buildLogHints(s)))
    return parts.joinToString("\n")
}

// The keys of the Repos screen: the ones the selected repo's role may not use are left out (b needs a maintainer, s an admin).
fun reposHints(s: TuiState): String = fitHints(s.width, reposHintList(s))

fun reposHintList(s: TuiState): List<String> {
    val hints = mutableListOf("j/k move", "enter runs", "t triggers", "a agent builds")
    val sel = if (s.repos.isEmpty()) RepoDto() else s.repos[s.repoSel].repo
    if (!isViewer(sel)) {
        hints.add("o tokens")
        hints.add("b secrets of repo")
    }
    if (s.admin) {
        hints.add("n new repo")
        hints.add("e edit repo")
        hints.add("s secrets")
    }
    hints.add("r refresh")
    hints.add("q dashboard")
    return hints
}

fun dashboardHints(s: TuiState): List<String> = listOf("tab panel", "j/k move", "enter open", "1/2" + (if (s.admin) "/3" else "") + " menu", "r refresh", "q quit")

fun renderTui(s: TuiState): String {
    if (s.screen == Screen.RUNVIEW) {
        val waiting = waitingBuildId(s)
        val status = if (s.notice != "") {
            text(s.notice, style { fg(Palette.error) })
        } else if (waiting != null) {
            text("building agent (build " + waiting.toString() + ") ...  l build log", style { fg(Palette.warning) })
        } else {
            ""
        }
        return renderRunView(s.rv.copy(statusLine = status))
    }
    if (s.screen == Screen.BUILDLOG) return renderBuildLog(s)
    val w = s.width
    return when (s.screen) {
        Screen.DASHBOARD -> framed(s, if (w >= 100) "dashboard" else "dashboard ─ " + dashSummary(s), dashboardHints(s), listOf()) { h -> dashboardBody(s, h) }
        Screen.CONNECT -> framed(s, "connect", listOf("r retry", "l log in", "q quit"), listOf()) { h ->
            panel("Sentinel", listOf("", "Connecting to " + s.creds.url + "…"), w, h, true)
        }
        Screen.LOGIN -> framed(s, "log in", listOf("tab next field", "enter next / log in", "ctrl+c quit"), listOf()) { h ->
            formPanel(
                "Log in",
                listOf(formLine("Sentinel URL", s.urlField, s.loginFocus == 0), formLine("Username", s.userField, s.loginFocus == 1), formLine("Password", s.passField, s.loginFocus == 2)),
                "", w, h,
            )
        }
        Screen.REPOS -> framed(s, "repos", reposHintList(s), listOf()) { h ->
            val rows = mutableListOf<List<String>>()
            for (r in s.repos) rows.add(listOf(r.repo.name, r.repo.defaultBranch, lastRunCell(r), if (r.repo.role == "") "-" else r.repo.role))
            tablePanel("Repos", listOf("Repo", "Branch", "Last run", "Role"), rows, s.repoSel, w, h, true)
        }
        Screen.RUNS -> {
            val hints = if (isViewer(s.repo)) listOf("j/k move", "enter run view", "r refresh", "q back") else listOf("j/k move", "enter run view", "n new run", "r refresh", "q back")
            framed(s, "repos ─ " + s.repo.name, hints, listOf()) { h ->
                val rows = mutableListOf<List<String>>()
                for (r in s.runs) rows.add(runRow(r))
                tablePanel(s.repo.name + " ─ runs", listOf("Run", "Status", "Ref", "Sha", "Duration", "Started by"), rows, s.runSel, w, h, true)
            }
        }
        Screen.START -> framed(s, s.repo.name + " ─ new run", listOf("tab next field", "enter next / start", "esc back"), listOf()) { h ->
            formPanel(
                "New run of " + s.repo.name,
                listOf(formLine("Ref", s.refField, s.startFocus == 0), formLine("Params", s.paramsField, s.startFocus == 1)),
                "empty ref = " + s.repo.defaultBranch + "; params are k=v pairs separated by spaces", w, h,
            )
        }
        Screen.TRIGGERS -> {
            val confirm = if (s.confirmDelete) listOf(text("delete trigger " + s.triggers[s.trigSel].id.toString() + "? y yes, any other key no", style { fg(Palette.warning) })) else listOf()
            val hints = if (s.confirmDelete) listOf() else if (isViewer(s.repo)) listOf("j/k move", "r refresh", "q back") else listOf("j/k move", "a add", "space on/off", "d delete", "r refresh", "q back")
            framed(s, "repos ─ " + s.repo.name + " ─ triggers", hints, confirm) { h ->
                val rows = mutableListOf<List<String>>()
                for (t in s.triggers) rows.add(triggerRow(t))
                tablePanel(s.repo.name + " ─ triggers", listOf("On", "Kind", "Spec", "Every", "State"), rows, s.trigSel, w, h, true)
            }
        }
        Screen.TRIGGER_ADD -> framed(s, s.repo.name + " ─ new trigger", listOf("tab next field", "enter next / save", "esc back"), listOf()) { h ->
            formPanel(
                "New trigger of " + s.repo.name,
                listOf(
                    formLine("Kind", s.trigKindField, s.trigFocus == 0), formLine("Spec", s.trigSpecField, s.trigFocus == 1),
                    formLine("Interval (s)", s.trigIntervalField, s.trigFocus == 2), formLine("Params", s.trigParamsField, s.trigFocus == 3),
                ),
                "kind poll: spec is a branch glob (main, release/*), interval at least the Sentinel's minimum; kind cron: spec is 5 fields, interval unused; params are k=v pairs",
                w, h,
            )
        }
        Screen.BUILDS -> framed(s, "repos ─ " + s.repo.name + " ─ agent builds", buildsHints(s), listOf()) { h ->
            val rows = mutableListOf<List<String>>()
            for (b in s.builds) rows.add(buildRow(b))
            tablePanel(s.repo.name + " ─ agent builds", listOf("Build", "Status", "Source", "Tree", "Error"), rows, s.buildSel, w, h, true)
        }
        Screen.SECRETS -> {
            val confirm = if (s.confirmDelete) listOf(text("delete " + s.secrets[s.secretSel].name + "? y yes, any other key no", style { fg(Palette.warning) })) else listOf()
            val hints = if (s.confirmDelete) listOf() else listOf("j/k move", "a add/replace", "d delete", "r refresh", "q back")
            framed(s, "secrets", hints, confirm) { h ->
                val rows = mutableListOf<List<String>>()
                for (m in s.secrets) rows.add(listOf(m.name, secretScope(s, m), "key v" + m.kekVersion.toString()))
                tablePanel("Secrets ─ values are never shown", listOf("Name", "Scope", "Key"), rows, s.secretSel, w, h, true)
            }
        }
        Screen.SECRET_ADD -> framed(s, "secrets ─ add", listOf("tab next field", "enter next / save", "esc back"), listOf()) { h ->
            formPanel(
                "Add or replace a secret",
                listOf(formLine("Name", s.nameField, s.secretFocus == 0), formLine("Value", s.valueField, s.secretFocus == 1), formLine("Repo (optional)", s.scopeField, s.secretFocus == 2)),
                "the value is masked; empty repo = global, a repo name = scoped to it", w, h,
            )
        }
        Screen.BINDINGS -> framed(s, "repos ─ " + s.repo.name + " ─ bindings", listOf("j/k move", "space bind/unbind", "r refresh", "q back"), listOf()) { h ->
            val rows = mutableListOf<List<String>>()
            for (b in s.bindRows) rows.add(listOf(if (b.bound) "[x]" else "[ ]", b.name, if (b.repoId == null) "global" else "repo"))
            tablePanel(s.repo.name + " ─ secret bindings", listOf("Bound", "Secret", "Scope"), rows, s.bindSel, w, h, true)
        }
        Screen.REPO_FORM -> repoFormFrame(s)
        Screen.TOKENS -> tokensFrame(s)
        Screen.TOKEN_ADD -> tokenAddFrame(s)
        Screen.TOKEN_SHOWN -> tokenShownFrame(s)
    }
}

// The keys of the agent builds: b (build now) is the maintainer's, a viewer does not see it.
fun buildsHints(s: TuiState): List<String> =
    if (isViewer(s.repo)) listOf("j/k move", "enter build log", "r refresh", "q back") else listOf("j/k move", "enter build log", "b build now", "r refresh", "q back")

// ---- the command

// `genki tui [--url u]`: no plain mode (spec 09): without a terminal (or with NO_COLOR) it prints the usage and exits 3.
fun tuiCommand(args: List<String>): Int {
    var urlFlag = ""
    var i = 0
    while (i < args.size) {
        val a = args[i]
        i += 1
        if (a == "--url" && i < args.size) {
            urlFlag = args[i]
            i += 1
        } else if (a.startsWith("--url=")) {
            urlFlag = a.substring(6)
        } else {
            println("genki tui: unknown argument " + a)
            println(TUI_USAGE)
            return 3
        }
    }
    if (!stdoutIsTerminal() || genki.tui.Theme.noColor()) {
        println(TUI_USAGE)
        return 3
    }
    val saved = readCredentials()
    val url = urlFlag.trimEnd('/')
    // --url names another Sentinel than the saved token belongs to: log in there.
    val usable = if (saved != null && (url == "" || url == saved.url)) saved else null
    val initial = if (usable != null) {
        TuiState(screen = Screen.CONNECT, creds = usable)
    } else {
        val base = if (url != "") url else (if (saved != null) saved.url else DEFAULT_URL)
        TuiState(screen = Screen.LOGIN, creds = Credentials(base, "", ""), urlField = TextField(base), loginFocus = if (base == "") 0 else 1)
    }
    // /dev/null is a character device too: a missing terminal shows up here, as a Go error from Bubble Tea.
    try {
        runTui(tuiModel(realTuiEnv(initial.creds), initial))
    } catch (e: Exception) {
        println("genki tui: " + (e.message ?: "cannot run the terminal UI"))
        println(TUI_USAGE)
        return 3
    }
    return 0
}
