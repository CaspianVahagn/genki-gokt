package genki.sentinel.runs

import genki.testkit.*
import genki.sentinel.store.*
import go.context.background
import go.os.exec.command
import go.time.sleep
import go.time.unixMilli
import gokotlin.concurrent.*
import kotlin.test.*

// Poll and cron triggers (P5-02), no network: the polls run against file:// bare repos, cron against an injected clock.

private class Clock(var ms: Long) {
    fun now(): Long = ms
}

// An empty commit on `branch` (created when missing) pushed to the bare repo behind url. work: a scratch dir.
private fun pushCommit(url: String, work: String, branch: String) {
    val bare = url.substring(7)
    gitIn("", "clone", "-q", bare, work)
    gitIn(work, "checkout", "-q", "-B", branch)
    gitIn(work, "commit", "-q", "--allow-empty", "-m", "c " + branch)
    gitIn(work, "push", "-q", "origin", branch)
    command("rm", "-rf", work).run()
}

private fun branchSha(url: String, branch: String): String =
    command("git", "--git-dir=" + url.substring(7), "rev-parse", branch).output().decodeToString().trim()

private class TriggerEnv(val env: RunEnv, val clock: Clock, val triggers: TriggerRepo, val service: TriggerService, val runService: RunService) {
    fun runsOf(repoId: Long): List<Run> = env.runs.page(repoId, 100L, null)
}

private fun makeTriggerEnv(env: RunEnv, startMs: Long): TriggerEnv {
    val clock = Clock(startMs)
    val sup = env.supervisor(FailingLauncher())
    // The scheduler is never started: the runs stay Queued.
    val scheduler = Scheduler(1, { _ -> false }, { _, _ -> })
    val runService = RunService(env.dir, env.repos, env.runs, env.stages, env.writer, scheduler, sup, env.builds, env.inputs, env.broker)
    val triggers = TriggerRepo(env.store)
    return TriggerEnv(env, clock, triggers, TriggerService(triggers, env.repos, runService, { clock.now() }), runService)
}

// GK-017: non-generic block (Unit-returning lambdas)
private fun withTriggers(startMs: Long, block: (TriggerEnv) -> Unit) = withRunEnv { env -> block(makeTriggerEnv(env, startMs)) }

@Test
fun globAndIntervalHelpers() {
    assertNull(globError("main"))
    assertNull(globError("release/*"))
    assertNotNull(globError(""))
    assertNotNull(globError("[a-"))
    assertTrue(globMatches("release/*", "release/1.0"))
    assertFalse(globMatches("release/*", "release/1/x"))
    assertFalse(globMatches("main", "main2"))
    assertNull(cronError("*/5 * * * *"))
    assertNull(cronError("@hourly"))
    val bad = cronError("not a cron")
    assertNotNull(bad)
    assertNotNull(cronError("* * * * * *"))
    // 30 s interval: 60, 120, ... capped at 30 min
    assertEquals(60000L, backoffMs(30L, 1L))
    assertEquals(120000L, backoffMs(30L, 2L))
    assertEquals(1800000L, backoffMs(30L, 20L))
    // an interval above the cap is never shortened
    assertEquals(7200000L, backoffMs(7200L, 3L))
}

@Test
fun firstPollRecordsOnlyThenOneNewCommitEnqueuesOneRun() = withTriggers(1000000L) { t ->
    val url = makeGitRepo(t.env.dir + "/src", mapOf("a" to "x"))
    val repo = t.env.repos.create("r", url, "main", "upload", false, 3600L)
    val tr = t.triggers.create(repo.id, TRIGGER_POLL, "main", "{\"env\":\"ci\"}", 30L, true, 0L)
    t.service.pollOnce(tr.id)
    var after = t.triggers.get(tr.id)!!
    assertEquals(0, t.runsOf(repo.id).size)
    assertEquals(mapOf("main" to headSha(url)), parseSeen(after.lastSeenSha))
    assertEquals("", after.lastError)
    assertEquals(1000000L + 30000L, after.nextDueAt)
    // nothing new: no run
    t.service.pollOnce(tr.id)
    assertEquals(0, t.runsOf(repo.id).size)
    // a new commit on main: exactly one run, with the trigger's params, the pinned sha and the trigger id
    pushCommit(url, t.env.dir + "/w1", "main")
    t.service.pollOnce(tr.id)
    val list = t.runsOf(repo.id)
    assertEquals(1, list.size)
    assertEquals(tr.id, list[0].triggerId)
    assertEquals("main", list[0].ref)
    assertEquals(headSha(url), list[0].commitSha)
    assertEquals(null, list[0].startedBy)
    assertEquals(RUN_QUEUED, list[0].status)
    assertEquals(mapOf("env" to "ci"), decodeParams(list[0].paramsJson))
    // polled again: the sha is recorded, no second run
    t.service.pollOnce(tr.id)
    assertEquals(1, t.runsOf(repo.id).size)
    assertEquals(tr.id, toRunDto(list[0]).triggerId)
}

