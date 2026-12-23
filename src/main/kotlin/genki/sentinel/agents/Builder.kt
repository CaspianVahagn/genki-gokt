package genki.sentinel.agents

import genki.dsl.docker.DockerContainer
import genki.dsl.docker.OneShot
import genki.dsl.docker.openDocker
import go.context.Context
import go.context.background
import go.os.getgid
import go.os.getuid
import go.os.stat
import go.regexp.mustCompile
import gokotlin.concurrent.*
import gokotlin.fs.readText

// The build half of spec 05 ("Build in builder container"): turns a prepared work directory into work/out/agent.

// workDir holds repo/ (the checkout, writable), genki/ (the library copy, absent without a configured library) and out/ (empty, the agent
// lands in out/agent). pipelineDir is the `.genki` directory below repo/.
class BuildRequest(val buildId: Long, val repoId: Long, val treeSha256: String, val pipelineDir: String, val workDir: String)

// ok: work/out/agent exists. Otherwise reason says why ("build exited with code 2", "timeout after 900 s", "docker: ...").
class BuildResult(val ok: Boolean, val reason: String)

interface AgentBuilder {
    // Runs the build and calls onLine for every line of its output (stdout and stderr, in order). Never throws: a failure is a BuildResult.
    // ctx is the Sentinel's, not a run's: cancelling a waiting run must not stop a build.
    fun build(ctx: Context, req: BuildRequest, onLine: (String) -> Unit): BuildResult

    // Removes the containers of builds that no longer have a Sentinel waiting for them (boot recovery). Never throws.
    fun removeBuildContainers()
}

// Volumes and mount points of spec 05. The image creates /cache/home and /cache/gomod world-writable, so that a new named volume is writable
// for the non-root user the container runs as.
// The image `builder/build-image.sh` tags (genki-builder:<gokt version>) and the default build timeout in seconds (SentinelConfig).
const val DEFAULT_BUILDER_IMAGE = "genki-builder:v0.17.0-alpha"
const val DEFAULT_BUILD_TIMEOUT_S = 900L

const val VOLUME_GOMOD = "genki-gomod"
const val VOLUME_GOKT_CACHE = "genki-gokt-cache"
const val BUILD_LABEL = "genki.agentbuild"

// gokt doctor only reports the toolchain; the first build downloads the JDK and the compiler jars into the cache volume.
// The first build of a fresh consumer project completes its go.mod and go.sum (gokt v0.8.0-alpha).
// GOWORK=off: a go.work of the repo does not list .genki, and go build would refuse it.
private const val BUILD_SCRIPT = "set -eo pipefail\n" +
    "echo '==> gokt doctor'\n" +
    "gokt --yes --plain doctor\n" +
    "echo '==> gokt build'\n" +
    "gokt --yes --plain build\n" +
    "echo '==> go build'\n" +
    "GOWORK=off go build -o /out/agent \"./gen/cmd/\$GENKI_PROGRAM\"\n" +
    "echo '==> done'\n"

class DockerAgentBuilder(private val image: String, private val timeoutS: Long) : AgentBuilder {
    override fun build(ctx: Context, req: BuildRequest, onLine: (String) -> Unit): BuildResult {
        val program = try {
            programOf(readText(req.workDir + "/repo/" + req.pipelineDir + "/gokt.yaml"))
        } catch (e: Exception) {
            return BuildResult(false, "cannot read " + req.pipelineDir + "/gokt.yaml: " + (e.message ?: "failed"))
        }
        if (program == "") return BuildResult(false, req.pipelineDir + "/gokt.yaml has no `program:` (the directory below gen/cmd/)")
        val (tctx, cancel) = ctx.withTimeout(timeoutS.seconds)
        try {
            val docker = try {
                openDocker(tctx)
            } catch (e: Exception) {
                return BuildResult(false, "docker: " + (e.message ?: "cannot open the client"))
            }
            try {
                if (!docker.ping()) return BuildResult(false, "docker daemon not reachable")
                if (!docker.hasImage(image)) return BuildResult(false, "builder image " + image + " not found: build it with builder/build-image.sh")
                val binds = mutableListOf(
                    req.workDir + "/repo:/work/repo",
                    req.workDir + "/out:/out",
                    VOLUME_GOMOD + ":/cache/gomod",
                    VOLUME_GOKT_CACHE + ":/cache/home",
                )
                if (isDirectory(req.workDir + "/genki")) binds.add(req.workDir + "/genki:/work/genki")
                val spec = OneShot(
                    image,
                    listOf("bash", "-c", BUILD_SCRIPT),
                    listOf("GENKI_PROGRAM=" + program),
                    binds,
                    getuid().toString() + ":" + getgid().toString(),
                    "/work/repo/" + req.pipelineDir,
                    mapOf(BUILD_LABEL to req.buildId.toString()),
                )
                val code = try {
                    docker.runToExit(spec) { _, line -> onLine(line) }
                } catch (e: Exception) {
                    if (tctx.err() != null) return BuildResult(false, "timeout after " + timeoutS.toString() + " s")
                    return BuildResult(false, "docker: " + (e.message ?: "failed"))
                }
                if (code != 0) return BuildResult(false, "build exited with code " + code.toString())
                return BuildResult(true, "")
            } finally {
                docker.close()
            }
        } finally {
            cancel()
        }
    }

    override fun removeBuildContainers() {
        try {
            val docker = openDocker(background())
            try {
                for (id in docker.containersWithLabelKey(BUILD_LABEL)) {
                    try {
                        docker.remove(DockerContainer(id))
                    } catch (e: Exception) {
                        // gone already
                    }
                }
            } finally {
                docker.close()
            }
        } catch (e: Exception) {
            // no docker daemon: no containers
        }
    }
}

// The value of `program:` in a gokt.yaml (top-level key; a trailing comment and quotes are dropped), or "". Only names made of
// letters, digits, '_', '-' and '.' count: the name ends up in a shell command.
fun programOf(yaml: String): String {
    for (raw in yaml.split("\n")) {
        if (!raw.startsWith("program:")) continue
        var v = raw.substring(8)
        val hash = v.indexOf("#")
        if (hash >= 0) v = v.substring(0, hash)
        v = v.trim().trim('"').trim('\'')
        return if (PROGRAM_NAME.matchString(v)) v else ""
    }
    return ""
}

private val PROGRAM_NAME = mustCompile("^[A-Za-z0-9_][A-Za-z0-9_.-]*$")

private val DIAGNOSTIC = mustCompile("^\\S+\\.kt:[0-9]+:[0-9]+: error:")

// true for a line like `/work/repo/.genki/src/main/kotlin/Pipeline.kt:12:5: error: Unresolved reference 'x'`.
fun isDiagnostic(line: String): Boolean = DIAGNOSTIC.matchString(line)

// The diagnostic as it is stored and shown: the container's `/work/repo/` prefix dropped.
fun cleanDiagnostic(line: String): String = line.replace("/work/repo/", "").trim()

fun isDirectory(path: String): Boolean = try {
    stat(path).isDir()
} catch (e: Exception) {
    false
}
