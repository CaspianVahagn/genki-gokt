package genki.dsl.docker

import go.context.Context
import go.context.background
import go.io.Writer
import go.io.pipe
import go.io.Reader
import go.encoding.json.newDecoder
import go.io.eof
import go.errors.`is`
import go.strings.newReader as newStringReader
import go.sync.Mutex
import go.time.sleep
import go.github.com.moby.moby.api.pkg.stdcopy.stdCopy
import go.github.com.moby.moby.api.types.container.Config
import go.github.com.moby.moby.api.types.container.HostConfig
import go.github.com.moby.moby.client.*
import gokotlin.concurrent.*

// Spec: docs/spec/02-pipeline-dsl.md#stage-execution (one container per docker {} block, steps are execs),
// docs/spec/01-architecture.md#constraints (labels genki.run, genki.stage). Decision D15.
// Docker API: github.com/moby/moby/client v0.6.3 (the old github.com/docker/docker/client is deprecated).

class DockerException(message: String) : Exception(message)

// A container started by DockerRunner. `stop` is closed by remove() so the cancel watcher goroutine exits.
class DockerContainer(val id: String) {
    val stop = Chan<Unit>()
    var removed = false
    // Held by whoever removes the container: the cancel watcher and remove() take turns, so remove() returns only after the removal is over.
    val mu = Mutex()
}

// A container that runs one command to its end (the agent builder, spec 05): image, argv, environment, bind mounts "host:container[:ro]",
// the user ("uid:gid", "" = the image's), the working directory and the labels.
class OneShot(
    val image: String,
    val cmd: List<String>,
    val env: List<String>,
    val binds: List<String>,
    val user: String,
    val workDir: String,
    val labels: Map<String, String>,
)

// The options of one exec in a container: user ("" = the container's), working directory (an absolute container path, "" = the
// container's) and environment ("KEY=value" entries, added to the container's; a later entry wins).
class ExecSpec(val user: String, val workDir: String, val env: List<String>)

// One object of the daemon's build answer (the fields match by name, case-insensitively).
private data class BuildMessage(val stream: String = "", val error: String = "", val errorDetail: BuildErrorDetail? = null)

private data class BuildErrorDetail(val message: String = "")

// Labels every genki container carries (spec 01 constraints).
fun stageLabels(run: String, stage: String): Map<String, String> = mapOf("genki.run" to run, "genki.stage" to stage)

// Client for DOCKER_HOST (the default daemon socket when unset); the API version is negotiated. Throws if the client cannot be created; it does not contact the daemon.
fun openDocker(ctx: Context): DockerRunner {
    val c = new(withHostFromEnv(), withAPIVersionNegotiation())
    return DockerRunner(c, ctx)
}

// ctx: cancelling it stops the exec in flight and removes the containers this runner started.
class DockerRunner(private val client: Client, private val ctx: Context) {
    // Removal must not use ctx: after a cancel every call on ctx fails at once.
    private val removeCtx: Context = background()

    // True when the daemon answers a ping.
    fun ping(): Boolean {
        try {
            client.ping(ctx, PingOptions())
            return true
        } catch (e: Exception) {
            return false
        }
    }

    // True when the image is present locally (nothing is pulled).
    fun hasImage(ref: String): Boolean {
        try {
            client.imageInspect(ctx, ref)
            return true
        } catch (e: Exception) {
            return false
        }
    }

    // Pulls ref unless it is already present locally.
    fun ensureImage(ref: String) {
        try {
            client.imageInspect(ctx, ref)
            return
        } catch (e: Exception) {
            // not present: pull below
        }
        val resp = client.imagePull(ctx, ref, ImagePullOptions())
        try {
            resp.wait(ctx)
        } finally {
            resp.close()
        }
    }

