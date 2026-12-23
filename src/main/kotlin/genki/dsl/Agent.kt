package genki.dsl

import genki.protocol.*
import gokotlin.GoName
import go.net.dial
import go.os.exit
import go.os.getenv
import go.os.getwd
import go.os.stderr
import go.os.args as osArgs
import go.time.now
import go.context.background
import gokotlin.concurrent.*
import gokotlin.json.toJson

// Agent entrypoint (P1-02). Spec: docs/spec/02-pipeline-dsl.md "Agent CLI contract", "Two phases inside the binary";
// docs/spec/03-run-protocol.md "Handshake". Exit codes: 0 succeeded, 1 failed, 2 cancelled, 3 protocol or usage error.

const val AGENT_VERSION = "0.2.0"

const val AGENT_USAGE = "usage: <pipeline> [--describe] [--param k=v]... [--only <stage>] [--from <stage>] [--workspace <dir>] [--no-docker]"

// Parsed agent flags (the table in docs/spec/02-pipeline-dsl.md).
class AgentFlags(
    val describe: Boolean = false,
    val params: Map<String, String> = mapOf(),
    val only: String? = null,
    val from: String? = null,
    val workspace: String = "",
    val noDocker: Boolean = false,
)

// Throws PipelineException on an unknown flag, a flag without its value, or a --param without '='.
fun parseAgentFlags(args: List<String>): AgentFlags {
    var describe = false
    var noDocker = false
    var only: String? = null
    var from: String? = null
    var workspace = ""
    val params = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        i += 1
        val eq = a.indexOf("=")
        val inline: String? = if (a.startsWith("--") && eq > 0) a.substring(eq + 1) else null
        val name = if (inline != null) a.substring(0, eq) else a
        if (name == "--describe") {
            describe = true
        } else if (name == "--no-docker") {
            noDocker = true
        } else if (name == "--param" || name == "--only" || name == "--from" || name == "--workspace") {
            var value = inline ?: ""
            if (inline == null) {
                if (i >= args.size) throw PipelineException("missing value for " + name)
                value = args[i]
                i += 1
            }
            if (name == "--param") {
                val e = value.indexOf("=")
                if (e < 0) throw PipelineException("--param expects k=v, got: " + value)
                params[value.substring(0, e)] = value.substring(e + 1)
            } else if (name == "--only") {
                only = value
            } else if (name == "--from") {
                from = value
            } else {
                workspace = value
            }
        } else {
            throw PipelineException("unknown flag: " + a)
        }
    }
    return AgentFlags(describe, params.toMap(), only, from, workspace, noDocker)
}

// Stable JSON of the stage graph and the declared param names (AgentGraph, struct field order; no maps in it, so the bytes do not vary between runs).
// The Sentinel validates the params of a run against `params` (spec 04).
fun describeJson(p: Pipeline): String {
    val g = describe(p.root)
    return AgentGraph(g.name, g.children, g.parallel, p.params.map { it.name }).toJson()
}

// The agent's main: parses the flags, then --describe, the socket host (GENKI_SOCKET set) or the local host. Returns the exit code.
fun runAgent(args: List<String>, p: Pipeline): Int {
    val flags: AgentFlags
    try {
        flags = parseAgentFlags(args)
    } catch (e: PipelineException) {
        return usageError(e.message ?: "bad arguments")
    }
    if (flags.describe) {
        println(describeJson(p))
        return 0
    }
    val socket = getenv("GENKI_SOCKET")
    if (socket == "") return runLocal(p, flags)
    return runManaged(p, flags, socket)
}

// pipeline(name) { }: the top-level entry of a pipeline program. Exits the process with the agent's code.
// GK-031 / GK-005: the Kotlin name `pipeline` would export as Go `Pipeline` and push class Pipeline to Pipeline_2 (a build warning); the Go name is set here
@GoName("PipelineMain")
fun pipeline(name: String, block: PipelineBuilder.() -> Unit) {
    val p = try {
        definePipeline(name, block)
    } catch (e: PipelineException) {
        usageError(e.message ?: "invalid pipeline")
        exit(3)
        return
    }
    p.sourceFile = pipelineCallerFile(Exception("pipeline").stackTraceToString())
    exit(runAgent(osArgs.drop(1), p))
}

