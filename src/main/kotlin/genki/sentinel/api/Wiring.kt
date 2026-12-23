package genki.sentinel.api

import genki.sentinel.agents.AgentRegistry
import genki.sentinel.auth.Authz
import genki.sentinel.plugins.PluginRoutes
import genki.sentinel.plugins.PluginStatus
import genki.sentinel.store.RunRepo
import genki.sentinel.runs.AgentBuildService
import genki.sentinel.runs.GitCredentials
import genki.sentinel.runs.RunService
import genki.sentinel.runs.TriggerService
import genki.sentinel.store.TriggerRepo
import genki.sentinel.auth.FORBIDDEN
import genki.sentinel.auth.Principal
import genki.sentinel.auth.TokenService
import genki.sentinel.store.AgentBuildRepo
import genki.sentinel.store.AuditRepo
import genki.sentinel.store.DataRepo
import genki.sentinel.store.MemberRepo
import genki.sentinel.store.RepoRepo
import genki.sentinel.store.SecretRepo
import genki.sentinel.store.Store
import genki.sentinel.store.TokenRepo
import genki.sentinel.store.UserRepo
import genki.sentinel.vault.Vault

// The REST/WS policy over the store: bearer tokens from api_token, the authorization matrix of spec 07.
// home: the data dir (GENKI_HOME), where uploaded agents are kept.
// vault: the unlocked vault (Sentinel.kt boots it); without one the secret write routes answer 503.
fun buildApiDeps(store: Store, home: String, runs: RunService? = null, vault: Vault? = null, agentRegistry: AgentRegistry? = null, triggerService: TriggerService? = null, pluginRoutes: List<PluginRoutes> = listOf(), pluginStatus: () -> List<PluginStatus> = { listOf() }): ApiDeps {
    val users = UserRepo(store)
    val repos = RepoRepo(store)
    val members = MemberRepo(store)
    val tokens = TokenService(users, TokenRepo(store))
    val authz = Authz(repos, members)
    // The Sentinel passes its registry (the one that builds); without one the API gets an upload-only registry.
    val agents = agentRegistry ?: AgentRegistry(home, AgentBuildRepo(store), repos)
    val gitCredentials = if (vault == null) null else GitCredentials(SecretRepo(store), vault, AuditRepo(store))
    val agentBuilds = AgentBuildService(home, agents, gitCredentials)
    return ApiDeps(
        authenticate = { token ->
            try {
                val a = tokens.authenticate(token)
                if (a == null) null else Principal(a.user.id, a.user.username, a.user.isAdmin, a.repoId)
            } catch (e: Exception) {
                null
            }
        },
        authorize = { p, topic ->
            try {
                authz.topic(p, topic)
            } catch (e: Exception) {
                FORBIDDEN
            }
        },
        setupRequired = {
            try {
                users.count() == 0L
            } catch (e: Exception) {
                false
            }
        },
        services = ApiServices(tokens, users, repos, members, authz, agents, runs, vault, SecretRepo(store), DataRepo(store), AuditRepo(store), TriggerRepo(store), triggerService, pluginRoutes, RunRepo(store), pluginStatus, agentBuilds),
        vaultState = { if (vault == null) "unknown" else "unlocked" },
    )
}
