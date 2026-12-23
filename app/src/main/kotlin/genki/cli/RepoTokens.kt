package genki.cli

import genki.sentinel.api.CreatedRepoTokenDto
import genki.sentinel.api.MAX_TOKEN_DAYS
import genki.sentinel.api.RepoTokenDto
import genki.sentinel.api.validTokenLabel
import genki.tui.Palette
import genki.tui.TextField
import genki.tui.none
import genki.tui.panel
import genki.tui.quit
import genki.tui.style
import genki.tui.text
import genki.tui.wrapRunes
import go.charm.land.bubbletea.v2.Cmd
import go.time.now
import go.time.unixMilli

// Repo tokens of `genki tui` (P9-04, spec 09 "Repo tokens", spec 07 "Repo tokens"): o on Repos (maintainer) lists the tokens of the repo;
// a creates one (label, expires in days, 0 = never); the created token is drawn once, on TOKEN_SHOWN, and dropped from the state on every way out.
// Messages: TokensLoaded (the list of a repo), TokenCreated (the answer of the create, the token in it).

class TokensLoaded(val repoId: Long, val rows: List<RepoTokenDto>)
class TokenCreated(val repoId: Long, val token: CreatedRepoTokenDto)

fun loadTokensCmd(env: TuiEnv, repoId: Long): Cmd? = apiCmd { TokensLoaded(repoId, env.api.repoTokens(repoId)) }

// o on Repos: the token table of the selected repo. A viewer is not offered it (a notice).
fun openTokens(env: TuiEnv, s: TuiState): Pair<TuiState, Cmd?> {
    if (s.repos.isEmpty()) return Pair(s, none())
    val repo = s.repos[s.repoSel].repo
    if (isViewer(repo)) return Pair(s.copy(notice = viewerNotice("manage repo tokens")), none())
    return Pair(
        s.copy(screen = Screen.TOKENS, repo = repo, tokens = listOf(), tokSel = 0, confirmDelete = false, busy = "loading tokens…", notice = ""),
        loadTokensCmd(env, repo.id),
    )
}

// j/k move, a add, d revoke (asks y/n first), r reload, q back to Repos.
fun tokensKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s.copy(shownToken = ""), quit())
    val repoId = s.repo.id
    if (s.confirmDelete) {
        if (k == "y" && s.tokens.isNotEmpty()) {
            val t = s.tokens[s.tokSel]
            return Pair(s.copy(confirmDelete = false, busy = "revoking…", notice = ""), apiCmd {
                env.api.revokeRepoToken(repoId, t.id)
                TokensLoaded(repoId, env.api.repoTokens(repoId))
            })
        }
        return Pair(s.copy(confirmDelete = false), none())
    }
    if (k == "q") return Pair(s.copy(screen = Screen.REPOS, notice = "", busy = ""), none())
    if (k == "r") return Pair(s.copy(busy = "loading tokens…", notice = ""), loadTokensCmd(env, repoId))
    if (k == "a") {
        return Pair(s.copy(screen = Screen.TOKEN_ADD, tokLabelField = TextField(), tokDaysField = TextField("90"), tokFocus = 0, notice = "", busy = "", submitting = false), none())
    }
    if (k == "d") {
        if (s.tokens.isEmpty()) return Pair(s, none())
        return Pair(s.copy(confirmDelete = true, notice = ""), none())
    }
    return Pair(s.copy(tokSel = moveSel(s.tokSel, s.tokens.size, k)), none())
}

// The form: label and days. enter moves on and submits on the days; esc goes back to the list. A bad label or days is a notice, a refusal of the server too.
fun tokenAddKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s, quit())
    if (k == "esc") return Pair(s.copy(screen = Screen.TOKENS, notice = "", busy = ""), none())
    if (k == "tab" || k == "down" || k == "shift+tab" || k == "up") return Pair(s.copy(tokFocus = 1 - s.tokFocus), none())
    if (k == "enter") {
        if (s.tokFocus == 0) return Pair(s.copy(tokFocus = 1), none())
        return submitToken(env, s)
    }
    if (s.tokFocus == 0) return Pair(s.copy(tokLabelField = s.tokLabelField.press(k)), none())
    return Pair(s.copy(tokDaysField = s.tokDaysField.press(k)), none())
}

// The days of the form: 0 (never) to MAX_TOKEN_DAYS; -1 when the text is not a number in that range.
fun tokenDaysOf(t: String): Long {
    var d = -1L
    try {
        d = t.toLong()
    } catch (e: Exception) {
        return -1L
    }
    if (d < 0L || d > MAX_TOKEN_DAYS) return -1L
    return d
}

fun submitToken(env: TuiEnv, s: TuiState): Pair<TuiState, Cmd?> {
    // A create on its way: the second enter sends nothing (a second token would replace the one the panel shows, unseen).
    if (s.submitting) return Pair(s, none())
    val label = s.tokLabelField.value
    if (!validTokenLabel(label)) return Pair(s.copy(notice = "label is 1 to 64 characters, no control characters"), none())
    val days = tokenDaysOf(s.tokDaysField.value)
    if (days < 0L) return Pair(s.copy(notice = "expires in days is 0 (never) or 1 to " + MAX_TOKEN_DAYS.toString()), none())
    val repoId = s.repo.id
    return Pair(s.copy(busy = "creating token…", notice = "", submitting = true), apiCmd { TokenCreated(repoId, env.api.createRepoToken(repoId, label, days)) })
}

