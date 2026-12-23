package genki.sentinel.runs

import genki.dsl.GenkiRequestError
import go.sync.Mutex
import gokotlin.concurrent.*

// ActionHandler cannot live here (Go import cycle genki.sentinel <-> runs; gokt reports such cycles, GK-064), hence this function-typed table.
// Action requests of a run (spec 10 "Action call from a pipeline"). Spec 10 defines ActionHandler in genki.sentinel (it is a Plugin, and
// that package imports this one), which registers its handlers here.

// What an ActionHandler is told about the run that calls it.
class RunInfo(val runId: Long, val repoId: Long, val number: Long, val ref: String, val commitSha: String)

class ActionResult(val value: String, val error: String)

class ActionTable(private val timeoutMs: Long = ACTION_TIMEOUT_MS) {
    private val mu = Mutex()
    private val calls = mutableMapOf<String, (RunInfo, Map<String, String>) -> String>()

    // false: a handler of that name was installed already (the new one replaces it).
    fun add(name: String, call: (RunInfo, Map<String, String>) -> String): Boolean {
        mu.lock()
        val had = calls.containsKey(name)
        calls[name] = call
        mu.unlock()
        return !had
    }

    // Runs the handler of `name` in a guard with the timeout. Throws GenkiRequestError (-> response ok=false) for an unknown action, a
    // handler that throws and a handler that does not answer in time. A late result of a timed-out handler is dropped.
    fun call(name: String, run: RunInfo, args: Map<String, String>): String {
        mu.lock()
        val fn = calls[name]
        mu.unlock()
        if (fn == null) throw GenkiRequestError("unknown action")
        val result = Chan<ActionResult>(1)
        go {
            try {
                result.send(ActionResult(fn(run, args), ""))
            } catch (e: Exception) {
                result.send(ActionResult("", e.message ?: "action failed"))
            }
        }
        var r: ActionResult? = null
        select {
            onReceive(result) { v -> r = v }
            onAfter(timeoutMs.milliseconds) { }
        }
        val got = r ?: throw GenkiRequestError("action " + name + " timed out")
        if (got.error != "") throw GenkiRequestError(got.error)
        return got.value
    }
}

const val ACTION_TIMEOUT_MS = 60000L
