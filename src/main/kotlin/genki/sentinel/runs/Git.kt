package genki.sentinel.runs

import go.bytes.Buffer
import go.context.Context
import go.syscall.SIGKILL
import go.syscall.SysProcAttr
import go.syscall.kill
import gokotlin.concurrent.*
import gokotlin.exec.*

// Checkout with the git CLI (decision D16). Spec: docs/spec/04-runs-and-triggers.md (Supervisor sequence).
class GitException(message: String) : Exception(message)

// A ref the CLI takes as a branch or tag name: no option look-alike, no whitespace or control characters.
fun validRef(ref: String): Boolean {
    if (ref == "" || ref.startsWith("-") || ref.length > 255) return false
    for (ch in ref) {
        if (ch <= ' ' || ch == '\u007f' || ch == '~' || ch == '^' || ch == ':' || ch == '?' || ch == '*' || ch == '[' || ch == '\\') return false
    }
    return true
}

fun validSha(s: String): Boolean {
    if (s.length != 40 && s.length != 64) return false
    for (ch in s) {
        if (!((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f'))) return false
    }
    return true
}

// The URL's user:password@ part is a credential: it never goes into an error that the API shows.
fun scrubUrls(text: String): String {
    var out = text
    var from = 0
    while (true) {
        val i = out.indexOf("://", from)
        if (i < 0) break
        val start = i + 3
        var end = start
        while (end < out.length && out[end] != '/' && out[end] != ' ' && out[end] != '\n' && out[end] != '\'' && out[end] != '"') end++
        val at = out.substring(start, end).lastIndexOf("@")
        if (at >= 0) out = out.substring(0, start) + out.substring(start + at + 1)
        from = start
    }
    return out
}

// Runs git with args (stdout and stderr together). Returns the output; a failing git is a GitException with the last lines of its output.
// env: the credential of the repo (GitAuth.env), empty without one.
private fun git(ctx: Context, dir: String, args: List<String>, env: List<String> = listOf()): String {
    val buf = Buffer()
    val cmd = command(ctx, "git", *args.toTypedArray()) {
        if (dir != "") this.dir = dir
        inheritEnv(listOf("GIT_TERMINAL_PROMPT=0") + env)
        stdout = buf
        stderr = buf
        // git starts helpers (git-remote-https, ssh) that hold the output pipe: a cancel or a timeout ends the whole process group,
        // and WaitDelay bounds the wait should one survive it.
        sysProcAttr = SysProcAttr().apply { setpgid = true }
        val self = this
        cancel = {
            kill(-self.process!!.pid, SIGKILL)
            null
        }
        waitDelay = 5.seconds
    }
    try {
        cmd.run()
    } catch (e: Exception) {
        val out = buf.toString().trim()
        val lines = out.split("\n")
        val tail = lines.takeLast(3).joinToString(" | ")
        throw GitException(scrubUrls(if (tail == "") (e.message ?: "git failed") else tail))
    }
    return buf.toString()
}

// Puts the repo at ref (a branch or tag; or exactly sha when given) into dir, a shallow checkout, and returns the commit sha.
fun gitCheckout(ctx: Context, url: String, ref: String, sha: String, dir: String, env: List<String> = listOf()): String {
    if (sha != "") {
        if (!validSha(sha)) throw GitException("bad commit sha")
        git(ctx, "", listOf("init", "-q", dir))
        git(ctx, dir, listOf("remote", "add", "origin", url))
        git(ctx, dir, listOf("fetch", "-q", "--depth", "1", "origin", sha), env)
        git(ctx, dir, listOf("checkout", "-q", "FETCH_HEAD"))
    } else {
        if (!validRef(ref)) throw GitException("bad ref")
        git(ctx, "", listOf("clone", "-q", "--depth", "1", "--branch=" + ref, "--", url, dir), env)
    }
    val head = git(ctx, dir, listOf("rev-parse", "HEAD")).trim()
    if (!validSha(head)) throw GitException("rev-parse HEAD gave: " + head)
    return head
}

// The branches of the remote and their commit shas (`git ls-remote --heads`), no checkout. Spec 04 Trigger details.
fun gitLsRemote(ctx: Context, url: String, env: List<String> = listOf()): Map<String, String> {
    val out = git(ctx, "", listOf("ls-remote", "--heads", "--", url), env)
    val heads = mutableMapOf<String, String>()
    for (line in out.split("\n")) {
        val tab = line.indexOf("\t")
        if (tab <= 0) continue
        val sha = line.substring(0, tab).trim()
        val ref = line.substring(tab + 1).trim()
        if (!ref.startsWith("refs/heads/") || !validSha(sha)) continue
        heads[ref.substring(11)] = sha
    }
    return heads
}
