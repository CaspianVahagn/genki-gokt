package genki.cli

import genki.sentinel.api.TriggerDto

// `genki trigger ...` (P5-03): poll and cron triggers of a repo, with the credentials of `genki login`.
// Spec: docs/spec/01-architecture.md (subcommands), 04-runs-and-triggers.md (Trigger details), 08-api-realtime.md (Triggers).
// Exit codes: 0 done, 1 failed (the Sentinel's message is printed), 2 usage.

const val TRIGGER_USAGE = """usage: genki trigger add <repo> poll <glob> [--interval s] [--param k=v]...
       genki trigger add <repo> cron "<5-field expression>" [--param k=v]...
       genki trigger list <repo>
       genki trigger rm <repo> <id>"""

const val DEFAULT_POLL_INTERVAL_S = 60L

// The parsed arguments of `trigger add`: positionals, --interval (0 = not given) and the --param pairs.
class TriggerArgs(val positional: List<String>, val intervalS: Long, val params: Map<String, String>)

// A usage mistake throws CmdUsage.
fun parseTriggerArgs(args: List<String>): TriggerArgs {
    val pos = mutableListOf<String>()
    var interval = 0L
    val params = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        i += 1
        var flag = ""
        var value = ""
        if (a == "--interval" || a == "--param") {
            if (i >= args.size) throw CmdUsage("missing value for " + a)
            flag = a
            value = args[i]
            i += 1
        } else if (a.startsWith("--interval=")) {
            flag = "--interval"
            value = a.substring(11)
        } else if (a.startsWith("--param=")) {
            flag = "--param"
            value = a.substring(8)
        } else if (a.startsWith("--")) {
            throw CmdUsage("unknown flag " + a)
        } else {
            pos.add(a)
        }
        if (flag == "--interval") {
            try {
                interval = value.toLong()
            } catch (e: Exception) {
                throw CmdUsage("--interval is a number of seconds, got " + value)
            }
            if (interval <= 0L) throw CmdUsage("--interval must be positive")
        } else if (flag == "--param") {
            val e = value.indexOf("=")
            if (e <= 0) throw CmdUsage("--param is k=v, got " + value)
            params[value.substring(0, e)] = value.substring(e + 1)
        }
    }
    return TriggerArgs(pos.toList(), interval, params.toMap())
}

fun triggerCommand(args: List<String>): Int {
    val sub = if (args.isEmpty()) "" else args[0]
    val a: TriggerArgs
    try {
        a = parseTriggerArgs(args.drop(1))
    } catch (e: CmdUsage) {
        println("genki trigger: " + (e.message ?: "bad arguments"))
        println(TRIGGER_USAGE)
        return 2
    }
    val p = a.positional
    val shape = (sub == "add" && p.size == 3 && (p[1] == "poll" || p[1] == "cron")) || (sub == "list" && p.size == 1) || (sub == "rm" && p.size == 2)
    if (!shape || (sub != "add" && (a.intervalS != 0L || a.params.isNotEmpty())) || (sub == "add" && p[1] == "cron" && a.intervalS != 0L)) {
        println(TRIGGER_USAGE)
        return 2
    }
    var rmId = 0L
    if (sub == "rm") {
        try {
            rmId = p[1].toLong()
        } catch (e: Exception) {
            println("genki trigger rm: the trigger id is a number, got " + p[1])
            return 2
        }
    }
    val creds = cliCredentials()
    if (creds == null) {
        println("genki trigger: not logged in (run genki login <url> first, or set GENKI_TOKEN)")
        return 1
    }
    val api = HttpApi(creds.url, creds.token)
    try {
        val repoId = repoIdOf(api, p[0])
        if (sub == "add") {
            val interval = if (p[1] == "poll") (if (a.intervalS == 0L) DEFAULT_POLL_INTERVAL_S else a.intervalS) else 0L
            val t = api.createTrigger(repoId, p[1], p[2], interval, a.params)
            println("trigger " + t.id.toString() + " added to " + p[0] + ": " + triggerLine(t))
        } else if (sub == "list") {
            val rows = api.triggers(repoId)
            for (t in rows) println(triggerLine(t))
            if (rows.isEmpty()) println("(no triggers)")
        } else {
            api.deleteTrigger(repoId, rmId)
            println("trigger " + rmId.toString() + " removed from " + p[0])
        }
    } catch (e: CmdUsage) {
        println("genki trigger: " + (e.message ?: ""))
        return 1
    } catch (e: Exception) {
        println("genki trigger: " + (e.message ?: "request failed"))
        return 1
    }
    return 0
}

// "#3  poll main every 60 s  enabled  params a=1" (a failing trigger also shows its last error).
fun triggerLine(t: TriggerDto): String {
    var out = "#" + t.id.toString() + "  " + t.kind + " " + t.spec
    if (t.kind == "poll") out += " every " + t.intervalS.toString() + " s"
    out += if (t.enabled) "  enabled" else "  disabled"
    val keys = t.params.keys.sorted()
    if (keys.isNotEmpty()) out += "  params " + keys.joinToString(" ") { k -> k + "=" + (t.params[k] ?: "") }
    if (t.lastError != "") out += "  last error: " + t.lastError
    return out
}
