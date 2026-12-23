package genki.cli

import genki.sentinel.api.AgentDto
import genki.sentinel.api.AgentLogDto
import genki.sentinel.api.BindableSecretDto
import genki.sentinel.api.BuildAgentRequest
import genki.sentinel.api.CreateRepoRequest
import genki.sentinel.api.CreateRepoTokenRequest
import genki.sentinel.api.CreateTriggerRequest
import genki.sentinel.api.CreatedRepoTokenDto
import genki.sentinel.api.PatchRepoRequest
import genki.sentinel.api.PatchTriggerRequest
import genki.sentinel.api.RepoTokenDto
import genki.sentinel.api.TriggerDto
import genki.sentinel.api.DataDto
import genki.sentinel.api.ErrorBody
import genki.sentinel.api.InputAnswerRequest
import genki.sentinel.api.MeResponse
import genki.sentinel.api.PutDataRequest
import genki.sentinel.api.PutSecretRequest
import genki.sentinel.api.RepoDto
import genki.sentinel.api.SecretDto
import genki.sentinel.api.StartRunRequest
import genki.sentinel.api.TokenRequest
import genki.sentinel.api.TokenResponse
import genki.sentinel.runs.RunDto
import genki.sentinel.runs.RunSnapshot
import genki.sentinel.DEFAULT_URL
import genki.sentinel.plugins.PluginStatus
import go.bytes.newReader
import go.io.readAll
import go.net.http.Client
import go.net.http.newRequest
import go.net.url.pathEscape
import go.os.getenv
import gokotlin.fs.readText
import gokotlin.json.decodeJson
import gokotlin.json.toJson

// The REST client of the CLI (`genki login`, `genki agent`, `genki tui`). Spec: docs/spec/08-api-realtime.md (Resources).
// The token is only ever sent in the Authorization header, never printed or logged.

// The status and the body of one HTTP answer.
class HttpAnswer(val status: Int, val body: ByteArray)

// The one request helper of the CLI: body == null sends no body. The token is only ever sent in the header.
fun apiRequest(method: String, url: String, token: String, contentType: String, sha: String, body: ByteArray?): HttpAnswer {
    val req = newRequest(method, url, if (body == null) null else newReader(body))
    if (token != "") req.header.set("Authorization", "Bearer " + token)
    if (contentType != "") req.header.set("Content-Type", contentType)
    if (sha != "") req.header.set("X-Genki-Sha256", sha)
    val resp = Client().`do`(req)
    val data = readAll(resp.body)
    resp.body!!.close()
    return HttpAnswer(resp.statusCode, data)
}

// The message of an error answer, or "HTTP <status>" when the body is not the API's error JSON.
fun errorMessage(a: HttpAnswer): String {
    val err = ErrorBody()
    try {
        a.body.decodeJson(err)
        if (err.error.message != "") return err.error.message
    } catch (e: Exception) {
        // not our JSON: keep the status
    }
    return "HTTP " + a.status
}

// An answer the API refused: the status (401 = the token is not valid) and the API's message.
class ApiError(val status: Int, message: String) : Exception(message)

// POST /api/auth/token: a new API token for the user. ApiError when the Sentinel refuses (401 bad credentials), the transport error otherwise.
fun requestToken(url: String, username: String, password: String, label: String): TokenResponse {
    val a = apiRequest("POST", url + "/api/auth/token", "", "application/json", "", TokenRequest(username, password, label).toJson().toByteArray())
    if (a.status != 201) throw ApiError(a.status, errorMessage(a))
    return a.body.decodeJson(TokenResponse())
}

// The saved credentials of `genki login`, or null when the file is missing, unreadable or has no token.
fun readCredentials(): Credentials? {
    val c = Credentials()
    try {
        readText(credentialsPath()).decodeJson(c)
    } catch (e: Exception) {
        return null
    }
    if (c.url == "" || c.token == "") return null
    return c
}

