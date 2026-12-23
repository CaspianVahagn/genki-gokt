package genki.dsl

import genki.dsl.docker.CaptureWriter
import genki.dsl.docker.DockerException
import genki.dsl.docker.DockerContainer
import genki.dsl.docker.DockerRunner
import genki.dsl.docker.ExecSpec
import genki.dsl.docker.LineWriter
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
import go.path.filepath.isLocal
import go.path.filepath.join
import gokotlin.fs.readTextOrNull
import gokotlin.GoName

// Thrown by onlyIf { false }. The engine catches it and reports the stage Skipped (not a failure).
class StageSkipped : Exception("stage skipped")

// A step that exited non-zero. The stage fails with this message.
class StepFailed(message: String) : Exception(message)

// Phase 2 receiver of a stage body (spec 02 "DSL surface"). Created by the engine; a body runs once.
// Exceptions thrown here are caught by the engine (Engine.kt runBody), never by Go.
class StageScope(val stageName: String, val rt: RunRuntime, val ctx: Context) {
    private var steps = 0

    // The files of the workspace, relative paths (Workspace.kt).
    val workspace = Workspace(rt.opts.workspace)

    // A line of the stage on stream stdout (a text of several lines is several lines). Masked.
    fun log(line: String) {
        for (l in line.split("\n")) rt.log(stageName, "stdout", l)
    }

    // A warning of the stage: a line on stream stderr with `WARNING: ` in front. Masked.
    fun warn(line: String) {
        for (l in line.split("\n")) rt.log(stageName, "stderr", "WARNING: " + l)
    }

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
        endStep(n, runStep(n) { hostShell(ctx, rt, stageName, cmd, listOf()) })
    }

    // The argv runs on the host with no shell (spec 02, Stage execution). dir is relative to the workspace; env is added to the process's.
    fun exec(vararg command: String, dir: String = "", env: Map<String, String> = mapOf()) {
        hostArgv(command.toList(), dir, env, null)
    }

    @GoName("ExecList")
    fun exec(command: List<String>, dir: String = "", env: Map<String, String> = mapOf()) {
        hostArgv(command, dir, env, null)
    }

    // exec, returning the stdout without its trailing line breaks (stdout is not logged, stderr is).
    fun execOutput(vararg command: String, dir: String = "", env: Map<String, String> = mapOf()): String {
        val cap = CaptureWriter()
        hostArgv(command.toList(), dir, env, cap)
        return cap.text()
    }

    @GoName("ExecOutputList")
    fun execOutput(command: List<String>, dir: String = "", env: Map<String, String> = mapOf()): String {
        val cap = CaptureWriter()
        hostArgv(command, dir, env, cap)
        return cap.text()
    }

    // Builds the image of a Dockerfile (spec 02, dockerBuild): dir is a directory of the workspace, the Dockerfile is relative to it. One step,
    // logged as `docker build -t <tag> <dir>`; the image stays after the run (labels genki.run, genki.stage). A failure fails the stage.
    fun dockerBuild(tag: String, dir: String, dockerfile: String = "Dockerfile", buildArgs: Map<String, String> = mapOf()) {
        val context = workspace.path(dir)
        if (!isLocal(dockerfile)) throw PipelineException("dockerfile outside the build directory: " + dockerfile)
        // the cleaned path: "./Dockerfile" and "Dockerfile" are the same file to the context and to the daemon
        val df = join(dockerfile)
        if (rt.opts.noDocker) {
            rt.log(stageName, "host", "dockerBuild " + tag + " skipped with --no-docker")
            return
        }
        val n = beginStep(shellLine(listOf("docker", "build", "-t", tag, dir)), "host")
        val code = runStep(n) {
            val d = openDocker(ctx)
            try {
                d.buildImage(tag, context, df, buildArgs, stageLabels(rt.opts.runId, stageName)) { stream, line -> rt.log(stageName, stream, line) }
            } catch (e: DockerException) {
                throw DockerException(buildFailure(e.message ?: "build failed", readTextOrNull(join(context, df)) ?: ""))
            } finally {
                d.close()
            }
            0
        }
        endStep(n, code)
    }

    // One exec step on the host: the argv in the workspace (dir relative to it), capture null: stdout is logged.
    private fun hostArgv(argv: List<String>, dir: String, env: Map<String, String>, capture: CaptureWriter?) {
        if (argv.isEmpty()) throw PipelineException("exec needs a command")
        val n = beginStep(shellLine(argv.map { rt.masker.mask(it) }), "host")
        val workDir = stageHostDir(rt.opts.workspace, dir)
        val code = runStep(n) { hostCommand(ctx, rt, stageName, argv, workDir, envLines(env), capture) }
        finishStep(n, code, overflowReason(capture))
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

    // Numbers the step, emits StepStart and echoes the command as a log line on stream. The command is masked: it may hold a secret
    // (an argument of exec), and StepStart is not masked by the log.
    fun beginStep(cmd: String, stream: String): Int {
        steps += 1
        val shown = rt.masker.mask(cmd)
        rt.emit(StepStart(stageName, steps, shown))
        rt.log(stageName, stream, "\$ " + shown)
        return steps
    }

    // Runs the body of a step, which returns the exit code. A body that throws (a cancel, a start error) still ends the step: StepEnd
    // with code -1 goes out before the exception does.
    fun runStep(step: Int, body: () -> Int): Int {
        var code = -1
        var returned = false
        try {
            code = body()
            returned = true
        } finally {
            if (!returned) rt.emit(StepEnd(stageName, step, code))
        }
        return code
    }

    // Ends the step: StepEnd with its code, then StepFailed when the code is not 0.
    fun endStep(step: Int, code: Int) {
        finishStep(step, code, "")
    }

    // endStep for a step that fails for a reason of its own (the output was over the cap): a 0 is sent as 1 and the stage fails with the reason.
    fun finishStep(step: Int, code: Int, reason: String) {
        val sent = if (reason != "" && code == 0) 1 else code
        rt.emit(StepEnd(stageName, step, sent))
        if (reason != "") throw StepFailed("step " + step + ": " + reason)
        if (code != 0) throw StepFailed("step " + step + " exited with " + code)
    }
}

