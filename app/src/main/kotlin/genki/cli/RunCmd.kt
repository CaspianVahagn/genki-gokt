package genki.cli

import genki.protocol.Message
import genki.protocol.Request
import genki.protocol.RunEnd
import genki.protocol.RunMeta
import genki.sentinel.api.RepoDto
import genki.sentinel.runs.RunDto
import genki.tui.PlainPrinter
import go.context.Context
import go.context.background
import go.os.interrupt
import go.os.signal.notifyContext
import go.time.Millisecond
import gokotlin.concurrent.*

// `genki run <repo> [--ref r] [--param k=v]... [--detach]` (P9-05): starts a run and follows it. With GENKI_TOKEN (and GENKI_URL) it runs from a
// script with a repo token. Spec: docs/spec/01-architecture.md (subcommands, CLI credentials), 08-api-realtime.md (Runs).
// Exit codes: 0 Succeeded, 1 any other end or a failure, 2 usage. ctrl+c stops following and leaves the run running (exit 1).

const val RUN_USAGE = """usage: genki run <repo> [--ref r] [--param k=v]... [--detach]
       GENKI_URL=<url> GENKI_TOKEN=<repo token> genki run <repo> ...   (a script, without the credentials file)"""

// How often a run that the live feed gave up on is asked for its status, and how many failed asks in a row end the wait.
const val RUN_POLL_MS = 3000L
const val RUN_POLL_GIVE_UP = 20

// The parsed arguments: the repo, --ref ("" = the default branch), the --param pairs and --detach.
class RunArgs(val repo: String, val ref: String, val params: Map<String, String>, val detach: Boolean)

// A usage mistake throws CmdUsage.
fun parseRunArgs(args: List<String>): RunArgs {
    val pos = mutableListOf<String>()
    var ref = ""
    var detach = false
    val params = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        i += 1
        if (a == "--detach") {
            detach = true
        } else if (a == "--ref") {
            if (i >= args.size) throw CmdUsage("missing value for --ref")
            ref = args[i]
            i += 1
        } else if (a == "--param") {
            if (i >= args.size) throw CmdUsage("missing value for --param")
            addRunParam(args[i], params)
            i += 1
        } else if (a.startsWith("--ref=")) {
            ref = a.substring(6)
        } else if (a.startsWith("--param=")) {
            addRunParam(a.substring(8), params)
        } else if (a.startsWith("--")) {
            throw CmdUsage("unknown flag " + a)
        } else {
            pos.add(a)
        }
    }
    if (pos.size != 1) throw CmdUsage("expected one repo name")
    return RunArgs(pos[0], ref, params.toMap(), detach)
}

// One --param value, k=v with a key: into params (a later key replaces an earlier one).
fun addRunParam(value: String, params: MutableMap<String, String>) {
    val e = value.indexOf("=")
    if (e <= 0) throw CmdUsage("--param is k=v, got " + value)
    params[value.substring(0, e)] = value.substring(e + 1)
}

fun runCommand(args: List<String>): Int {
    val a: RunArgs
    try {
        a = parseRunArgs(args)
    } catch (e: CmdUsage) {
        println("genki run: " + (e.message ?: "bad arguments"))
        println(RUN_USAGE)
        return 2
    }
    val creds = cliCredentials()
    if (creds == null) {
        println("genki run: not logged in (run genki login <url> first, or set GENKI_TOKEN)")
        return 1
    }
    val api = HttpApi(creds.url, creds.token)
    var repo = RepoDto()
    var run = RunDto()
    try {
        repo = api.repoNamed(a.repo) ?: throw CmdUsage("no repo named " + a.repo)
        run = api.startRun(repo.id, a.ref, a.params)
    } catch (e: CmdUsage) {
        println("genki run: " + (e.message ?: ""))
        return 1
    } catch (e: Exception) {
        println("genki run: " + (e.message ?: "request failed"))
        return 1
    }
    println("run #" + run.number.toString() + " of " + a.repo + " started")
    if (a.detach) return 0
    // ctrl+c ends the following, not the run: the signal context is what followRun watches.
    val (sigCtx, stopSignals) = notifyContext(background(), interrupt)
    val feed = openWsFeed(creds.url, creds.token, repo, run)
    val code = followRun(api, repo, run, feed, sigCtx, RUN_POLL_MS, { line -> println(line) })
    stopSignals()
    return code
}

// Follows a run until its RunEnd: the messages go to out as plain lines (RunMeta and input requests are read here, a RunEnd is not printed).
// Then the run's status over REST decides the exit code (finalStatus): the feed may end with RunEnd("failed") when it gave up on the connection.
// ctx done (ctrl+c) stops the feed and returns 1 with the run left running. feed.events must be filled by the caller (tests) or by openWsFeed.
fun followRun(api: HttpApi, repo: RepoDto, run: RunDto, feed: RunFeed, ctx: Context, pollMs: Long, out: (String) -> Unit): Int {
    val printer = PlainPrinter { line -> out(line) }
    var buildShown = false
    var ended = false
    while (!ended) {
        var msg: Message? = null
        select {
            onReceive(feed.events) { m -> msg = m }
            onDone(ctx) { }
        }
        val m = msg
        if (m == null) {
            feed.stop()
            out("stopped following, run #" + run.number.toString() + " goes on")
            return 1
        } else if (m is RunEnd) {
            ended = true
        } else if (m is RunMeta) {
            if (!buildShown && m.status == "Preparing" && m.agentBuildId > 0L) {
                buildShown = true
                out("building agent (build " + m.agentBuildId.toString() + ")")
            }
        } else if (m is Request) {
            if (m.kind == "input") out("waiting for approval: " + m.name + " (answer it in genki tui)")
        } else {
            printer.print(m)
        }
    }
    feed.stop()
    return finalStatus(api, repo, run, ctx, pollMs, out)
}

// The exit code of a run from its status over REST (GET .../runs/:n): a final status prints the last line `run #<n> <status>` (the run's error
// after it, if any) and returns 0 for Succeeded, 1 otherwise. A run that is not over yet (the feed gave up, the run goes on) is polled every
// pollMs. RUN_POLL_GIVE_UP failed asks in a row: `cannot tell how the run ended`, 1.
fun finalStatus(api: HttpApi, repo: RepoDto, run: RunDto, ctx: Context, pollMs: Long, out: (String) -> Unit): Int {
    val num = run.number.toString()
    var fails = 0
    var warned = false
    while (true) {
        var got = false
        var r = RunDto()
        try {
            r = api.run(repo.id, run.number)
            got = true
            fails = 0
        } catch (e: Exception) {
            fails++
            if (fails >= RUN_POLL_GIVE_UP) {
                out("cannot tell how the run ended")
                return 1
            }
        }
        if (got) {
            val end = runEndStatus(r.status)
            if (end != "") {
                out("run #" + num + " " + r.status + (if (r.error == "") "" else ": " + r.error))
                return if (end == "succeeded") 0 else 1
            }
            if (!warned) {
                out("live log lost, waiting for the run to end")
                warned = true
            }
        }
        select {
            onAfter(Millisecond * pollMs) { }
            onDone(ctx) { }
        }
        if (isDone(ctx)) {
            out("stopped following, run #" + num + " goes on")
            return 1
        }
    }
    return 1
}
