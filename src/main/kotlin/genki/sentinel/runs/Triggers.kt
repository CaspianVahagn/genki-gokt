package genki.sentinel.runs

import genki.dsl.writeErr
import genki.sentinel.store.*
import go.context.Context
import go.context.background
import go.github.com.robfig.cron.v3.*
import go.path.match
import go.sync.Mutex
import go.time.now
import go.time.unixMilli
import gokotlin.concurrent.*
import gokotlin.json.decodeJson

// Poll and cron triggers. Spec: docs/spec/04-runs-and-triggers.md (Trigger details). One loop owns the due times:
// select { onAfter(until the next due); onReceive(changed); onDone(ctx) }. A poll (git ls-remote) runs in a guarded goroutine of its own with a
// timeout, one per trigger at a time, so a hung remote blocks neither other triggers nor cron.

const val DEFAULT_POLL_MIN_INTERVAL_S = 30L
const val MAX_POLL_BACKOFF_MS = 1800000L
const val POLL_TIMEOUT_MS = 60000L

// The longest the loop sleeps: a changed clock is noticed at the latest then.
private const val MAX_WAIT_MS = 60000L
private const val MIN_WAIT_MS = 20L

// null: the glob is valid, else why not. `*` and `?` do not cross '/' (path.Match).
fun globError(glob: String): String? {
    if (glob.trim() == "" || glob.length > 255) return "branch glob must not be empty (max 255 characters)"
    if (glob.startsWith("-")) return "branch glob must not start with '-'"
    try {
        match(glob, "x")
    } catch (e: Exception) {
        return "invalid branch glob: " + (e.message ?: "bad pattern")
    }
    return null
}

fun globMatches(glob: String, branch: String): Boolean {
    try {
        return match(glob, branch)
    } catch (e: Exception) {
        return false
    }
}

// null: a valid standard 5-field cron expression (or a @every / @daily descriptor), else the parser's message.
fun cronError(spec: String): String? {
    try {
        parseStandard(spec)
        return null
    } catch (e: Exception) {
        return e.message ?: "invalid cron expression"
    }
}

// The first tick after fromMs (unix ms), in the Sentinel host's local time zone. 0 when the expression has none or does not parse.
fun cronNext(spec: String, fromMs: Long): Long {
    try {
        val sched = parseStandard(spec)
        val t = sched.next(unixMilli(fromMs))
        // a Schedule with no next tick returns the zero Time
        return if (t.isZero()) 0L else t.unixMilli()
    } catch (e: Exception) {
        return 0L
    }
}

// The wait after the failure number failCount (1 = the first): interval * 2^failCount, at most the larger of the interval and 30 min.
fun backoffMs(intervalS: Long, failCount: Long): Long {
    val base = intervalS * 1000L
    val cap = if (base > MAX_POLL_BACKOFF_MS) base else MAX_POLL_BACKOFF_MS
    var d = base
    var i = 0L
    while (i < failCount && d < cap) {
        d *= 2L
        i++
    }
    return if (d > cap) cap else d
}

fun parseSeen(json: String): Map<String, String> {
    if (json == "") return mapOf()
    return try {
        json.decodeJson<Map<String, String>>()
    } catch (e: Exception) {
        mapOf()
    }
}