// The file of the program that calls pipeline(..): the innermost frame of the trace taken inside it that is not genki library code (spec 02,
// Stage execution: the `from` position of a failure). "" when there is none.
// GK-128: `go.runtime.caller` does not resolve in gokotlin (no go/runtime binding), so the file comes from the stack trace, which names it as
// the failure positions do.
fun pipelineCallerFile(trace: String): String {
    val loc = innermostFrame(trace) ?: return ""
    return fileOfLocation(loc)
}

// Bare mode: LocalHost in the workspace (flag, else the current directory).
fun runLocal(p: Pipeline, flags: AgentFlags): Int {
    val ws = if (flags.workspace != "") flags.workspace else getwd()
    try {
        resolveParams(p, flags.params)
    } catch (e: PipelineException) {
        return usageError(e.message ?: "bad params")
    }
    val opts = RunOptions(ws, flags.params, flags.only, flags.from, flags.noDocker, "local-" + now().unixMilli())
    val status = try {
        execute(p, LocalHost(ws), opts)
    } catch (e: PipelineException) {
        return usageError(e.message ?: "bad run options")
    }
    return exitCodeOf(status)
}

// Managed mode: connect, hello, await welcome (or reject), run, wait for the host to close the socket.
fun runManaged(p: Pipeline, flags: AgentFlags, socket: String): Int {
    // CLI params and --only / --from are checked before the handshake: a bad value must not leave the host with a socket closed without run.end.
    try {
        resolveParams(p, flags.params)
        selectedStages(p, RunOptions("", mapOf(), flags.only, flags.from, flags.noDocker, ""))
    } catch (e: PipelineException) {
        return usageError(e.message ?: "bad arguments")
    }
    val conn = try {
        dial("unix", socket)
    } catch (e: Exception) {
        return protocolError("connect " + socket + ": " + e.message)
    }
    val writer = NdjsonWriter(conn)
    val reader = NdjsonReader(conn)
    val first: Message? = try {
        writer.write(Hello(PROTOCOL_VERSION, p.name, AGENT_VERSION, describe(p.root)))
        reader.next()
    } catch (e: Exception) {
        return protocolError("handshake: " + e.message)
    }
    if (first == null) return protocolError("host closed the socket before welcome")
    if (first is Reject) return protocolError("rejected: " + first.reason)
    if (first !is Welcome) return protocolError("expected welcome, got " + first.type)
    val welcome: Welcome = first
    try {
        resolveParams(p, welcome.params)
    } catch (e: PipelineException) {
        return protocolError(e.message ?: "bad params")
    }
    val (ctx, cancel) = background().withCancel()
    val host = SocketHost(writer, ctx, cancel)
    for (v in welcome.maskList) host.addMask(v)
    val ws = if (welcome.workspace != "") welcome.workspace else getwd()
    val opts = RunOptions(ws, welcome.params, flags.only, flags.from, flags.noDocker, welcome.runId)
    go { host.readLoop(reader) }
    val status = try {
        execute(p, host, opts, ctx)
    } catch (e: PipelineException) {
        cancel()
        return protocolError(e.message ?: "bad run options")
    }
    if (host.isLost()) return protocolError("connection lost before run.end")
    return exitCodeOf(status)
}

fun exitCodeOf(status: RunStatus): Int = when (status) {
    RunStatus.Succeeded -> 0
    RunStatus.Failed -> 1
    RunStatus.Cancelled -> 2
}

fun usageError(message: String): Int {
    writeErr("genki: " + message + "\n" + AGENT_USAGE + "\n")
    return 3
}

fun protocolError(message: String): Int {
    writeErr("genki: " + message + "\n")
    return 3
}

fun writeErr(text: String) {
    stderr.writeString(text)
}