// The credentials of the REST commands (P9-05, spec 01 "CLI credentials"): GENKI_TOKEN when it is set (trimmed, not empty), with GENKI_URL
// (trailing / cut) or DEFAULT_URL. The URL of the credentials file is never used with that token, so a token is not sent to another Sentinel.
// GENKI_URL alone is ignored. Without GENKI_TOKEN: the file of `genki login`. Null when there is neither.
fun cliCredentials(): Credentials? {
    val token = getenv("GENKI_TOKEN").trim()
    if (token != "") {
        var url = getenv("GENKI_URL").trim()
        if (url == "") url = DEFAULT_URL
        while (url.endsWith("/")) url = url.substring(0, url.length - 1)
        return Credentials(url, token)
    }
    return readCredentials()
}

// A repo with the status (and number) of its latest run ("" / 0 = no run yet): one row of the Repos screen.
data class RepoRow(val repo: RepoDto = RepoDto(), val lastStatus: String = "", val lastNumber: Long = 0)

// What the TUI screens need of the Sentinel. HttpApi is the real one, the tests put a fake in its place.
interface TuiApi {
    fun me(): MeResponse
    fun repos(): List<RepoRow>

    // Newest first.
    fun runs(repoId: Long): List<RunDto>
    fun startRun(repoId: Long, ref: String, params: Map<String, String>): RunDto
    fun cancel(repoId: Long, number: Long)

    // The live view of a run: protocol messages on feed.events until the run ends or feed.stop() is called.
    fun openFeed(repo: RepoDto, run: RunDto): RunFeed

    // POST .../runs/{n}/input/{reqId} {approve} (maintainer).
    fun answerInput(repoId: Long, number: Long, reqId: Long, approve: Boolean)

    // Secrets (admin): metadata only, a value goes in and never comes out. repoId null = global.
    fun secrets(): List<SecretDto>
    fun putSecret(name: String, value: String, repoId: Long?)
    fun deleteSecret(name: String, repoId: Long?)

    // The secrets a repo may bind, with bound set for the bound ones; bind / unbind by name (maintainer).
    fun bindable(repoId: Long): List<BindableSecretDto>
    fun bind(repoId: Long, name: String)
    fun unbind(repoId: Long, name: String)

    // Triggers of a repo (P5-03): list (viewer), create / enable / delete (maintainer, else ApiError 403).
    fun triggers(repoId: Long): List<TriggerDto>
    fun createTrigger(repoId: Long, kind: String, spec: String, intervalS: Long, params: Map<String, String>): TriggerDto
    fun setTriggerEnabled(repoId: Long, triggerId: Long, enabled: Boolean)
    fun deleteTrigger(repoId: Long, triggerId: Long)

    // Agent builds of a repo (newest first), the whole log of one, and its live feed: Log("build", ...) lines, Log("status", <status>) changes
    // and RunEnd(<final status>) on feed.events until a final status or feed.stop().
    fun builds(repoId: Long): List<AgentDto>
    fun buildLog(repoId: Long, buildId: Long): AgentLogDto
    fun openBuildFeed(buildId: Long): RunFeed

    // The Dashboard (P8, spec 09): the runs and agent builds of every visible repo (GET /api/runs, /api/agents), the plugins (admin).
    fun allRuns(limit: Int): List<RunDto>
    fun allAgents(limit: Int): List<AgentDto>
    fun plugins(): List<PluginStatus>

    // Repos (P9-03): create and patch (admin, POST /repos and PATCH /repos/:id). The credential is a secret name here, never its value.
    fun createRepo(req: CreateRepoRequest): RepoDto
    fun patchRepo(repoId: Long, req: PatchRepoRequest): RepoDto

    // Agent build on demand (P9-02, maintainer): ref "" = the default branch. The answer is the agent, Building (202) or Ready (200).
    fun buildAgent(repoId: Long, ref: String): AgentDto

    // Repo tokens (P9-04, maintainer): the list, a create (days 0 = never; the token is in that answer only) and a revoke.
    fun repoTokens(repoId: Long): List<RepoTokenDto>
    fun createRepoToken(repoId: Long, label: String, days: Long): CreatedRepoTokenDto
    fun revokeRepoToken(repoId: Long, tokenId: Long)
}

