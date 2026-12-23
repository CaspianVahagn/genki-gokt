package genki.sentinel.plugins

import genki.host.ChildLauncher
import genki.testkit.*
import genki.sentinel.runs.*
import genki.sentinel.store.*
import go.context.background
import go.context.withCancel
import go.encoding.json.unmarshal
import go.time.now
import go.sync.Mutex
import go.time.sleep
import gokotlin.concurrent.*
import kotlin.test.*

// Plugin runtime of P6-01: lifecycle, names, KV, vault reads, config, events, trigger sources, shutdown. Spec: docs/spec/10-plugins.md.

private class Named(override val name: String) : Plugin

@Test
fun initThrowingPluginIsDisabledAndTheOthersRun() {
    withPluginEnv { env ->
        val bad = Probe("bad", failInit = true)
        val good = Probe("good")
        val rt = env.runtime(listOf(bad, good))
        rt.initAll()
        assertEquals(PLUGIN_DISABLED, rt.state("bad"))
        assertEquals(PLUGIN_INITIALIZED, rt.state("good"))
        assertEquals("boom in init", rt.error("bad"))
        // GET /api/plugins reads this: install order, state and the reason of a Disabled one (P7-01)
        assertEquals(
            listOf(PluginStatus("bad", PLUGIN_DISABLED, "boom in init"), PluginStatus("good", PLUGIN_INITIALIZED, "")),
            rt.statuses(),
        )
        assertTrue(env.log.text().contains("plugin bad: error: init failed, the plugin is disabled: boom in init"), env.log.text())
        // the other extension points of a Disabled plugin are not used
        val routeNames = rt.routeSets().map { it.plugin }
        assertEquals(listOf("good"), routeNames)
        val (ctx, cancel) = background().withCancel()
        rt.start(ctx) { _, _ -> }
        assertEquals(PLUGIN_RUNNING, rt.state("good"))
        assertEquals(PLUGIN_DISABLED, rt.state("bad"))
        rt.tap("run:1", "run.updated", "{}")
        env.waitFor("the good listener's event", 3000L) { good.events().size == 1 }
        sleep(50.milliseconds)
        assertEquals(0, bad.events().size)
        cancel()
        rt.stopAll(2000L)
        assertEquals(PLUGIN_STOPPED, rt.state("good"))
        assertTrue(good.stopped)
        assertFalse(bad.stopped)
    }
}

@Test
fun disabledPluginsActionIsNotRegistered() {
    withPluginEnv { env ->
        val rt = env.runtime(listOf(Probe("bad", failInit = true), Probe("good")))
        rt.initAll()
        val t = rt.actions(1000L)
        val info = RunInfo(1, 1, 1, "main", "")
        assertEquals("ok", t.call("good-act", info, mapOf()))
        val failure = try {
            t.call("bad-act", info, mapOf())
            ""
        } catch (e: Exception) {
            e.message ?: ""
        }
        assertEquals("unknown action", failure)
    }
}

@Test
fun duplicateAndInvalidNamesAreRefused() {
    assertNull(nameProblem(listOf(Named("a"), Named("b-1"), Named("c_2"))))
    val dup = nameProblem(listOf(Named("a"), Named("b"), Named("a")))
    assertNotNull(dup)
    assertTrue(dup.contains("\"a\" is installed twice"), dup)
    assertNotNull(nameProblem(listOf(Named("Slack"))))
    assertNotNull(nameProblem(listOf(Named("has space"))))
    assertNotNull(nameProblem(listOf(Named(""))))
    assertNotNull(nameProblem(listOf(Named("a/b"))))
}

@Test
fun kvIsNamespacedPerPlugin() {
    withPluginEnv { env ->
        val a = Probe("alpha")
        val b = Probe("beta")
        val rt = env.runtime(listOf(a, b))
        rt.initAll()
        val ka = a.ctx!!.store
        val kb = b.ctx!!.store
        ka.put("k", "from-a")
        kb.put("k", "from-b")
        ka.put("deploy/prod", "1")
        ka.put("deploy/dev", "2")
        ka.put("other", "3")
        assertEquals("from-a", ka.get("k"))
        assertEquals("from-b", kb.get("k"))
        assertNull(kb.get("deploy/prod"))
        assertEquals(listOf("deploy/dev", "deploy/prod"), ka.keys("deploy/"))
        assertEquals(listOf("k"), kb.keys(""))
        assertEquals(4, ka.keys().size)
        assertTrue(ka.delete("k"))
        assertFalse(ka.delete("k"))
        assertNull(ka.get("k"))
        assertEquals("from-b", kb.get("k"), "deleting in one namespace leaves the other")
        ka.put("k", "again")
        ka.put("k", "replaced")
        assertEquals("replaced", ka.get("k"))
        assertFailsWith<IllegalArgumentException> { ka.put("", "x") }
    }
}