// enter, esc and q leave the token panel for the list (reloaded); the token is dropped from the state here, the only way it leaves it.
fun tokenShownKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s.copy(shownToken = ""), quit())
    if (k == "enter" || k == "esc" || k == "q") {
        val repoId = s.repo.id
        return Pair(s.copy(screen = Screen.TOKENS, shownToken = "", tokens = listOf(), tokSel = 0, busy = "loading tokens…", notice = ""), loadTokensCmd(env, repoId))
    }
    return Pair(s, none())
}

// A paste into the label or the days field (see pasteInto in Tui.kt): one insert, the text already checked.
fun tokenAddPaste(s: TuiState, t: String): TuiState = if (s.tokFocus == 0) s.copy(tokLabelField = s.tokLabelField.paste(t)) else s.copy(tokDaysField = s.tokDaysField.paste(t))

fun onTokensLoaded(s: TuiState, m: TokensLoaded): Pair<TuiState, Cmd?> {
    if (s.screen == Screen.TOKENS && s.repo.id == m.repoId) {
        return Pair(s.copy(tokens = m.rows, tokSel = clamp(s.tokSel, m.rows.size), busy = "", confirmDelete = false), none())
    }
    return Pair(s, none())
}

// The token is drawn once, on TOKEN_SHOWN. The form may have been left while the create ran: the token is still shown (it cannot be read again).
fun onTokenCreated(s: TuiState, m: TokenCreated): Pair<TuiState, Cmd?> {
    if (s.repo.id != m.repoId) return Pair(s.copy(notice = "a token was created for another repo: revoke it from that repo's tokens", submitting = false), none())
    return Pair(s.copy(screen = Screen.TOKEN_SHOWN, shownToken = m.token.token, tokLabelField = TextField(), busy = "", notice = "", submitting = false), none())
}

// The line that runs a pipeline with the token: the Sentinel URL, the token, the repo.
fun runWithTokenLine(s: TuiState, token: String): String = "GENKI_URL=" + s.creds.url + " GENKI_TOKEN=" + token + " genki run " + s.repo.name

// "2026-01-02 15:04" of a unix ms, "never" for null.
fun milliOrNever(ms: Long?): String {
    val v = ms ?: return "never"
    return unixMilli(v).format("2006-01-02 15:04")
}

// The expiry: never for null, `expired` in the error colour once it is in the past, else the time.
fun expiryCell(ms: Long?, nowMs: Long): String {
    val v = ms ?: return "never"
    if (v < nowMs) return text("expired", style { fg(Palette.error) })
    return unixMilli(v).format("2006-01-02 15:04")
}

fun tokenRow(t: RepoTokenDto, nowMs: Long): List<String> =
    listOf(t.label, t.user, milliOrNever(t.createdAt), milliOrNever(t.lastUsedAt), expiryCell(t.expiresAt, nowMs))

fun tokensFrame(s: TuiState): String {
    val confirm = if (s.confirmDelete && s.tokens.isNotEmpty()) listOf(text("revoke " + s.tokens[s.tokSel].label + "? y yes, any other key no", style { fg(Palette.warning) })) else listOf()
    val hints = if (s.confirmDelete) listOf() else listOf("j/k move", "a add", "d revoke", "r refresh", "q back")
    return framed(s, "repos ─ " + s.repo.name + " ─ tokens", hints, confirm) { h ->
        val nowMs = now().unixMilli()
        val rows = mutableListOf<List<String>>()
        for (t in s.tokens) rows.add(tokenRow(t, nowMs))
        tablePanel(s.repo.name + " ─ tokens", listOf("Label", "Owner", "Created", "Last used", "Expires"), rows, s.tokSel, s.width, h, true)
    }
}

fun tokenAddFrame(s: TuiState): String =
    framed(s, "repos ─ " + s.repo.name + " ─ new token", listOf("tab next field", "enter next / create", "esc back"), listOf()) { h ->
        formPanel(
            "New token of " + s.repo.name,
            listOf(formLine("Label", s.tokLabelField, s.tokFocus == 0), formLine("Days", s.tokDaysField, s.tokFocus == 1)),
            "label: 1 to 64 characters; days: 0 = never, 1 to " + MAX_TOKEN_DAYS.toString() + " (90 by default)",
            s.width, h,
        )
    }

// The created token, drawn once: the token and the run line, each wrapped to the inner width of the panel (nothing is cut at 80 columns).
fun tokenShownFrame(s: TuiState): String =
    framed(s, "repos ─ " + s.repo.name + " ─ token", listOf("enter, esc or q back to the tokens"), listOf()) { h ->
        val inner = s.width - 4
        val body = mutableListOf<String>()
        body.add("")
        body.add(text("Token of " + s.repo.name + ", shown once; copy it now:", style { fg(Palette.subtle) }))
        for (l in wrapRunes(s.shownToken, inner)) body.add(l)
        body.add("")
        body.add(text("Run a pipeline with it:", style { fg(Palette.subtle) }))
        for (l in wrapRunes(runWithTokenLine(s, s.shownToken), inner)) body.add(l)
        panel("Repo token", body, s.width, h, true)
    }
