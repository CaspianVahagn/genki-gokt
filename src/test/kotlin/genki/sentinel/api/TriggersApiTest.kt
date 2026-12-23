package genki.sentinel.api

import genki.host.AgentLauncher
import genki.host.AgentProcess
import genki.host.AgentSpec
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.runs.*
import genki.sentinel.store.*
import genki.sentinel.vault.bootVault
import go.encoding.json.unmarshal
import go.net.http.httptest.*
import go.os.mkdirTemp
import go.os.removeAll
import kotlin.test.*

// The trigger REST routes (P5-02): authz matrix and validation. The loop is not started here; its behaviour is in runs/TriggersTest.

private class NoTriggerLauncher : AgentLauncher {
    override fun launch(spec: AgentSpec): AgentProcess = throw Exception("not used")
}

private class TriggerCleaner : ContainerCleaner {
    override fun removeRunContainers(runId: Long): Int = 0
}

// GK-017: non-generic block (Unit-returning lambdas)
private fun withTriggersApi(block: (ApiEnv) -> Unit) {
    val dir = mkdirTemp("", "genki-trigapi-")
    try {
        val store = openStore(dir + "/genki.db")
        val hub = Hub()
        val repos = RepoRepo(store)
        val runRepo = RunRepo(store)
        val stages = StageRunRepo(store)
        val inputRepo = InputRepo(store)
        val writer = RunWriter(runRepo, stages, hub, inputRepo)
        val broker = InputBroker(writer, inputRepo)
        val builds = AgentBuildRepo(store)
        val supervisor = Supervisor(dir, runRepo, repos, AgentRegistry(dir, builds, repos), writer, hub, NoTriggerLauncher(), TriggerCleaner())
        val scheduler = Scheduler(1, { _ -> false }, { ctx, id -> supervisor.run(ctx, id) })
        val service = RunService(dir, repos, runRepo, stages, writer, scheduler, supervisor, builds, inputRepo, broker)
        val triggers = TriggerService(TriggerRepo(store), repos, service)
        val srv = newServer(apiMux(buildApiDeps(store, dir, service, null, null, triggers), hub))
        try {
            block(ApiEnv(store, dir, hub, srv, bootVault(store, dir, "").vault))
        } finally {
            srv.close()
            store.close()
        }
    } finally {
        removeAll(dir)
    }
}

private fun dtoOf(json: String): TriggerDto {
    val d = TriggerDto()
    unmarshal(json.toByteArray(), d)
    return d
}

@Test
fun triggerRoutesFollowTheAuthorizationMatrix() = withTriggersApi { env ->
    val maint = env.userWithToken("maint", false)
    val viewer = env.userWithToken("viewer", false)
    val outsider = env.userWithToken("outsider", false)
    val repo = env.repos.create("r", "file:///x", "main")
    val other = env.repos.create("o", "file:///y", "main")
    env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
    env.members.set(repo.id, viewer.first, ROLE_VIEWER)
    val base = env.url + "/api/repos/" + repo.id.toString() + "/triggers"
    val body = "{\"kind\":\"poll\",\"spec\":\"main\",\"intervalS\":30,\"params\":{\"a\":\"b\"}}"

    assertEquals(401, call("GET", base, null, null).status)
    assertEquals(403, call("POST", base, viewer.second, body).status, "a viewer cannot create")
    assertEquals(404, call("POST", base, outsider.second, body).status, "a non-member does not see the repo")
    assertEquals(404, call("GET", base, outsider.second, null).status)

    val made = call("POST", base, maint.second, body)
    assertEquals(201, made.status, made.body)
    val t = dtoOf(made.body)
    assertEquals("poll", t.kind)
    assertEquals("main", t.spec)
    assertEquals(30L, t.intervalS)
    assertEquals(mapOf("a" to "b"), t.params)
    assertTrue(t.enabled)
    assertTrue(t.nextDueAt > 0L)
    val one = base + "/" + t.id.toString()

    val listed = call("GET", base, viewer.second, null)
    assertEquals(200, listed.status, listed.body)
    assertTrue(listed.body.contains("\"spec\":\"main\""), listed.body)
    assertEquals(403, call("PATCH", one, viewer.second, "{\"enabled\":false}").status)
    assertEquals(404, call("PATCH", one, outsider.second, "{\"enabled\":false}").status)
    assertEquals(403, call("DELETE", one, viewer.second, null).status)
    assertEquals(404, call("DELETE", one, outsider.second, null).status)

    // a trigger of another repo is not found through this repo's path
    env.members.set(other.id, maint.first, ROLE_MAINTAINER)
    val foreign = call("POST", env.url + "/api/repos/" + other.id.toString() + "/triggers", maint.second, body)
    assertEquals(201, foreign.status, foreign.body)
    assertEquals(404, call("PATCH", base + "/" + dtoOf(foreign.body).id.toString(), maint.second, "{\"enabled\":false}").status)
    assertEquals(404, call("DELETE", base + "/9999", maint.second, null).status)

    val off = call("PATCH", one, maint.second, "{\"enabled\":false}")
    assertEquals(200, off.status, off.body)
    assertFalse(dtoOf(off.body).enabled)
    assertEquals(0L, dtoOf(off.body).nextDueAt)
    assertFalse(env.store.queryString("SELECT enabled FROM trigger WHERE id = " + t.id.toString()) == "1")
    val on = call("PATCH", one, maint.second, "{\"enabled\":true,\"intervalS\":120,\"params\":{\"x\":\"y\"}}")
    assertEquals(200, on.status, on.body)
    assertTrue(dtoOf(on.body).enabled)
    assertEquals(120L, dtoOf(on.body).intervalS)
    assertEquals(mapOf("x" to "y"), dtoOf(on.body).params)
    assertEquals(204, call("DELETE", one, maint.second, null).status)
    assertEquals(0L, TriggerRepo(env.store).list(repo.id, 10L, null).size.toLong())
    assertEquals(404, call("DELETE", one, maint.second, null).status)
}

