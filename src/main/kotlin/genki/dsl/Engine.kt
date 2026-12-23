package genki.dsl

import genki.protocol.*
import go.context.Context
import go.context.background
import genki.dsl.docker.LineWriter
import go.sync.Mutex
import go.time.now
import gokotlin.concurrent.*
import gokotlin.exec.command
import gokotlin.exec.inheritEnv
import gokotlin.exec.runExitCode

// Phase 2: walks the stage tree and runs the bodies. Spec: docs/spec/02-pipeline-dsl.md (Stage execution, Stage states, Constraints).
// Every event goes to the Host; the engine masks Log lines itself before they leave (defense in depth, spec 03 constraints).

// State shared by the stages of one run.
class RunRuntime(val host: Host, val opts: RunOptions, val params: Map<String, String>) {
    val masker = Masker()

    fun emit(m: Message) {
        host.emit(m)
    }

    // A log line of a stage, masked.
    fun log(stage: String, stream: String, line: String) {
        host.emit(Log(stage, stream, masker.mask(line)))
    }

    // A secret value: masked from now on, in the engine and in the host.
    fun addMask(value: String) {
        masker.add(value)
        host.addMask(value)
    }
}

// Declared params with their defaults, overridden by given. Unknown names and values outside choices are a PipelineException.
fun resolveParams(p: Pipeline, given: Map<String, String>): Map<String, String> {
    val out = mutableMapOf<String, String>()
    for (prm in p.params) out[prm.name] = prm.default
    for ((k, v) in given) {
        val prm = p.params.firstOrNull { it.name == k } ?: throw PipelineException("unknown param: " + k)
        if (prm.choices.isNotEmpty() && !prm.choices.contains(v)) {
            throw PipelineException("param " + k + "=" + v + " is not one of " + prm.choices.joinToString(", "))
        }
        out[k] = v
    }
    return out
}

// The stage names that run under --only / --from. Unknown names are a PipelineException (before any event).
fun selectedStages(p: Pipeline, opts: RunOptions): Set<String> {
    val names = stageNames(p.root)
    val only = opts.only
    val from = opts.from
    if (only != null && !names.contains(only)) throw PipelineException("unknown stage for --only: " + only)
    if (from != null && !names.contains(from)) throw PipelineException("unknown stage for --from: " + from)
    val out = mutableSetOf<String>()
    var started = from == null
    for (n in names) {
        if (n == from) started = true
        if (started && (only == null || n == only)) out.add(n)
    }
    return out
}

// Runs the pipeline. Returns the run result; RunEnd is emitted last, after the post blocks.
// ctx: cancelling it cancels the stages in flight (they end Cancelled) and the run ends cancelled.
fun execute(p: Pipeline, host: Host, opts: RunOptions, ctx: Context = background()): RunStatus {
    val sel = selectedStages(p, opts)
    val rt = RunRuntime(host, opts, resolveParams(p, opts.params))
    val root = runNode(p.root, rt, ctx, sel)
    val status = if (root == StageStatus.Failed) {
        RunStatus.Failed
    } else if (root == StageStatus.Cancelled) {
        RunStatus.Cancelled
    } else {
        RunStatus.Succeeded
    }
    runPost(p.post, rt, status)
    rt.emit(RunEnd(wireRunStatus(status)))
    return status
}

fun runNode(node: Node, rt: RunRuntime, ctx: Context, sel: Set<String>): StageStatus = when (node) {
    is Stage -> runStage(node, rt, ctx, sel)
    is Parallel -> runParallel(node.children, rt, ctx, sel)
    is Sequence -> runSequence(node.children, rt, ctx, sel)
}

// Sequential: after a failure the rest is Skipped; after a cancel the rest is Cancelled.
fun runSequence(children: List<Node>, rt: RunRuntime, ctx: Context, sel: Set<String>): StageStatus {
    var result = StageStatus.Succeeded
    var blocked: StageStatus? = null
    for (c in children) {
        val b = blocked
        if (b != null) {
            markStages(c, rt, b)
            continue
        }
        val s = runNode(c, rt, ctx, sel)
        if (s == StageStatus.Failed) {
            result = StageStatus.Failed
            blocked = StageStatus.Skipped
        } else if (s == StageStatus.Cancelled) {
            if (result != StageStatus.Failed) result = StageStatus.Cancelled
            blocked = StageStatus.Cancelled
        }
        if (ctx.err() != null) blocked = StageStatus.Cancelled
    }
    return result
}

// Parallel via group(ctx): the first branch that fails cancels the group context, and the sibling stages end Cancelled.
fun runParallel(children: List<Node>, rt: RunRuntime, ctx: Context, sel: Set<String>): StageStatus {
    val (pctx, pcancel) = ctx.withCancel()
    val mu = Mutex()
    val results = mutableListOf<StageStatus>()
    group(pctx) { gctx ->
        for (c in children) {
            go {
                // Nothing may escape a goroutine of the group: a failure is a status here.
                val s: StageStatus = try {
                    runNode(c, rt, gctx, sel)
                } catch (e: Exception) {
                    rt.log("", "error", e.message ?: "branch failed")
                    StageStatus.Failed
                }
                mu.lock()
                results.add(s)
                mu.unlock()
                if (s == StageStatus.Failed) pcancel()
            }
        }
    }
    pcancel()
    return aggregate(results)
}