class TriggerService(
    private val triggers: TriggerRepo,
    private val repos: RepoRepo,
    private val runs: RunService,
    // Unix ms; tests inject a clock.
    private val clock: () -> Long = { now().unixMilli() },
    private val pollTimeoutMs: Long = POLL_TIMEOUT_MS,
    // SentinelConfig.pollMinIntervalS: the REST layer refuses a shorter poll interval.
    val pollMinIntervalS: Long = DEFAULT_POLL_MIN_INTERVAL_S,
    // The git credentials of private repos; null: a repo that names one cannot be polled.
    private val credentials: GitCredentials? = null,
) {
    private val mu = Mutex()
    private val inflight = mutableSetOf<Long>()
    private val changedCh = Chan<Boolean>(1)

    // The REST layer calls this after a create, PATCH or DELETE: the loop re-reads the due times. Never blocks.
    fun changed() {
        select {
            onSend(changedCh, true) { }
            default { }
        }
    }

    // The loop, on a goroutine of its own. A tick that was missed while the Sentinel was down is not replayed: the cron due times are
    // recomputed from the clock first.
    fun start(ctx: Context) {
        reschedule()
        go { loop(ctx) }
    }

    private fun loop(ctx: Context) {
        var alive = true
        while (alive) {
            var wait = MAX_WAIT_MS
            try {
                wait = tick()
            } catch (e: Exception) {
                writeErr("genki sentinel: triggers: " + (e.message ?: "failed") + "\n")
            }
            select {
                onAfter(wait.milliseconds) { }
                onReceive(changedCh) { }
                onDone(ctx) { alive = false }
            }
        }
    }

    // Boot: the due time of every enabled cron trigger is the first tick after now.
    fun reschedule() {
        val t = clock()
        for (tr in triggers.enabled()) {
            if (tr.kind == TRIGGER_CRON) triggers.setNextDue(tr.id, cronNext(tr.spec, t))
        }
    }

    // Does what is due now: fires cron triggers, starts the polls (each in its own goroutine). Returns the ms until something is due next.
    fun tick(): Long {
        val t = clock()
        var wait = MAX_WAIT_MS
        for (tr in triggers.enabled()) {
            if (tr.nextDueAt <= t) {
                if (tr.kind == TRIGGER_CRON) {
                    fireCron(tr, t)
                } else if (tr.kind == TRIGGER_POLL && claim(tr.id)) {
                    go {
                        try {
                            pollOnce(tr.id)
                        } catch (e: Exception) {
                            writeErr("genki sentinel: triggers: poll of trigger " + tr.id.toString() + ": " + (e.message ?: "failed") + "\n")
                        } finally {
                            release(tr.id)
                            changed()
                        }
                    }
                }
            }
        }
        // A poll in flight wakes the loop (changed) when it is done: it does not set the wait.
        for (tr in triggers.enabled()) {
            if (isInflight(tr.id)) continue
            val d = tr.nextDueAt - clock()
            if (d < wait) wait = d
        }
        return if (wait < MIN_WAIT_MS) MIN_WAIT_MS else wait
    }

    private fun claim(id: Long): Boolean {
        mu.lock()
        try {
            if (inflight.contains(id)) return false
            inflight.add(id)
            return true
        } finally {
            mu.unlock()
        }
    }

    private fun release(id: Long) {
        mu.lock()
        inflight.remove(id)
        mu.unlock()
    }

    private fun isInflight(id: Long): Boolean {
        mu.lock()
        val b = inflight.contains(id)
        mu.unlock()
        return b
    }

    // A cron tick: a run on the default branch, then the next due time (always from the clock, so no tick is replayed).
    private fun fireCron(tr: Trigger, t: Long) {
        var err = ""
        val repo = repos.get(tr.repoId)
        if (repo == null) {
            triggers.recordPoll(tr.id, null, "repo is gone", 0L, cronNext(tr.spec, t))
            return
        }
        try {
            runs.startFromTrigger(repo, repo.defaultBranch, "", decodeParams(tr.paramsJson), tr.id, tr.kind)
        } catch (e: Exception) {
            err = e.message ?: "could not start the run"
        }
        triggers.recordPoll(tr.id, null, err, 0L, cronNext(tr.spec, t))
    }

    // One poll of a poll trigger. Public for the tests (they call tick(), which starts it on a goroutine).
    fun pollOnce(id: Long) {
        val tr = triggers.get(id) ?: return
        if (!tr.enabled || tr.kind != TRIGGER_POLL) return
        val repo = repos.get(tr.repoId) ?: return
        val (ctx, cancel) = background().withTimeout(pollTimeoutMs.milliseconds)
        var heads: Map<String, String> = mapOf()
        var failure = ""
        try {
            val auth = openGitAuth(credentials, repo, "trigger:" + tr.id.toString(), false)
            try {
                heads = gitLsRemote(ctx, repo.url, auth.env)
            } finally {
                auth.close()
            }
        } catch (e: Exception) {
            failure = scrubUrls(e.message ?: "git ls-remote failed")
        } finally {
            cancel()
        }
        if (failure != "") {
            val fails = tr.failCount + 1L
            triggers.recordPoll(tr.id, null, failure, fails, clock() + backoffMs(tr.intervalS, fails))
            return
        }
        val old = parseSeen(tr.lastSeenSha)
        val first = tr.lastSeenSha == ""
        val seen = mutableMapOf<String, String>()
        var err = ""
        val branches = heads.keys.toList().sorted()
        for (b in branches) {
            if (!globMatches(tr.spec, b)) continue
            val sha = heads[b] ?: continue
            if (first || old[b] == sha) {
                seen[b] = sha
                continue
            }
            // A disable or delete that came while ls-remote ran stops the trigger before the next run.
            val now = triggers.get(id)
            if (now == null || !now.enabled) return
            try {
                runs.startFromTrigger(repo, b, sha, decodeParams(tr.paramsJson), tr.id, tr.kind)
                seen[b] = sha
            } catch (e: Exception) {
                // Not recorded: the next poll tries this commit again.
                err = "could not start a run for " + b + ": " + (e.message ?: "failed")
                val o = old[b]
                if (o != null) seen[b] = o
            }
        }
        val fails = if (err == "") 0L else tr.failCount + 1L
        val due = if (err == "") clock() + tr.intervalS * 1000L else clock() + backoffMs(tr.intervalS, fails)
        triggers.recordPoll(tr.id, encodeJson(seen), err, fails, due)
    }
}