class HttpApi(val url: String, val token: String) : TuiApi {
    // body: a request object sent as JSON, null for none.
    private fun call(method: String, path: String, body: Any?): ByteArray {
        val a = apiRequest(method, url + path, token, if (body == null) "" else "application/json", "", if (body == null) null else body.toJson().toByteArray())
        if (a.status < 200 || a.status > 299) throw ApiError(a.status, errorMessage(a))
        return a.body
    }

    override fun me(): MeResponse {
        return call("GET", "/api/me", null).decodeJson(MeResponse())
    }

    override fun repos(): List<RepoRow> {
        val list = call("GET", "/api/repos?limit=200", null).decodeJson<List<RepoDto>>()
        // One request: GET /api/repos carries role and latestRun of every repo (spec 08), no request per repo.
        val out = mutableListOf<RepoRow>()
        for (r in list) {
            val latest = r.latestRun
            out.add(RepoRow(r, if (latest == null) "" else latest.status, if (latest == null) 0L else latest.number))
        }
        return out
    }

    override fun runs(repoId: Long): List<RunDto> {
        val list = call("GET", "/api/repos/" + repoId.toString() + "/runs?limit=50", null).decodeJson<List<RunDto>>()
        return list
    }

    // GET /repos/:id/runs/:n (viewer): the answer is {run, stages, graph}; only the run is wanted here (`genki run` after the feed).
    fun run(repoId: Long, number: Long): RunDto {
        return call("GET", "/api/repos/" + repoId.toString() + "/runs/" + number.toString(), null).decodeJson(RunSnapshot()).run
    }

    override fun startRun(repoId: Long, ref: String, params: Map<String, String>): RunDto {
        return call("POST", "/api/repos/" + repoId.toString() + "/runs", StartRunRequest(ref, params)).decodeJson(RunDto())
    }

    override fun cancel(repoId: Long, number: Long) {
        call("POST", "/api/repos/" + repoId.toString() + "/runs/" + number.toString() + "/cancel", null)
    }

    override fun openFeed(repo: RepoDto, run: RunDto): RunFeed = openWsFeed(url, token, repo, run)

    override fun answerInput(repoId: Long, number: Long, reqId: Long, approve: Boolean) {
        call("POST", "/api/repos/" + repoId.toString() + "/runs/" + number.toString() + "/input/" + reqId.toString(), InputAnswerRequest(approve))
    }

    override fun secrets(): List<SecretDto> {
        val list = call("GET", "/api/secrets?limit=200", null).decodeJson<List<SecretDto>>()
        return list
    }

    // The value travels in the JSON body only (never in the URL or an argument list).
    override fun putSecret(name: String, value: String, repoId: Long?) {
        call("PUT", "/api/secrets/" + escapePath(name), PutSecretRequest(value, repoId))
    }

    override fun deleteSecret(name: String, repoId: Long?) {
        call("DELETE", "/api/secrets/" + escapePath(name) + (if (repoId == null) "" else "?repoId=" + repoId.toString()), null)
    }

    override fun bindable(repoId: Long): List<BindableSecretDto> {
        val list = call("GET", "/api/repos/" + repoId.toString() + "/secrets", null).decodeJson<List<BindableSecretDto>>()
        return list
    }

    override fun bind(repoId: Long, name: String) {
        call("PUT", "/api/repos/" + repoId.toString() + "/secret-bindings/" + escapePath(name), null)
    }

    override fun unbind(repoId: Long, name: String) {
        call("DELETE", "/api/repos/" + repoId.toString() + "/secret-bindings/" + escapePath(name), null)
    }

    override fun triggers(repoId: Long): List<TriggerDto> {
        val list = call("GET", "/api/repos/" + repoId.toString() + "/triggers?limit=200", null).decodeJson<List<TriggerDto>>()
        return list
    }

    override fun createTrigger(repoId: Long, kind: String, spec: String, intervalS: Long, params: Map<String, String>): TriggerDto {
        return call("POST", "/api/repos/" + repoId.toString() + "/triggers", CreateTriggerRequest(kind, spec, intervalS, params, null)).decodeJson(TriggerDto())
    }

