package genki.sentinel.api

import genki.sentinel.agents.AgentException
import genki.sentinel.agents.BuildEvents
import genki.sentinel.agents.MAX_AGENT_BYTES
import genki.sentinel.auth.READ
import genki.sentinel.auth.WRITE
import genki.sentinel.runs.EventSink
import genki.sentinel.runs.encodeJson
import genki.sentinel.runs.repoTopic
import genki.sentinel.store.AgentBuild
import genki.sentinel.store.STATUS_READY
import go.net.http.ServeMux
import go.net.http.maxBytesReader
import gokotlin.GoTags
import gokotlin.http.*

// /api/repos/{id}/agents and /api/repos/{id}/pinned-agent. Spec: docs/spec/05-agent-builds.md (Upload), docs/spec/08-api-realtime.md (Agents).
// Authorization: upload, build and pin need maintainer (write), list needs viewer or up (spec 07).
@GoTags("json")
data class AgentDto(
    val id: Long = 0,
    val repoId: Long = 0,
    val source: String = "",
    val status: String = "",
    val treeSha256: String = "",
    val binSha256: String = "",
    val graphJson: String = "",
    val error: String = "",
    val createdAt: Long = 0,
)

// GET /repos/:id/agents/:agentId/log (spec 08)
@GoTags("json")
data class AgentLogDto(
    val agentId: Long = 0,
    val status: String = "",
    val error: String = "",
    val truncated: Boolean = false,
    val log: String = "",
)

// The payload of agentbuild.log
@GoTags("json")
data class AgentBuildLog(val buildId: Long = 0, val lines: List<String> = listOf())

fun agentBuildTopic(id: Long): String = "agentbuild:" + id.toString()

// The build events (spec 08) on the Hub: agentbuild.updated goes to agentbuild:<id> and repo:<repoId>, agentbuild.log to agentbuild:<id>.
class HubBuildEvents(private val sink: EventSink) : BuildEvents {
    override fun updated(build: AgentBuild) {
        val json = encodeJson(toAgentDto(build))
        sink.publish(agentBuildTopic(build.id), "agentbuild.updated", json)
        sink.publish(repoTopic(build.repoId), "agentbuild.updated", json)
    }

    override fun log(buildId: Long, lines: List<String>) {
        sink.publish(agentBuildTopic(buildId), "agentbuild.log", encodeJson(AgentBuildLog(buildId, lines)))
    }
}

// ref: "" (or an empty body) = the default branch.
@GoTags("json")
data class BuildAgentRequest(val ref: String = "")

@GoTags("json")
data class PinRequest(val agentId: Long = 0)

fun toAgentDto(b: AgentBuild): AgentDto = AgentDto(b.id, b.repoId, b.source, b.status, b.treeSha256, b.binSha256, b.graphJson, b.error, b.createdAt)

fun ServeMux.agentsRoutes(deps: ApiDeps, svc: ApiServices, hub: Hub) {
    post("/api/repos/{id}/agents") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { _, repo ->
                val sha = r.header.get("X-Genki-Sha256")
                if (sha == "") {
                    writeError(w, 400, "bad_request", "X-Genki-Sha256 header is required")
                } else {
                    try {
                        val res = svc.agents.storeUpload(repo.id, maxBytesReader(w, r.body, MAX_AGENT_BYTES), sha)
                        w.json(toAgentDto(res.build), if (res.created) 201 else 200)
                    } catch (e: AgentException) {
                        writeError(w, e.status, e.code, e.detail)
                    }
                }
            }
        }
    }
    post("/api/repos/{id}/agents/build") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { p, repo ->
                val builds = svc.agentBuilds
                val req = BuildAgentRequest()
                if (builds == null) {
                    writeError(w, 409, "no_agent", "this Sentinel cannot build agents: upload and pin one")
                } else if (r.contentLength == 0L || readJson(w, r, req)) {
                    try {
                        val b = builds.build(r.context(), repo, req.ref, actorOf(p))
                        w.json(toAgentDto(b), if (b.status == STATUS_READY) 200 else 202)
                    } catch (e: AgentException) {
                        writeError(w, e.status, e.code, e.detail)
                    }
                }
            }
        }
    }
    get("/api/repos/{id}/agents") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, READ, false) { _, repo ->
                val page = pageParams(w, r)
                if (page != null) {
                    val out = mutableListOf<AgentDto>()
                    for (b in svc.agents.list(repo.id, page.limit, page.before)) out.add(toAgentDto(b))
                    w.json(out)
                }
            }
        }
    }
    get("/api/repos/{id}/agents/{agentId}/log") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, READ, false) { _, repo ->
                val agentId = pathId(r, "agentId")
                if (agentId == null) {
                    writeError(w, 404, "not_found", "no such built agent")
                } else {
                    try {
                        val l = svc.agents.buildLog(repo, agentId)
                        w.json(AgentLogDto(l.build.id, l.build.status, l.build.error, l.truncated, l.log))
                    } catch (e: AgentException) {
                        writeError(w, e.status, e.code, e.detail)
                    }
                }
            }
        }
    }
    put("/api/repos/{id}/pinned-agent") { w, r ->
        guarded(w) {
            withRepo(w, r, deps, svc, WRITE, false) { _, repo ->
                val req = PinRequest()
                if (readJson(w, r, req)) {
                    try {
                        svc.agents.pin(repo, req.agentId)
                        publishRepo(hub, repo.id, "updated")
                        w.json(toRepoDto(svc.repos.get(repo.id)!!))
                    } catch (e: AgentException) {
                        writeError(w, e.status, e.code, e.detail)
                    }
                }
            }
        }
    }
}
