# 08 · REST API and WebSocket

## Goal

API-first Sentinel: REST for commands and queries, one WebSocket per client for live state and log tails.

## Resources

```mermaid
flowchart LR
  Api["/api"] --> Auth["/auth/token"]
  Api --> Users["/users"]
  Api --> Repos["/repos/:id"]
  Repos --> Runs["/runs/:n"]
  Runs --> Stages["/stages/:name/log?from=line"]
  Runs --> Arts["/artifacts/:path"]
  Runs --> Cancel["POST /cancel"]
  Runs --> Input["POST /input/:reqId"]
  Runs --> Rerun["POST /rerun"]
  Repos --> Agents["/agents, /agents/build, /pinned-agent"]
  Repos --> RTok["/tokens"]
  Repos --> Trig["/triggers"]
  Repos --> Members["/members"]
  Repos --> Bind["/secret-bindings"]
  Repos --> RData["/data/:key"]
  Api --> Secrets["/secrets (write-only values)"]
  Api --> GData["/data/:key"]
  Api --> AllRuns["/runs, /agents (all visible repos)"]
  Api --> Ws["/ws"]
  Api --> Health["/health"]
  Api --> PluginR["/plugins/:name/* (ApiRoutes)"]
```

- `GET /repos`, `GET /repos/:id` (P7-01): a `RepoDto` also carries `role` (the caller's role in the repo: `admin`, `maintainer` or `viewer`) and `latestRun` (`{id, number, status}` of the repo's newest run, null while it has none). The list fills both for the whole page with one query each (the roles of the caller, a window function over `run` for the latest runs), never one request per repo; the TUI draws its Repos table from this one answer
- `GET /runs` and `GET /agents` (P8, the TUI Dashboard): the runs (`RunDto`) and the agents (the `/repos/:id/agents` shape) of every repo the caller may see (admin: all; others: the repos they are a member of), newest first (`?limit=&before=`, cursor on id), one query each, never one request per repo. A member of no repo gets `[]`
- `GET /plugins` (admin, P7-01): `[{name, state, error}]` of the installed plugins in install order; `state` is `Registered`, `Initialized`, `Running`, `Stopped` or `Disabled` (then `error` says why, spec 10). A non-admin gets 403. It sits next to the `/plugins/:name/*` routes of the plugins
- JSON only; errors `{"error":{"code","message"}}`
- List endpoints: `?limit=&before=` cursor on id (newest first; `limit` default 50, max 200)
- `POST /api/auth/token` `{username, password, label}` -> 201 `{token, user, isAdmin}`; `GET /api/me` -> `{user, isAdmin}` (both on the login / TUI Connect path)
- `/users` (GET list, POST create, PATCH `isAdmin`/`disabled`/`password`) and `/repos/:id/members` (GET, PUT `/:userId` `{role}`, DELETE `/:userId`): admin only. `POST /repos` admin only; `GET /repos` lists the repos the caller may see; `GET/PATCH/DELETE /repos/:id` per spec 07 (PATCH/DELETE: admin)
- `POST /repos` and `PATCH /repos/:id` take `gitCredentialSecret` (spec 06): the name of a vault secret, `""` = none; 400 when it is no valid secret name. The secret need not exist yet (a repo-scoped one can only be made after the repo). `RepoDto.gitCredentialSecret` carries the name for admins and is empty for everyone else; the value is never returned
- No user exists yet -> every route except `/health` answers 503 `{"error":{"code":"setup_required",...}}`
- A non-member gets the same 404 for an existing repo as for a missing one
- Agents (spec 05, upload branch): `POST /repos/:id/agents` takes the raw binary (`application/octet-stream`, max 200 MiB) with header `X-Genki-Sha256` (lowercase hex SHA-256 of the body). 201 with the agent (`{id, repoId, source, status, treeSha256, binSha256, graphJson, error, createdAt}`, `treeSha256` is the hash of a built agent (empty for an upload), `error` the failure reason of a Failed build, `graphJson` is the `--describe` output as a string); 200 with the same agent when the repo already has a Ready upload with that digest; 400 header missing, digest mismatch or body unreadable or over the limit; 422 not a linux amd64/arm64 ELF, or `--describe` fails or takes longer than 10 s. `GET /repos/:id/agents` lists the repo's agents (`?limit=&before=`, newest first). `PUT /repos/:id/pinned-agent` `{agentId}` -> 200 with the repo; 404 when the agent is not one of this repo's; 409 when it is not Ready. Upload, list and pin use the repo's maintainer/viewer rules of spec 07 (upload and pin: maintainer, list: viewer and up). `GET /repos/:id/agents/:agentId/log` (viewer) -> `{agentId, status, error, truncated, log}`: the build log of a built agent as one string (the last 1 MiB, `truncated` true when it was cut); 404 when the agent is not one of this repo's, is an upload, or its log is gone (Retired)

