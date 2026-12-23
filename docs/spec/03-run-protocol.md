# 03 · Run protocol (Agent ↔ Host)

## Goal

One wire protocol for managed and local runs: events flow up, requests get answers, cancel flows down.

## Transport

- Unix domain socket, path in `GENKI_SOCKET`, mode `0600`, one per run
- Host listens, agent connects once
- NDJSON: one JSON object per line, UTF-8, max line 1 MiB (longer log lines split with `cont: true`)
- Every message: `{"v":1,"type":"...","ts":<unixMillis>, ...}`; requests add `id`

## Handshake

```mermaid
sequenceDiagram
  autonumber
  participant H as Host
  participant Ag as Agent

  H->>H: listen run.sock
  H->>Ag: spawn (env GENKI_SOCKET, args)
  Ag->>H: hello(protocol=1, pipeline, agentVersion, graph)
  alt protocol mismatch or graph invalid
    H-->>Ag: reject(reason)
    Ag->>Ag: exit 3
  else ok
    H-->>Ag: welcome(runId, params, workspace, maskList)
  end
  Note over Ag,H: stage events and requests flow
  Ag->>H: run.end(status)
  H->>H: close socket
```

## Message catalogue

```mermaid
classDiagram
  class Message
  <<sealed>> Message
  class Hello { protocol: Int; pipeline: String; agentVersion: String; graph: Graph }
  class Welcome { runId: String; params: Map; workspace: String; maskList: List }
  class Reject { reason: String }
  class StageStart { stage: String }
  class StageEnd { stage: String; status: String; durationMs: Long }
  class StepStart { stage: String; step: Int; cmd: String }
  class StepEnd { stage: String; step: Int; exitCode: Int }
  class Log { stage: String; stream: String; line: String; cont: Boolean }
  class ArtifactMsg { path: String; size: Long; sha256: String }
  class Request { id: Long; kind: String; name: String; args: Map }
  class Response { id: Long; ok: Boolean; value: String; error: String }
  class Cancel { reason: String }
  class RunEnd { status: String }

  Message <|-- Hello
  Message <|-- Welcome
  Message <|-- Reject
  Message <|-- StageStart
  Message <|-- StageEnd
  Message <|-- StepStart
  Message <|-- StepEnd
  Message <|-- Log
  Message <|-- ArtifactMsg
  Message <|-- Request
  Message <|-- Response
  Message <|-- Cancel
  Message <|-- RunEnd
```

| Direction | Types |
|---|---|
| Agent → Host | `hello`, `stage.start`, `stage.end`, `step.start`, `step.end`, `log`, `artifact`, `request`, `run.end` |
| Host → Agent | `welcome`, `reject`, `response`, `cancel` |
| `request.kind` | `secret`, `data`, `input`, `action`, `artifact.upload` |

- `stream` ∈ `stdout`, `stderr`, `host`, `genki`, `error`
- Decoding: envelope `{type}` first, then concrete `@GoTags("json") data class` (showcase: sealed + json; friction → finding)

## Request / response

```mermaid
sequenceDiagram
  autonumber
  participant Ag as Agent
  participant H as Host
  participant P as Policy (bindings, vault, plugins)

  Ag->>H: request(id, kind, name, args)
  H->>P: resolve(run, kind, name, args)
  alt denied
    P-->>H: denied
    H-->>Ag: response(id, ok=false, error="denied")
  else unknown name
    P-->>H: missing
    H-->>Ag: response(id, ok=false, error="not found")
  else ok
    P-->>H: value
    H->>H: add value to run mask list (secret only)
    H-->>Ag: response(id, ok=true, value)
  end
  Note over Ag: DSL throws GenkiRequestError on ok=false → stage Failed
```

- `input`: response arrives only after a user approves/rejects (TUI) or timeout → `ok=false`
- Requests are concurrent; responses matched by `id` (agent side: `Chan` per pending id)

## Cancellation

```mermaid
sequenceDiagram
  autonumber
  participant H as Host
  participant Ag as Agent
  participant D as Docker

  H->>Ag: cancel(reason)
  Ag->>Ag: cancel root context
  Ag->>D: stop containers labelled genki.run
  Ag->>H: stage.end(Cancelled) per running stage
  Ag->>H: run.end(Cancelled)
  alt agent silent > 10s grace
    H->>Ag: SIGTERM
    alt still alive after 5s
      H->>Ag: SIGKILL
    end
    H->>D: remove containers labelled genki.run
  end
```

## Connection loss

```mermaid
flowchart TD
  Lost([socket EOF / error]) --> Side{Which side?}
  Side -->|Agent sees it| AgentAct[cancel context, stop containers, exit 3]
  Side -->|Host sees it| Exited{process exited?}
  Exited -->|yes, run.end received| Done([finalize with reported status])
  Exited -->|yes, no run.end| Err([Run Errored])
  Exited -->|no| Kill[SIGTERM, cleanup containers] --> Err
```

## Constraints

- Protocol version bump on any breaking field change
- Host never forwards secret values to WebSocket clients
- Masking applied on host before persistence and fan-out (agent masks too, defense in depth)
- Line ordering preserved per stage; no global ordering across parallel stages beyond `ts`
