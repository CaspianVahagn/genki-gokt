package genki.cli

import genki.sentinel.api.AgentDto
import genki.sentinel.api.CreateRepoRequest
import genki.sentinel.api.PatchRepoRequest
import genki.sentinel.api.RepoDto
import genki.tui.Palette
import genki.tui.TextField
import genki.tui.cmd
import genki.tui.none
import genki.tui.quit
import genki.tui.style
import genki.tui.text
import go.charm.land.bubbletea.v2.Cmd
import go.os.getenv
import go.os.readFile

// The repo form of `genki tui` (P9-03, spec 09 "Add and edit a repo", "Build now"): n on Repos adds a repo, e edits the selected one (admins).
// The credential is stored as the repo-scoped vault secret GIT_CREDENTIAL and named in gitCredentialSecret; the TUI never reads it back and
// shows only `stored` or `none`. The masked credential field is the one place the value lives: it is cleared on submit, on esc and on every way out.
// Messages: RepoSaved (the form closes for Repos, reloaded), BuildStarted (the log of the build opens), and the Failed / NeedLogin of the steps.

// The secret a repo's git credential is stored under (spec 09).
const val GIT_CREDENTIAL = "GIT_CREDENTIAL"

// The fields of the form: 0 name (add only), 1 URL, 2 branch, 3 agent source, 4 credential (masked). Enter on the last one submits.
const val REPO_FORM_LAST = 4

class RepoSaved(val repoId: Long, val notice: String)
// notice: what the screen says when it is left for Repos ("" = the build log opens, or "build N started").
class BuildStarted(val repo: RepoDto, val build: AgentDto, val notice: String)

// n on Repos (admin): the add form, prefilled as the spec says (branch main, source build).
fun openRepoAdd(s: TuiState): Pair<TuiState, Cmd?> = Pair(
    s.copy(
        screen = Screen.REPO_FORM, repoEditing = null, repoNameField = TextField(), repoUrlField = TextField(), repoBranchField = TextField("main"),
        repoSourceField = TextField("build"), repoCredField = TextField("", true), repoFocus = 0, notice = "", busy = "", submitting = false,
    ),
    none(),
)

// e on Repos (admin): the edit form of the selected repo. The name is not in it (the server cannot rename).
fun openRepoEdit(s: TuiState): Pair<TuiState, Cmd?> {
    if (s.repos.isEmpty()) return Pair(s, none())
    val repo = s.repos[s.repoSel].repo
    return Pair(
        s.copy(
            screen = Screen.REPO_FORM, repoEditing = repo, repoNameField = TextField(repo.name), repoUrlField = TextField(repo.url),
            repoBranchField = TextField(repo.defaultBranch), repoSourceField = TextField(repo.agentSource), repoCredField = TextField("", true),
            repoFocus = 1, notice = "", busy = "", submitting = false,
        ),
        none(),
    )
}

// Tab and shift+tab move between the fields (the name is skipped when editing); enter moves on and submits on the credential; esc leaves for Repos.
fun repoFormKey(env: TuiEnv, s: TuiState, k: String): Pair<TuiState, Cmd?> {
    if (k == "ctrl+c") return Pair(s.copy(repoCredField = TextField("", true)), quit())
    if (k == "esc") return Pair(s.copy(screen = Screen.REPOS, repoEditing = null, repoCredField = TextField("", true), notice = "", busy = ""), none())
    val first = if (s.repoEditing == null) 0 else 1
    if (k == "tab" || k == "down") return Pair(s.copy(repoFocus = if (s.repoFocus >= REPO_FORM_LAST) first else s.repoFocus + 1), none())
    if (k == "shift+tab" || k == "up") return Pair(s.copy(repoFocus = if (s.repoFocus <= first) REPO_FORM_LAST else s.repoFocus - 1), none())
    if (k == "enter") {
        if (s.repoFocus < REPO_FORM_LAST) return Pair(s.copy(repoFocus = s.repoFocus + 1), none())
        return submitRepoForm(env, s)
    }
    return Pair(repoFormPress(s, k), none())
}

fun repoFormPress(s: TuiState, k: String): TuiState = when (s.repoFocus) {
    0 -> s.copy(repoNameField = s.repoNameField.press(k))
    1 -> s.copy(repoUrlField = s.repoUrlField.press(k))
    2 -> s.copy(repoBranchField = s.repoBranchField.press(k))
    3 -> s.copy(repoSourceField = s.repoSourceField.press(k))
    else -> s.copy(repoCredField = s.repoCredField.press(k))
}

// A paste into the focused field of the form (see pasteInto in Tui.kt): one insert, the text already checked.
fun repoFormPaste(s: TuiState, t: String): TuiState = when (s.repoFocus) {
    0 -> s.copy(repoNameField = s.repoNameField.paste(t))
    1 -> s.copy(repoUrlField = s.repoUrlField.paste(t))
    2 -> s.copy(repoBranchField = s.repoBranchField.paste(t))
    3 -> s.copy(repoSourceField = s.repoSourceField.paste(t))
    else -> s.copy(repoCredField = s.repoCredField.paste(t))
}

