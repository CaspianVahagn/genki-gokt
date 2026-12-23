package genki.sentinel.runs

import genki.dsl.GenkiRequestError
import genki.host.RequestHandler
import genki.sentinel.store.*
import genki.sentinel.vault.Vault
import go.context.Context

// What the request handlers of every run share: the vault and its stores, the input broker, the installed actions.
class RequestServices(
    val secrets: SecretRepo,
    val vault: Vault,
    val data: DataRepo,
    val audit: AuditRepo,
    val broker: InputBroker,
    val actions: ActionTable,
    // How long an `input` waits for an answer (spec 04): 24 h by default.
    val inputTimeoutS: Long = DEFAULT_INPUT_TIMEOUT_S,
)

const val DEFAULT_INPUT_TIMEOUT_S = 86400L

private const val MAX_NAME_IN_AUDIT = 256

// Answers the requests of one managed run (spec 03 Request / response, spec 06 Secret request from a run). ctx is done when the run is
// cancelled or over: an input that waits is released then. Called concurrently, one goroutine per request. services null: no P4 machinery
// (tests of the run lifecycle alone), every request is answered ok=false.
class SentinelRequestHandler(
    private val run: Run,
    private val services: RequestServices?,
    private val ctx: Context,
    // The commit the run was checked out at; RunInfo.commitSha. The Run row read at queue time may still have none.
    private val commitSha: String = run.commitSha,
) : RequestHandler {
    override fun handle(kind: String, name: String, args: Map<String, String>): String {
        val s = services ?: throw GenkiRequestError(kind + " requests are not available here")
        if (kind == "secret") return secret(s, name)
        if (kind == "data") return s.data.resolve(run.repoId, name) ?: throw GenkiRequestError("not found")
        if (kind == "input") return input(s, name, args["stage"] ?: "")
        if (kind == "action") return s.actions.call(name, RunInfo(run.id, run.repoId, run.number, run.ref, commitSha), args)
        throw GenkiRequestError("unknown request kind: " + kind)
    }

    // Only a secret bound to the run's repo is handed out, repo scope first (SecretRepo.boundFor). Every answer is audited; the value never is.
    private fun secret(s: RequestServices, name: String): String {
        val actor = "run:" + run.id.toString()
        val shown = if (name.length > MAX_NAME_IN_AUDIT) name.substring(0, MAX_NAME_IN_AUDIT) else name
        val meta = s.secrets.boundFor(run.repoId, name)
        if (meta == null) {
            s.audit.append(actor, "secret.get", null, shown, run.repoId, "denied")
            throw GenkiRequestError("denied")
        }
        val value: String
        try {
            value = s.vault.reveal(meta.id)
        } catch (e: Exception) {
            s.audit.append(actor, "secret.get", meta.id, meta.name, run.repoId, "error")
            throw GenkiRequestError("secret unavailable")
        }
        s.audit.append(actor, "secret.get", meta.id, meta.name, run.repoId, "granted")
        return value
    }

    private fun input(s: RequestServices, prompt: String, stage: String): String {
        val status = s.broker.ask(ctx, run.id, stage, prompt, s.inputTimeoutS)
        if (status == INPUT_APPROVED) return "approved"
        throw GenkiRequestError(status)
    }
}
