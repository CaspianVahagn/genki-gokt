package genki.sentinel.runs

import genki.sentinel.agents.AgentException
import genki.sentinel.agents.AgentRegistry
import genki.sentinel.store.AgentBuild
import genki.sentinel.store.Repo
import genki.sentinel.store.SOURCE_BUILD
import go.context.Context
import go.os.FileMode
import go.os.mkdirAll
import go.os.mkdirTemp
import go.os.removeAll
import gokotlin.concurrent.*

// Build an agent on demand (P9-02): a temporary checkout with the repo's git credential, then the build of its tree hash. Spec:
// docs/spec/05-agent-builds.md (Build on demand), 06-vault.md (Git credential of a repo).

// The checkouts of this service are $home/workspaces/build-<random>; run workspaces are $home/workspaces/<run id>.
const val BUILD_CHECKOUT_PREFIX = "build-"

const val CHECKOUT_TIMEOUT_MS = 120000L

class AgentBuildService(
    private val home: String,
    private val agents: AgentRegistry,
    private val credentials: GitCredentials?,
    private val checkoutTimeoutMs: Long = CHECKOUT_TIMEOUT_MS,
) {
    // The agent of repo at ref ("" = the default branch): Ready, or Building (the log and the end arrive on agentbuild:<id>).
    // ctx ends the checkout, not the build. Throws AgentException with the HTTP answer.
    fun build(ctx: Context, repo: Repo, ref: String, actor: String): AgentBuild {
        val r = if (ref == "") repo.defaultBranch else ref
        if (!validRef(r)) throw AgentException(400, "bad_request", "ref must not be empty, start with '-' or contain whitespace or control characters")
        if (repo.agentSource != SOURCE_BUILD) throw AgentException(409, "agent_source", "the agent source of the repo is upload: nothing to build")
        if (!agents.canBuild()) throw AgentException(409, "no_agent", "this Sentinel cannot build agents: upload and pin one")
        val parent = home + "/workspaces"
        mkdirAll(parent, FileMode("700".toInt(8)))
        val dir = mkdirTemp(parent, BUILD_CHECKOUT_PREFIX) // 0700
        try {
            checkout(ctx, repo, r, dir, actor)
            return agents.requestBuild(repo, dir)
        } finally {
            removeAll(dir)
        }
    }

    // Failures are 422 git_failed: the git message has no URL userinfo (git() scrubs it) and never the credential.
    private fun checkout(ctx: Context, repo: Repo, ref: String, dir: String, actor: String) {
        val (limited, cancel) = ctx.withTimeout(checkoutTimeoutMs.milliseconds)
        try {
            val auth = openGitAuth(credentials, repo, actor, true)
            try {
                gitCheckout(limited, repo.url, ref, "", dir, auth.env)
            } finally {
                auth.close()
            }
        } catch (e: GitException) {
            val reason = if (limited.err() != null) "the checkout was cancelled or took too long" else (e.message ?: "git failed")
            throw AgentException(422, "git_failed", reason)
        } finally {
            cancel()
        }
    }
}