@Test
fun vaultReaderIsAuditedAsThePluginAndNeverLogsTheValue() {
    withPluginEnv { env ->
        val repo = env.repos.create("r", "file:///x", "main")
        env.vault.put("hook-url", null, "https://hooks.example/SECRET-VALUE-1")
        env.vault.put("scoped", repo.id, "SECRET-VALUE-2")
        val p = Probe("notifier")
        val rt = env.runtime(listOf(p))
        rt.initAll()
        val reader = p.ctx!!.vault
        assertEquals("https://hooks.example/SECRET-VALUE-1", reader.secret("hook-url"))
        assertNull(reader.secret("missing"))
        assertNull(reader.secret("scoped"), "a repo-scoped secret is not readable by a plugin")

        val rows = env.audit.list(50, null).filter { it.actor == "plugin:notifier" }
        assertEquals(3, rows.size)
        // newest first
        assertEquals(listOf("denied", "denied", "granted"), rows.map { it.outcome })
        assertEquals(listOf("scoped", "missing", "hook-url"), rows.map { it.secretName })
        for (r in rows) {
            assertEquals("secret.get", r.action)
            assertNull(r.repoId)
        }
        assertNotNull(rows[2].secretId)
        assertNull(rows[0].secretId)
        // the value is in no log line and no audit row
        val seen = env.log.text() + env.audit.list(50, null).joinToString("") { it.actor + it.action + it.secretName + it.outcome }
        assertFalse(seen.contains("SECRET-VALUE"), seen)
        assertTrue(env.log.text().contains("plugin notifier: warning: secret missing denied"), env.log.text())
    }
}

@Test
fun configIsGivenByInstallAndTheEnvironmentWins() {
    val given = mapOf("urlSecret" to "hook", "channel" to "ci")
    val env = listOf("PATH=/bin", "GENKI_PLUGIN_SLACK_NOTIFIER_URLSECRET=from-env", "GENKI_PLUGIN_SLACK_NOTIFIER_TOKEN=t", "GENKI_PLUGIN_OTHER_CHANNEL=nope", "GENKI_PLUGIN_SLACK_NOTIFIER_=empty")
    val m = mergeConfig("slack-notifier", given, env)
    assertEquals("from-env", m["urlSecret"])
    assertEquals("ci", m["channel"])
    assertEquals("t", m["token"], "an env-only key arrives lower-cased")
    assertEquals(3, m.size)
    assertEquals("SLACK_NOTIFIER", envName("slack-notifier"))
    assertEquals(given, mergeConfig("x", given, listOf()))
}

@Test
fun pluginContextCarriesTheMergedConfig() {
    withPluginEnv { env ->
        val p = Probe("cfg")
        val rt = env.runtime(listOf(p), mapOf("cfg" to mapOf("a" to "1")), listOf("GENKI_PLUGIN_CFG_A=2", "GENKI_PLUGIN_CFG_B=3"))
        rt.initAll()
        assertEquals(mapOf("a" to "2", "b" to "3"), p.ctx!!.config)
        assertEquals("cfg", p.ctx!!.name)
        p.ctx!!.log.info("hello")
        assertTrue(env.log.text().contains("genki sentinel: plugin cfg: hello\n"), env.log.text())
    }
}

// ---- events

private fun runStatusOf(e: SentinelEvent): String {
    val d = RunDto()
    unmarshal(e.payloadJson.toByteArray(), d)
    return d.status
}

