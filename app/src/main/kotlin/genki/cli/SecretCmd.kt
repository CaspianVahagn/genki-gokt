package genki.cli

import go.io.readAll
import go.os.stdin

// `genki secret ...` and `genki data ...` (P4-04): secrets, bindings and the data store from scripts, with the credentials of `genki login`.
// Spec: docs/spec/01-architecture.md (subcommands), 06-vault.md. A value is read from stdin only (--value-stdin is required): it never
// appears on the command line (ps, shell history) and is never printed. Exit codes: 0 done, 1 failed, 2 usage.

const val SECRET_USAGE = """usage: genki secret set <name> [--repo <repo>] --value-stdin
       genki secret bind <repo> <name>
       genki secret unbind <repo> <name>
       genki secret list"""

const val DATA_USAGE = """usage: genki data set <key> [--repo <repo>] --value-stdin
       genki data get <key> [--repo <repo>]"""

// Positional arguments, --repo and --value-stdin. A usage mistake throws CmdUsage.
class CmdUsage(message: String) : Exception(message)

class CmdArgs(val positional: List<String>, val repo: String, val valueStdin: Boolean)

fun parseCmdArgs(args: List<String>): CmdArgs {
    val pos = mutableListOf<String>()
    var repo = ""
    var stdinFlag = false
    var i = 0
    while (i < args.size) {
        val a = args[i]
        i += 1
        if (a == "--value-stdin") {
            stdinFlag = true
        } else if (a == "--repo") {
            if (i >= args.size) throw CmdUsage("missing value for --repo")
            repo = args[i]
            i += 1
        } else if (a.startsWith("--repo=")) {
            repo = a.substring(7)
        } else if (a == "--value" || a.startsWith("--value=")) {
            throw CmdUsage("a value is never taken from the command line, use --value-stdin")
        } else if (a.startsWith("--")) {
            throw CmdUsage("unknown flag " + a)
        } else {
            pos.add(a)
        }
    }
    return CmdArgs(pos.toList(), repo, stdinFlag)
}

// The text of stdin as it is.
fun readStdinText(): String = readAll(stdin).decodeToString()

// Without one trailing line break (`echo s3cr3t | genki secret set ...` stores s3cr3t).
fun withoutLineBreak(text: String): String {
    if (text.endsWith("\r\n")) return text.substring(0, text.length - 2)
    if (text.endsWith("\n")) return text.substring(0, text.length - 1)
    return text
}

// The text of stdin, without one trailing line break.
fun readStdinValue(): String = withoutLineBreak(readStdinText())

fun secretCommand(args: List<String>): Int = secretCommandWith(args, { readStdinValue() })

// readValue is stdin in the binary, a fixed text in the tests.
fun secretCommandWith(args: List<String>, readValue: () -> String): Int {
    val sub = if (args.isEmpty()) "" else args[0]
    val a: CmdArgs
    try {
        a = parseCmdArgs(args.drop(1))
    } catch (e: CmdUsage) {
        println("genki secret: " + (e.message ?: "bad arguments"))
        println(SECRET_USAGE)
        return 2
    }
    val shape = (sub == "set" && a.positional.size == 1) || ((sub == "bind" || sub == "unbind") && a.positional.size == 2) || (sub == "list" && a.positional.isEmpty())
    if (!shape || (a.valueStdin && sub != "set") || (a.repo != "" && sub != "set") || (sub == "set" && !a.valueStdin)) {
        println(SECRET_USAGE)
        return 2
    }
    val creds = cliCredentials()
    if (creds == null) {
        println("genki secret: not logged in (run genki login <url> first, or set GENKI_TOKEN)")
        return 1
    }
    val api = HttpApi(creds.url, creds.token)
    try {
        if (sub == "set") {
            val name = a.positional[0]
            val repoId = if (a.repo == "") null else repoIdOf(api, a.repo)
            val value = readValue()
            if (value == "") {
                println("genki secret: the value (stdin) is empty")
                return 1
            }
            api.putSecret(name, value, repoId)
            println("secret " + name + " stored (" + (if (a.repo == "") "global" else "repo " + a.repo) + ")")
        } else if (sub == "bind" || sub == "unbind") {
            val repoId = repoIdOf(api, a.positional[0])
            val name = a.positional[1]
            if (sub == "bind") api.bind(repoId, name) else api.unbind(repoId, name)
            println((if (sub == "bind") "bound " else "unbound ") + name + (if (sub == "bind") " to " else " from ") + a.positional[0])
        } else {
            val rows = api.secrets()
            for (m in rows) println(m.name + "  " + (if (m.repoId == null) "global" else "repo #" + m.repoId.toString()) + "  key v" + m.kekVersion.toString())
            if (rows.isEmpty()) println("(no secrets)")
        }
    } catch (e: CmdUsage) {
        println("genki secret: " + (e.message ?: ""))
        return 1
    } catch (e: Exception) {
        println("genki secret: " + (e.message ?: "request failed"))
        return 1
    }
    return 0
}

fun dataCommand(args: List<String>): Int = dataCommandWith(args, { readStdinValue() })

fun dataCommandWith(args: List<String>, readValue: () -> String): Int {
    val sub = if (args.isEmpty()) "" else args[0]
    val a: CmdArgs
    try {
        a = parseCmdArgs(args.drop(1))
    } catch (e: CmdUsage) {
        println("genki data: " + (e.message ?: "bad arguments"))
        println(DATA_USAGE)
        return 2
    }
    if (!((sub == "set" || sub == "get") && a.positional.size == 1) || (sub == "set" && !a.valueStdin) || (sub == "get" && a.valueStdin)) {
        println(DATA_USAGE)
        return 2
    }
    val creds = cliCredentials()
    if (creds == null) {
        println("genki data: not logged in (run genki login <url> first, or set GENKI_TOKEN)")
        return 1
    }
    val api = HttpApi(creds.url, creds.token)
    try {
        val key = a.positional[0]
        val repoId = if (a.repo == "") null else repoIdOf(api, a.repo)
        if (sub == "set") {
            api.putData(key, readValue(), repoId)
            println("data " + key + " stored (" + (if (a.repo == "") "global" else "repo " + a.repo) + ")")
        } else {
            println(api.getData(key, repoId))
        }
    } catch (e: CmdUsage) {
        println("genki data: " + (e.message ?: ""))
        return 1
    } catch (e: Exception) {
        println("genki data: " + (e.message ?: "request failed"))
        return 1
    }
    return 0
}

// The id of the repo with this name; CmdUsage (exit 1 with the message) when there is none.
fun repoIdOf(api: HttpApi, name: String): Long {
    val r = api.repoNamed(name) ?: throw CmdUsage("no repo named " + name)
    return r.id
}
