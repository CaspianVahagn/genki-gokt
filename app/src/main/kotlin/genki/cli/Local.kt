package genki.cli

import genki.dsl.writeErr
import genki.host.AgentProcess
import genki.host.AgentSpec
import genki.host.HostResult
import genki.host.LocalRequestHandler
import genki.host.RunConfig
import genki.host.RunHost
import genki.host.TERM_AFTER_MS
import genki.host.KILL_AFTER_MS
import genki.host.NO_CONNECT_GRACE_MS
import genki.host.agentEnv
import genki.host.startAgent
import genki.protocol.Message
import genki.protocol.Request
import genki.protocol.Response
import genki.protocol.RunEnd
import genki.tui.PlainPrinter
import genki.tui.RunViewState
import genki.tui.Theme
import genki.tui.eventBatchCmd
import genki.tui.runTui
import genki.tui.runView
import go.context.background
import go.os.interrupt
import go.os.ModeCharDevice
import go.os.ModePerm
import go.os.create
import go.os.environ
import go.os.getenv
import gokotlin.exec.command
import gokotlin.exec.inheritEnv
import go.os.mkdirAll
import go.os.signal.notifyContext
import go.os.stdout
import go.path.filepath.abs
import go.sync.Mutex
import go.time.now
import gokotlin.concurrent.*
import gokotlin.fs.readText

// `genki local [dir]` (P2-03): builds <dir>/.genki, runs its agent on a run socket and shows the run, as the RunView on a terminal
// or as plain lines. Spec: docs/spec/01-architecture.md "Local TUI run". Exit codes: 0 succeeded, 1 failed, 2 cancelled (the agent's
// code), 3 usage, build or protocol error, and an agent that ends without run.end.

const val LOCAL_USAGE = "usage: genki local [dir] [--only <stage>] [--from <stage>] [--param k=v]... [--plain]"

// A usage error: printed with LOCAL_USAGE, exit 3.
class LocalUsage(message: String) : Exception(message)

class LocalFlags(
    val dir: String,
    val only: String?,
    val from: String?,
    val params: Map<String, String>,
    val plain: Boolean,
)

// Parses the arguments after `local`. Flags may come before or after the directory; the directory defaults to the cwd.
fun parseLocalFlags(args: List<String>): LocalFlags {
    var dir: String? = null
    var only: String? = null
    var from: String? = null
    var plain = false
    val params = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        i += 1
        if (a == "--plain") {
            plain = true
        } else if (a == "--only" || a == "--from" || a == "--param") {
            if (i >= args.size) throw LocalUsage("missing value for " + a)
            val v = args[i]
            i += 1
            if (a == "--only") {
                only = v
            } else if (a == "--from") {
                from = v
            } else {
                val e = v.indexOf("=")
                if (e < 0) throw LocalUsage("--param expects k=v, got: " + v)
                params[v.substring(0, e)] = v.substring(e + 1)
            }
        } else if (a.startsWith("--")) {
            throw LocalUsage("unknown flag: " + a)
        } else {
            if (dir != null) throw LocalUsage("more than one directory: " + a)
            dir = a
        }
    }
    return LocalFlags(dir ?: ".", only, from, params.toMap(), plain)
}

// The program of gokt.yaml: the value of its top-level `program:` line (the file is small, a line scan is enough).
fun programOf(yaml: String): String {
    for (raw in yaml.split("\n")) {
        if (raw.startsWith("program:")) {
            val v = raw.substring(8).trim()
            if (v != "") return v
        }
    }
    throw LocalUsage("no program: line in .genki/gokt.yaml")
}

// The values of <dir>/.genki/secrets.local.env: the mask list the agent gets in Welcome (the same file LocalSources reads).
fun secretValues(genkiDir: String): List<String> {
    val text = try {
        readText(genkiDir + "/secrets.local.env")
    } catch (e: Exception) {
        return listOf()
    }
    val out = mutableListOf<String>()
    for (raw in text.split("\n")) {
        val line = raw.trim()
        if (line == "" || line.startsWith("#")) continue
        val eq = line.indexOf("=")
        if (eq < 0) continue
        val v = line.substring(eq + 1).trim()
        if (v != "") out.add(v)
    }
    return out
}