fun aggregate(results: List<StageStatus>): StageStatus {
    if (results.contains(StageStatus.Failed)) return StageStatus.Failed
    if (results.contains(StageStatus.Cancelled)) return StageStatus.Cancelled
    if (results.contains(StageStatus.Succeeded)) return StageStatus.Succeeded
    return StageStatus.Skipped
}

fun runStage(stage: Stage, rt: RunRuntime, ctx: Context, sel: Set<String>): StageStatus {
    if (!sel.contains(stage.name)) {
        markStages(stage, rt, StageStatus.Skipped)
        return StageStatus.Skipped
    }
    if (ctx.err() != null) {
        markStages(stage, rt, StageStatus.Cancelled)
        return StageStatus.Cancelled
    }
    return runBody(stage.name, stage.body, rt, ctx)
}

// Stages that do not run still get a start/end pair, so every stage has the same event shape.
fun markStages(node: Node, rt: RunRuntime, status: StageStatus) {
    for (n in stageNames(node)) {
        rt.emit(StageStart(n))
        rt.emit(StageEnd(n, wireStageStatus(status), 0))
    }
}

// Runs one body between StageStart and StageEnd. Any exception ends the stage: Failed (Cancelled when ctx is done), message logged as stream "error".
fun runBody(name: String, body: StageScope.() -> Unit, rt: RunRuntime, ctx: Context): StageStatus {
    rt.emit(StageStart(name))
    val t0 = now().unixMilli()
    var status = StageStatus.Succeeded
    try {
        body(StageScope(name, rt, ctx))
    } catch (e: StageSkipped) {
        status = StageStatus.Skipped
    } catch (e: Exception) {
        status = if (ctx.err() != null) StageStatus.Cancelled else StageStatus.Failed
        rt.log(name, "error", withPosition(e.message ?: "stage failed", pipelinePosition(e.stackTraceToString())))
    }
    rt.emit(StageEnd(name, wireStageStatus(status), now().unixMilli() - t0))
    return status
}

// `<message> (at Pipeline.kt:12)`, or the message alone without a position (spec 02, Stage execution).
fun withPosition(message: String, position: String?): String = if (position == null) message else message + " (at " + position + ")"

// The pipeline's position of a failure (spec 02): the innermost frame of the trace (stackTraceToString(): `\tat fn (file:line)` lines, the
// thrown exception's frames before any `Caused by:`) that is not genki library code, as its path below src/main/kotlin/ (or src/test/kotlin/).
// The frames carry the `//line` positions of the generated Go. null: only library frames.
fun pipelinePosition(trace: String): String? {
    for (line in trace.split("\n")) {
        if (line.startsWith("Caused by:")) return null
        if (!line.startsWith("\tat ") || !line.endsWith(")")) continue
        val open = line.lastIndexOf(" (")
        if (open < 0) continue
        val loc = line.substring(open + 2, line.length - 1)
        val colon = loc.lastIndexOf(":")
        if (colon <= 0) continue
        val file = loc.substring(0, colon)
        if (!file.endsWith(".kt") || file.contains(LIBRARY_SOURCES)) continue
        return shortSourcePath(file) + loc.substring(colon)
    }
    return null
}

// The genki library's own sources; their frames are skipped by pipelinePosition.
const val LIBRARY_SOURCES = "src/main/kotlin/genki/"

// The path of a Kotlin source below its source root: `/w/.genki/src/main/kotlin/ci/Steps.kt` -> `ci/Steps.kt`, else the file name.
// The frame of a program names the real file since v0.8.0-alpha (GK-107 fixed); the cut keeps the TUI line short.
fun shortSourcePath(file: String): String {
    for (root in listOf("src/main/kotlin/", "src/test/kotlin/")) {
        val i = file.lastIndexOf(root)
        if (i >= 0) return file.substring(i + root.length)
    }
    val slash = file.lastIndexOf("/")
    return if (slash < 0) file else file.substring(slash + 1)
}

// Post blocks run on a context of their own, so that `always` also runs after a cancel.
fun runPost(post: PostBlocks, rt: RunRuntime, result: RunStatus) {
    val ctx = background()
    val always = post.always
    if (always != null) runBody("post.always", always, rt, ctx)
    val success = post.success
    if (success != null && result == RunStatus.Succeeded) runBody("post.success", success, rt, ctx)
    val failure = post.failure
    if (failure != null && result == RunStatus.Failed) runBody("post.failure", failure, rt, ctx)
}

// Runs `sh -c cmd` on the host in the workspace. The process is bound to ctx, so a cancel kills it. Each output line goes to the log
// (stream stdout / stderr). Returns the exit code (-1 when killed by a signal).
fun hostShell(ctx: Context, rt: RunRuntime, stage: String, cmd: String, env: List<String>): Int {
    val out = LineWriter("stdout", { s, l -> rt.log(stage, s, l) })
    val err = LineWriter("stderr", { s, l -> rt.log(stage, s, l) })
    val c = command(ctx, "sh", "-c", cmd) {
        dir = rt.opts.workspace
        if (env.isNotEmpty()) inheritEnv(env)
        // A killed shell can leave a child holding the pipes; WaitDelay bounds the wait for them.
        waitDelay = 2.seconds
        stdout = out
        stderr = err
    }
    // A cancelled context kills the shell: its status is -1, as for any signal.
    val code = c.runExitCode()
    out.flush()
    err.flush()
    return code
}
