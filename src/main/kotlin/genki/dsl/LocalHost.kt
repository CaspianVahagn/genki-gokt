package genki.dsl

import genki.protocol.*
import go.bufio.newScanner
import go.os.getenv
import go.os.stdin

// Bare mode host (spec 01 execution modes): secrets from <workspace>/.genki/secrets.local.env, data from <workspace>/.genki/data/<key>,
// input approved by GENKI_AUTO_APPROVE=1 or a y answer on stdin, actions run from <workspace>/.genki/actions/<name> (sources in LocalSources).
// Events are printed as plain lines: "[stage] line", stderr lines as "[stage] ! line". Printed text is masked.
class LocalHost(
    private val workspace: String,
    private val autoApprove: Boolean = getenv("GENKI_AUTO_APPROVE") == "1",
    private val out: (String) -> Unit = { s -> println(s) },
    private val answer: () -> String = { readStdinLine() },
) : Host {
    private val masker = Masker()
    private val sources = LocalSources(workspace)

    override fun emit(m: Message) {
        val text = when (m) {
            is StageStart -> "[" + m.stage + "] start"
            is StageEnd -> "[" + m.stage + "] " + m.status + " (" + m.durationMs + " ms)"
            is Log -> "[" + m.stage + "] " + (if (m.stream == "stderr" || m.stream == "error") "! " else "") + m.line
            is ArtifactMsg -> "artifact " + m.path + " " + m.size + " bytes sha256=" + m.sha256
            is RunEnd -> "run " + m.status
            else -> ""
        }
        if (text != "") out(masker.mask(text))
    }

    override fun request(kind: String, name: String, args: Map<String, String>): String = when (kind) {
        "secret" -> sources.secret(name)
        "data" -> sources.data(name)
        "input" -> input(name)
        "action" -> action(name, args)
        else -> throw GenkiRequestError("unknown request kind: " + kind)
    }

    override fun addMask(value: String) {
        masker.add(value)
    }

    private fun input(prompt: String): String {
        if (autoApprove) {
            out("[input] " + prompt + " (auto-approved)")
            return "approved"
        }
        out("[input] " + prompt + " [y/N]")
        val a = answer().trim().lowercase()
        if (a == "y" || a == "yes") return "approved"
        throw GenkiRequestError("input rejected: " + prompt)
    }

    // The action's output is printed as "[action name] line".
    private fun action(name: String, args: Map<String, String>): String {
        val text = sources.action(name, args)
        for (line in text.split("\n")) {
            if (line.trim() != "") out(masker.mask("[action " + name + "] " + line))
        }
        return ""
    }
}

// One line from stdin; "" at EOF.
fun readStdinLine(): String {
    val sc = newScanner(stdin)
    if (sc.scan()) return sc.text()
    return ""
}