@Test
fun invalidGlobIntervalAndCronAreBadRequests() = withTriggersApi { env ->
    val maint = env.userWithToken("maint", false)
    val repo = env.repos.create("r", "file:///x", "main")
    env.members.set(repo.id, maint.first, ROLE_MAINTAINER)
    val base = env.url + "/api/repos/" + repo.id.toString() + "/triggers"
    fun bad(body: String): String {
        val r = call("POST", base, maint.second, body)
        assertEquals(400, r.status, body + " -> " + r.body)
        return r.body
    }
    bad("{\"kind\":\"poll\",\"spec\":\"\",\"intervalS\":30}")
    bad("{\"kind\":\"poll\",\"spec\":\"[a-\",\"intervalS\":30}")
    val short = bad("{\"kind\":\"poll\",\"spec\":\"main\",\"intervalS\":29}")
    assertTrue(short.contains("30"), short)
    bad("{\"kind\":\"poll\",\"spec\":\"main\"}")
    val cron = bad("{\"kind\":\"cron\",\"spec\":\"every day\"}")
    assertTrue(cron.contains("cron") || cron.contains("expected") || cron.contains("Expected") || cron.contains("field"), cron)
    bad("{\"kind\":\"cron\",\"spec\":\"* * * * * *\"}")
    bad("{\"kind\":\"plugin:x\",\"spec\":\"x\"}")
    bad("{\"kind\":\"poll\",\"spec\":\"main\",\"intervalS\":30,\"params\":{\"a\":1}}")
    assertEquals(0, TriggerRepo(env.store).list(repo.id, 10L, null).size)

    val ok = call("POST", base, maint.second, "{\"kind\":\"cron\",\"spec\":\"*/5 * * * *\"}")
    assertEquals(201, ok.status, ok.body)
    assertTrue(dtoOf(ok.body).nextDueAt > 0L)
    val one = base + "/" + dtoOf(ok.body).id.toString()
    assertEquals(400, call("PATCH", one, maint.second, "{\"spec\":\"nonsense\"}").status)
    assertEquals(400, call("PATCH", one, maint.second, "not json").status)
    assertEquals("*/5 * * * *", TriggerRepo(env.store).get(dtoOf(ok.body).id)!!.spec)
    val poll = call("POST", base, maint.second, "{\"kind\":\"poll\",\"spec\":\"release/*\",\"intervalS\":60}")
    assertEquals(201, poll.status, poll.body)
    assertEquals(400, call("PATCH", base + "/" + dtoOf(poll.body).id.toString(), maint.second, "{\"intervalS\":5}").status)
    assertEquals(400, call("PATCH", base + "/" + dtoOf(poll.body).id.toString(), maint.second, "{\"spec\":\"\"}").status)
}
