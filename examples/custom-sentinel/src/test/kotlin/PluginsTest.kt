import genki.sentinel.*
import genki.sentinel.auth.Principal
import genki.sentinel.runs.RunInfo
import go.io.readAll
import go.net.http.httptest.newRecorder
import go.net.http.httptest.newRequest
import go.net.http.newServeMux
import go.sync.Mutex
import gokotlin.http.*
import gokotlin.httptest.withTestServer
import gokotlin.json.decodeJson
import kotlin.test.*

// Tests of the two plugins without a Sentinel: they get a PluginContext made of fakes (KvStore, VaultReader and Logger are interfaces).

class MemKv : KvStore {
    val data = mutableMapOf<String, String>()

    override fun get(key: String): String? = data[key]

    override fun put(key: String, value: String) {
        data[key] = value
    }

    override fun delete(key: String): Boolean = data.remove(key) != null

    override fun keys(prefix: String): List<String> = data.keys.filter { it.startsWith(prefix) }.sorted()
}

class MapVault(val secrets: Map<String, String>) : VaultReader {
    override fun secret(name: String): String? = secrets[name]
}

class MemLog : Logger {
    val lines = mutableListOf<String>()

    override fun info(message: String) {
        lines.add("info " + message)
    }

    override fun warn(message: String) {
        lines.add("warn " + message)
    }

    override fun error(message: String) {
        lines.add("error " + message)
    }
}

fun fakeContext(name: String, kv: KvStore, vault: VaultReader, log: Logger, config: Map<String, String>): PluginContext =
    PluginContext(name, kv, vault, log, config)

// A webhook receiver: records the bodies it gets (and the paths).
class Receiver {
    private val mu = Mutex()
    val bodies = mutableListOf<String>()

    fun add(b: String) {
        mu.lock()
        bodies.add(b)
        mu.unlock()
    }

    fun count(): Int {
        mu.lock()
        val n = bodies.size
        mu.unlock()
        return n
    }
}

const val RUN_FINISHED_JSON = """{"id":9,"repoId":3,"number":12,"status":"Succeeded","startedAt":1000,"finishedAt":5000}"""

@Test
fun runMessageFormatsRepoNumberStatusAndDuration() {
    val run = genki.sentinel.runs.RunDto(repoId = 3, number = 12, status = "Failed", startedAt = 1000, finishedAt = 6500)
    assertEquals("repo 3 #12 Failed (5s)", runMessage(run))
}

@Test
fun notifierPostsTheRunMessageOnRunFinishedAndNeverOnOtherEvents() {
    val rec = Receiver()
    val mux = newServeMux()
    mux.post("/hook") { w, r ->
        rec.add(readAll(r.body).decodeToString())
        w.status(200)
    }
    withTestServer(mux) { srv ->
        val log = MemLog()
        val n = WebhookNotifier()
        val url = srv.url + "/hook"
        n.init(fakeContext("webhook", MemKv(), MapVault(mapOf("HOOK" to url)), log, mapOf("urlSecret" to "HOOK")))

        n.onEvent(SentinelEvent("run:9", "run.finished", RUN_FINISHED_JSON))
        assertEquals(1, rec.count())
        val msg = rec.bodies[0].decodeJson(WebhookMessage())
        assertEquals("repo 3 #12 Succeeded (4s)", msg.text)
        assertEquals("""{"text":"repo 3 #12 Succeeded (4s)"}""", rec.bodies[0])

        // not a run.finished: a run.updated, a stage event and an agent build event send nothing
        n.onEvent(SentinelEvent("run:9", "run.updated", RUN_FINISHED_JSON))
        n.onEvent(SentinelEvent("run:9", "stage.updated", """{"runId":9,"stage":{"name":"build","status":"Running"}}"""))
        n.onEvent(SentinelEvent("agentbuild:1", "agentbuild.updated", """{"id":1,"status":"Ready"}"""))
        n.onEvent(SentinelEvent("run:9", "log", """{"runId":9,"stage":"build","lines":[]}"""))
        assertEquals(1, rec.count())

        // input.requested: a message by default
        n.onEvent(SentinelEvent("run:9", "input.requested", """{"id":2,"runId":9,"stage":"deploy","prompt":"deploy?","status":"open"}"""))
        assertEquals(2, rec.count())
        assertEquals("""{"text":"run 9 is waiting for approval: deploy?"}""", rec.bodies[1])

        // the URL is in no log line
        assertFalse(log.lines.joinToString("\n").contains(url))
    }
}

@Test
fun notifierWithNotifyInputFalseIsQuietOnInputRequested() {
    val rec = Receiver()
    val mux = newServeMux()
    mux.post("/hook") { w, r ->
        rec.add(readAll(r.body).decodeToString())
        w.status(200)
    }
    withTestServer(mux) { srv ->
        val n = WebhookNotifier()
        n.init(fakeContext("webhook", MemKv(), MapVault(mapOf("HOOK" to srv.url + "/hook")), MemLog(), mapOf("urlSecret" to "HOOK", "notifyInput" to "false")))
        n.onEvent(SentinelEvent("run:9", "input.requested", """{"id":2,"runId":9,"prompt":"deploy?"}"""))
        assertEquals(0, rec.count())
    }
}