@Test
fun listenerSeesRunEventsOfARealRunInOrder() {
    withPluginEnv { env ->
        val p = Probe("watch")
        val rt = env.runtime(listOf(p))
        rt.initAll()
        val (ctx, cancel) = background().withCancel()
        rt.start(ctx) { _, _ -> }
        val m = env.runService(TapSink(rt), ChildLauncher("plain"))
        val repo = env.repoWithAgent("r1", makeGitRepo(env.dir + "/src"))
        val run = m.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        m.supervisor.run(background(), run.id)
        m.writer.sync()
        env.waitFor("the finished event", 5000L) { p.events().any { it.type == "run.finished" } }

        val events = p.events()
        assertEquals(RUN_SUCCEEDED, env.runs.get(run.id)!!.status, env.runs.get(run.id)!!.error)
        // the run: topic only: the repo: copies are not delivered, log batches are not events
        for (e in events) {
            assertFalse(e.topic.startsWith("repo:"), e.topic)
            assertNotEquals("log.batch", e.type)
        }
        val statuses = mutableListOf<String>()
        for (e in events) {
            if (e.type != "run.updated" && e.type != "run.finished") continue
            val s = runStatusOf(e)
            if (statuses.isEmpty() || statuses[statuses.size - 1] != s) statuses.add(s)
        }
        assertEquals(listOf(RUN_QUEUED, RUN_PREPARING, RUN_RUNNING, RUN_SUCCEEDED), statuses)
        // run.finished comes after the last run.updated and exactly once; stage events are delivered too
        assertEquals(1, events.count { it.type == "run.finished" })
        assertEquals("run.finished", events.last { it.type == "run.updated" || it.type == "run.finished" }.type)
        assertTrue(events.any { it.type == "stage.updated" })
        assertTrue(events.all { it.topic == "run:" + run.id.toString() }, events.map { it.topic }.toString())
        cancel()
        rt.stopAll(2000L)
    }
}

private class Slow(override val name: String, private val gate: Chan<Boolean>) : EventListener {
    private val mu = Mutex()
    private var n = 0

    override fun onEvent(e: SentinelEvent) {
        gate.receive()
        mu.lock()
        n++
        mu.unlock()
    }

    fun count(): Int {
        mu.lock()
        val c = n
        mu.unlock()
        return c
    }
}

@Test
fun slowListenerDoesNotBlockTheTapAndItsDropsAreCounted() {
    withPluginEnv { env ->
        val gate = Chan<Boolean>()
        val slow = Slow("slow", gate)
        val fast = Probe("fast")
        val rt = env.runtime(listOf(slow, fast))
        rt.initAll()
        val (ctx, cancel) = background().withCancel()
        rt.start(ctx) { _, _ -> }
        val total = LISTENER_BUFFER * 2 + 44
        val t0 = now().unixMilli()
        for (i in 0 until total) rt.tap("run:1", "run.updated", "{\"i\":" + i.toString() + "}")
        val took = now().unixMilli() - t0
        assertTrue(took < 2000L, "the tap blocked for " + took.toString() + " ms")
        // the listener holds one event in onEvent and its buffer holds LISTENER_BUFFER more
        val dropped = rt.dropped("slow")
        assertTrue(dropped >= (total - LISTENER_BUFFER - 1).toLong() && dropped <= (total - LISTENER_BUFFER).toLong(), "dropped " + dropped.toString())
        // the fast listener has its own buffer: every event is either delivered or counted, and at least a full buffer is delivered.
        // How much more depends on whether its goroutine got scheduled during the burst (it may not: then it drops as many as the slow one).
        env.waitFor("the fast listener's events", 5000L) { fast.events().size.toLong() + rt.dropped("fast") == total.toLong() }
        assertTrue(fast.events().size >= LISTENER_BUFFER, "fast got " + fast.events().size.toString())
        assertTrue(rt.dropped("fast") <= (total - LISTENER_BUFFER).toLong(), "fast dropped " + rt.dropped("fast").toString())
        assertTrue(env.log.text().contains("plugin slow: warning: event listener is too slow, 1 event(s) dropped so far"), env.log.text())
        assertTrue(env.log.text().contains("100 event(s) dropped"), env.log.text())
        // release the slow one: it gets what was buffered, then stops with the context
        cancel()
        gate.send(true)
        rt.stopAll(3000L)
        assertEquals(PLUGIN_STOPPED, rt.state("slow"))
    }
}

private class Thrower(override val name: String) : EventListener {
    private val mu = Mutex()
    val got = mutableListOf<String>()

    override fun onEvent(e: SentinelEvent) {
        mu.lock()
        got.add(e.type)
        mu.unlock()
        if (e.type == "bad") throw IllegalStateException("listener boom")
    }

    fun count(): Int {
        mu.lock()
        val c = got.size
        mu.unlock()
        return c
    }
}