// The checks come first: a bad value keeps the form with a notice and nothing is sent. The key file of `@<path>` is read here, before any call.
// The credential field is emptied as the command starts: after the save, a failure or esc the value is not in the state any more.
fun submitRepoForm(env: TuiEnv, s: TuiState): Pair<TuiState, Cmd?> {
    // A submit on its way: the second enter sends nothing (a second POST would be refused: the repo exists).
    if (s.submitting) return Pair(s, none())
    val url = s.repoUrlField.value
    val branch = s.repoBranchField.value
    val source = s.repoSourceField.value
    val raw = s.repoCredField.value
    val editing = s.repoEditing
    if (url == "") return Pair(s.copy(notice = "url is required"), none())
    if (branch == "") return Pair(s.copy(notice = "branch is required"), none())
    if (source != "build" && source != "upload") return Pair(s.copy(notice = "agent source is build or upload"), none())
    if (editing == null) {
        val name = s.repoNameField.value
        if (name == "") return Pair(s.copy(notice = "name is required"), none())
        if (raw == "-") return Pair(s.copy(notice = "- removes a credential: edit the repo to remove it"), none())
        var cred = ""
        try {
            cred = credentialOf(raw)
        } catch (e: Exception) {
            return Pair(s.copy(notice = failureText(e)), none())
        }
        val credential = cred
        val req = CreateRepoRequest(name = name, url = url, defaultBranch = branch, agentSource = source)
        val build = source == "build"
        return Pair(s.copy(busy = "adding repo…", notice = "", repoCredField = TextField("", true), submitting = true), cmd { addRepo(env, req, credential, build) })
    }
    // Edit: `-` removes the credential, an empty one leaves it, anything else replaces it. Only the changed fields go into the PATCH.
    val remove = raw == "-"
    var cred = ""
    if (raw != "" && !remove) {
        try {
            cred = credentialOf(raw)
        } catch (e: Exception) {
            return Pair(s.copy(notice = failureText(e)), none())
        }
    }
    val credential = cred
    val changed = url != editing.url || branch != editing.defaultBranch || source != editing.agentSource || credential != "" || remove
    if (!changed) return Pair(s.copy(screen = Screen.REPOS, repoEditing = null, repoCredField = TextField("", true), notice = "nothing changed"), none())
    val patch = PatchRepoRequest(
        url = if (url != editing.url) url else null,
        defaultBranch = if (branch != editing.defaultBranch) branch else null,
        agentSource = if (source != editing.agentSource) source else null,
        gitCredentialSecret = if (credential != "") GIT_CREDENTIAL else if (remove) "" else null,
    )
    return Pair(s.copy(busy = "saving repo…", notice = "", repoCredField = TextField("", true), submitting = true), cmd { saveRepo(env, editing, patch, credential, remove) })
}

// The credential as the command sends it: a token as typed, or the content of the key file of `@<path>` (~/ is the home directory). The file is
// sent unchanged (its final line break is ssh's); its content never goes into an error, only the path and the reason do.
fun credentialOf(raw: String): String {
    if (!raw.startsWith("@")) return raw
    var path = raw.substring(1)
    if (path.startsWith("~/")) path = getenv("HOME") + path.substring(1)
    try {
        return readFile(path).decodeToString()
    } catch (e: Exception) {
        throw Exception("cannot read the key file " + path + ": " + failureText(e))
    }
}

// The add, in order: POST /repos without a credential; then, with a credential, PUT the secret with the repo id and PATCH the name into
// gitCredentialSecret; then, for source build, the build. A failure of the create keeps the form (Failed). A failure after it leaves for Repos
// with the notice `repo added, but <step> failed: <message>` (RepoSaved, the list reloaded).
fun addRepo(env: TuiEnv, req: CreateRepoRequest, cred: String, build: Boolean): Any {
    var repo = RepoDto()
    try {
        repo = env.api.createRepo(req)
    } catch (e: Exception) {
        val again = if (cred != "") "; the credential was not stored, type it again" else ""
        return stepFailure(e, "repo not added: " + failureText(e) + again)
    }
    if (cred != "") {
        try {
            env.api.putSecret(GIT_CREDENTIAL, cred, repo.id)
            env.api.patchRepo(repo.id, PatchRepoRequest(gitCredentialSecret = GIT_CREDENTIAL))
        } catch (e: Exception) {
            return RepoSaved(repo.id, "repo added, but credential failed: " + failureText(e))
        }
    }
    if (!build) return RepoSaved(repo.id, "repo added")
    try {
        val b = env.api.buildAgent(repo.id, "")
        return BuildStarted(repo, b, "repo added")
    } catch (e: Exception) {
        return RepoSaved(repo.id, "repo added, but build failed: " + failureText(e))
    }
}

