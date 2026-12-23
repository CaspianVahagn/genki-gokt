package genki.sentinel.agents

import genki.sentinel.store.AgentBuild
import genki.sentinel.store.AgentBuildRepo
import genki.sentinel.store.Repo
import genki.sentinel.store.RepoRepo
import genki.sentinel.store.SOURCE_BUILD
import genki.sentinel.store.SOURCE_UPLOAD
import genki.sentinel.store.STATUS_BUILDING
import genki.sentinel.store.STATUS_FAILED
import genki.sentinel.store.STATUS_READY
import genki.sentinel.store.STATUS_VERIFYING
import go.context.Context
import go.context.background
import go.crypto.sha256
import go.debug.elf.ELFCLASS64
import go.debug.elf.ELFOSABI_LINUX
import go.debug.elf.ELFOSABI_NONE
import go.debug.elf.EM_AARCH64
import go.debug.elf.EM_X86_64
import go.debug.elf.open
import go.encoding.hex
import go.io.Reader
import go.io.copy
import go.io.multiWriter
import go.os.File
import go.os.FileMode
import go.os.chmod
import go.os.createTemp
import go.os.mkdirAll
import go.os.readFile
import go.os.remove
import go.os.removeAll
import go.os.rename
import go.os.stat
import go.sync.Mutex
import gokotlin.concurrent.*
import gokotlin.exec.command
import gokotlin.exec.outputText
import gokotlin.json.isValidJson
import gokotlin.json.decodeJson

// Agent registry: uploaded agent binaries, the pinned agent, the agents built from a repo's `.genki/` and the agent a run uses.
// Spec: docs/spec/05-agent-builds.md (Agents directory, Upload, Resolve agent for a run, Build in builder container, Constraints).

// 200 MiB: the largest accepted upload (the handler wraps the request body with this limit).
const val MAX_AGENT_BYTES = 200L shl 20

// A failure with its HTTP answer: 400 digest or body, 404 no such agent, 409 not Ready or no agent, 422 not a runnable agent.
class AgentException(val status: Int, val code: String, val detail: String) : Exception(detail)

// The agent a run executes: the agent_build id and the binary's path.
class ResolvedAgent(val id: Long, val path: String)

// The param names a graph_json (the `--describe` output) declares; null when it does not say (an agent that predates `params`, or not JSON).
fun graphParams(graphJson: String): List<String>? {
    val g = genki.protocol.AgentGraph()
    try {
        graphJson.decodeJson(g)
    } catch (e: Exception) {
        return null
    }
    return g.params
}

// The names in params that declared does not list, sorted. declared == null (unknown): none.
fun undeclaredNames(declared: List<String>?, params: Map<String, String>): List<String> {
    if (declared == null) return listOf()
    return params.keys.filter { k -> !declared.contains(k) }.sorted()
}


// created = false: the repo already had a Ready upload with the same digest, which is returned.
class UploadResult(val build: AgentBuild, val created: Boolean)

// How many Ready agents (and how many Failed builds) a repo keeps (spec 05 Constraints).
const val KEEP_READY = 10

// The log of a built agent as the REST route serves it: the last MAX_LOG_BYTES of build.log.
class BuildLogText(val build: AgentBuild, val truncated: Boolean, val log: String)

const val MAX_LOG_BYTES = 1 shl 20