// Receiver of docker { }. The container starts at the first step, so env(), workdir() and user() must come before it; it is removed when
// the block ends. Spec 02, Stage execution: workdir and user are the block's defaults, a step's own dir, user and env win for that step.
class DockerScope(private val scope: StageScope, private val image: String) {
    private val envLines = mutableListOf<String>()
    private var workdirPath = "/workspace"
    private var userName = ""
    private var started = false
    private var runner: DockerRunner? = null
    private var container: DockerContainer? = null

    fun env(key: String, value: String) {
        checkBeforeSteps("env(\"$key\")")
        envLines.add("$key=$value")
    }

    // The working directory of the block's steps: a container path, /workspace by default.
    fun workdir(path: String) {
        checkBeforeSteps("workdir(\"$path\")")
        if (path == "") throw PipelineException("workdir() needs a path in docker(\"$image\")")
        workdirPath = path
    }

    // The user of the block's steps (uid, uid:gid or a name); "" is the image's user.
    fun user(name: String) {
        checkBeforeSteps("user(\"$name\")")
        userName = name
    }

    private fun checkBeforeSteps(what: String) {
        if (started) throw PipelineException("$what must come before the first sh() or exec() in docker(\"$image\")")
    }

    fun sh(cmd: String) {
        runIn(listOf("sh", "-c", cmd), cmd, "", "", mapOf(), null)
    }

    // The argv runs with no shell, in dir (relative to the block's workdir), as user, with env added to the block's.
    fun exec(vararg command: String, dir: String = "", user: String = "", env: Map<String, String> = mapOf()) {
        runCommand(command.toList(), dir, user, env, null)
    }

    @GoName("ExecList")
    fun exec(command: List<String>, dir: String = "", user: String = "", env: Map<String, String> = mapOf()) {
        runCommand(command, dir, user, env, null)
    }

    // exec, returning the stdout without its trailing line breaks (stdout is not logged, stderr is).
    fun execOutput(vararg command: String, dir: String = "", user: String = "", env: Map<String, String> = mapOf()): String {
        val cap = CaptureWriter()
        runCommand(command.toList(), dir, user, env, cap)
        return cap.text()
    }