// gokt --plain build in <dir>/.genki, then go build of ./gen/cmd/<program> into out/agent (GOWORK=off, as gokt builds each project).
// Both steps write their output to logPath. False when one of them fails.
fun buildAgent(genkiDir: String, program: String, logPath: String): Boolean {
    val log = create(logPath)
    try {
        command("gokt", "--plain", "build") {
            dir = genkiDir
            stdout = log
            stderr = log
        }.run()
        command("go", "build", "-o", "out/agent", "./gen/cmd/" + program) {
            dir = genkiDir
            stdout = log
            stderr = log
            inheritEnv("GOWORK=off")
        }.run()
        return true
    } catch (e: Exception) {
        return false
    } finally {
        log.close()
    }
}

// Prints a log file to stderr (build diagnostics, the agent's own output). Nothing when the file is empty or missing.
fun printLog(path: String) {
    try {
        val text = readText(path)
        if (text != "") writeErr(text)
    } catch (e: Exception) {
        // no log: nothing to print
    }
}

// stdout is a terminal when it is a character device (the isatty test with the standard library only).
fun stdoutIsTerminal(): Boolean {
    return try {
        (stdout.stat().mode() and ModeCharDevice).toInt() != 0
    } catch (e: Exception) {
        false
    }
}

// The exit code of a run: the agent's, or 3 when the run was lost or the handshake was rejected.
fun localExitCode(r: HostResult, agentCode: Int): Int = if (r.lost || r.status == "rejected") 3 else agentCode

fun localUsageError(message: String): Int {
    writeErr("genki local: " + message + "\n" + LOCAL_USAGE + "\n")
    return 3
}

fun localFail(message: String): Int {
    writeErr("genki local: " + message + "\n")
    return 3
}