    // Creates and starts a container that keeps running (entrypoint override) so that steps can exec in it.
    // The workspace is bind-mounted at /workspace, which is also the working directory.
    fun startContainer(image: String, workspace: String, env: List<String>, labels: Map<String, String>): DockerContainer {
        val cfg = Config()
        cfg.image = image
        cfg.entrypoint = mutableListOf("sleep", "infinity")
        cfg.workingDir = "/workspace"
        cfg.env = env.toMutableList()
        cfg.labels = labels.toMutableMap()
        val hc = HostConfig()
        hc.binds = mutableListOf(workspace + ":/workspace")
        // `sleep` as PID 1 does not reap orphans: a process a step left behind would stay a zombie (docker run --init)
        hc.init = true
        val opts = ContainerCreateOptions()
        opts.config = cfg
        opts.hostConfig = hc
        val created = client.containerCreate(ctx, opts)
        val c = DockerContainer(created.id)
        // Cancel watcher: when ctx is cancelled, force-remove the container. Not started for a context that never cancels.
        val done = ctx.done()
        if (done != null) {
            val stop = c.stop
            go {
                select {
                    onReceive(done) { _ ->
                        c.mu.lock()
                        try {
                            if (!c.removed) {
                                c.removed = true
                                client.containerRemove(removeCtx, c.id, forceRemove())
                            }
                        } catch (e: Exception) {
                            // already removed
                        } finally {
                            c.mu.unlock()
                        }
                    }
                    onReceive(stop) { _ -> }
                }
            }
        }
        client.containerStart(ctx, c.id, ContainerStartOptions())
        return c
    }

    // Runs spec to its end: creates the container, streams stdout and stderr line by line to onLine(stream, line), waits for it to stop and
    // returns the exit code. The container is removed at the end, also when ctx is cancelled or times out (then this throws DockerException).
    fun runToExit(spec: OneShot, onLine: (String, String) -> Unit): Int {
        val cfg = Config()
        cfg.image = spec.image
        cfg.cmd = spec.cmd.toMutableList()
        cfg.workingDir = spec.workDir
        cfg.env = spec.env.toMutableList()
        cfg.labels = spec.labels.toMutableMap()
        if (spec.user != "") cfg.user = spec.user
        val hc = HostConfig()
        hc.binds = spec.binds.toMutableList()
        val opts = ContainerCreateOptions()
        opts.config = cfg
        opts.hostConfig = hc
        val created = client.containerCreate(ctx, opts)
        val c = DockerContainer(created.id)
        try {
            client.containerStart(ctx, c.id, ContainerStartOptions())
            val lo = ContainerLogsOptions()
            lo.showStdout = true
            lo.showStderr = true
            lo.follow = true
            val logs = client.containerLogs(ctx, c.id, lo)
            val out = LineWriter("stdout", onLine)
            val err = LineWriter("stderr", onLine)
            try {
                stdCopy(out, err, logs)
            } catch (e: Exception) {
                throw DockerException("container log stream: " + (e.message ?: "failed"))
            } finally {
                logs.close()
            }
            out.flush()
            err.flush()
            // The log stream ends when the container stops; the state can lag a moment behind.
            var tries = 0
            while (true) {
                val st = client.containerInspect(removeCtx, c.id, ContainerInspectOptions()).container.state
                if (st != null && !st.running) return st.exitCode
                tries++
                if (tries > 100) throw DockerException("container did not stop")
                sleep(50.milliseconds)
            }
        } finally {
            try {
                remove(c)
            } catch (e: Exception) {
                // already gone
            }
        }
    }

    // Runs cmd via sh -c style argv in the container. onLine(stream, line) gets each line of stdout and stderr,
    // stream is "stdout" or "stderr". Returns the exit code. Exceptions from onLine do not escape (see LineWriter).
    fun exec(c: DockerContainer, cmd: List<String>, onLine: (String, String) -> Unit): Int {
        val out = LineWriter("stdout", onLine)
        val code = execWith(c, cmd, ExecSpec("", "", listOf()), out, onLine)
        out.flush()
        return code
    }

