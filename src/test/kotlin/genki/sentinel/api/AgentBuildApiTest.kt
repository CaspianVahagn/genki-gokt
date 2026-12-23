package genki.sentinel.api

import genki.sentinel.agents.AgentBuilder
import genki.sentinel.agents.AgentException
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.agents.BuildRequest
import genki.sentinel.agents.BuildResult
import genki.sentinel.auth.newToken
import genki.sentinel.auth.sha256Hex
import genki.sentinel.runs.AgentBuildService
import genki.sentinel.runs.removeBuildCheckouts
import genki.sentinel.store.*
import genki.sentinel.vault.bootVault
import genki.testkit.*
import go.context.Context
import go.context.background
import go.net.http.Handler
import go.net.http.HandlerFunc
import go.net.http.httptest.newServer
import go.os.FileMode
import go.os.mkdirAll
import go.os.mkdirTemp
import go.os.readDir
import go.os.removeAll
import go.os.writeFile
import go.sync.Mutex
import go.time.now
import go.time.since
import go.time.sleep
import gokotlin.concurrent.*
import kotlin.test.*

// POST /api/repos/:id/agents/build (P9-02), with a fake builder and real git. Spec: docs/spec/05-agent-builds.md (Build on demand).

private class GatedBuilder : AgentBuilder {
    private val mu = Mutex()
    private var count = 0
    var fail = false
    var gate: Chan<Boolean>? = null

    fun calls(): Int {
        mu.lock()
        val c = count
        mu.unlock()
        return c
    }

    override fun build(ctx: Context, req: BuildRequest, onLine: (String) -> Unit): BuildResult {
        mu.lock()
        count++
        mu.unlock()
        val g = gate
        if (g != null) g.receive()
        if (fail) return BuildResult(false, "build exited with code 2")
        writeFile(req.workDir + "/out/agent", "#!/bin/sh\necho '{}'\n".toByteArray(), FileMode("755".toInt(8)))
        return BuildResult(true, "")
    }

    override fun removeBuildContainers() {}
}

private class BuildApiEnv(val api: ApiEnv, val registry: AgentRegistry, val builder: GatedBuilder, val maintainer: String, val maintainerId: Long) {
    fun repo(name: String, url: String, source: String = "build"): Repo {
        val r = api.repos.create(name, url, "main", source, false, 3600)
        api.members.set(r.id, maintainerId, ROLE_MAINTAINER)
        return r
    }

    fun build(repo: Repo, body: String? = null, token: String = maintainer): HttpReply =
        call("POST", api.url + "/api/repos/" + repo.id.toString() + "/agents/build", token, body)

    fun status(id: Long): String = AgentBuildRepo(api.store).get(id)!!.status

    fun waitFor(id: Long, status: String) {
        var waited = 0
        while (status(id) != status) {
            if (waited >= 5000) fail("build " + id.toString() + " is " + status(id) + ", not " + status)
            sleep(20.milliseconds)
            waited += 20
        }
    }

    // The names below $home/workspaces.
    fun checkouts(): List<String> = try {
        readDir(api.dir + "/workspaces").map { it.name() }
    } catch (e: Exception) {
        listOf<String>()
    }
}

