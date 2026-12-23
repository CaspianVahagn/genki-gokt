package genki.cli

import genki.sentinel.api.CreateRepoRequest
import genki.sentinel.api.PatchRepoRequest
import genki.sentinel.api.RepoDto

// `genki repo add <name> <url> [...]` and `genki repo list` (P9-05): repos from scripts, with the credentials of `genki login` or GENKI_TOKEN.
// Spec: docs/spec/01-architecture.md (subcommands), 06-vault.md (GIT_CREDENTIAL). The git credential is read from stdin (--credential-stdin)
// or named (--credential-secret) and is never an argument. Exit codes: 0 done, 1 failed, 2 usage. `repo add` does not start a build.

const val REPO_USAGE = """usage: genki repo add <name> <url> [--branch b] [--agent-source build|upload] [--credential-stdin | --credential-secret name]
       genki repo list"""

// The parsed arguments of `repo add`: name and url, --branch and --agent-source ("" = not given), the credential flags.
class RepoAddArgs(val positional: List<String>, val branch: String, val agentSource: String, val credStdin: Boolean, val credSecret: String)

// A usage mistake throws CmdUsage.
fun parseRepoAddArgs(args: List<String>): RepoAddArgs {
    val pos = mutableListOf<String>()
    var branch = ""
    var source = ""
    var credStdin = false
    var credSecret = ""
    var i = 0
    while (i < args.size) {
        val a = args[i]
        i += 1
        if (a == "--credential-stdin") {
            credStdin = true
        } else if (a == "--branch" || a == "--agent-source" || a == "--credential-secret") {
            if (i >= args.size) throw CmdUsage("missing value for " + a)
            val v = args[i]
            i += 1
            if (a == "--branch") branch = v
            if (a == "--agent-source") source = v
            if (a == "--credential-secret") credSecret = v
        } else if (a.startsWith("--branch=")) {
            branch = a.substring(9)
        } else if (a.startsWith("--agent-source=")) {
            source = a.substring(15)
        } else if (a.startsWith("--credential-secret=")) {
            credSecret = a.substring(20)
        } else if (a == "--credential" || a.startsWith("--credential=")) {
            throw CmdUsage("a credential is never taken from the command line, use --credential-stdin")
        } else if (a.startsWith("--")) {
            throw CmdUsage("unknown flag " + a)
        } else {
            pos.add(a)
        }
    }
    return RepoAddArgs(pos.toList(), branch, source, credStdin, credSecret)
}

// The credential as stored: an ssh key (its text starts with -----BEGIN) unchanged, its final line break is part of the key; any other text
// without one trailing line break (readStdinValue's rule).
fun credentialValue(text: String): String = if (text.startsWith("-----BEGIN")) text else withoutLineBreak(text)

fun repoCommand(args: List<String>): Int = repoCommandWith(args, { readStdinText() })

// readStdin is stdin in the binary, a fixed text in the tests. It is read before the create, so an empty credential creates nothing.
fun repoCommandWith(args: List<String>, readStdin: () -> String): Int {
    val sub = if (args.isEmpty()) "" else args[0]
    if (sub == "list") {
        if (args.size != 1) {
            println(REPO_USAGE)
            return 2
        }
        return repoListCommand()
    }
    if (sub != "add") {
        println(REPO_USAGE)
        return 2
    }
    val a: RepoAddArgs
    try {
        a = parseRepoAddArgs(args.drop(1))
    } catch (e: CmdUsage) {
        println("genki repo add: " + (e.message ?: "bad arguments"))
        println(REPO_USAGE)
        return 2
    }
    if (a.positional.size != 2 || (a.agentSource != "" && a.agentSource != "build" && a.agentSource != "upload") || (a.credStdin && a.credSecret != "")) {
        println(REPO_USAGE)
        return 2
    }
    var cred = ""
    if (a.credStdin) {
        cred = credentialValue(readStdin())
        if (cred == "") {
            println("genki repo add: the credential (stdin) is empty, nothing was added")
            return 2
        }
    }
    val creds = cliCredentials()
    if (creds == null) {
        println("genki repo add: not logged in (run genki login <url> first, or set GENKI_TOKEN)")
        return 1
    }
    val api = HttpApi(creds.url, creds.token)
    val name = a.positional[0]
    var repo = RepoDto()
    try {
        repo = api.createRepo(CreateRepoRequest(
            name = name,
            url = a.positional[1],
            defaultBranch = if (a.branch == "") "main" else a.branch,
            agentSource = if (a.agentSource == "") "build" else a.agentSource,
            gitCredentialSecret = a.credSecret,
        ))
    } catch (e: Exception) {
        println("genki repo add: " + (e.message ?: "request failed"))
        return 1
    }
    if (a.credStdin) {
        try {
            api.putSecret(GIT_CREDENTIAL, cred, repo.id)
        } catch (e: Exception) {
            println("repo " + name + " added, but storing the credential failed: " + (e.message ?: "request failed"))
            println("finish with: genki secret set GIT_CREDENTIAL --repo " + name + " --value-stdin (then ctrl+d), and link it: PATCH /api/repos/" + repo.id.toString() + " {\"gitCredentialSecret\":\"GIT_CREDENTIAL\"} or e on Repos in genki tui")
            return 1
        }
        try {
            api.patchRepo(repo.id, PatchRepoRequest(gitCredentialSecret = GIT_CREDENTIAL))
        } catch (e: Exception) {
            println("repo " + name + " added, but linking the credential failed: " + (e.message ?: "request failed"))
            println("finish with: PATCH /api/repos/" + repo.id.toString() + " {\"gitCredentialSecret\":\"GIT_CREDENTIAL\"} or e on Repos in genki tui")
            return 1
        }
    }
    println("repo " + name + " added (id " + repo.id.toString() + ")")
    return 0
}

// `genki repo list`: the visible repos (name, url, branch, agent source).
fun repoListCommand(): Int {
    val creds = cliCredentials()
    if (creds == null) {
        println("genki repo list: not logged in (run genki login <url> first, or set GENKI_TOKEN)")
        return 1
    }
    val api = HttpApi(creds.url, creds.token)
    try {
        val rows = api.repos()
        for (r in rows) {
            println(r.repo.name + "  " + r.repo.url + "  " + r.repo.defaultBranch + "  " + r.repo.agentSource)
        }
        if (rows.isEmpty()) println("(no repos)")
    } catch (e: Exception) {
        println("genki repo list: " + (e.message ?: "request failed"))
        return 1
    }
    return 0
}
