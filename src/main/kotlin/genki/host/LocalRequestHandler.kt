package genki.host

import genki.dsl.GenkiRequestError
import genki.dsl.LocalSources
import go.os.getenv

// Answers the requests of a local run from the workspace, from the same sources as LocalHost (genki.dsl LocalSources).
// input (P4-04), in this order: GENKI_AUTO_APPROVE=1 approves; else `asker` (the interactive RunView: it blocks until y or n) decides;
// without an asker (--plain, no terminal) the input is rejected. The two automatic answers are reported through `note`, so a plain run says
// that nobody was asked and why.
// action: the value is the action's combined output (LocalHost prints it and returns "" instead).
class LocalRequestHandler(
    workspace: String,
    private val autoApprove: Boolean = getenv("GENKI_AUTO_APPROVE") == "1",
    // (prompt, stage) -> approved. Called from the goroutine of the request, so it may block.
    private val asker: ((String, String) -> Boolean)? = null,
    private val note: (String) -> Unit = { _ -> },
) : RequestHandler {
    private val sources = LocalSources(workspace)

    override fun handle(kind: String, name: String, args: Map<String, String>): String = when (kind) {
        "secret" -> sources.secret(name)
        "data" -> sources.data(name)
        "action" -> sources.action(name, args)
        "input" -> input(name, args["stage"] ?: "")
        else -> throw GenkiRequestError("unknown request kind: " + kind)
    }

    private fun input(prompt: String, stage: String): String {
        if (autoApprove) {
            note("[input] " + prompt + " auto-approved (GENKI_AUTO_APPROVE=1)")
            return "approved"
        }
        val ask = asker
        if (ask == null) {
            note("[input] " + prompt + " rejected: no terminal to ask on (set GENKI_AUTO_APPROVE=1 to approve)")
            throw GenkiRequestError("input rejected: no terminal to ask on, set GENKI_AUTO_APPROVE=1 to approve")
        }
        if (ask(prompt, stage)) return "approved"
        throw GenkiRequestError("input rejected: " + prompt)
    }
}
