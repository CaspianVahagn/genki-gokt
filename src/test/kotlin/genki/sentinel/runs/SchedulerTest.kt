package genki.sentinel.runs

import genki.sentinel.store.*
import go.context.Context
import go.context.background
import go.sync.Mutex
import go.time.sleep
import gokotlin.concurrent.*
import kotlin.test.*

// The scheduler (P3-05): slots, per-repo lock, queue order. The run executor is a fake that waits for a gate.

private class Fake {
    private val mu = Mutex()
    val log = mutableListOf<String>()
    val gates = mutableMapOf<Long, Chan<Boolean>>()

    fun gate(id: Long): Chan<Boolean> {
        val g = Chan<Boolean>(1)
        mu.lock()
        gates[id] = g
        mu.unlock()
        return g
    }

    fun note(s: String) {
        mu.lock()
        log.add(s)
        mu.unlock()
    }

    fun seen(): List<String> {
        mu.lock()
        val c = log.toList()
        mu.unlock()
        return c
    }

    fun execute(ctx: Context, id: Long) {
        note("start " + id.toString())
        val g = gates[id]
        if (g != null) {
            select {
                onReceive(g) { _ -> }
                onDone(ctx) { }
            }
        }
        note("end " + id.toString())
    }
}

private fun waitUntil(what: String, cond: () -> Boolean) {
    var waited = 0
    while (!cond()) {
        if (waited >= 5000) fail("timed out waiting for " + what)
        sleep(10.milliseconds)
        waited += 10
    }
}

@Test
fun schedulerOneSlotRunsTwoReposOneAfterTheOther() {
    val f = Fake()
    val g1 = f.gate(1)
    val g2 = f.gate(2)
    val s = Scheduler(1, { _ -> true }, { ctx, id -> f.execute(ctx, id) })
    val (ctx, stop) = background().withCancel()
    s.start(ctx)
    s.enqueue(1, 10)
    s.enqueue(2, 20)
    waitUntil("run 1 started") { f.seen().contains("start 1") }
    sleep(100.milliseconds)
    assertEquals(listOf("start 1"), f.seen(), "the second run waits for the slot")
    assertEquals(1, s.running())
    g1.send(true)
    waitUntil("run 2 started") { f.seen().contains("start 2") }
    assertEquals(listOf("start 1", "end 1", "start 2"), f.seen())
    g2.send(true)
    waitUntil("run 2 ended") { f.seen().contains("end 2") }
    stop()
    assertTrue(s.awaitStopped(5000L))
    assertEquals(0, s.running())
}

@Test
fun schedulerSerializesARepoWithoutAllowConcurrent() {
    val f = Fake()
    val g1 = f.gate(1)
    val g2 = f.gate(2)
    val g3 = f.gate(3)
    // Plenty of slots: only the repo lock holds run 2 back. Run 3 belongs to another repo and overtakes it.
    val s = Scheduler(5, { _ -> false }, { ctx, id -> f.execute(ctx, id) })
    val (ctx, stop) = background().withCancel()
    s.start(ctx)
    s.enqueue(1, 10)
    s.enqueue(2, 10)
    s.enqueue(3, 20)
    waitUntil("runs 1 and 3 started") { f.seen().contains("start 1") && f.seen().contains("start 3") }
    sleep(100.milliseconds)
    assertFalse(f.seen().contains("start 2"), "same repo, busy")
    g1.send(true)
    waitUntil("run 2 started") { f.seen().contains("start 2") }
    assertTrue(f.seen().indexOf("end 1") < f.seen().indexOf("start 2"))
    g2.send(true)
    g3.send(true)
    waitUntil("all ended") { f.seen().contains("end 2") && f.seen().contains("end 3") }
    stop()
    assertTrue(s.awaitStopped(5000L))
}

@Test
fun schedulerRunsARepoWithAllowConcurrentInParallel() {
    val f = Fake()
    val g1 = f.gate(1)
    val g2 = f.gate(2)
    val s = Scheduler(5, { _ -> true }, { ctx, id -> f.execute(ctx, id) })
    val (ctx, stop) = background().withCancel()
    s.start(ctx)
    s.enqueue(1, 10)
    s.enqueue(2, 10)
    waitUntil("both started") { f.seen().contains("start 1") && f.seen().contains("start 2") }
    g1.send(true)
    g2.send(true)
    stop()
    assertTrue(s.awaitStopped(5000L))
}

@Test
fun schedulerStopCancelsRunningRunsAndWaitsForThem() {
    val f = Fake()
    f.gate(1)
    val s = Scheduler(2, { _ -> true }, { ctx, id -> f.execute(ctx, id) })
    val (ctx, stop) = background().withCancel()
    s.start(ctx)
    s.enqueue(1, 10)
    waitUntil("run started") { f.seen().contains("start 1") }
    stop()
    assertTrue(s.awaitStopped(5000L))
    assertEquals(listOf("start 1", "end 1"), f.seen())
}

@Test
fun recoveryErrorsActiveRunsAndRequeuesQueuedOnes() {
    withRunEnv { env ->
        val repo = env.repos.create("rec", "file:///nowhere", "main")
        val running = env.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        val queued1 = env.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        val queued2 = env.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        val preparing = env.writer.createRun(repo.id, "main", mapOf(), null, null, "")
        assertTrue(env.writer.begin(running.id))
        assertTrue(env.writer.running(running.id))
        assertTrue(env.writer.begin(preparing.id))
        env.stages.insertIfMissing(running.id, "build", "sequence", 0, STAGE_RUNNING, "logs/x/build.ndjson")

        val f = Fake()
        val cleaner = CountingCleaner()
        val s = Scheduler(1, { _ -> false }, { ctx, id -> f.execute(ctx, id) })
        val res = recoverRuns(env.dir, env.runs, env.writer, cleaner, s)
        assertEquals(2, res.errored)
        assertEquals(2, res.requeued)
        assertEquals(listOf(running.id, preparing.id), cleaner.ids)
        assertEquals(RUN_ERRORED, env.status(running.id))
        assertEquals("sentinel restart", env.runs.get(running.id)!!.error)
        assertEquals(RUN_ERRORED, env.status(preparing.id))
        assertEquals(STAGE_FAILED, env.stageStatus(running.id, "build"), "the open stage ended with the run")

        // The scheduler takes the Queued runs in queued_at order.
        val (ctx, stop) = background().withCancel()
        s.start(ctx)
        waitUntil("both ran") { f.seen().contains("end " + queued1.id.toString()) && f.seen().contains("end " + queued2.id.toString()) }
        assertEquals(listOf("start " + queued1.id.toString(), "end " + queued1.id.toString(), "start " + queued2.id.toString(), "end " + queued2.id.toString()), f.seen())
        stop()
        assertTrue(s.awaitStopped(5000L))
    }
}