// The edit, in order: the credential (PUT the secret) if one was typed; one PATCH of the changed fields; for `-`, the delete of the stored
// secret when its name is GIT_CREDENTIAL. A failure keeps the form with its message.
fun saveRepo(env: TuiEnv, repo: RepoDto, patch: PatchRepoRequest, cred: String, remove: Boolean): Any {
    if (cred != "") {
        try {
            env.api.putSecret(GIT_CREDENTIAL, cred, repo.id)
        } catch (e: Exception) {
            return stepFailure(e, "credential was not stored: " + failureText(e))
        }
    }
    try {
        env.api.patchRepo(repo.id, patch)
    } catch (e: Exception) {
        return stepFailure(e, "repo not saved: " + failureText(e))
    }
    if (remove && repo.gitCredentialSecret == GIT_CREDENTIAL) {
        try {
            env.api.deleteSecret(GIT_CREDENTIAL, repo.id)
        } catch (e: Exception) {
            return RepoSaved(repo.id, "repo saved, but the credential was not deleted: " + failureText(e))
        }
    }
    return RepoSaved(repo.id, "")
}

// The message of a failed call: a 401 means the token is no good (Login), anything else is the notice of the screen (as apiCmd does).
fun stepFailure(e: Exception, text: String): Any = if (e is ApiError && e.status == 401) NeedLogin("not logged in: " + failureText(e)) else Failed(text)

fun failureText(e: Exception): String = e.message ?: "request failed"

// Repos after a save or an add: the form closes and the list is loaded again, the notice stays. On Repos already (esc during the add) the list
// is loaded again and the notice tells what happened; on another screen, the form being left, only the notice is kept.
fun onRepoSaved(env: TuiEnv, s: TuiState, m: RepoSaved): Pair<TuiState, Cmd?> {
    if (s.screen == Screen.REPOS) return Pair(s.copy(busy = "loading repos…", notice = m.notice, submitting = false), loadReposCmd(env))
    if (s.screen != Screen.REPO_FORM) return Pair(if (m.notice == "") s else s.copy(notice = m.notice), none())
    return Pair(
        s.copy(screen = Screen.REPOS, repoEditing = null, repoCredField = TextField("", true), busy = "loading repos…", notice = m.notice, submitting = false),
        loadReposCmd(env),
    )
}

// The log of the build opens (q goes back to Builds, reloaded). On Repos (esc during the add) the list is loaded and the notice says the repo
// was added and its build started; elsewhere the notice only.
fun onBuildStarted(env: TuiEnv, s: TuiState, m: BuildStarted): Pair<TuiState, Cmd?> {
    val started = if (m.notice == "") "build " + m.build.id.toString() + " started" else m.notice
    if (s.screen == Screen.REPOS) return Pair(s.copy(busy = "loading repos…", notice = started, submitting = false), loadReposCmd(env))
    if (s.screen != Screen.REPO_FORM && s.screen != Screen.BUILDS) return Pair(s.copy(notice = started, submitting = false), none())
    return openBuildLog(env, s.copy(repo = m.repo, submitting = false), m.build, Screen.BUILDS)
}

// b on Builds (maintainer): a build of the default branch; the log opens when the Sentinel answers (202 Building or 200 Ready).
fun buildNowCmd(env: TuiEnv, repo: RepoDto): Cmd? = apiCmd { BuildStarted(repo, env.api.buildAgent(repo.id, ""), "") }

// The repo form: name (add only), URL, branch, agent source, the masked credential. Edit shows whether a credential is stored.
fun repoFormFrame(s: TuiState): String {
    val editing = s.repoEditing
    val w = s.width
    val crumb = if (editing == null) "repos ─ new repo" else "repos ─ " + editing.name + " ─ edit"
    val title = if (editing == null) "New repo" else "Edit " + editing.name
    val fields = mutableListOf<String>()
    if (editing == null) fields.add(formLine("Name", s.repoNameField, s.repoFocus == 0))
    fields.add(formLine("URL", s.repoUrlField, s.repoFocus == 1))
    fields.add(formLine("Branch", s.repoBranchField, s.repoFocus == 2))
    fields.add(formLine("Agent source", s.repoSourceField, s.repoFocus == 3))
    fields.add(formLine("Credential", s.repoCredField, s.repoFocus == 4))
    val help = if (editing == null) {
        "source build builds the agent after the add; a credential is a token (https) or @<path> of a key file on this computer (ssh); it is masked and not kept"
    } else {
        fields.add(text("  current credential: " + (if (editing.gitCredentialSecret == "") "none" else "stored"), style { fg(Palette.subtle) }))
        "empty credential = unchanged, - removes it, anything else replaces the stored one; only the changed fields are sent"
    }
    return framed(s, crumb, listOf("tab next field", "enter next / save", "esc back"), listOf()) { h -> formPanel(title, fields, help, w, h) }
}
