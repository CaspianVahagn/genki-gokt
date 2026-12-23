# 04 · Runs and triggers

## Goal

Manual, polling and cron triggers produce queued runs; the supervisor checks out, resolves an agent, spawns it and finalizes.

## Trigger → queue

```mermaid
flowchart TD
  Manual([Manual: TUI / POST /api/repos/:id/runs]) --> Enq
  Poll([Poller tick per repo]) --> LsRemote[git ls-remote branches matching pattern]
  LsRemote --> NewSha{sha differs from last seen?}
  NewSha -->|no| Idle([skip])
  NewSha -->|yes| Store[update last seen sha] --> Enq
  Cron([Cron tick]) --> Enq
  Enq[create Run: Queued, trigger, ref, params] --> Validate{params valid vs cached graph?}
  Validate -->|no| Reject([Run Errored: invalid params; build source: checked by the Supervisor after resolve])
  Validate -->|yes| Q[(run queue Chan)]
```

- Params validation (P7-01), placed by where the graph of the agent that will run is known. **Upload source**: the graph is the `--describe` graph of the pinned Ready agent, known up front, so the check is at enqueue: a manual `POST /runs` or a rerun answers 400 `invalid_params` (`unknown params: a, b`, sorted, no run created); a run started by a poll or cron trigger or by a plugin is created and ends `Errored` at once (`invalid params: unknown params: a, b`). **Build source**: the agent depends on the commit being run (the newest Ready build is usually of another tree, and a pipeline that adds `param("x")` must be able to build and run with `x`), so nothing is checked at enqueue (manual and trigger runs alike are accepted, a manual `POST` is 201); the Supervisor checks after `resolve` returned the agent of this run's commit and, for a param that agent's graph does not declare, ends the run `Errored` (`invalid params: unknown params: a, b`) before the agent is spawned. No pin, or an agent whose graph predates `params`: every param is accepted and the agent decides, as before. Values are not checked here (`choices` stay the agent's check, exit 3)
- Poll interval per trigger, min 30s (`SentinelConfig.pollMinIntervalS`; tests lower it); `git ls-remote` failure → log on trigger, backoff ×2 up to 30min
- Cron expression parsed with the `robfig/cron/v3` standard 5-field parser (CONFIRMED in P5-02: `parseStandard`, `Schedule.next`); missed ticks while down are not replayed

### Trigger details (P5-02)

```mermaid
flowchart TD
  Loop([one loop in the Sentinel]) --> Due{enabled trigger with next_due_at <= now?}
  Due -->|none| Wait["select: onAfter(until next due), onReceive(changed), onDone(ctx)"]
  Wait --> Due
  Due -->|cron| Fire[enqueue run on the default branch, trigger_id, params] --> NextC["next_due_at = schedule.next(now)"]
  Due -->|poll, not in flight| Guard["go { git ls-remote --heads url, 60 s timeout }"]
  Guard --> Ok{ls-remote ok?}
  Ok -->|no| Fail["last_error = message, fail_count + 1, next_due_at = now + min(interval * 2^fail_count, max(interval, 30 min))"]
  Ok -->|yes| Match[branches matching the glob]
  Match --> First{last_seen_sha is empty?}
  First -->|yes| Rec[record the map, no run]
  First -->|no| Diff[for each branch whose sha is new or differs: enqueue run ref=branch, sha pinned]
  Diff --> Rec
  Rec --> Clear[last_error = empty, fail_count = 0, next_due_at = now + interval]
```

- The minimum is `SentinelConfig.pollMinIntervalS`; the environment variable `GENKI_POLL_MIN_INTERVAL_S` (a positive number) overrides it for demos
- `kind` is `poll` or `cron` (`plugin:x` is refused by the REST API: a plugin `TriggerSource` (spec 10) has no trigger row; the runs it starts carry `trigger_kind = plugin:<kind>` and a null `trigger_id`)
- Poll `spec` is a branch glob matched with Go's `path.Match`: `main`, `release/*`. `*` and `?` do not cross `/` (`release/*` matches `release/1.0` but not `release/1/x`); `[` classes work. An empty or malformed glob is invalid. `intervalS` is required and >= the configured minimum (30)
- Cron `spec` is a standard 5-field expression (minute hour dom month dow) or a `@hourly`-style descriptor; the parser's message is the 400 message. Cron ticks run on the Sentinel host's local time zone. `intervalS` is not used
- `last_seen_sha` of a poll trigger is a JSON object branch -> sha of every matching branch at the last successful poll (one column serves several branches). Empty = never polled: the first poll after creation (or after the spec changes or the trigger is switched on again) records the map and starts no run, so adding a trigger does not start a run per branch. Later a branch that is new or has a new sha starts one run; a branch that vanished leaves the map. The run's `ref` is the branch and its `commit_sha` the ls-remote sha (pinned: the supervisor checks out exactly that commit, as for a rerun), `trigger_id` the trigger, `started_by` empty, `params` the trigger's params
- A cron tick starts a run with `ref` = the repo's default branch, no pinned sha (checkout resolves it), the trigger's params
- A run is started through `RunService`, the path of manual runs: same numbering, scheduler and `run.updated` events
- Failure log: the trigger's `last_error` (the scrubbed message of the failed ls-remote or of the failed enqueue; empty when the last poll succeeded) and `fail_count` (the backoff exponent). A success resets both. The REST DTO shows `lastError`
- `next_due_at` (unix ms): poll = now when created or enabled (first poll at once), then now + interval; cron = `schedule.next(now)`, recomputed from the clock at creation, when enabled, after a tick and **at Sentinel boot** (so ticks missed while down are not replayed). Disabled triggers are never due. A PATCH or DELETE wakes the loop (`changed`), so disabling or deleting takes effect without a restart: a poll already in flight finishes but its result is dropped when the trigger is disabled or gone
- One poll per trigger at a time (an in-flight set); each poll runs in its own guarded goroutine with a 60 s timeout, so a hung `git ls-remote` blocks neither other triggers nor cron
- A trigger run carries `trigger_kind` `poll` or `cron` (P7-01; plugin runs `plugin:<kind>`), so the Runs table can name who started it
- Private repos: `ls-remote` and the checkout use the repo's `git_credential_secret` (spec 06, Git credential of a repo); a missing or unusable credential is a failed poll (`last_error`, backoff), or a run `Errored` with `checkout: ...`

## Scheduler

```mermaid
flowchart TD
  Q[(queue)] --> Slot{free slot? max_concurrent_runs}
  Slot -->|no| Wait[wait on slot Chan]
  Wait --> Slot
  Slot -->|yes| RepoLock{repo allows concurrent?}
  RepoLock -->|no, repo busy| Requeue[park until repo run ends]
  Requeue --> Slot
  RepoLock -->|yes| Sup[spawn supervisor goroutine]
```

- `select { onReceive(queue), onReceive(slotFreed), onDone(ctx) }` (showcase)

## Supervisor sequence

```mermaid
sequenceDiagram
  autonumber
  participant Sc as Scheduler
  participant Su as Supervisor
  participant G as Git
  participant Ar as Agent registry
  participant Ag as Agent process
  participant Hub as Event hub
  participant DB as SQLite

  Sc->>Su: start(run)
  Su->>DB: run Preparing
  Su->>Hub: run.updated
  Su->>G: clone --depth 1 ref into workspaces/run (git credential of the repo, see 06)
  alt clone fails
    Su->>DB: run Errored(checkout)
  else ok
    Su->>Ar: resolve(repo, commit)
    alt agent build needed
      Ar->>Ar: build in builder container (see 05)
    end
    alt no agent available
      Ar-->>Su: error
      Su->>DB: run Errored(agent)
    else agent path
      Ar-->>Su: path, agentId
      Su->>Su: listen run.sock
      Su->>Ag: spawn --run --param ... (cwd workspace)
      Ag->>Su: hello(graph)
      Su->>DB: insert stage_runs from graph
      Su-->>Ag: welcome
      Su->>DB: run Running
      loop events
        Ag->>Su: stage/step/log/request
        Su->>Su: mask, append log file
        Su->>DB: stage status changes
        Su->>Hub: publish
      end
      Ag->>Su: run.end(status)
      Su->>DB: run final status, duration
    end
  end
  Su->>Su: cleanup workspace (keep on failure if repo.keep_failed_workspace)
  Su->>Hub: run.finished
  Su->>Sc: slot freed
```

## Run states

```mermaid
stateDiagram-v2
  [*] --> Queued
  Queued --> Cancelled: cancel
  Queued --> Errored: invalid params
  Queued --> Preparing: slot acquired
  Preparing --> Errored: checkout / agent failure
  Preparing --> Cancelled: cancel
  Preparing --> Running: welcome sent
  Running --> WaitingInput: input request open
  WaitingInput --> Running: input answered
  Running --> Succeeded: run.end ok
  Running --> Failed: run.end failed
  Running --> Cancelled: cancel acknowledged
  WaitingInput --> Cancelled: cancel acknowledged
  Running --> Errored: protocol error / connection loss
  Running --> TimedOut: repo.run_timeout exceeded
  Succeeded --> [*]
  Failed --> [*]
  Cancelled --> [*]
  Errored --> [*]
  TimedOut --> [*]
```

- Input (spec 03): a stage `input(prompt)` opens an `input_request` (`open`) and moves the run to `WaitingInput` (`input.requested`); with several open at once (parallel stages) the run stays `WaitingInput` until the last one is answered. `POST .../input/:reqId` (maintainer) sets `approved` or `rejected` (`answered_by`, `answered_at`; `input.answered`); the request answers the agent `approved`, or `ok=false` (`rejected`). No answer within `inputTimeoutS` (default 24 h) -> `timeout`, `ok=false`. A cancel or timeout of the run while waiting -> the request ends `cancelled` and the run is `Cancelled` through the usual sequence. An answer and a timeout of the same request have exactly one winner (conditional update)
- `TimedOut` sends `cancel(reason=timeout)`, follows cancel sequence in [03](03-run-protocol.md)
- Status transitions are conditional (`UPDATE ... WHERE status IN (from)`), so a cancel and a slot acquisition of the same Queued run have exactly one winner. Cancel of a Queued run is the REST handler's, of an active run the supervisor's: the active run registers before it leaves Queued
- The final status of a run: timeout flagged -> `TimedOut`; agent `run.end` -> `Succeeded` / `Failed` / `Cancelled`; no `run.end` -> `Cancelled` when a cancel was requested, else `Errored` (with the exit code and the agent's output when it died before the handshake); handshake rejected -> `Errored`
- When the run ends, stages still `Pending` or `Running` become `Cancelled` (run Cancelled or TimedOut), else `Failed` (was running) or `Skipped` (was pending). A stage a `stage.start` names that the graph did not (post blocks) gets its row on the fly
- An agent that exits without ever connecting: the host (supervisor and `genki local`, shared `AgentProcess.watchNeverConnected`) stops waiting for it 2s after the process ended; locally the run is lost, exit 3
- Cancel grace (spec 03): 10s without the agent finishing the run -> SIGTERM, 5s later SIGKILL; containers labelled `genki.run=<run id>` are removed when the run ends
- Concurrency: at most `max_concurrent_runs` supervisors at once; a repo without `allow_concurrent` runs one at a time (its other queued runs wait, other repos' runs may overtake). Shutdown on SIGINT/SIGTERM cancels the running runs and waits for the supervisors

## Sentinel restart recovery

```mermaid
flowchart TD
  Boot([Sentinel boot]) --> Scan[find runs in Preparing / Running / WaitingInput]
  Scan --> Each{for each}
  Each --> Kill[remove containers labelled genki.run=id]
  Kill --> Mark[mark Errored: sentinel restart]
  Boot --> Requeue[Queued runs stay queued, reloaded into queue in queued_at order]
```

- Recovery also removes `workspaces/<id>` of the recovered runs, and runs before the scheduler takes any run

## Constraints

- Run number per repo monotonic (`repo.next_run_number`), shown as `#42`
- Re-run = new run with same ref sha + params (`rerun_of` set)
- Replay locally (P7-01): the RunView of a finished Sentinel run shows (`r` toggles it) a copyable `genki local <dir> --param k=v ...` line (values with spaces or shell characters in single quotes, one `--param` per param, sorted; a long command continues after ` \`) and under it `at <ref>@<sha7> (check it out in <dir> first)`. **Decision: `genki local --ref <sha>` is not implemented.** `genki local` runs the working tree of `<dir>` (that is its point: try the pipeline before pushing); a `--ref` would need a `git worktree add` into a temp dir, a second build of `.genki` there and its cleanup, for a flow the user does with one `git checkout`. The line says which commit to have checked out instead