    override fun setTriggerEnabled(repoId: Long, triggerId: Long, enabled: Boolean) {
        call("PATCH", "/api/repos/" + repoId.toString() + "/triggers/" + triggerId.toString(), PatchTriggerRequest(null, null, null, enabled))
    }

    override fun deleteTrigger(repoId: Long, triggerId: Long) {
        call("DELETE", "/api/repos/" + repoId.toString() + "/triggers/" + triggerId.toString(), null)
    }

    override fun builds(repoId: Long): List<AgentDto> {
        val list = call("GET", "/api/repos/" + repoId.toString() + "/agents?limit=200", null).decodeJson<List<AgentDto>>()
        return list
    }

    override fun buildLog(repoId: Long, buildId: Long): AgentLogDto {
        return call("GET", "/api/repos/" + repoId.toString() + "/agents/" + buildId.toString() + "/log", null).decodeJson(AgentLogDto())
    }

    override fun openBuildFeed(buildId: Long): RunFeed = openBuildWsFeed(url, token, buildId)

    override fun allRuns(limit: Int): List<RunDto> {
        val list = call("GET", "/api/runs?limit=" + limit.toString(), null).decodeJson<List<RunDto>>()
        return list
    }

    override fun allAgents(limit: Int): List<AgentDto> {
        val list = call("GET", "/api/agents?limit=" + limit.toString(), null).decodeJson<List<AgentDto>>()
        return list
    }

    override fun plugins(): List<PluginStatus> {
        val list = call("GET", "/api/plugins", null).decodeJson<List<PluginStatus>>()
        return list
    }

    override fun createRepo(req: CreateRepoRequest): RepoDto = call("POST", "/api/repos", req).decodeJson(RepoDto())

    override fun patchRepo(repoId: Long, req: PatchRepoRequest): RepoDto = call("PATCH", "/api/repos/" + repoId.toString(), req).decodeJson(RepoDto())

    override fun buildAgent(repoId: Long, ref: String): AgentDto =
        call("POST", "/api/repos/" + repoId.toString() + "/agents/build", BuildAgentRequest(ref)).decodeJson(AgentDto())

    override fun repoTokens(repoId: Long): List<RepoTokenDto> {
        val list = call("GET", "/api/repos/" + repoId.toString() + "/tokens?limit=200", null).decodeJson<List<RepoTokenDto>>()
        return list
    }

    override fun createRepoToken(repoId: Long, label: String, days: Long): CreatedRepoTokenDto =
        call("POST", "/api/repos/" + repoId.toString() + "/tokens", CreateRepoTokenRequest(label, days)).decodeJson(CreatedRepoTokenDto())

    override fun revokeRepoToken(repoId: Long, tokenId: Long) {
        call("DELETE", "/api/repos/" + repoId.toString() + "/tokens/" + tokenId.toString(), null)
    }

    // The CLI side (SecretCmd.kt): the repo by name (first page of 200), and the data store.
    fun repoNamed(name: String): RepoDto? {
        val list = call("GET", "/api/repos?limit=200", null).decodeJson<List<RepoDto>>()
        for (r in list) {
            if (r.name == name) return r
        }
        return null
    }

    private fun dataBase(repoId: Long?): String = if (repoId == null) "/api/data/" else "/api/repos/" + repoId.toString() + "/data/"

    fun putData(key: String, value: String, repoId: Long?) {
        call("PUT", dataBase(repoId) + escapeKey(key), PutDataRequest(value))
    }

    fun getData(key: String, repoId: Long?): String {
        val out = DataDto()
        (call("GET", dataBase(repoId) + escapeKey(key), null)).decodeJson(out)
        return out.value
    }
}

// A data key ("hosts/prod"): every segment escaped, the slashes stay.
fun escapeKey(key: String): String = key.split("/").joinToString("/") { seg -> pathEscape(seg) }

// One path segment, escaped (a name is validated by the server; this keeps a typo from changing the route).
fun escapePath(segment: String): String = pathEscape(segment)