    // exec with the user, working directory and environment of one step (spec 02, Stage execution). The bytes of stdout go to stdout
    // (a LineWriter for lines, a CaptureWriter for execOutput; the caller flushes a LineWriter); stderr lines go to onLine("stderr", line).
    // Returns the exit code of the process.
    fun execWith(c: DockerContainer, cmd: List<String>, spec: ExecSpec, stdout: Writer, onLine: (String, String) -> Unit): Int {
        val eo = ExecCreateOptions()
        eo.attachStdout = true
        eo.attachStderr = true
        eo.cmd = cmd.toMutableList()
        eo.user = spec.user
        eo.workingDir = spec.workDir
        eo.env = spec.env.toMutableList()
        val created = client.execCreate(ctx, c.id, eo)
        val att = client.execAttach(ctx, created.id, ExecAttachOptions())
        val err = LineWriter("stderr", onLine)
        try {
            stdCopy(stdout, err, att.reader)
        } catch (e: Exception) {
            throw DockerException("exec stream: " + e.message)
        } finally {
            att.close()
        }
        err.flush()
        val info = client.execInspect(ctx, created.id, ExecInspectOptions())
        return info.exitCode
    }

    // Force-removes the container. Idempotent for the caller; the cancel watcher stops after this.
    fun remove(c: DockerContainer) {
        c.mu.lock()
        try {
            if (c.removed) return
            c.removed = true
            c.stop.close()
            client.containerRemove(removeCtx, c.id, forceRemove())
        } finally {
            c.mu.unlock()
        }
    }

    // Builds dir (the build context, spec 02 dockerBuild) into the image tag with the daemon's classic builder. The context is streamed from a
    // goroutine through a pipe (BuildContext.kt); the daemon's JSON answer is read as it comes, and onLine(stream, line) gets its output lines.
    // A failure in the answer throws DockerException with the daemon's message. Closing the pipe at the end ends the goroutine.
    fun buildImage(tag: String, dir: String, dockerfile: String, buildArgs: Map<String, String>, labels: Map<String, String>, onLine: (String, String) -> Unit) {
        val (pr, pw) = pipe()
        go { streamBuildContext(pw, dir, dockerfile) }
        val opts = ImageBuildOptions()
        opts.tags = mutableListOf(tag)
        opts.dockerfile = dockerfile
        opts.remove = true
        opts.forceRemove = true
        val args = mutableMapOf<String, String?>()
        for ((k, v) in buildArgs) args[k] = v
        opts.buildArgs = args
        opts.labels = labels.toMutableMap()
        try {
            val res = client.imageBuild(ctx, pr, opts)
            // the answer of ImageBuild always has a body
            val body = res.body!!
            try {
                readBuildAnswer(body, onLine)
            } finally {
                body.close()
            }
        } finally {
            pr.close()
        }
    }

    // The daemon's answer: JSON objects one after another (`stream` lines, an `error` that fails the build; the HTTP status is 200).
    private fun readBuildAnswer(body: Reader, onLine: (String, String) -> Unit) {
        val dec = newDecoder(body)
        while (true) {
            val m = BuildMessage()
            try {
                dec.decode(m)
            } catch (e: GoError) {
                if (`is`(e, eof)) break
                throw DockerException("build output: " + e.message)
            }
            val detail = m.errorDetail
            val failure = if (m.error != "") m.error else if (detail != null) detail.message else ""
            if (failure != "") throw DockerException(failure)
            for (l in m.stream.split("\n")) {
                if (l != "") onLine("stdout", l)
            }
        }
    }

    // Removes the image tag (tests remove the images they built). Force: also when containers use it.
    fun removeImage(tag: String) {
        val o = ImageRemoveOptions()
        o.force = true
        client.imageRemove(removeCtx, tag, o)
    }

    // IDs of all containers (running or stopped) whose label `key` equals `value`.
    // The daemon filters by label (Filters() is make(client.Filters)).
    fun containersWithLabel(key: String, value: String): List<String> {
        val opts = ContainerListOptions()
        opts.all = true
        opts.filters = Filters().add("label", key + "=" + value)
        return client.containerList(removeCtx, opts).items.map { it.id }
    }

    // IDs of all containers (running or stopped) that have the label `key`, whatever its value.
    fun containersWithLabelKey(key: String): List<String> {
        val opts = ContainerListOptions()
        opts.all = true
        opts.filters = Filters().add("label", key)
        return client.containerList(removeCtx, opts).items.map { it.id }
    }

    fun close() {
        client.close()
    }

    private fun forceRemove(): ContainerRemoveOptions {
        val o = ContainerRemoveOptions()
        o.force = true
        return o
    }
}