// home = the data dir (GENKI_HOME): uploads live in $home/agents/<repoId>/upload-<binSha256>/agent, builds in .../build-<treeSha256>/.
// builder: null = this Sentinel cannot build (resolve of a build repo answers 409). libraryDir: the genki library checkout that is copied to
// /work/genki for the build ("" = none). rootCtx: the builds' parent context (the Sentinel's, not a run's).
class AgentRegistry(
    private val home: String,
    private val builds: AgentBuildRepo,
    private val repos: RepoRepo,
    private val builder: AgentBuilder? = null,
    private val events: BuildEvents = NoBuildEvents(),
    private val libraryDir: String = "",
    private val rootCtx: Context = background(),
) {
    // Guards the decision "reuse, wait or start" per (repo, tree hash) and with it the one-build-per-hash rule; inflight maps the key to the
    // channel that is closed when that build has ended (Ready or Failed, the database says which).
    private val mu = Mutex()
    private val inflight = mutableMapOf<String, Chan<Boolean>>()

    // Streams stream into a temp file under $home/agents/<repoId>/ while hashing it, then checks the digest against sha256Hex (lowercase hex),
    // the ELF header, runs `agent --describe` and moves the file to upload-<binSha256>/agent. Any failure removes the temp file.
    fun storeUpload(repoId: Long, stream: Reader, sha256Hex: String): UploadResult {
        val dir = home + "/agents/" + repoId.toString()
        mkdirAll(dir, FileMode("700".toInt(8)))
        val tmp = createTemp(dir, "upload-*.tmp")
        val tmpPath = tmp.name()
        try {
            val binSha = writeAndHash(tmp, stream)
            if (binSha != sha256Hex) throw AgentException(400, "bad_request", "X-Genki-Sha256 does not match the body")
            val existing = builds.readyByBinSha(repoId, binSha)
            if (existing != null) {
                remove(tmpPath)
                return UploadResult(existing, false)
            }
            checkElf(tmpPath)
            chmod(tmpPath, FileMode("755".toInt(8)))
            val graph = describe(tmpPath)
            val finalDir = dir + "/upload-" + binSha
            mkdirAll(finalDir, FileMode("755".toInt(8)))
            val finalPath = finalDir + "/agent"
            rename(tmpPath, finalPath)
            val row = builds.insert(repoId, SOURCE_UPLOAD, binSha, finalPath, STATUS_READY, graph)
            return UploadResult(row, true)
        } catch (e: Exception) {
            removeQuietly(tmpPath)
            throw e
        }
    }

    // Agents of a repo, newest first (the list endpoint pages them).
    // graphParams of the build's graph_json; null when the build is unknown or says nothing.
    fun declaredOf(id: Long): List<String>? {
        val b = builds.get(id) ?: return null
        return graphParams(b.graphJson)
    }

    fun list(repoId: Long, limit: Long, before: Long?): List<AgentBuild> = builds.page(repoId, limit, before)

    // The builds of several repos (null: all), newest first (GET /api/agents, P8).
    fun listOfRepos(repoIds: List<Long>?, limit: Long, before: Long?): List<AgentBuild> = builds.pageOfRepos(repoIds, limit, before)

    // Pins an agent of the repo. The agent must belong to the repo and be Ready.
    fun pin(repo: Repo, agentId: Long) {
        val b = builds.get(agentId)
        if (b == null || b.repoId != repo.id) throw AgentException(404, "not_found", "no such agent")
        if (b.status != STATUS_READY) throw AgentException(409, "conflict", "agent is not Ready")
        repos.setPinned(repo.id, b.id)
    }

    // The agent for a run of repo, whose checkout is workspace. Upload source: the pinned agent when it is Ready, else a "no agent" error.
    // Build source: the Ready build of the tree hash of workspace/<pipelineDir>; a Building one is waited for (ctx ends the wait, not the build),
    // a Failed one is an error, none starts a build. onBuild(id) is called with the build's id once there is one to wait for.
    fun resolve(ctx: Context, repo: Repo, workspace: String, onBuild: (Long) -> Unit = { _ -> }): ResolvedAgent {
        if (repo.agentSource == SOURCE_UPLOAD) {
            val pinned = repo.pinnedAgentId
            val b = if (pinned == null) null else builds.get(pinned)
            if (b == null || b.status != STATUS_READY || b.repoId != repo.id) {
                throw AgentException(409, "no_agent", "no agent: pin a Ready upload to the repo")
            }
            return ResolvedAgent(b.id, b.path)
        }
        return resolveBuilt(ctx, repo, workspace, onBuild)
    }

    private fun resolveBuilt(ctx: Context, repo: Repo, workspace: String, onBuild: (Long) -> Unit): ResolvedAgent {
        val bld = builder ?: throw AgentException(409, "no_agent", "this Sentinel cannot build agents: upload and pin one")
        val src = workspace + "/" + repo.pipelineDir
        if (!isDirectory(src)) throw AgentException(409, "no_agent", "no " + repo.pipelineDir + "/ in the repository: nothing to build")
        val hash = treeHash(src)
        val key = repo.id.toString() + "/" + hash
        var pass = 0
        while (pass < 4) {
            pass++
            var wait: Chan<Boolean>? = null
            var started: AgentBuild? = null
            mu.lock()
            try {
                val have = builds.byTree(repo.id, hash)
                if (have != null && have.status == STATUS_READY) {
                    if (fileIsPresent(have.path)) return ResolvedAgent(have.id, have.path)
                    // The file is gone: this build counts as none.
                    builds.retire(have.id)
                    touch(have.id)
                } else if (have != null && have.status == STATUS_FAILED) {
                    throw AgentException(409, "build_failed", "agent build failed (build " + have.id.toString() + "): " + have.error)
                } else if (have != null) {
                    wait = inflight[key]
                    if (wait == null) {
                        builds.markFailed(have.id, "build lost")
                        touch(have.id)
                        throw AgentException(409, "build_failed", "agent build failed (build " + have.id.toString() + "): build lost")
                    }
                    started = have
                }
                if (started == null) {
                    val (row, done) = startLocked(bld, repo, workspace, hash)
                    wait = done
                    started = row
                }
            } finally {
                mu.unlock()
            }
            val w = wait ?: continue
            val b = started
            onBuild(b.id)
            var cancelled = false
            select {
                onReceive(w) { _ -> }
                onDone(ctx) { cancelled = true }
            }
            if (cancelled) throw AgentException(409, "cancelled", "cancelled while waiting for agent build " + b.id.toString())
        }
        throw AgentException(409, "no_agent", "agent build did not settle")
    }

    // Starts the build of (repo, hash) from the checkout in workspace: the Building row, the work copy and the build goroutine. The channel
    // closes when the build has ended. mu is held by the caller, which has made sure that no build of the key is running.
    private fun startLocked(bld: AgentBuilder, repo: Repo, workspace: String, hash: String): Pair<AgentBuild, Chan<Boolean>> {
        val key = repo.id.toString() + "/" + hash
        val dir = buildDir(repo.id, hash)
        mkdirAll(dir, FileMode("700".toInt(8)))
        val row = builds.insertBuilding(repo.id, hash, dir + "/agent")
        val done = Chan<Boolean>()
        inflight[key] = done
        touch(row.id)
        // The checkout is copied while the caller still has it; the build outlives the run or request.
        try {
            prepareWork(repo, workspace, dir)
        } catch (e: Exception) {
            finishFailed(row, "cannot prepare the build: " + (e.message ?: "failed"), dir)
            // Not endBuild: it takes mu, which is held here.
            inflight.remove(key)
            done.close()
            throw AgentException(409, "build_failed", "agent build failed (build " + row.id.toString() + "): cannot prepare the build")
        }
        val req = BuildRequest(row.id, repo.id, hash, repo.pipelineDir, dir + "/work")
        go { runBuild(bld, row, req, dir, key, done) }
        return Pair(row, done)
    }

    // False: this Sentinel has no builder.
    fun canBuild(): Boolean = builder != null

    // Build on demand (spec 05): the agent of the tree hash of workspace/<pipelineDir>, without waiting for a build. A Ready one is returned
    // as it is, a running one too; none or a Failed one starts a build (only this call retries a Failed build, a run reports it).
    fun requestBuild(repo: Repo, workspace: String): AgentBuild {
        val bld = builder ?: throw AgentException(409, "no_agent", "this Sentinel cannot build agents: upload and pin one")
        val src = workspace + "/" + repo.pipelineDir
        if (!isDirectory(src)) throw AgentException(409, "no_agent", "no " + repo.pipelineDir + "/ in the repository: nothing to build")
        val hash = treeHash(src)
        val key = repo.id.toString() + "/" + hash
        while (true) {
            var windingDown: Chan<Boolean>? = null
            mu.lock()
            try {
                val have = builds.byTree(repo.id, hash)
                if (have != null) {
                    val running = inflight[key]
                    if (have.status == STATUS_READY) {
                        if (fileIsPresent(have.path)) return have
                        builds.retire(have.id)
                        touch(have.id)
                    } else if (have.status == STATUS_FAILED) {
                        // The row is marked before the build goroutine has removed its work copy: retry only once it is gone.
                        if (running != null) {
                            windingDown = running
                        } else {
                            builds.retire(have.id)
                            touch(have.id)
                        }
                    } else if (running != null) {
                        return have
                    } else {
                        builds.markFailed(have.id, "build lost")
                        builds.retire(have.id)
                        touch(have.id)
                    }
                }
                if (windingDown == null) {
                    val (row, _) = startLocked(bld, repo, workspace, hash)
                    return row
                }
            } finally {
                mu.unlock()
            }
            windingDown.receive()
        }
    }

    private fun buildDir(repoId: Long, hash: String): String = home + "/agents/" + repoId.toString() + "/build-" + hash

    // dir/work/repo: the checkout without .git; dir/work/genki: the library copy; dir/work/out: where the agent lands.
    private fun prepareWork(repo: Repo, workspace: String, dir: String) {
        val work = dir + "/work"
        removeAll(work)
        copyTree(workspace, work + "/repo", setOf(".git"))
        if (libraryDir != "") copyTree(libraryDir, work + "/genki", LIBRARY_COPY_SKIP)
        mkdirAll(work + "/out", FileMode("700".toInt(8)))
    }

    // The build goroutine: builds, verifies, records the end, then wakes the waiters.
    private fun runBuild(bld: AgentBuilder, row: AgentBuild, req: BuildRequest, dir: String, key: String, done: Chan<Boolean>) {
        try {
            val sink = BuildLogSink(row.id, dir + "/build.log", events)
            val result = try {
                bld.build(rootCtx, req) { l -> sink.line(l) }
            } catch (e: Exception) {
                BuildResult(false, "builder: " + (e.message ?: "failed"))
            }
            sink.close()
            if (!result.ok) {
                val diag = sink.firstDiagnostic()
                finishFailed(row, if (diag != "") diag else result.reason, dir)
            } else {
                verifyAndPublish(row, dir)
            }
        } catch (e: Exception) {
            finishFailed(row, "internal: " + (e.message ?: "unexpected failure"), dir)
        } finally {
            endBuild(key, row.repoId, done)
        }
    }

    // Verifying: --describe of the built binary; then it moves to build-<hash>/agent and the row is Ready.
    private fun verifyAndPublish(row: AgentBuild, dir: String) {
        val built = dir + "/work/out/agent"
        builds.setStatus(row.id, STATUS_VERIFYING)
        touch(row.id)
        try {
            chmod(built, FileMode("755".toInt(8)))
            val graph = describe(built)
            val sha = hex.encodeToString(hashOf(readFile(built)))
            rename(built, dir + "/agent")
            builds.markReady(row.id, sha, graph)
            removeAll(dir + "/work")
            touch(row.id)
        } catch (e: AgentException) {
            finishFailed(row, "describe: " + e.detail, dir)
        } catch (e: Exception) {
            finishFailed(row, "verify: " + (e.message ?: "failed"), dir)
        }
    }

    private fun finishFailed(row: AgentBuild, error: String, dir: String) {
        builds.markFailed(row.id, error)
        removeAll(dir + "/work")
        touch(row.id)
    }

    // The build is over (its row says how): the key leaves the map before the waiters wake, so a retry does not wait for it again.
    private fun endBuild(key: String, repoId: Long, done: Chan<Boolean>) {
        mu.lock()
        inflight.remove(key)
        mu.unlock()
        done.close()
        gc(repoId)
    }

    // Publishes the row as it is now.
    private fun touch(id: Long) {
        val b = builds.get(id) ?: return
        try {
            events.updated(b)
        } catch (e: Exception) {
            // an event must not fail a build
        }
    }

    // Retention (spec 05 Constraints): the repo keeps its newest KEEP_READY Ready agents, the pinned one and those active runs use; the others
    // are Retired and their directory is deleted. Of the Failed builds the newest KEEP_READY stay (their log is the answer to "why").
    // Holds mu: a build that is being started reuses the directory of an older build of its tree, which must not be deleted under it.
    fun gc(repoId: Long) {
        mu.lock()
        try {
            val pinned = repos.get(repoId)?.pinnedAgentId
            val used = builds.usedByActiveRuns(repoId)
            retireBeyond(builds.ofStatus(repoId, STATUS_READY), pinned, used)
            retireBeyond(builds.ofStatus(repoId, STATUS_FAILED), null, setOf())
        } catch (e: Exception) {
            // retention is housekeeping: the next build tries again
        } finally {
            mu.unlock()
        }
    }

    private fun retireBeyond(newestFirst: List<AgentBuild>, pinned: Long?, used: Set<Long>) {
        var i = 0
        for (b in newestFirst) {
            i++
            if (i <= KEEP_READY || b.id == pinned || used.contains(b.id)) continue
            builds.retire(b.id)
            val dir = dirOf(b.path)
            if (dir.startsWith(home + "/agents/") && dir.length > home.length + 9) removeAll(dir)
            touch(b.id)
        }
    }

    // Boot: builds that were running when the Sentinel went down are Failed, their containers and work copies are removed, retention runs.
    // Returns how many builds it failed.
    fun recoverBuilds(): Int {
        val b = builder
        if (b != null) b.removeBuildContainers()
        var n = 0
        for (row in builds.withStatus(listOf(STATUS_BUILDING, STATUS_VERIFYING))) {
            builds.markFailed(row.id, "sentinel restarted")
            removeAll(dirOf(row.path) + "/work")
            touch(row.id)
            n++
        }
        for (id in builds.repoIds()) gc(id)
        return n
    }

    // The log of a built agent of the repo (the last MAX_LOG_BYTES). 404: no such agent of this repo, an upload, or its log is gone.
    fun buildLog(repo: Repo, agentId: Long): BuildLogText {
        val b = builds.get(agentId)
        if (b == null || b.repoId != repo.id || b.source != SOURCE_BUILD) throw AgentException(404, "not_found", "no such built agent")
        val bytes = try {
            readFile(dirOf(b.path) + "/build.log")
        } catch (e: Exception) {
            throw AgentException(404, "not_found", "the build log is gone")
        }
        val cut = bytes.size > MAX_LOG_BYTES
        val text = (if (cut) bytes.drop(bytes.size - MAX_LOG_BYTES).toByteArray() else bytes).decodeToString()
        return BuildLogText(b, cut, text)
    }
}

