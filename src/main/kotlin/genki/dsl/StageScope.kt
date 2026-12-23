package genki.dsl

import genki.dsl.docker.DockerContainer
import genki.dsl.docker.DockerRunner
import genki.dsl.docker.openDocker
import genki.dsl.docker.stageLabels
import genki.protocol.ArtifactMsg
import genki.protocol.StepEnd
import genki.protocol.StepStart
import go.context.Context
import go.crypto.sha256
import go.encoding.hex
import go.io.copy
import go.io.multiWriter
import go.os.ModePerm
import go.os.create
import go.os.mkdirAll
import go.os.open
import go.path.filepath.dir
import go.path.filepath.join

// Thrown by onlyIf { false }. The engine catches it and reports the stage Skipped (not a failure).
class StageSkipped : Exception("stage skipped")

// A step that exited non-zero. The stage fails with this message.
class StepFailed(message: String) : Exception(message)

// Phase 2 receiver of a stage body (spec 02 "DSL surface"). Created by the engine; a body runs once.
// Exceptions thrown here are caught by the engine (Engine.kt runBody), never by Go.
class StageScope(val stageName: String, val rt: RunRuntime, val ctx: Context) {
    private var steps = 0

    fun param(name: String): String = rt.params[name] ?: throw PipelineException("unknown param: " + name)

    // Marks the stage Skipped when cond is false. Call it first in the body: work done before it has already run.
    fun onlyIf(cond: () -> Boolean) {
        if (!cond()) throw StageSkipped()
    }

    // Asks the host for approval; throws GenkiRequestError when rejected (stage Failed).
    fun input(prompt: String) {
        rt.host.request("input", prompt, mapOf("stage" to stageName))
    }

    // Secret value, masked from here on (its value never reaches the log).
    fun secret(name: String): String {
        val v = rt.host.request("secret", name, mapOf<String, String>())
        rt.addMask(v)
        return v
    }

    fun data(key: String): String = rt.host.request("data", key, mapOf<String, String>())

    fun action(name: String, args: Map<String, String>): String = rt.host.request("action", name, args)

    // A command on the host process, in the workspace. Logged as stream "host".
    fun sh(cmd: String) {
        val n = beginStep(cmd, "host")
        val code = hostShell(ctx, rt, stageName, cmd, listOf())
        endStep(n, code)
    }

    // One container per block (spec 02 stage execution). With noDocker the block runs its steps on the host.
    fun docker(image: String, block: DockerScope.() -> Unit) {
        val d = DockerScope(this, image)
        try {
            block(d)
        } finally {
            d.close()
        }
    }

    // Copies <workspace>/<path> to <workspace>/.genki/out/<path> and emits the artifact with its sha256.
    fun archive(path: String) {
        rt.emit(copyArtifact(rt.opts.workspace, path))
    }

    // Numbers the step, emits StepStart and echoes the command as a log line on stream.
    fun beginStep(cmd: String, stream: String): Int {
        steps += 1
        rt.emit(StepStart(stageName, steps, cmd))
        rt.log(stageName, stream, "\$ " + cmd)
        return steps
    }

    fun endStep(step: Int, code: Int) {
        rt.emit(StepEnd(stageName, step, code))
        if (code != 0) throw StepFailed("step " + step + " exited with " + code)
    }
}

// Receiver of docker { }. The container starts at the first sh, so env() must come before it; it is removed when the block ends.
class DockerScope(private val scope: StageScope, private val image: String) {
    private val env = mutableListOf<String>()
    private var runner: DockerRunner? = null
    private var container: DockerContainer? = null

    fun env(key: String, value: String) {
        if (container != null) throw PipelineException("env(\"$key\") must come before the first sh() in docker(\"$image\")")
        env.add("$key=$value")
    }

    fun sh(cmd: String) {
        val rt = scope.rt
        val stream = if (rt.opts.noDocker) "host" else "genki"
        val n = scope.beginStep(cmd, stream)
        val code: Int
        if (rt.opts.noDocker) {
            code = hostShell(scope.ctx, rt, scope.stageName, cmd, env)
        } else {
            code = execInContainer(cmd)
        }
        scope.endStep(n, code)
    }

    fun archive(path: String) {
        scope.archive(path)
    }

    // Removes the container and closes the client. A failure here must not hide the stage's own result.
    fun close() {
        val d = runner ?: return
        try {
            val c = container
            if (c != null) d.remove(c)
        } catch (e: Exception) {
            // already removed by the cancel watcher
        }
        d.close()
    }

    private fun execInContainer(cmd: String): Int {
        val c = container ?: startContainer()
        // GK-025: runner is set by startContainer(), which the line above runs on first use
        val d = runner!!
        return d.exec(c, listOf("sh", "-c", cmd)) { stream, line -> scope.rt.log(scope.stageName, stream, line) }
    }

    // Opens a runner bound to the stage context (cancelling it stops the exec and removes the container).
    private fun startContainer(): DockerContainer {
        val d = openDocker(scope.ctx)
        runner = d
        d.ensureImage(image)
        val rt = scope.rt
        val c = d.startContainer(image, rt.opts.workspace, env, stageLabels(rt.opts.runId, scope.stageName))
        container = c
        return c
    }
}

// Copies the file and hashes it in one pass. Errors (missing source, unwritable target) propagate: the stage fails.
fun copyArtifact(workspace: String, path: String): ArtifactMsg {
    val src = join(workspace, path)
    val dst = join(workspace, ".genki", "out", path)
    mkdirAll(dir(dst), ModePerm)
    val input = open(src)
    val output = create(dst)
    val hasher = sha256.new()
    var size = 0L
    try {
        size = copy(multiWriter(output, hasher), input)
    } finally {
        input.close()
        output.close()
    }
    val sum = hex.encodeToString(hasher.sum(null))
    return ArtifactMsg(path, size, sum)
}
