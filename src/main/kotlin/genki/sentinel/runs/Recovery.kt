package genki.sentinel.runs

import genki.sentinel.agents.AgentRegistry
import genki.sentinel.store.*
import go.os.readDir
import go.os.removeAll

// Spec: docs/spec/04-runs-and-triggers.md (Sentinel restart recovery). Runs that were Preparing, Running or WaitingInput when the
// sentinel went down have no supervisor any more: their containers are removed and they end Errored. Queued runs go back into the queue
// in queued_at order. Call it once at boot, before the scheduler starts. Returns the runs it errored and the runs it re-queued.
class RecoveryResult(val errored: Int, val requeued: Int)

fun recoverRuns(home: String, runs: RunRepo, writer: RunWriter, cleaner: ContainerCleaner, scheduler: Scheduler): RecoveryResult {
    var errored = 0
    for (r in runs.withStatus(ACTIVE_RUN_STATUSES)) {
        cleaner.removeRunContainers(r.id)
        if (writer.finish(r.id, RUN_ERRORED, "sentinel restart")) errored++
        removeAll(home + "/workspaces/" + r.id.toString())
    }
    var requeued = 0
    for (r in runs.withStatus(listOf(RUN_QUEUED))) {
        scheduler.enqueue(r.id, r.repoId)
        requeued++
    }
    return RecoveryResult(errored, requeued)
}

// Spec 05 (Build on demand): the temporary checkouts a stopped Sentinel left behind. Call it at boot, before requests are served.
// Returns how many it removed.
fun removeBuildCheckouts(home: String): Int {
    val parent = home + "/workspaces"
    val entries = try {
        readDir(parent)
    } catch (e: Exception) {
        return 0 // no workspaces yet
    }
    var n = 0
    for (e in entries) {
        if (!e.name().startsWith(BUILD_CHECKOUT_PREFIX)) continue
        removeAll(parent + "/" + e.name())
        n++
    }
    return n
}

// Spec 05 (Constraints): agent builds that were Building or Verifying at shutdown are Failed ("sentinel restarted"), their containers and work
// copies are removed and retention runs. Call it at boot, before runs resume. Returns how many builds it failed.
fun recoverBuilds(agents: AgentRegistry): Int = agents.recoverBuilds()