private fun dirOf(path: String): String {
    val i = path.lastIndexOf("/")
    return if (i < 0) "" else path.substring(0, i)
}

private fun fileIsPresent(path: String): Boolean = try {
    stat(path)
    true
} catch (e: Exception) {
    false
}

private fun hashOf(data: ByteArray): ByteArray {
    val h = sha256.new()
    h.write(data)
    return h.sum(null)
}

// Copies the stream into the file and returns the lowercase hex SHA-256 of what was written. A read failure (the body is
// over the limit, or the client went away) is a 400.
private fun writeAndHash(tmp: File, stream: Reader): String {
    val hasher = sha256.new()
    try {
        copy(multiWriter(tmp, hasher), stream)
    } catch (e: Exception) {
        throw AgentException(400, "bad_request", "upload failed or is larger than 200 MiB")
    } finally {
        tmp.close()
    }
    return hex.encodeToString(hasher.sum(null))
}

// The header of a linux amd64/arm64 64-bit ELF. Anything else (a script, a 32-bit or other-OS binary) is a 422.
private fun checkElf(path: String) {
    val f = try {
        open(path)
    } catch (e: Exception) {
        throw AgentException(422, "invalid_agent", "not an ELF binary")
    }
    try {
        val h = f.fileHeader // GK-061: the embedded Go FileHeader is exposed as fileHeader, not FileHeader
        val ok = h.`class` == ELFCLASS64 &&
            (h.machine == EM_X86_64 || h.machine == EM_AARCH64) &&
            (h.osabi == ELFOSABI_NONE || h.osabi == ELFOSABI_LINUX)
        if (!ok) throw AgentException(422, "invalid_agent", "not a linux amd64 or arm64 64-bit ELF agent")
    } finally {
        f.close()
    }
}

// Runs `<path> --describe` with a 10 s limit. The output must be JSON; it is returned as the graph.
private fun describe(path: String): String {
    val (ctx, cancel) = background().withTimeout(10.seconds)
    val out = try {
        command(ctx, path, "--describe") {}.outputText()
    } catch (e: Exception) {
        throw AgentException(422, "invalid_agent", "agent --describe failed or timed out")
    } finally {
        cancel()
    }
    if (!out.isValidJson()) throw AgentException(422, "invalid_agent", "agent --describe did not print JSON")
    return out
}

private fun removeQuietly(path: String) {
    try {
        remove(path)
    } catch (e: Exception) {
        // already moved into place, or never created
    }
}
