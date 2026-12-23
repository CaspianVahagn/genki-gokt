package genki.sentinel.store

import go.time.now
import gokotlin.sql.*

// Spec: docs/spec/05-agent-builds.md (Agent build states), docs/spec/11-data-model.md (AGENT_BUILD).
// Source and status are plain strings: the table CHECK constrains the source; the status values are the Ready/Failed states.
const val SOURCE_UPLOAD = "upload"
const val SOURCE_BUILD = "build"
const val STATUS_READY = "Ready"
const val STATUS_FAILED = "Failed"
const val STATUS_BUILDING = "Building"
const val STATUS_VERIFYING = "Verifying"
const val STATUS_RETIRED = "Retired"

// One agent_build row. Nullable columns read as "" when NULL (an upload has no tree hash, a Ready row has no error).
class AgentBuild(
    val id: Long,
    val repoId: Long,
    val source: String,
    val treeSha256: String,
    val binSha256: String,
    val path: String,
    val status: String,
    val graphJson: String,
    val error: String,
    val createdAt: Long,
)

class AgentBuildRepo(private val store: Store) {
    // Inserts a row and returns it. The caller has checked the digest and the file.
    fun insert(repoId: Long, source: String, binSha256: String, path: String, status: String, graphJson: String): AgentBuild {
        val ts = now().unixMilli()
        val res = store.db.exec(
            "INSERT INTO agent_build (repo_id, source, bin_sha256, path, status, graph_json, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            repoId, source, binSha256, path, status, graphJson, ts,
        )
        return AgentBuild(res.lastInsertId(), repoId, source, "", binSha256, path, status, graphJson, "", ts)
    }

    // A source=build row in Building for the tree hash. path is where the agent will be (build-<hash>/agent).
    fun insertBuilding(repoId: Long, treeSha256: String, path: String): AgentBuild {
        val ts = now().unixMilli()
        val res = store.db.exec(
            "INSERT INTO agent_build (repo_id, source, tree_sha256, path, status, created_at) VALUES (?, ?, ?, ?, ?, ?)",
            repoId, SOURCE_BUILD, treeSha256, path, STATUS_BUILDING, ts,
        )
        return AgentBuild(res.lastInsertId(), repoId, SOURCE_BUILD, treeSha256, "", path, STATUS_BUILDING, "", "", ts)
    }

    // The newest row of the repo for a tree hash that is not Retired, or null.
    fun byTree(repoId: Long, treeSha256: String): AgentBuild? {
        val l = query(BUILD_COLUMNS + " WHERE repo_id = ? AND tree_sha256 = ? AND status != ? ORDER BY id DESC LIMIT 1", repoId, treeSha256, STATUS_RETIRED)
        return if (l.isEmpty()) null else l[0]
    }

    fun setStatus(id: Long, status: String) {
        store.db.exec("UPDATE agent_build SET status = ? WHERE id = ?", status, id)
    }

    fun markReady(id: Long, binSha256: String, graphJson: String) {
        store.db.exec("UPDATE agent_build SET status = ?, bin_sha256 = ?, graph_json = ?, error = NULL WHERE id = ?", STATUS_READY, binSha256, graphJson, id)
    }

    fun markFailed(id: Long, error: String) {
        store.db.exec("UPDATE agent_build SET status = ?, error = ? WHERE id = ?", STATUS_FAILED, error, id)
    }

    fun retire(id: Long) {
        store.db.exec("UPDATE agent_build SET status = ? WHERE id = ?", STATUS_RETIRED, id)
    }

    // Rows in one of the statuses, oldest first (boot recovery).
    fun withStatus(statuses: List<String>): List<AgentBuild> {
        val marks = statuses.joinToString(",") { "?" }
        val args = mutableListOf<Any?>()
        for (s in statuses) args.add(s)
        return query(BUILD_COLUMNS + " WHERE status IN (" + marks + ") ORDER BY id", *args.toTypedArray())
    }

    // The rows of the repo in a status, newest first (retention).
    fun ofStatus(repoId: Long, status: String): List<AgentBuild> =
        query(BUILD_COLUMNS + " WHERE repo_id = ? AND status = ? ORDER BY id DESC", repoId, status)

    // The ids of the agents that active runs of the repo (Preparing, Running, WaitingInput) are using.
    fun usedByActiveRuns(repoId: Long): Set<Long> {
        return store.db.queryAll(
            "SELECT DISTINCT agent_build_id FROM run WHERE repo_id = ? AND agent_build_id IS NOT NULL AND status IN (?, ?, ?)",
            repoId, RUN_PREPARING, RUN_RUNNING, RUN_WAITING_INPUT,
        ) {
            var id = 0L
            scan(ptr(id))
            id
        }.toSet()
    }

    // The repo ids that have agent rows (boot retention).
    fun repoIds(): List<Long> {
        return store.db.queryAll("SELECT DISTINCT repo_id FROM agent_build ORDER BY repo_id") {
            var id = 0L
            scan(ptr(id))
            id
        }
    }

    fun get(id: Long): AgentBuild? {
        val l = query(BUILD_COLUMNS + " WHERE id = ?", id)
        return if (l.isEmpty()) null else l[0]
    }

    // The Ready row of the repo with this binary digest, or null.
    fun readyByBinSha(repoId: Long, binSha256: String): AgentBuild? {
        val l = query(BUILD_COLUMNS + " WHERE repo_id = ? AND bin_sha256 = ? AND status = ? ORDER BY id LIMIT 1", repoId, binSha256, STATUS_READY)
        return if (l.isEmpty()) null else l[0]
    }

    // The builds of several repos (null: every repo), newest first with an exclusive id cursor: GET /api/agents (P8).
    fun pageOfRepos(repoIds: List<Long>?, limit: Long, before: Long?): List<AgentBuild> {
        val b = before ?: Long.MAX_VALUE
        if (repoIds == null) return query(BUILD_COLUMNS + " WHERE id < ? ORDER BY id DESC LIMIT ?", b, limit)
        if (repoIds.isEmpty()) return listOf()
        val args = mutableListOf<Any?>(b)
        for (id in repoIds) args.add(id)
        args.add(limit)
        return query(BUILD_COLUMNS + " WHERE id < ? AND repo_id IN (" + repoIds.joinToString(",") { "?" } + ") ORDER BY id DESC LIMIT ?", *args.toTypedArray())
    }

    // Newest first with an exclusive id cursor (the list endpoints' paging).
    fun page(repoId: Long, limit: Long, before: Long?): List<AgentBuild> =
        query(BUILD_COLUMNS + " WHERE repo_id = ? AND id < ? ORDER BY id DESC LIMIT ?", repoId, before ?: Long.MAX_VALUE, limit)

    private fun query(sql: String, vararg args: Any?): List<AgentBuild> {
        return store.db.queryAll(sql, *args) {
            var id = 0L
            var repoId = 0L
            var source = ""
            var tree: String? = null
            var bin: String? = null
            var path: String? = null
            var status = ""
            var graph: String? = null
            var err: String? = null
            var createdAt = 0L
            scan(ptr(id), ptr(repoId), ptr(source), ptr(tree), ptr(bin), ptr(path), ptr(status), ptr(graph), ptr(err), ptr(createdAt))
            AgentBuild(
                id, repoId, source,
                tree ?: "",
                bin ?: "",
                path ?: "",
                status,
                graph ?: "",
                err ?: "",
                createdAt,
            )
        }
    }
}

private const val BUILD_COLUMNS = "SELECT id, repo_id, source, tree_sha256, bin_sha256, path, status, graph_json, error, created_at FROM agent_build"