fun local(args: List<String>): Int {
    val flags: LocalFlags
    try {
        flags = parseLocalFlags(args)
    } catch (e: LocalUsage) {
        return localUsageError(e.message ?: "bad arguments")
    }
    val dir: String
    val genkiDir: String
    val program: String
    try {
        dir = abs(flags.dir)
        genkiDir = dir + "/.genki"
        program = programOf(readText(genkiDir + "/gokt.yaml"))
    } catch (e: Exception) {
        return localUsageError("no .genki project in " + flags.dir + ": " + (e.message ?: "gokt.yaml unreadable"))
    }
    val outDir = genkiDir + "/out"
    try {
        mkdirAll(outDir, ModePerm)
    } catch (e: Exception) {
        return localFail("cannot create " + outDir + ": " + (e.message ?: ""))
    }
    val buildLog = outDir + "/build.log"
    if (!buildAgent(genkiDir, program, buildLog)) {
        printLog(buildLog)
        return localFail("build failed")
    }

    val tui = !flags.plain && !Theme.noColor() && stdoutIsTerminal()
    val events = Chan<Message>(1024)
    val printer = PlainPrinter { line -> println(line) }
    // Set by the run goroutine (serve runs there); read after it has finished.
    var sawEnd = false
    val onEvent: (Message) -> Unit = { m ->
        if (m is RunEnd) sawEnd = true
        if (tui) events.send(m) else printer.print(m)
    }
    val runId = "local-" + now().unixMilli().toString()
    // Ctrl-C (plain mode) cancels the run: the signal context is the parent of the run context that serve watches.
    val (sigCtx, stopSignals) = notifyContext(background(), interrupt)
    val (runCtx, cancelRun) = sigCtx.withCancel()
    // `input()` in the RunView (P4-04): the request goes to the screen as the protocol Request, the handler blocks until y / n sends the
    // answer (answers) or the run is cancelled / the screen is closed (askCtx), and the Response closes the prompt bar. Plain mode has no asker.
    val askMu = Mutex()
    val waiting = mutableMapOf<Long, Chan<Boolean>>()
    val (askCtx, stopAsking) = runCtx.withCancel()
    var nextAsk = 0L
    val asker: ((String, String) -> Boolean)? = if (!tui) null else { prompt, stage ->
        val answer = Chan<Boolean>(1)
        askMu.lock()
        nextAsk += 1
        val id = nextAsk
        waiting[id] = answer
        askMu.unlock()
        events.send(Request(id, "input", prompt, mapOf("stage" to stage)))
        var approved = false
        select {
            onReceive(answer) { a -> approved = a }
            onDone(askCtx) { }
        }
        askMu.lock()
        waiting.remove(id)
        askMu.unlock()
        events.send(Response(id, approved, if (approved) "approved" else "rejected", ""))
        approved
    }
    // y / n of the screen: the answer of request id (one answer per request, the channel holds it).
    val onAnswer: (Long, Boolean) -> Unit = { id, approve ->
        askMu.lock()
        val ch = waiting[id]
        askMu.unlock()
        if (ch != null) ch.send(approve)
    }
    val host: RunHost
    try {
        host = RunHost(RunConfig(runId, flags.params, dir, secretValues(genkiDir)), LocalRequestHandler(dir, getenv("GENKI_AUTO_APPROVE") == "1", asker, { line -> if (!tui) println(line) }), onEvent)
    } catch (e: Exception) {
        stopAsking()
        cancelRun()
        return localFail("cannot listen for the agent: " + (e.message ?: ""))
    }

    val agentArgs = mutableListOf<String>()
    val only = flags.only
    if (only != null) {
        agentArgs.add("--only")
        agentArgs.add(only)
    }
    val from = flags.from
    if (from != null) {
        agentArgs.add("--from")
        agentArgs.add(from)
    }
    for ((k, v) in flags.params) {
        agentArgs.add("--param")
        agentArgs.add(k + "=" + v)
    }
    val agentLog = outDir + "/agent.log"
    val spec = AgentSpec(outDir + "/agent", agentArgs, agentEnv(host.socketPath), dir, agentLog)

    // The run goroutine: serve until the run ends (or is lost), then the agent's exit code. finished is closed when both are done.
    val finished = Chan<Boolean>(1)
    var result: HostResult? = null
    var agentCode = 3
    var startError = ""
    var agent: AgentProcess? = null
    try {
        agent = startAgent(spec)
    } catch (e: Exception) {
        startError = e.message ?: "start failed"
        cancelRun()
    }
    val started = agent
    // An agent that exits before it connects (a bad --param) would leave serve() waiting for ever: the run is lost then (exit 3, spec 01).
    val serveEnded = Chan<Boolean>()
    if (started != null) started.watchNeverConnected(NO_CONNECT_GRACE_MS, serveEnded) { cancelRun() }
    go {
        result = host.serve(runCtx)
        serveEnded.close()
        // An agent that ended without run.end: the run is Failed for the screen too.
        if (!sawEnd) onEvent(RunEnd("failed"))
        // An agent that outlives the run by the cancellation grace (spec 03) gets SIGTERM, then SIGKILL.
        if (started != null) agentCode = started.waitWithGrace(TERM_AFTER_MS, KILL_AFTER_MS)
        finished.send(true)
    }
    if (startError == "") {
        if (tui) {
            // q leaves the screen; c and ctrl+c cancel the run from the screen.
            // y / n answer the input prompt; the same RunView code as the Sentinel's (genki.tui).
            runTui(runView(RunViewState(), { host.cancel("cancelled") }, { eventBatchCmd(events) }, onAnswer))
            // The screen is gone: stop a run that is still going (a waiting input is rejected), and keep draining the events so the host never blocks on a full queue.
            host.cancel("screen closed")
            stopAsking()
            go {
                while (true) {
                    events.receive()
                }
            }
        }
    }
    finished.receive()
    stopSignals()
    if (startError != "") return localFail("cannot start the agent: " + startError)
    val res = result ?: HostResult("errored", true, "no result from the host")
    if (res.lost) writeErr("genki local: run lost: " + res.reason + "\n")
    if (agentCode == 3) printLog(agentLog)
    return localExitCode(res, agentCode)
}
