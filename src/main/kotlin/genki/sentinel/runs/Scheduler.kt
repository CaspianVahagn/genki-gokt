package genki.sentinel.runs

import genki.sentinel.store.RepoRepo
import go.context.Context
import go.sync.Mutex
import gokotlin.concurrent.*

// Spec: docs/spec/04-runs-and-triggers.md (Scheduler). One goroutine owns the pending list, the slot count and the busy repos;
// enqueue() and the end of a run reach it through channels: select { onReceive(queue); onReceive(slotFreed); onDone(ctx) }.

class QueuedRun(val runId: Long, val repoId: Long)

// execute runs one run to its end (Supervisor.run); it is called on a goroutine of its own. allowsConcurrent(repoId): the repo's allow_concurrent.
class Scheduler(
    private val maxConcurrent: Int,
    private val allowsConcurrent: (Long) -> Boolean,
    private val execute: (Context, Long) -> Unit,
) {
    private val queue = Chan<QueuedRun>(1024)
    private val slotFreed = Chan<QueuedRun>()
    private val stopped = Chan<Boolean>()
    private val mu = Mutex()
    private var runningNow = 0

    // Adds a Queued run to the queue. Blocks only when 1024 runs are waiting for the loop to take them.
    fun enqueue(runId: Long, repoId: Long) {
        queue.send(QueuedRun(runId, repoId))
    }

    // How many runs hold a slot right now.
    fun running(): Int {
        mu.lock()
        val n = runningNow
        mu.unlock()
        return n
    }

    // Starts the loop. It ends when ctx is done; the supervisors it started get the same ctx, so they cancel their runs.
    fun start(ctx: Context) {
        go { loop(ctx) }
    }

    // After ctx is done: waits until the loop has ended and every run it started has returned, or timeoutMs has passed. true: all returned.
    fun awaitStopped(timeoutMs: Long): Boolean {
        var ok = false
        select {
            onReceiveOk(stopped) { _, _ -> ok = true }
            onAfter(timeoutMs.milliseconds) { }
        }
        return ok
    }

    private fun loop(ctx: Context) {
        val pending = mutableListOf<QueuedRun>()
        val busy = mutableMapOf<Long, Int>()
        var alive = true
        while (alive) {
            select {
                onReceive(queue) { q ->
                    pending.add(q)
                    dispatch(ctx, pending, busy)
                }
                onReceive(slotFreed) { f ->
                    mu.lock()
                    runningNow--
                    mu.unlock()
                    val left = (busy[f.repoId] ?: 1) - 1
                    if (left <= 0) busy.remove(f.repoId) else busy[f.repoId] = left
                    dispatch(ctx, pending, busy)
                }
                onDone(ctx) { alive = false }
            }
        }
        // Wait for the runs still going: each one reports on slotFreed when it has returned.
        while (running() > 0) {
            val f = slotFreed.receive()
            mu.lock()
            runningNow--
            mu.unlock()
        }
        stopped.close()
    }

    // Starts every pending run that fits, in queue order. A run of a repo that is busy (and does not allow concurrent runs) waits;
    // later runs of other repos may overtake it.
    private fun dispatch(ctx: Context, pending: MutableList<QueuedRun>, busy: MutableMap<Long, Int>) {
        var i = 0
        while (i < pending.size) {
            if (running() >= maxConcurrent) return
            val q = pending[i]
            val inUse = busy[q.repoId] ?: 0
            if (inUse > 0 && !allowsConcurrent(q.repoId)) {
                i++
            } else {
                pending.removeAt(i)
                busy[q.repoId] = inUse + 1
                mu.lock()
                runningNow++
                mu.unlock()
                go {
                    try {
                        execute(ctx, q.runId)
                    } finally {
                        slotFreed.send(q)
                    }
                }
            }
        }
    }
}