@Test
fun nonMatchingBranchDoesNotStartARun() = withTriggers(1000000L) { t ->
    val url = makeGitRepo(t.env.dir + "/src", mapOf("a" to "x"))
    val repo = t.env.repos.create("r", url, "main", "upload", false, 3600L)
    val tr = t.triggers.create(repo.id, TRIGGER_POLL, "release/*", "{}", 30L, true, 0L)
    t.service.pollOnce(tr.id)
    assertEquals("{}", t.triggers.get(tr.id)!!.lastSeenSha)
    pushCommit(url, t.env.dir + "/w1", "main")
    pushCommit(url, t.env.dir + "/w2", "feature/x")
    pushCommit(url, t.env.dir + "/w3", "release/1/deep")
    t.service.pollOnce(tr.id)
    assertEquals(0, t.runsOf(repo.id).size)
    // a new matching branch starts one run on that branch
    pushCommit(url, t.env.dir + "/w4", "release/1.0")
    t.service.pollOnce(tr.id)
    val list = t.runsOf(repo.id)
    assertEquals(1, list.size)
    assertEquals("release/1.0", list[0].ref)
    assertEquals(branchSha(url, "release/1.0"), list[0].commitSha)
}

@Test
fun brokenUrlBacksOffAndRecovers() = withTriggers(5000000L) { t ->
    val good = makeGitRepo(t.env.dir + "/src", mapOf("a" to "x"))
    val broken = "file://" + t.env.dir + "/nowhere/bare.git"
    val repo = t.env.repos.create("r", broken, "main", "upload", false, 3600L)
    val tr = t.triggers.create(repo.id, TRIGGER_POLL, "main", "{}", 30L, true, 0L)
    t.service.pollOnce(tr.id)
    var s = t.triggers.get(tr.id)!!
    assertTrue(s.lastError != "")
    assertEquals(1L, s.failCount)
    assertEquals(5000000L + 60000L, s.nextDueAt)
    t.clock.ms += 60000L
    t.service.pollOnce(tr.id)
    s = t.triggers.get(tr.id)!!
    assertEquals(2L, s.failCount)
    assertEquals(t.clock.ms + 120000L, s.nextDueAt)
    // the remote comes back: the error and the backoff are cleared, the first successful poll records only
    t.env.repos.update(repo.copy(url = good))
    t.clock.ms += 120000L
    t.service.pollOnce(tr.id)
    s = t.triggers.get(tr.id)!!
    assertEquals("", s.lastError)
    assertEquals(0L, s.failCount)
    assertEquals(t.clock.ms + 30000L, s.nextDueAt)
    assertEquals(0, t.runsOf(repo.id).size)
    assertEquals(mapOf("main" to headSha(good)), parseSeen(s.lastSeenSha))
}

@Test
fun tickStartsDuePollsOnceAndKeepsTheOthersWaiting() = withTriggers(2000000L) { t ->
    val url = makeGitRepo(t.env.dir + "/src", mapOf("a" to "x"))
    val repo = t.env.repos.create("r", url, "main", "upload", false, 3600L)
    val due = t.triggers.create(repo.id, TRIGGER_POLL, "main", "{}", 30L, true, 2000000L)
    val later = t.triggers.create(repo.id, TRIGGER_POLL, "main", "{}", 30L, true, 2000000L + 10000L)
    val off = t.triggers.create(repo.id, TRIGGER_POLL, "main", "{}", 30L, false, 0L)
    val wait = t.service.tick()
    t.env.waitFor("the first poll", 10000L) { t.triggers.get(due.id)!!.lastSeenSha != "" }
    assertEquals("", t.triggers.get(later.id)!!.lastSeenSha)
    assertEquals("", t.triggers.get(off.id)!!.lastSeenSha)
    assertTrue(wait <= 10000L)
}

