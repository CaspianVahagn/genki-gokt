package genki.sentinel.runs

import genki.sentinel.store.*
import go.context.Context
import go.sync.Mutex
import gokotlin.concurrent.*

// Hands the answer of a REST call to the request that waits for it (spec 04 Running <-> WaitingInput, spec 03 input).
// The database row is the truth: an answer, a timeout and a cancel each close the request with a conditional update, exactly one wins.
// The channel only wakes the waiting handler up.
class InputBroker(private val writer: RunWriter, private val inputs: InputRepo) {
    private val mu = Mutex()
    private val waiting = mutableMapOf<Long, Chan<String>>()

    // The handler side: opens the request, blocks until it is answered, timed out (timeoutS) or ctx is done (the run is cancelled), and
    // returns its final status (approved | rejected | timeout | cancelled).
    fun ask(ctx: Context, runId: Long, stage: String, prompt: String, timeoutS: Long): String {
        val req = writer.openInput(runId, stage, prompt)
        val ch = Chan<String>(1)
        mu.lock()
        waiting[req.id] = ch
        mu.unlock()
        try {
            // An answer that came between the insert and the registration found nobody to wake: the row says it.
            val already = inputs.get(req.id)
            if (already != null && already.status != INPUT_OPEN) return already.status
            var got = ""
            var cancelled = false
            select {
                onReceive(ch) { v -> got = v }
                onAfter(timeoutS.seconds) { }
                onDone(ctx) { cancelled = true }
            }
            if (got != "") return got
            val status = if (cancelled) INPUT_CANCELLED else INPUT_TIMEOUT
            if (writer.closeInput(req.id, status, null)) return status
            // Answered in the same moment: that answer stands.
            return inputs.get(req.id)?.status ?: status
        } finally {
            mu.lock()
            waiting.remove(req.id)
            mu.unlock()
        }
    }

    // The REST side: approve or reject an open request. false: it is closed already (answered, timed out, cancelled).
    fun answer(req: InputRequest, approve: Boolean, userId: Long): Boolean {
        val status = if (approve) INPUT_APPROVED else INPUT_REJECTED
        if (!writer.closeInput(req.id, status, userId)) return false
        mu.lock()
        val ch = waiting[req.id]
        mu.unlock()
        // Capacity 1 and one send per request: never blocks.
        if (ch != null) ch.send(status)
        return true
    }
}
