import genki.sentinel.*
import genki.sentinel.runs.RunInfo
import gokotlin.json.toJson
import go.time.now
import gokotlin.GoTags
import gokotlin.http.json
import gokotlin.http.query
import gokotlin.http.status
import gokotlin.json.decodeJson

// What `deploy` records per environment: the plugin KV key "last/<env>" holds it as JSON.
@GoTags("json")
data class Deployment(
    val env: String = "",
    val sha: String = "",
    val runId: Long = 0,
    val number: Long = 0,
    val at: Long = 0,
)

const val KEY_PREFIX = "last/"

// An ActionHandler and ApiRoutes in one class: `action("deploy", mapOf("env" to "prod"))` in a pipeline records the deployment and
// answers "deployed <sha> to <env>"; GET /api/plugins/deploy/last?env=prod answers the last one as JSON (a badge-like endpoint).
class DeployPlugin : ActionHandler, ApiRoutes {
    override val name = "deploy"
    override val actionName = "deploy"

    private var kv: KvStore? = null

    override fun init(ctx: PluginContext) {
        kv = ctx.store
    }

    override fun handle(run: RunInfo, args: Map<String, String>): String {
        val env = args["env"] ?: ""
        if (env == "") throw IllegalArgumentException("deploy needs an env argument")
        val d = Deployment(env = env, sha = run.commitSha, runId = run.runId, number = run.number, at = now().unixMilli())
        kv!!.put(KEY_PREFIX + env, d.toJson())
        return "deployed " + run.commitSha + " to " + env
    }

    override fun routes(r: RouteBuilder) {
        r.get("/last") { _, w, req ->
            val env = req.query("env") ?: ""
            val raw = if (env == "") null else kv!!.get(KEY_PREFIX + env)
            if (raw == null) {
                w.status(404)
            } else {
                val d = Deployment()
                raw.decodeJson(d)
                w.json(d)
            }
        }
    }
}
