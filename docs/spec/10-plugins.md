# 10 · Plugins and the Sentinel as a library

## Goal

Extend the Sentinel at compile time: import the library, install plugins, build your own binary.

## Embedding

```kotlin
import genki.sentinel.*

fun main(args: Array<String>) = sentinel(args) {
    config { home = "/var/lib/genki"; maxConcurrentRuns = 4 }
    install(SlackNotifier(), config = mapOf("urlSecret" to "slack-webhook"))
    install(K8sDeployAction())
    install(GiteaPollTrigger())
}
```

- The stock `genki sentinel serve` is `sentinel(args) { }` with no plugins
- The extension points are declared in `genki.sentinel.plugins` (the `api` and `runs` packages use them and cannot import `genki.sentinel`: Go has no import cycles) and re-exported from `genki.sentinel` as typealiases (`Plugin`, `ActionHandler`, `EventListener`, `TriggerSource`, `ApiRoutes`, `PluginContext`, `KvStore`, `VaultReader`, `Logger`, `SentinelEvent`, `RouteBuilder`, `RunInfo`), so `import genki.sentinel.*` is enough. `TriggerRequest` and `Principal` (route handlers) are imported from `genki.sentinel.plugins` and `genki.sentinel.auth`
- `install(plugin, config = mapOf(...))`: `config` is the plugin's `PluginContext.config` (see Constraints)
- How a separate project consumes `genki.sentinel` is D24 in [00](00-decisions.md): `dependencies: - module:` or `- path:` in its `gokt.yaml`

## Extension points

```mermaid
classDiagram
  class Plugin {
    <<interface>>
    name: String
    init(ctx: PluginContext)
    stop()
  }
  class EventListener {
    <<interface>>
    onEvent(e: SentinelEvent)
  }
  class SentinelEvent {
    topic: String
    type: String
    payloadJson: String
  }
  class TriggerRequest {
    repoId: Long
    ref: String
    sha: String?
    params: Map
  }
  class RouteBuilder {
    get(path, handler)
    post(path, handler)
    put(path, handler)
    delete(path, handler)
  }
  class KvStore {
    <<interface>>
    get(key) String?
    put(key, value)
    delete(key) Boolean
    keys(prefix) List
  }
  class VaultReader {
    <<interface>>
    secret(name) String?
  }
  class ActionHandler {
    <<interface>>
    actionName: String
    handle(run: RunInfo, args: Map) String
  }
  class RunInfo {
    runId: Long
    repoId: Long
    number: Long
    ref: String
    commitSha: String
  }
  class TriggerSource {
    <<interface>>
    kind: String
    start(ctx, emit: fn)
  }
  TriggerSource ..> TriggerRequest
  EventListener ..> SentinelEvent
  ApiRoutes ..> RouteBuilder
  PluginContext --> KvStore
  PluginContext --> VaultReader
  class ApiRoutes {
    <<interface>>
    routes(r: RouteBuilder)
  }
  class PluginContext {
    store: KvStore
    vault: VaultReader
    log: Logger
    config: Map
  }
  Plugin <|-- EventListener
  Plugin <|-- ActionHandler
  ActionHandler ..> RunInfo
  Plugin <|-- TriggerSource
  Plugin <|-- ApiRoutes
  Plugin --> PluginContext
```

| Point | Fires on | Example |
|---|---|---|
| `EventListener` | run/stage/input/agent-build events from the hub (not log lines) | Slack/Matrix notifier, metrics |
| `ActionHandler` | agent `action(name, args)` request | deploy to k8s with Sentinel-held kubeconfig |
| `TriggerSource` | plugin-defined: it calls `emit` | Gitea API poller, file watcher |
| `ApiRoutes` | `/api/plugins/<name>/*` | web UI, badges |

One class may implement several points (`class Deploy : ActionHandler, ApiRoutes`); the runtime dispatches on the type (`if (p is EventListener)`). `init` and `stop` have empty defaults, so a plugin overrides only what it needs.

