package genki.dsl

import gokotlin.exec.command
import gokotlin.exec.combinedText
import gokotlin.exec.inheritEnv
import gokotlin.fs.readTextOrNull

// The workspace sources of bare and local runs (spec 01 execution modes): secrets from <workspace>/.genki/secrets.local.env,
// data from <workspace>/.genki/data/<key>, actions from <workspace>/.genki/actions/<name>.
// Shared by LocalHost (prints the action output) and genki.host.LocalRequestHandler (returns it to the agent).
class LocalSources(private val workspace: String) {
    // KEY=VALUE lines; # starts a comment. Missing file or key: GenkiRequestError (the stage fails).
    fun secret(name: String): String {
        val text = readText(workspace + "/.genki/secrets.local.env") ?: throw GenkiRequestError("secret not found: " + name)
        for (raw in text.split("\n")) {
            val line = raw.trim()
            if (line == "" || line.startsWith("#")) continue
            val eq = line.indexOf("=")
            if (eq < 0) continue
            if (line.substring(0, eq).trim() == name) return line.substring(eq + 1).trim()
        }
        throw GenkiRequestError("secret not found: " + name)
    }

    fun data(key: String): String {
        if (key.startsWith("/") || key.contains("..")) throw GenkiRequestError("invalid data key: " + key)
        val text = readText(workspace + "/.genki/data/" + key) ?: throw GenkiRequestError("data not found: " + key)
        return text.trim()
    }

    // Runs <workspace>/.genki/actions/<name> with the args as GENKI_ARG_<KEY> variables. Returns its combined output.
    // GenkiRequestError when the action cannot run or exits non-zero.
    fun action(name: String, args: Map<String, String>): String {
        val cmd = command(workspace + "/.genki/actions/" + name) {
            dir = workspace
            inheritEnv(args.map { (k, v) -> "GENKI_ARG_" + k.uppercase() + "=" + v })
        }
        try {
            return cmd.combinedText()
        } catch (e: Exception) {
            throw GenkiRequestError("action " + name + " failed: " + e.message)
        }
    }

    private fun readText(path: String): String? = try {
        readTextOrNull(path)
    } catch (e: Exception) {
        null
    }
}
