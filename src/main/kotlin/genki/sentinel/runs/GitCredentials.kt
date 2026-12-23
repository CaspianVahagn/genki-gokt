package genki.sentinel.runs

import genki.sentinel.store.AuditRepo
import genki.sentinel.store.Repo
import genki.sentinel.store.SecretRepo
import genki.sentinel.vault.Vault
import go.net.url.parse
import go.os.FileMode
import go.os.mkdirTemp
import go.os.removeAll
import go.os.writeFile

// The git credential of a repo for the Sentinel's own git calls. Spec: docs/spec/06-vault.md "Git credential of a repo" (decision D16).

// The user name sent with a bare token: GitHub's name for it; other hosts accept any name with a token, or need `user:token`.
const val DEFAULT_GIT_USER = "x-access-token"

// Answers git's two prompts, and only for the host of the repo's url. The values come from the environment, never from this file.
private const val ASKPASS = "#!/bin/sh\n" +
    "case \"\$1\" in\n" +
    "  \"Username for '\$GENKI_GIT_SCHEME://\$GENKI_GIT_HOST'\"*) printf '%s\\n' \"\$GENKI_GIT_USERNAME\" ;;\n" +
    "  \"Password for '\$GENKI_GIT_SCHEME://\"*\"@\$GENKI_GIT_HOST'\"*) printf '%s\\n' \"\$GENKI_GIT_PASSWORD\" ;;\n" +
    "  *) exit 1 ;;\n" +
    "esac\n"

// The environment entries git needs, and the temp dir (0700) behind them. close() removes it; call it when git has ended.
class GitAuth(val env: List<String>, private val dir: String) {
    fun close() {
        if (dir != "") removeAll(dir)
    }
}

// ssh://..., or the scp form user@host:path (no scheme, a ':' before the first '/').
fun isSshUrl(url: String): Boolean {
    if (url.contains("://")) return url.startsWith("ssh://")
    val colon = url.indexOf(":")
    val slash = url.indexOf("/")
    return colon > 0 && (slash < 0 || colon < slash)
}

// Prepares git for url with the secret's value. Throws GitException (its text never contains the value).
fun gitAuthFor(url: String, value: String): GitAuth {
    val isKey = value.trim().startsWith("-----BEGIN")
    if (isSshUrl(url)) {
        if (!isKey) throw GitException("the git credential of an ssh url must be a private key")
        return sshAuth(value)
    }
    val u = try {
        parse(url)
    } catch (e: Exception) {
        throw GitException("the repo url cannot be parsed")
    }
    if (u.scheme != "https" && u.scheme != "http") throw GitException("a git credential needs an https or ssh url")
    val host = u.hostname()
    if (u.scheme == "http" && host != "localhost" && host != "127.0.0.1" && host != "::1") {
        throw GitException("a git credential is not sent over http, use https")
    }
    if (isKey) throw GitException("the git credential of an https url must be a token, not a private key")
    return tokenAuth(u.scheme, u.host, value.trim())
}

private fun tokenAuth(scheme: String, host: String, value: String): GitAuth {
    val colon = value.indexOf(":")
    val user = if (colon > 0) value.substring(0, colon) else DEFAULT_GIT_USER
    val token = if (colon > 0) value.substring(colon + 1) else value
    return withAuthDir { dir ->
        writeFile(dir + "/askpass", ASKPASS.toByteArray(), FileMode("700".toInt(8)))
        listOf(
            "GIT_ASKPASS=" + dir + "/askpass",
            // the script matches git's English prompts
            "LC_ALL=C",
            // no credential helper of the host user: it would win over askpass, and would store the token
            "GIT_CONFIG_COUNT=1",
            "GIT_CONFIG_KEY_0=credential.helper",
            "GIT_CONFIG_VALUE_0=",
            "GENKI_GIT_SCHEME=" + scheme,
            "GENKI_GIT_HOST=" + host,
            "GENKI_GIT_USERNAME=" + user,
            "GENKI_GIT_PASSWORD=" + token,
        )
    }
}

private fun sshAuth(key: String): GitAuth = withAuthDir { dir ->
    // OpenSSH refuses a key file without the final line break, which `genki secret set` drops
    writeFile(dir + "/key", (key.trim() + "\n").toByteArray(), FileMode("600".toInt(8)))
    listOf(
        "GIT_SSH_COMMAND=ssh -i '" + dir + "/key' -o IdentitiesOnly=yes -o IdentityAgent=none -o BatchMode=yes -o StrictHostKeyChecking=accept-new",
    )
}

private fun withAuthDir(fill: (String) -> List<String>): GitAuth {
    val dir = try {
        mkdirTemp("", "genki-git-")
    } catch (e: Exception) {
        throw GitException("git credential: cannot create a temp dir")
    }
    try {
        return GitAuth(fill(dir), dir)
    } catch (e: Exception) {
        removeAll(dir)
        throw GitException("git credential: cannot write the temp files")
    }
}

class GitCredentials(private val secrets: SecretRepo, private val vault: Vault, private val audit: AuditRepo) {
    // The secret `name`, the repo's own first, then the global one. No binding needed: an admin named it in the repo's settings.
    fun open(repo: Repo, name: String, actor: String, auditGranted: Boolean): GitAuth {
        val meta = secrets.bindableByName(repo.id, name)
        if (meta == null) {
            audit.append(actor, "git.credential", null, name, repo.id, "error")
            throw GitException("git credential: no secret named " + name)
        }
        val value = try {
            vault.reveal(meta.id)
        } catch (e: Exception) {
            audit.append(actor, "git.credential", meta.id, name, repo.id, "error")
            throw GitException("git credential: secret " + name + " is unavailable")
        }
        val auth = gitAuthFor(repo.url, value)
        if (auditGranted) audit.append(actor, "git.credential", meta.id, name, repo.id, "granted")
        return auth
    }
}

// The credential of repo, or an empty GitAuth when it names none.
fun openGitAuth(credentials: GitCredentials?, repo: Repo, actor: String, auditGranted: Boolean): GitAuth {
    val name = repo.gitCredentialSecret ?: ""
    if (name == "") return GitAuth(listOf(), "")
    if (credentials == null) throw GitException("git credential: no vault")
    return credentials.open(repo, name, actor, auditGranted)
}