@Test
fun throwingListenerKeepsGettingLaterEvents() {
    withPluginEnv { env ->
        val t = Thrower("thrower")
        val rt = env.runtime(listOf(t))
        rt.initAll()
        val (ctx, cancel) = background().withCancel()
        rt.start(ctx) { _, _ -> }
        rt.tap("run:1", "bad", "{}")
        rt.tap("run:1", "good", "{}")
        rt.tap("run:1", "bad", "{}")
        rt.tap("run:1", "good", "{}")
        env.waitFor("all four events", 3000L) { t.count() == 4 }
        assertEquals(PLUGIN_RUNNING, rt.state("thrower"))
        assertTrue(env.log.text().contains("plugin thrower: error: onEvent(bad) failed: listener boom"), env.log.text())
        cancel()
        rt.stopAll(2000L)
    }
}

// ---- trigger sources

private class Poker(override val name: String, private val repoId: Long, private val failStart: Boolean) : TriggerSource {
    override val kind: String = "poke"

    override fun start(ctx: go.context.Context, emit: (TriggerRequest) -> Unit) {
        if (failStart) throw IllegalStateException("source boom")
        emit(TriggerRequest(repoId, "", null, mapOf("why" to "poked")))
        emit(TriggerRequest(repoId, "feature/x", "0123456789abcdef0123456789abcdef01234567"))
        emit(TriggerRequest(repoId + 99))
        emit(TriggerRequest(repoId, "-bad ref"))
    }
}

@Test
fun triggerSourceEmitEnqueuesRunsAndAFailingOneIsDisabledAlone() {
    withPluginEnv { env ->
        val repo = env.repoWithAgent("r2")
        val m = env.runService(TapSink(env.runtime(listOf())))
        val good = Poker("poker", repo.id, false)
        val bad = Poker("badsource", repo.id, true)
        val other = Probe("other")
        val rt = env.runtime(listOf(good, bad, other))
        rt.initAll()
        val (ctx, cancel) = background().withCancel()
        rt.start(ctx) { kind, req -> emitPluginRun(env.repos, m.service, kind, req) { s -> env.log.add(s) } }
        env.waitFor("the source's runs", 3000L) { env.runs.page(repo.id, 10, null).size == 2 }
        env.waitFor("the failing source to be disabled", 3000L) { rt.state("badsource") == PLUGIN_DISABLED }

        assertEquals(PLUGIN_RUNNING, rt.state("poker"))
        assertEquals(PLUGIN_RUNNING, rt.state("other"))
        assertEquals("source boom", rt.error("badsource"))
        val runs = env.runs.page(repo.id, 10, null).reversed()
        assertEquals(2, runs.size)
        assertEquals("main", runs[0].ref, "ref \"\" is the default branch")
        assertEquals("plugin:poke", runs[0].triggerKind)
        assertNull(runs[0].triggerId)
        assertNull(runs[0].startedBy)
        assertEquals(RUN_QUEUED, runs[0].status)
        assertEquals("poked", decodeParams(runs[0].paramsJson)["why"])
        assertEquals("feature/x", runs[1].ref)
        assertEquals("0123456789abcdef0123456789abcdef01234567", runs[1].commitSha)
        assertEquals("plugin:poke", env.runs.get(runs[1].id)!!.triggerKind)
        // the DTO shows where the run came from
        assertTrue(encodeJson(toRunDto(runs[0])).contains("\"triggerKind\":\"plugin:poke\""))
        // an unknown repo and a bad ref are logged, never thrown into the plugin
        val log = env.log.text()
        assertTrue(log.contains("plugin:poke: no such repo " + (repo.id + 99).toString()), log)
        assertTrue(log.contains("plugin:poke: could not start a run: bad ref"), log)
        assertTrue(log.contains("plugin badsource: error: trigger source start failed, the plugin is disabled: source boom"), log)
        cancel()
        rt.stopAll(2000L)
    }
}

// ---- shutdown

private class Hanging(override val name: String) : Plugin {
    override fun stop() {
        sleep(10000.milliseconds)
    }
}

@Test
fun shutdownIsBoundedWhenAPluginHangsInStop() {
    withPluginEnv { env ->
        val ok = Probe("fine")
        val rt = env.runtime(listOf(Hanging("hangs"), ok))
        rt.initAll()
        val (ctx, cancel) = background().withCancel()
        rt.start(ctx) { _, _ -> }
        cancel()
        val t0 = now().unixMilli()
        rt.stopAll(300L)
        val took = now().unixMilli() - t0
        assertTrue(took < 3000L, "stopAll took " + took.toString() + " ms")
        assertTrue(ok.stopped)
        assertTrue(env.log.text().contains("stop() did not return within 300 ms"), env.log.text())
    }
}