// GK-017: non-generic block (Unit-returning lambdas)
private fun withBuildApi(block: (BuildApiEnv) -> Unit) {
    val dir = mkdirTemp("", "genki-buildapi-")
    try {
        val store = openStore(dir + "/genki.db")
        val hub = Hub()
        val vault = bootVault(store, dir, "").vault
        val builder = GatedBuilder()
        val registry = AgentRegistry(dir, AgentBuildRepo(store), RepoRepo(store), builder)
        val srv = newServer(apiMux(buildApiDeps(store, dir, null, vault, registry), hub))
        try {
            val api = ApiEnv(store, dir, hub, srv, vault)
            val mo = api.userWithToken("mo", false)
            block(BuildApiEnv(api, registry, builder, mo.second, mo.first))
        } finally {
            srv.close()
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}

// A git repo with a pipeline under scratch/name; its file:// url.
private fun pipelineRepo(dir: String, name: String, marker: String = "one"): String {
    val under = dir + "/" + name
    mkdirAll(under, FileMode("700".toInt(8)))
    return makeGitRepo(under, mapOf(".genki/gokt.yaml" to "program: agent\n", ".genki/marker" to marker))
}

@Test
fun buildOnDemandAnswers202WhileBuildingAnd200OnceReady() = withBuildApi { env ->
    val repo = env.repo("demo", pipelineRepo(env.api.dir, "src"))
    env.builder.gate = Chan<Boolean>()

    // two calls at once: one build
    val replies = Chan<HttpReply>(2)
    for (i in 0 until 2) {
        go { replies.send(env.build(repo)) }
    }
    val a = replies.receive()
    val b = replies.receive()
    assertEquals(202, a.status, a.body)
    assertEquals(202, b.status, b.body)
    assertTrue(a.body.contains("\"status\":\"Building\""), a.body)
    assertEquals(idOf(a.body), idOf(b.body))
    assertEquals(listOf<String>(), env.checkouts(), "the checkout is gone while the build still runs")

    env.builder.gate!!.close()
    env.waitFor(idOf(a.body), STATUS_READY)
    // an explicit ref and an empty object work too
    for (body in listOf<String?>(null, "{}", "{\"ref\":\"main\"}")) {
        val ready = env.build(repo, body)
        assertEquals(200, ready.status, ready.body)
        assertEquals(idOf(a.body), idOf(ready.body))
    }
    assertEquals(1, env.builder.calls())
    assertEquals(listOf<String>(), env.checkouts())
}

@Test
fun aFailedBuildIsRetriedByTheCallAndStillReportedByARun() = withBuildApi { env ->
    val url = pipelineRepo(env.api.dir, "src")
    val repo = env.repo("demo", url)
    env.builder.fail = true
    val first = env.build(repo)
    assertEquals(202, first.status, first.body)
    env.waitFor(idOf(first.body), STATUS_FAILED)

    // what a run does with the same tree
    val ws = env.api.dir + "/run-ws"
    mkdirAll(ws + "/.genki", FileMode("700".toInt(8)))
    writeFile(ws + "/.genki/gokt.yaml", "program: agent\n".toByteArray(), FileMode("644".toInt(8)))
    writeFile(ws + "/.genki/marker", "one".toByteArray(), FileMode("644".toInt(8)))
    val e = assertFailsWith<AgentException> { env.registry.resolve(background(), repo, ws) }
    assertEquals("build_failed", e.code)
    assertEquals(1, env.builder.calls())

    env.builder.fail = false
    val second = env.build(repo)
    assertEquals(202, second.status, second.body)
    assertNotEquals(idOf(first.body), idOf(second.body))
    env.waitFor(idOf(second.body), STATUS_READY)
    assertEquals(idOf(second.body), env.registry.resolve(background(), repo, ws).id, "the same tree hash")
    assertEquals(2, env.builder.calls())
}

@Test
fun buildOnDemandRefusals() = withBuildApi { env ->
    val url = pipelineRepo(env.api.dir, "src")
    val repo = env.repo("demo", url)

    for (ref in listOf("-x", "a b", "a..b:c")) {
        val r = env.build(repo, "{\"ref\":\"" + ref + "\"}")
        assertEquals(400, r.status, ref + ": " + r.body)
    }
    assertEquals(400, env.build(repo, "nope").status)

    val upload = env.build(env.repo("up", url, "upload"))
    assertEquals(409, upload.status)
    assertTrue(upload.body.contains("\"code\":\"agent_source\""), upload.body)

    mkdirAll(env.api.dir + "/plain", FileMode("700".toInt(8)))
    val bare = env.build(env.repo("nopipeline", makeGitRepo(env.api.dir + "/plain")))
    assertEquals(409, bare.status, bare.body)
    assertTrue(bare.body.contains("\"code\":\"no_agent\""), bare.body)

    val branch = env.build(repo, "{\"ref\":\"missing-branch\"}")
    assertEquals(422, branch.status, branch.body)
    assertTrue(branch.body.contains("\"code\":\"git_failed\"") && branch.body.contains("missing-branch"), branch.body)

    val viewer = env.api.userWithToken("vera", false)
    env.api.members.set(repo.id, viewer.first, ROLE_VIEWER)
    assertEquals(403, env.build(repo, null, viewer.second).status)
    assertEquals(404, env.build(repo, null, env.api.userWithToken("out", false).second).status)
    val token = newToken()
    env.api.tokens.create(env.maintainerId, sha256Hex(token), "ci", null, repo.id, 1L)
    assertEquals(403, env.build(repo, null, token).status)

    assertEquals(0, env.builder.calls())
    assertEquals(listOf<String>(), env.checkouts())
}

@Test
fun aSentinelWithoutABuilderAnswersNoAgent() = withApi { env ->
    val root = env.userWithToken("root", true)
    val repo = env.repos.create("demo", "file:///nowhere", "main", "build", false, 3600)
    val r = call("POST", env.url + "/api/repos/" + repo.id.toString() + "/agents/build", root.second, null)
    assertEquals(409, r.status, r.body)
    assertTrue(r.body.contains("\"code\":\"no_agent\""), r.body)
}

@Test
fun buildCheckoutUsesTheReposCredentialAndNeverShowsIt() = withBuildApi { env ->
    pipelineRepo(env.api.dir, "src")
    withPrivateGit(env.api.dir + "/src", "dana") { base ->
        val plain = env.repo("private", base + "/bare.git")
        env.api.repos.update(plain.copy(gitCredentialSecret = "GIT_TOKEN"))
        val repo = env.api.repos.get(plain.id)!!

        // refused: a wrong token in the vault, and another one as userinfo of the url
        env.api.vault.put("GIT_TOKEN", null, "dana:wrong-token-55")
        val refused = env.build(repo)
        assertEquals(422, refused.status, refused.body)
        assertTrue(refused.body.contains("\"code\":\"git_failed\""), refused.body)
        assertFalse(refused.body.contains("wrong-token-55"), refused.body)
        val withUserinfo = env.repo("userinfo", "http://dana:url-pass-99@" + base.substring(7) + "/bare.git")
        val again = env.build(withUserinfo)
        assertEquals(422, again.status, again.body)
        assertFalse(again.body.contains("url-pass-99") || again.body.contains("dana:") || again.body.contains("dana@"), again.body)
        assertEquals(listOf<String>(), env.checkouts())

        env.api.vault.put("GIT_TOKEN", null, "dana:" + PRIVATE_GIT_TOKEN)
        val ok = env.build(repo)
        assertEquals(202, ok.status, ok.body)
        env.waitFor(idOf(ok.body), STATUS_READY)
        assertEquals(listOf<String>(), env.checkouts())
        val rows = env.api.audit.list(10L, null).filter { it.action == "git.credential" }
        assertEquals("user:mo", rows[0].actor)
        assertEquals("granted", rows[0].outcome)
    }
}

@Test
fun aCheckoutThatHangsIsCutOff() = withBuildApi { env ->
    val release = Chan<Boolean>()
    val h: Handler = HandlerFunc { w, _ ->
        release.receive()
        w.writeHeader(500)
    }
    val srv = newServer(h)
    try {
        val repo = env.repo("slow", srv.url + "/x.git")
        val service = AgentBuildService(env.api.dir, env.registry, null, 500L)
        val started = now()
        val e = assertFailsWith<AgentException> { service.build(background(), repo, "", "user:mo") }
        assertEquals("git_failed", e.code)
        assertTrue(since(started).seconds() < 20.0, "cut off: " + since(started).toString())
        assertEquals(listOf<String>(), env.checkouts())
    } finally {
        release.close()
        srv.close()
    }
}

@Test
fun leftoverBuildCheckoutsAreRemovedAtStart() {
    val dir = mkdirTemp("", "genki-leftover-")
    try {
        assertEquals(0, removeBuildCheckouts(dir), "no workspaces yet")
        mkdirAll(dir + "/workspaces/build-123/.git", FileMode("700".toInt(8)))
        mkdirAll(dir + "/workspaces/build-456", FileMode("700".toInt(8)))
        mkdirAll(dir + "/workspaces/7", FileMode("700".toInt(8)))
        assertEquals(2, removeBuildCheckouts(dir))
        assertEquals(listOf("7"), readDir(dir + "/workspaces").map { it.name() })
    } finally {
        removeAll(dir)
    }
}