@Test
fun disabledOrDeletedTriggerStopsWithoutRestart() = withTriggers(1000000L) { t ->
    val url = makeGitRepo(t.env.dir + "/src", mapOf("a" to "x"))
    val repo = t.env.repos.create("r", url, "main", "upload", false, 3600L)
    val a = t.triggers.create(repo.id, TRIGGER_POLL, "main", "{}", 30L, true, 0L)
    val b = t.triggers.create(repo.id, TRIGGER_POLL, "main", "{}", 30L, true, 0L)
    t.service.pollOnce(a.id)
    t.service.pollOnce(b.id)
    pushCommit(url, t.env.dir + "/w1", "main")
    t.triggers.update(a.id, "main", "{}", 30L, false, 0L, false)
    assertTrue(t.triggers.delete(b.id))
    t.service.pollOnce(a.id)
    t.service.pollOnce(b.id)
    t.clock.ms += 100000L
    t.service.tick()
    sleep(300.milliseconds)
    assertEquals(0, t.runsOf(repo.id).size)
}

@Test
fun cronEnqueuesOnDueTicksAndNotForTicksMissedWhileStopped() = withTriggers(0L) { t ->
    val url = makeGitRepo(t.env.dir + "/src", mapOf("a" to "x"))
    val repo = t.env.repos.create("r", url, "main", "upload", false, 3600L)
    // 2030-01-01 12:00:30 UTC; "* * * * *" ticks at the full minute
    t.clock.ms = 1893499230000L
    val spec = "* * * * *"
    val tr = t.triggers.create(repo.id, TRIGGER_CRON, spec, "{\"k\":\"v\"}", 0L, true, cronNext(spec, t.clock.ms))
    val first = t.triggers.get(tr.id)!!.nextDueAt
    assertTrue(first > t.clock.ms && first - t.clock.ms <= 60000L)
    // before the tick: nothing
    t.service.tick()
    assertEquals(0, t.runsOf(repo.id).size)
    // on the tick: one run on the default branch with the trigger's params; a second tick at the same time adds none
    t.clock.ms = first + 1000L
    t.service.tick()
    t.service.tick()
    var list = t.runsOf(repo.id)
    assertEquals(1, list.size)
    assertEquals(tr.id, list[0].triggerId)
    assertEquals("main", list[0].ref)
    assertEquals("", list[0].commitSha)
    assertEquals(mapOf("k" to "v"), decodeParams(list[0].paramsJson))
    val second = t.triggers.get(tr.id)!!.nextDueAt
    assertTrue(second > t.clock.ms)
    // the Sentinel is down for ten minutes: after the boot nothing is replayed, the next tick is the first one after now
    t.clock.ms += 600000L + 5000L
    t.service.reschedule()
    t.service.tick()
    assertEquals(1, t.runsOf(repo.id).size)
    val booted = t.triggers.get(tr.id)!!.nextDueAt
    assertTrue(booted > t.clock.ms && booted - t.clock.ms <= 60000L)
    t.clock.ms = booted
    t.service.tick()
    assertEquals(2, t.runsOf(repo.id).size)
}

@Test
fun theLoopPollsOnItsOwnAndWakesOnChange() = withTriggers(0L) { t ->
    val url = makeGitRepo(t.env.dir + "/src", mapOf("a" to "x"))
    val repo = t.env.repos.create("r", url, "main", "upload", false, 3600L)
    // the real clock, a 1 s interval
    val real = TriggerService(t.triggers, t.env.repos, t.runService, pollMinIntervalS = 1L)
    val (ctx, cancel) = background().withCancel()
    real.start(ctx)
    try {
        val tr = t.triggers.create(repo.id, TRIGGER_POLL, "main", "{}", 1L, true, 1L)
        real.changed()
        t.env.waitFor("the first poll", 10000L) { t.triggers.get(tr.id)!!.lastSeenSha != "" }
        assertEquals(0, t.runsOf(repo.id).size)
        pushCommit(url, t.env.dir + "/w1", "main")
        t.env.waitFor("the run of the new commit", 10000L) { t.runsOf(repo.id).size == 1 }
        // disabled: later commits start nothing
        t.triggers.update(tr.id, "main", "{}", 1L, false, 0L, false)
        real.changed()
        pushCommit(url, t.env.dir + "/w2", "main")
        sleep(2500.milliseconds)
        assertEquals(1, t.runsOf(repo.id).size)
    } finally {
        cancel()
    }
}