    @GoName("ExecOutputList")
    fun execOutput(command: List<String>, dir: String = "", user: String = "", env: Map<String, String> = mapOf()): String {
        val cap = CaptureWriter()
        runCommand(command, dir, user, env, cap)
        return cap.text()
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

    private fun runCommand(argv: List<String>, dir: String, user: String, env: Map<String, String>, capture: CaptureWriter?) {
        if (argv.isEmpty()) throw PipelineException("exec needs a command")
        runIn(argv, shellLine(argv.map { scope.rt.masker.mask(it) }), dir, user, env, capture)
    }

    // One step of the block. display is the command as logged; capture null: stdout is logged line by line.
    private fun runIn(argv: List<String>, display: String, dir: String, user: String, env: Map<String, String>, capture: CaptureWriter?) {
        started = true
        val rt = scope.rt
        val noDocker = rt.opts.noDocker
        val path = stepDir(workdirPath, dir)
        // --no-docker runs the steps on the host: a container directory is valid there only inside the workspace (/workspace). Refused before
        // the step starts, so nothing runs.
        if (noDocker && !inWorkspace(path)) {
            throw PipelineException("directory " + path + " is not in the workspace: with --no-docker the steps run on the host, in /workspace or below")
        }
        val n = scope.beginStep(display, if (noDocker) "host" else "genki")
        val u = if (user != "") user else userName
        val stepEnv = envLines(env)
        val code = scope.runStep(n) {
            if (noDocker) {
                if (u != "") rt.log(scope.stageName, "host", "user " + u + " is ignored with --no-docker")
                hostCommand(scope.ctx, rt, scope.stageName, argv, hostDir(rt.opts.workspace, path), envLines.toList() + stepEnv, capture)
            } else {
                execInContainer(argv, path, u, stepEnv, capture)
            }
        }
        scope.finishStep(n, code, overflowReason(capture))
    }

    private fun execInContainer(argv: List<String>, dir: String, user: String, stepEnv: List<String>, capture: CaptureWriter?): Int {
        val c = container ?: startContainer()
        // GK-025: runner is set by startContainer(), which the line above runs on first use
        val d = runner!!
        val spec = ExecSpec(user, dir, stepEnv)
        val rt = scope.rt
        val stage = scope.stageName
        if (capture != null) {
            return d.execWith(c, argv, spec, capture, { stream, line -> rt.log(stage, stream, line) })
        }
        val out = LineWriter("stdout", { stream, line -> rt.log(stage, stream, line) })
        val code = d.execWith(c, argv, spec, out, { stream, line -> rt.log(stage, stream, line) })
        out.flush()
        return code
    }

    // Opens a runner bound to the stage context (cancelling it stops the exec and removes the container).
    private fun startContainer(): DockerContainer {
        val d = openDocker(scope.ctx)
        runner = d
        d.ensureImage(image)
        val rt = scope.rt
        val c = d.startContainer(image, rt.opts.workspace, envLines, stageLabels(rt.opts.runId, scope.stageName))
        container = c
        return c
    }
}

// The container path of a step's directory: dir relative to the block's workdir, or an absolute path as it is ("" is the workdir).
private fun stepDir(base: String, dir: String): String = if (dir.startsWith("/")) join(dir) else join(base, dir)

// Whether a container path is /workspace or below it.
private fun inWorkspace(path: String): Boolean = path == "/workspace" || path.startsWith("/workspace/")

// The host directory of a stage's exec (no container): dir relative to the workspace, or an absolute path (/workspace is the workspace).
private fun stageHostDir(workspace: String, dir: String): String = if (dir.startsWith("/")) hostDir(workspace, join(dir)) else join(workspace, dir)

// The host path of a container path of a step: /workspace is the workspace (it is the workspace on the host, --no-docker and exec).
private fun hostDir(workspace: String, path: String): String = if (path == "/workspace") workspace else if (path.startsWith("/workspace/")) join(workspace, path.substring(11)) else path

// The arguments as one line for a shell (spec 02, Stage execution).
fun shellLine(argv: List<String>): String {
    var out = ""
    for (i in 0 until argv.size) {
        if (i > 0) out += " "
        out += shellArg(argv[i])
    }
    return out
}

// Characters an argument may have and still be shown as it is.
private const val SHELL_SAFE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-./:=@%+,"

// One argument for a shell: safe ones as they are, the others and the empty one in single quotes, with ' written as '\''. A line break is
// shown as \n / \r, so the command stays one log line.
private fun shellArg(arg: String): String {
    val shown = arg.replace("\n", "\\n").replace("\r", "\\r")
    var safe = shown != ""
    for (ch in shown) {
        if (!SHELL_SAFE.contains(ch)) safe = false
    }
    if (safe) return shown
    return "'" + shown.replace("'", "'\\''") + "'"
}

// The message of a failed build (spec 02, dockerBuild). The daemon's classic builder says that an option needs BuildKit (`--mount`); a heredoc in
// a COPY or ADD line fails as "no source files were specified", so that failure is named when the Dockerfile has such a line. Any other
// failure keeps the daemon's message (a shift in a RUN, a commented `--mount`, an unreachable daemon).
fun buildFailure(message: String, dockerfileText: String): String {
    val heredocCopy = message.contains("no source files were specified") && copyHeredoc(dockerfileText)
    if (message.contains("requires BuildKit") || heredocCopy) {
        return "the Dockerfile needs BuildKit (RUN --mount, heredocs): dockerBuild uses the classic builder: " + message
    }
    return message
}

// Whether an instruction line of the Dockerfile (COPY or ADD) has a heredoc.
private fun copyHeredoc(text: String): Boolean {
    for (line in text.split("\n")) {
        val l = line.trim().uppercase()
        if ((l.startsWith("COPY ") || l.startsWith("ADD ")) && line.contains("<<")) return true
    }
    return false
}

// The "KEY=value" entries of an env map.
private fun envLines(env: Map<String, String>): List<String> {
    val out = mutableListOf<String>()
    for ((k, v) in env) out.add(k + "=" + v)
    return out
}

// The reason a step fails for its output: execOutput over MAX_CAPTURE. "" when it did not.
private fun overflowReason(capture: CaptureWriter?): String = if (capture != null && capture.overflowed()) "execOutput: stdout is over 10 MiB" else ""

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