@Test
fun notifierWithoutUrlSecretConfigFailsInitAndAMissingSecretSendsNothing() {
    val failed = try {
        WebhookNotifier().init(fakeContext("webhook", MemKv(), MapVault(mapOf()), MemLog(), mapOf()))
        ""
    } catch (e: Exception) {
        e.message ?: ""
    }
    assertTrue(failed.contains("urlSecret"), failed)

    val log = MemLog()
    val n = WebhookNotifier()
    n.init(fakeContext("webhook", MemKv(), MapVault(mapOf()), log, mapOf("urlSecret" to "HOOK")))
    n.onEvent(SentinelEvent("run:9", "run.finished", RUN_FINISHED_JSON))
    assertTrue(log.lines.joinToString("\n").contains("the secret HOOK is not set"), log.lines.joinToString("\n"))
}

@Test
fun notifierDoesNotLogTheUrlWhenTheWebhookIsDownOrAnswersAnError() {
    val log = MemLog()
    val secretUrl = "http://127.0.0.1:1/services/T000/B000/s3cr3t-token"
    val n = WebhookNotifier()
    n.init(fakeContext("webhook", MemKv(), MapVault(mapOf("HOOK" to secretUrl)), log, mapOf("urlSecret" to "HOOK")))
    n.onEvent(SentinelEvent("run:9", "run.finished", RUN_FINISHED_JSON))
    val text = log.lines.joinToString("\n")
    assertTrue(text.contains("the webhook request failed"), text)
    assertFalse(text.contains("s3cr3t-token"), text)
    assertFalse(text.contains("127.0.0.1"), text)

    val mux = newServeMux()
    mux.post("/s3cr3t-token") { w, _ -> w.status(500) }
    withTestServer(mux) { srv ->
        val log2 = MemLog()
        val n2 = WebhookNotifier()
        n2.init(fakeContext("webhook", MemKv(), MapVault(mapOf("HOOK" to srv.url + "/s3cr3t-token")), log2, mapOf("urlSecret" to "HOOK")))
        n2.onEvent(SentinelEvent("run:9", "run.finished", RUN_FINISHED_JSON))
        val t2 = log2.lines.joinToString("\n")
        assertTrue(t2.contains("webhook answered HTTP 500"), t2)
        assertFalse(t2.contains("s3cr3t-token"), t2)
    }
}

@Test
fun deployRecordsTheDeploymentAndReturnsTheResult() {
    val kv = MemKv()
    val p = DeployPlugin()
    p.init(fakeContext("deploy", kv, MapVault(mapOf()), MemLog(), mapOf()))
    val out = p.handle(RunInfo(9, 3, 12, "main", "abc123"), mapOf("env" to "prod"))
    assertEquals("deployed abc123 to prod", out)
    assertEquals(listOf("last/prod"), kv.keys("last/"))
    val d = kv.get("last/prod")!!.decodeJson(Deployment())
    assertEquals("prod", d.env)
    assertEquals("abc123", d.sha)
    assertEquals(9L, d.runId)
    assertEquals(12L, d.number)
    assertTrue(d.at > 0)

    // a second deploy replaces the first one; no env fails the step
    p.handle(RunInfo(10, 3, 13, "main", "def456"), mapOf("env" to "prod"))
    assertTrue(kv.get("last/prod")!!.contains("def456"))
    val failure = try {
        p.handle(RunInfo(11, 3, 14, "main", "x"), mapOf())
        ""
    } catch (e: Exception) {
        e.message ?: ""
    }
    assertTrue(failure.contains("env"), failure)
}

private fun getLast(p: DeployPlugin, query: String): Pair<Int, String> {
    val b = RouteBuilder()
    p.routes(b)
    val route = b.routes.first { it.method == "GET" && it.path == "/last" }
    val w = newRecorder()
    route.handler(Principal(1, "ann", false), w, newRequest("GET", "/api/plugins/deploy/last" + query, null))
    return Pair(w.code, w.body!!.toString())
}

@Test
fun lastRouteAnswersTheLastDeploymentOfAnEnv() {
    val kv = MemKv()
    val p = DeployPlugin()
    p.init(fakeContext("deploy", kv, MapVault(mapOf()), MemLog(), mapOf()))
    assertEquals(404, getLast(p, "?env=prod").first)
    p.handle(RunInfo(9, 3, 12, "main", "abc123"), mapOf("env" to "prod"))
    val (code, body) = getLast(p, "?env=prod")
    assertEquals(200, code)
    assertTrue(body.contains("\"sha\":\"abc123\""), body)
    assertTrue(body.contains("\"env\":\"prod\""), body)
    assertEquals(404, getLast(p, "?env=staging").first)
    assertEquals(404, getLast(p, "").first)
}