## Action call from a pipeline

```mermaid
sequenceDiagram
  autonumber
  participant Ag as Agent
  participant Su as Supervisor
  participant Reg as Plugin registry
  participant P as ActionHandler

  Ag->>Su: request(kind=action, name=notify, args)
  Su->>Reg: handler for notify
  alt none
    Reg-->>Su: missing
    Su-->>Ag: response(ok=false, unknown action)
  else found
    Su->>P: handle(runInfo, args) in guard with timeout 60s
    alt throws or times out
      P-->>Su: error
      Su-->>Ag: response(ok=false, error)
    else
      P-->>Su: result
      Su-->>Ag: response(ok=true, result)
    end
  end
```

- Installed handlers are found by `actionName` (a second handler with the same name replaces the first, a warning on stderr); the call runs in its own goroutine under a guard (an exception is `ok=false` with its message, a panic is never the Sentinel's) and a 60 s timeout (`ok=false`, `timed out`). `RunInfo.commitSha` is the commit the checkout resolved (a run queued without a sha has none until then). Stock Sentinel ships no action handler
- In local mode, `action()` resolves to `.genki/actions/<name>` executable if present; otherwise it fails with a hint

## Plugin lifecycle

```mermaid
stateDiagram-v2
  [*] --> Registered: install()
  Registered --> Initialized: init(ctx) ok
  Registered --> Disabled: init throws (logged, Sentinel continues)
  Initialized --> Running: Sentinel serve
  Running --> Disabled: TriggerSource.start throws
  Running --> Stopped: shutdown
  Stopped --> [*]
  Disabled --> [*]
```

- Boot order of `genki sentinel serve`: names checked (a duplicate or invalid name prints the message and exits 1, before the database is opened) -> store and vault -> `init(ctx)` of every plugin in install order, then, for an `ApiRoutes`, `routes(r)` -> action table, event tap and routes are built from the plugins that are not Disabled -> recovery -> triggers -> plugins Running (listeners and trigger sources started) -> serving
- A plugin whose `init` or `routes` throws is **Disabled**: the failure is logged (`genki sentinel: plugin <name>: error: init failed, the plugin is disabled: <message>`), none of its extension points is used (no action, no route, no events, no source) and the Sentinel serves on
- State visibility (P7-01): `GET /api/plugins` (admin, spec 08) lists every installed plugin with its state and, for a Disabled one, the logged reason (`PluginRuntime.statuses()`), so an operator can see without the log that a plugin is off. No TUI screen
- A `TriggerSource` whose `start` throws is Disabled the same way (it gets no further events; its action and routes, already registered, stay). Other plugins are not affected
- Shutdown: the Sentinel context is cancelled (SIGINT/SIGTERM); the runs stop first, then the listeners' goroutines end (the event in flight finishes) and every Running plugin's `stop()` runs, in a goroutine of its own, all within 5 s: a plugin that hangs costs the bound, a line on the log, not the shutdown

## Event delivery

```mermaid
flowchart LR
  W[run writer, agent builder, repo API] --> Hub[Hub.publish]
  Hub --> Clients[WebSocket clients]
  Hub -->|tap, never blocks| Rt[PluginRuntime.tap]
  Rt -->|per listener: offer, drop if full| Ch1[(Chan 256)]
  Rt --> Ch2[(Chan 256)]
  Ch1 --> G1["goroutine: onEvent, catch and log"]
  Ch2 --> G2["goroutine: onEvent, catch and log"]
```

- The hub calls its taps for every `publish` (not for `publishLog`: log batches are not plugin events) in the publisher's goroutine, before the clients. The run writer is one goroutine, so a listener sees the events of the runs in the order they were written (`run.updated` ... `run.finished`)
- The `repo:<id>` copies of run and agent-build events are not delivered (they repeat the `run:<id>` / `agentbuild:<id>` event). A listener gets `run.updated`, `run.finished`, `stage.updated`, `input.requested`, `input.answered`, `agentbuild.updated`, `agentbuild.log`, `repo.updated` with `SentinelEvent.topic` as published and `payloadJson` as in the WebSocket frame (spec 08 event payloads)
- A listener that is slow loses events, never blocks the hub: its `Chan` holds 256 events; when it is full the event is dropped for that listener and a per-listener counter grows. The first drop and then every 100th is logged (`plugin <name>: warning: event listener is too slow, <n> event(s) dropped so far`)
- `onEvent` throwing is caught and logged (`onEvent(<type>) failed: <message>`); the listener keeps receiving

## Trigger sources

- `kind` names the source; a run it starts shows `plugin:<kind>`. `start(ctx, emit)` is called once on a goroutine of its own after the recovery, with the Sentinel context; it may return after launching goroutines of its own or block until `ctx` is done
- `emit(TriggerRequest(repoId, ref = "", sha = null, params = {}))` starts a run through `RunService.startFromPlugin`: the path of poll and cron triggers (numbering, scheduler, `run.updated` events). `ref` "" = the repo's default branch, `sha` null = the checkout resolves the ref. There is **no `trigger` row**: `run.trigger_id` stays null, `run.trigger_kind` (migration 005) is `plugin:<kind>`, and the run DTO has `triggerKind` (spec 08; empty for every other run). `started_by` is empty
- `emit` never throws: an unknown repo, a bad ref or sha is logged (`genki sentinel: plugin:<kind>: ...`) and the run is not started

## API routes

- `routes(r)` registers `r.get/post/put/delete(path) { user, w, req -> ... }`; `path` starts with `/` and may use Go 1.22 wildcards (`{id}`, `{rest...}`). `/` is exactly `/api/plugins/<name>/`; a second registration of the same method and path throws (the plugin is Disabled)
- Mounted at `/api/plugins/<name><path>`. Every request needs a valid bearer token (401 without one, 503 while no user exists, like every route) and the handler receives the authenticated `Principal`; what a user may do beyond that is the plugin's call (it can ask `user.isAdmin`). An exception in a handler is a 500 `internal` (the message is not shown); the server keeps serving. A path no plugin registered is the API's 404
- A route pattern that conflicts with another already mounted is skipped with a log line

## Constraints

- Plugin names are unique and match `^[a-z][a-z0-9_-]{0,31}$` (they are URL segments, the KV namespace, the audit actor and part of an environment variable name)
- KV store namespaced per plugin (`plugin_kv(plugin, key, value)`): the plugin name is bound into the `KvStore` it gets, so no call names another namespace. Keys 1..512 bytes, values up to 1 MiB; `keys(prefix)` is sorted
- Event listeners get events through their own buffered `Chan`, so a slow plugin never blocks the hub (drop + counter)
- Plugins read secrets through `VaultReader.secret(name)`: global secrets only (a repo-scoped or missing one is `null`); every call writes an `audit_event` with actor `plugin:<name>`, action `secret.get`, the secret name, no repo, outcome `granted | denied | error`; the value is never logged by the runtime (a denial logs the name only)
- `PluginContext.config`: `install(plugin, config = ...)` overlaid by the environment variables `GENKI_PLUGIN_<NAME>_<KEY>` (`NAME` and `KEY` upper-cased, every character outside `A-Z0-9` becomes `_`: plugin `slack-notifier`, key `urlSecret` -> `GENKI_PLUGIN_SLACK_NOTIFIER_URLSECRET`). The environment wins; a variable for a key `install` did not give adds that key lower-cased. Plugin `a` and plugin `a_b` share a prefix: avoid such names if both read the environment
- `PluginContext.log` writes to the server log (stderr) with the prefix `genki sentinel: plugin <name>:` and the level (`warning:`, `error:`)
