package genki.cli

import genki.dsl.writeErr
import genki.sentinel.api.MAX_TOKEN_DAYS
import genki.sentinel.api.validTokenLabel

// `genki token create|list|revoke` (P9-05): repo tokens for scripts (spec 07, "Repo tokens (P9)"), with the credentials of `genki login` or GENKI_TOKEN.
// `create` prints only the token and a line break on stdout (`T=$(genki token create ...)`); everything else goes to stderr. A token is never an
// argument. Exit codes: 0 done, 1 failed, 2 usage.

const val TOKEN_USAGE = """usage: genki token create <repo> --label l [--expires-days n]
       genki token list <repo>
       genki token revoke <repo> <id>"""

const val DEFAULT_TOKEN_DAYS = 90L

// The parsed arguments: positionals, --label and --expires-days ("" / -1 = not given).
class TokenArgs(val positional: List<String>, val label: String, val labelGiven: Boolean, val days: Long, val daysGiven: Boolean)

// A usage mistake throws CmdUsage.
fun parseTokenArgs(args: List<String>): TokenArgs {
    val pos = mutableListOf<String>()
    var label = ""
    var labelGiven = false
    var days = -1L
    var daysGiven = false
    var i = 0
    while (i < args.size) {
        val a = args[i]
        i += 1
        if (a == "--label" || a == "--expires-days") {
            if (i >= args.size) throw CmdUsage("missing value for " + a)
            if (a == "--label") {
                label = args[i]
                labelGiven = true
            } else {
                days = daysOf(args[i])
                daysGiven = true
            }
            i += 1
        } else if (a.startsWith("--label=")) {
            label = a.substring(8)
            labelGiven = true
        } else if (a.startsWith("--expires-days=")) {
            days = daysOf(a.substring(15))
            daysGiven = true
        } else if (a.startsWith("--")) {
            throw CmdUsage("unknown flag " + a)
        } else {
            pos.add(a)
        }
    }
    return TokenArgs(pos.toList(), label, labelGiven, days, daysGiven)
}

// --expires-days: 0 (never) or 1 to MAX_TOKEN_DAYS.
fun daysOf(text: String): Long {
    val d: Long
    try {
        d = text.toLong()
    } catch (e: Exception) {
        throw CmdUsage("--expires-days is a number of days, got " + text)
    }
    if (d < 0L || d > MAX_TOKEN_DAYS) throw CmdUsage("--expires-days is 0 (never) or 1 to " + MAX_TOKEN_DAYS.toString() + ", got " + text)
    return d
}

fun tokenCommand(args: List<String>): Int {
    val sub = if (args.isEmpty()) "" else args[0]
    val a: TokenArgs
    try {
        a = parseTokenArgs(args.drop(1))
    } catch (e: CmdUsage) {
        println("genki token: " + (e.message ?: "bad arguments"))
        println(TOKEN_USAGE)
        return 2
    }
    val p = a.positional
    val shape = (sub == "create" && p.size == 1 && a.labelGiven) || (sub == "list" && p.size == 1) || (sub == "revoke" && p.size == 2)
    if (!shape || (sub != "create" && (a.labelGiven || a.daysGiven)) || (sub == "create" && !validTokenLabel(a.label))) {
        println(TOKEN_USAGE)
        return 2
    }
    var revokeId = 0L
    if (sub == "revoke") {
        try {
            revokeId = p[1].toLong()
        } catch (e: Exception) {
            println("genki token revoke: the token id is a number, got " + p[1])
            return 2
        }
    }
    val creds = cliCredentials()
    if (creds == null) {
        println("genki token: not logged in (run genki login <url> first, or set GENKI_TOKEN)")
        return 1
    }
    val api = HttpApi(creds.url, creds.token)
    try {
        val repoId = repoIdOf(api, p[0])
        if (sub == "create") {
            val days = if (a.daysGiven) a.days else DEFAULT_TOKEN_DAYS
            val t = api.createRepoToken(repoId, a.label, days)
            println(t.token)
            writeErr("token #" + t.id.toString() + " for " + p[0] + ", expires " + milliOrNever(t.expiresAt) + " (label " + t.label + ")\n")
        } else if (sub == "list") {
            val rows = api.repoTokens(repoId)
            for (t in rows) {
                println("#" + t.id.toString() + "  " + t.label + "  " + t.user + "  created " + milliOrNever(t.createdAt) + "  last used " + milliOrNever(t.lastUsedAt) + "  expires " + milliOrNever(t.expiresAt))
            }
            if (rows.isEmpty()) println("(no tokens)")
        } else {
            api.revokeRepoToken(repoId, revokeId)
            println("token #" + revokeId.toString() + " revoked on " + p[0])
        }
    } catch (e: CmdUsage) {
        println("genki token " + sub + ": " + (e.message ?: ""))
        return 1
    } catch (e: Exception) {
        println("genki token " + sub + ": " + (e.message ?: "request failed"))
        return 1
    }
    return 0
}