- Runs (spec 04, P3-05): `POST /repos/:id/runs` `{ref?, params?}` -> 201 run (Queued; `ref` defaults to the repo's default branch; maintainer). `GET /repos/:id/runs` lists runs (`?limit=&before=`, newest first; viewer). `GET /repos/:id/runs/:n` -> `{run, stages, graph}` (the same shape as the WebSocket `snapshot`; viewer). `GET /repos/:id/runs/:n/stages/:name/log?from=<line>&limit=<n>` -> `{stage, lines}` with the lines whose `n` is greater than `from` (default 0, `limit` default 1000, max 5000; viewer). `POST /repos/:id/runs/:n/cancel` -> 200 run (maintainer; 409 when the run has finished). `POST /repos/:id/runs/:n/rerun` -> 201 new run with the same commit sha and params and `rerunOf` set (maintainer). A `ref` that is empty, starts with `-` or contains whitespace or control characters is a 400. Params are a flat `{name: value}` string map; a param the pipeline does not declare is a 400 `invalid_params` when the graph is known at enqueue, i.e. for an upload source with a pinned agent (also for a rerun); for a build source the run is accepted and the Supervisor ends it Errored after resolve (spec 04, Params validation)

- Triggers (spec 04, P5-02): `GET /repos/:id/triggers` (viewer; `?limit=&before=`, newest first) lists `TriggerDto`s `{id, repoId, kind, spec, intervalS, params, enabled, lastSeen, lastError, nextDueAt}` (`lastSeen` = branch -> sha map of a poll trigger, empty for cron; `nextDueAt` 0 when disabled). `POST /repos/:id/triggers` `{kind, spec, intervalS?, params?, enabled?}` -> 201 (maintainer; `enabled` defaults true). `PATCH /repos/:id/triggers/:tid` `{spec?, intervalS?, params?, enabled?}` -> 200 (maintainer; `kind` cannot change; a changed `spec`, or `enabled` going from false to true, clears `lastSeen`). `DELETE /repos/:id/triggers/:tid` -> 204 (maintainer). 400: `kind` not `poll` / `cron`, a poll `spec` that is not a valid branch glob, `intervalS` below the poll minimum (30 s) or missing for poll, a cron `spec` the parser rejects (its message is the error message), params not a flat string map. A trigger of another repo or a missing one is 404. A started run carries `triggerId` (`RunDto`, null for manual runs) and `triggerKind` (`poll` or `cron` for a run a trigger started, `plugin:<kind>` for a run a plugin `TriggerSource` started, spec 10; empty for manual runs and reruns)
- Repo tokens (spec 07, P9-01; maintainer, a repo token itself gets 403): `POST /repos/:id/tokens` `{label, expiresInDays?}` -> 201 `{id, repoId, label, user, expiresAt, lastUsedAt, createdAt, token}`; `token` appears in this answer only. `label` is 1 to 64 characters without control characters; `expiresInDays` absent = 90, 0 = never, else 1 to 3650, anything else 400. `GET /repos/:id/tokens` (`?limit=&before=`, newest first) lists the active and expired tokens of the repo without `token`, revoked ones are left out. `DELETE /repos/:id/tokens/:tid` -> 204; 404 when it is not an active or expired token of this repo. Times are unix ms, null when never. `GET /me` also carries `repoId` (null for a login token)
- Agent build on demand (spec 05, P9-02; maintainer): `POST /repos/:id/agents/build` `{ref?}` (default: the default branch) checks the ref out with the repo's git credential and starts the build. 202 with the agent (`Building`), 200 when a Ready one of that tree exists. 400 bad ref; 409 `agent_source` when the repo's source is `upload`, `no_agent` when there is no `.genki/` or no builder, `build_failed` when the work copy cannot be prepared; 422 `git_failed` when the checkout fails (the scrubbed git message, never a credential). The log and the end arrive on `agentbuild:<id>` like any build
- Plugin routes (spec 10, P6-01): a plugin's `ApiRoutes` are served under `/api/plugins/<name>/...`; a bearer token is required (401), the handler gets the user, an exception in it is a 500 `internal`. Unknown plugin paths are the 404 of any unknown `/api/` path

- Secrets (spec 06, P4-02): `PUT /secrets/:name` `{value, repoId?}` -> 200 `{id, name, scope, repoId, kekVersion, updatedAt}` (create or replace; admin only; `name` must match `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`, else 400; `value` required, 1 to 65536 bytes; unknown `repoId` 404). `GET /secrets` lists the same metadata (`?limit=&before=`, admin only). `DELETE /secrets/:name[?repoId=]` -> 204 (admin; 404 when missing). No response ever carries a value or a key. Without a vault the write route answers 503
- Bindings (maintainer) work by secret name: `GET /repos/:id/secret-bindings` lists the bound secrets (`id, name, scope, repoId, kekVersion, updatedAt`); `PUT /repos/:id/secret-bindings/:name` -> 200 metadata (idempotent) binds the repo-scoped secret of that name, else the global one; `DELETE /repos/:id/secret-bindings/:name` -> 204 unbinds the bound one of that name (repo scope first), 404 when none. An unknown name, or one that exists only as another repo's scoped secret, is 404. `GET /repos/:id/secrets` (maintainer) lists the bindable secrets, the global ones plus this repo's scoped ones: `[{name, scope, repoId, updatedAt, bound}]`, never a value
- Data: `GET /data/:key` and `GET /repos/:id/data/:key` -> `{key, value, scope, repoId}` (404 missing; the repo route reads only that repo's own entry); `PUT` `{value}` -> 200 the same shape; `DELETE` -> 204. `GET /data` and `GET /repos/:id/data` list the scope (`?limit=&before=`, newest first). Keys may contain `/` (`hosts/prod`, wildcard `{key...}`); an invalid key is 400. A `../` or `//` segment is cleaned by the mux (a 308 redirect the client follows), so only the cleaned key is stored. Global: any authenticated user reads, admin writes; repo: viewer reads, maintainer writes (non-member 404)
- `GET /audit?limit=&before=` (admin) -> `[{id, actor, action, secretId, secretName, repoId, outcome, at}]`, newest first

## Event payloads

```mermaid
classDiagram
  class RunDto { id: Long; repoId: Long; number: Long; status: String; ref: String; commitSha: String; params: Map; error: String; agentBuildId: Long; startedBy: Long; rerunOf: Long; triggerId: Long; queuedAt: Long; startedAt: Long; finishedAt: Long; triggerKind: String }
  class RepoDto { id: Long; name: String; url: String; defaultBranch: String; pipelineDir: String; agentSource: String; pinnedAgentId: Long; allowConcurrent: Boolean; runTimeoutS: Long; keepFailedWorkspace: Boolean; role: String; latestRun: LatestRunDto }
  class LatestRunDto { id: Long; number: Long; status: String }
  class PluginDto { name: String; state: String; error: String }
  RepoDto *-- LatestRunDto
  class TriggerDto { id: Long; repoId: Long; kind: String; spec: String; intervalS: Long; params: Map; enabled: Boolean; lastSeen: Map; lastError: String; nextDueAt: Long }
  class StageDto { name: String; parentPath: String; ord: Long; status: String; lineCount: Long; startedAt: Long; finishedAt: Long }
  class InputDto { id: Long; runId: Long; stage: String; prompt: String; status: String; answeredBy: Long; answeredAt: Long }
  class RunSnapshot { run: RunDto; stages: List~StageDto~; graph: StageNode; inputs: List~InputDto~ }
  class StageNode { name: String; children: List~StageNode~; parallel: Boolean }
  class StageUpdated { runId: Long; stage: StageDto }
  class LogLine { n: Long; ts: Long; s: String; l: String }
  class LogBatch { runId: Long; stage: String; lines: List~LogLine~ }
  RunSnapshot *-- RunDto
  RunSnapshot *-- InputDto
  RunSnapshot *-- StageDto
  RunSnapshot *-- StageNode
  StageUpdated *-- StageDto
  LogBatch *-- LogLine
```

| Frame `type` | Topic | Payload |
|---|---|---|
| `run.updated` | `run:<id>` and `repo:<repoId>` | `RunDto` (every status change, commit sha, agent) |
| `run.finished` | `run:<id>` and `repo:<repoId>` | `RunDto`, once, after the final `run.updated` |
| `stage.updated` | `run:<id>` | `StageUpdated` (rows inserted from the graph, status changes, `lineCount`) |
| `input.requested` | `run:<id>` | `InputDto` (`status` `open`), when a stage asks for approval (the run is `WaitingInput` from then on) |
| `input.answered` | `run:<id>` | `InputDto` with the final `status` (`approved`, `rejected`, `timeout` or `cancelled`) |
| `log.batch` | `run:<id>:log:<stage>` | `LogBatch`, lines in order |
| `agentbuild.updated` | `agentbuild:<id>` and `repo:<repoId>` | `AgentDto` (`{id, repoId, source, status, treeSha256, binSha256, graphJson, error, createdAt}`) at every status change of a build (`Building`, `Verifying`, `Ready`, `Failed`, `Retired`) |
| `agentbuild.log` | `agentbuild:<id>` | `{buildId, lines: [string]}` build output, in order, flushed every 100 ms; the whole log is `GET .../agents/:agentId/log` |
| `snapshot` | `run:<id>` (reply to subscribe) | `RunSnapshot` |

- `RunSnapshot.inputs` are the input requests still `open` (the TUI shows the prompt after a reconnect, also from `GET /repos/:id/runs/:n`). `POST /repos/:id/runs/:n/input/:reqId` `{approve: bool}` (maintainer) answers one: 200 the `InputDto`; 404 unknown request (of another run too); 409 when it was answered, timed out or cancelled already. The stage fails when it is rejected
- `RunSnapshot.graph` is the stage graph of spec 03 (`StageNode`: `name`, `children`, `parallel`), the `graphJson` of the run's agent build; an empty node while the run has no agent yet. The stage rows alone lose where parallel blocks begin and end, so the TUI draws the graph from this field and takes the statuses from `stages`
- Times are unix milliseconds, 0 = not yet. Statuses are the Run states of [04](04-runs-and-triggers.md) (`Queued`, `Preparing`, `Running`, `WaitingInput`, `Succeeded`, `Failed`, `Cancelled`, `Errored`, `TimedOut`) and the stage states of [02](02-pipeline-dsl.md) capitalized (`Pending`, `Running`, `WaitingInput`, `Succeeded`, `Failed`, `Skipped`, `Cancelled`)
- `n` is the 1-based line number within the stage, the `n` of the log file line of [11](11-data-model.md)

## WebSocket session

```mermaid
sequenceDiagram
  autonumber
  participant T as TUI
  participant WS as WS hub
  participant Su as Supervisor

  T->>WS: GET /api/ws (Bearer)
  WS-->>T: hello(user, serverVersion)
  T->>WS: subscribe(topic=repos)
  T->>WS: subscribe(topic=run:42, logs=[build], fromLine=0)
  WS->>WS: authz per topic
  alt denied
    WS-->>T: error(topic, 403)
  else
    WS-->>T: snapshot(run, stages)
    WS-->>T: log.batch(stage, lines 0..n from file)
    loop live
      Su-->>WS: event
      WS-->>T: run.updated / stage.updated / log.batch / input.requested
    end
  end
  T->>WS: unsubscribe(run:42)
  T->>WS: ping
  WS-->>T: pong
```

- Topics: `repos`, `repo:<id>`, `run:<id>`, `run:<id>:log:<stage>`, `agentbuild:<id>`
- Client frame `{type:"subscribe", topic, fromLine?}`. `subscribe run:<id>` is answered with a `snapshot` after the subscription is registered (events are full state, so a duplicate is harmless). `subscribe run:<id>:log:<stage>` with `fromLine` (number of lines the client already has, 0 = all) first sends the file lines with `n > fromLine` as `log.batch` frames of at most 500 lines, then goes live; without `fromLine` it is live only
- Backfill without gap or duplicate: the hub registers the subscription as holding (live batches for that client are kept aside, not sent), the reader backfills from the file and reports the last `n` sent, then the hub sends the held batches trimmed to `n` greater than that and goes live with a cursor at the last line the client has. The log file is written before a batch is published, so a line is in the file, in a batch, or both; a batch that still starts at or before the cursor (published after the backfill read the file) is trimmed too, and the cursor is dropped with the first batch that starts after it
- Log batching: flush every 50ms or 500 lines
- Slow client: per-client buffered `Chan`; overflow → drop client with `close(4008 lagging)`; TUI reconnects with `fromLine`

## Hub fan-out

```mermaid
flowchart LR
  Su1[supervisor run A] --> Hub[(hub Chan)]
  Su2[supervisor run B] --> Hub
  Ab[agent builder] --> Hub
  Hub --> Router{topic subscribers}
  Router --> C1[client 1 Chan]
  Router --> C2[client 2 Chan]
  Router --> PL[plugin EventListeners via a tap, spec 10]
```

## Constraints

- Log endpoints serve masked content only (masking happened at write)
- WS message size max 1 MiB
- `/health` unauthenticated: `{"ok":true,"vault":"unlocked","db":"ok"}` (the Sentinel does not listen before the vault is unlocked)
