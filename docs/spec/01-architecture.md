# 01 · Architecture

## Goal

Three binaries, one protocol: the Sentinel orchestrates, Agents are pipelines, the `genki` CLI/TUI observes and runs locally.

## Components

```mermaid
flowchart LR
  subgraph Host[Sentinel host]
    S[Sentinel]
    DB[(SQLite)]
    FS[(data dir: agents/ logs/ artifacts/ workspaces/)]
    D[Docker Engine]
    subgraph RunN[per run]
      Sock([run.sock])
      A[Agent binary]
    end
    B[Builder container]
  end
  Git[(Git remotes)]
  TUI[genki TUI]

  TUI <-->|HTTP + WebSocket| S
  S --> DB
  S --> FS
  S -->|spawn| A
  S <-->|NDJSON| Sock
  A <-->|NDJSON| Sock
  A -->|stage containers| D
  S -->|gokt build| B
  B --> D
  S -->|clone / ls-remote| Git
```

## Execution modes

```mermaid
flowchart TD
  Who{Who starts the agent?}
  Who -->|"gokt run / ./agent"| Bare[Bare mode]
  Who -->|genki local| Local[Local TUI mode]
  Who -->|Sentinel| Managed[Managed mode]

  Bare --> BareHost[In-process LocalHost: secrets from .genki/secrets.local.env, data from .genki/data/, plain log to stdout]
  Local --> LocalHost[genki CLI hosts run.sock, renders TUI, same LocalHost sources]
  Managed --> SentHost[Sentinel hosts run.sock, vault + DB, WebSocket fan-out]

  BareHost --> Same([Identical pipeline code path])
  LocalHost --> Same
  SentHost --> Same
```

- Agent detects mode: `GENKI_SOCKET` set → socket host; unset → in-process `LocalHost`.
- `gokt debug --break Pipeline.kt:N` works in Bare mode unchanged.

## Deployment modes of the Sentinel

```mermaid
flowchart LR
  Lib[genki.sentinel library] --> Stock[genki binary: stock sentinel, no plugins]
  Lib --> Custom[user main.kt: Sentinel with install plugins]
  Plug[Plugin libraries: gokotlin or Go] --> Custom
  Custom --> Own[own sentinel binary]
```

## Module layout

```mermaid
flowchart TD
  subgraph Lib[gokt library project: repo root, no main]
    protocol[genki.protocol: messages, codec]
    dsl[genki.dsl: pipeline DSL, LocalHost, SocketHost, docker runner]
    host[genki.host: run-socket host side: handshake, events, request dispatch, cancel]
    tui[genki.tui: Bubble Tea DSL + RunView]
    sentinel[genki.sentinel: library API, services, store]
  end
  subgraph App[gokt program project: app/]
    cli[genki.cli: main, subcommands, screens]
  end
  subgraph Pipe[gokt program project per repo: .genki/]
    pmain[Pipeline.kt: fun main = pipeline]
  end
  subgraph Custom[gokt program project: custom sentinel]
    cmain[main.kt: Sentinel install plugins]
  end

  dsl --> protocol
  host --> protocol
  host --> dsl
  sentinel --> protocol
  sentinel --> host
  tui --> protocol
  cli --> tui
  cli --> host
  cli --> sentinel
  cli --> dsl
  App -->|"dependencies: path: .."| Lib
  Pipe -->|"dependencies: path or module"| Lib
  Custom -->|"dependencies: path or module"| Lib
```

| Subcommand | Purpose |
|---|---|
| `genki sentinel serve [--addr host:port]` | run the Sentinel; default address `127.0.0.1:9307` |
| `genki sentinel admin create` / `vault rotate` | host-side admin |
| `genki login [url]` | obtain API token; default url `http://127.0.0.1:9307` |
| `genki agent upload <repo> <file> [--pin]` | upload an agent binary to a repo (maintainer), optionally pin it as the repo's agent |
| `genki agent builds <repo>` / `agent log <repo> <id>` | the agent builds of a repo (id, status, tree hash, error) / the build log of one (viewer) |
| `genki trigger add <repo> poll <glob> [--interval s] [--param k=v]` / `add <repo> cron "<expr>"` | add a poll trigger (default interval 60 s) or a cron trigger (maintainer) |
| `genki trigger list <repo>` / `trigger rm <repo> <id>` | list a repo's triggers / delete one |
| `genki secret set <name> [--repo r] --value-stdin` | store a secret (admin); the value is read from stdin, never from an argument; `--repo` scopes it to a repo |
| `genki secret bind <repo> <name>` / `unbind <repo> <name>` | bind a secret to a repo by name / remove the binding (maintainer) |
| `genki secret list` | secret metadata: name, scope, key version (admin); never a value |
| `genki data set <key> [--repo r] --value-stdin` / `data get <key> [--repo r]` | the data store (spec 06): write a plain-text value from stdin / print it |
| `genki repo add <name> <url> [--branch b] [--agent-source build\|upload] [--credential-stdin \| --credential-secret name]` | add a repo (admin); the git credential is read from stdin and stored as the repo-scoped secret `GIT_CREDENTIAL` (P9) |
| `genki repo list` | the visible repos: name, url, branch, agent source |
| `genki agent build <repo> [--ref r]` | build the repo's agent now and print the build log (maintainer) |
| `genki token create <repo> --label l [--expires-days n]` / `token list <repo>` / `token revoke <repo> <id>` | repo tokens (spec 07); create prints the token once on stdout, everything else on stderr |
| `genki run <repo> [--ref r] [--param k=v]... [--detach]` | start a run, print its log, exit with its result: 0 Succeeded, 1 any other end or failure, 2 usage |
| `genki tui` | connect to Sentinel: repos (add, edit), runs, RunView, secrets, bindings, triggers, agent builds, repo tokens |

| `genki local [dir] [--only s] [--from s] [--param k=v] [--plain]` | build + run `<dir>/.genki/` pipeline locally with TUI |

- **CLI credentials** (P9): `GENKI_TOKEN` in the environment is used before the credentials file, with `GENKI_URL` (default: the default URL, never the file's URL, so a token is not sent to another Sentinel). A token is never an argument. `genki tui` reads the file only
- The agent source of an existing repo is changed in the TUI (`e` on Repos) or with `PATCH /api/repos/<id>`
- gokotlin allows one `fun main` per project, and a dependency must not have one (D23) → library root, program projects depend on it
- `genki.host` is shared: `genki local` uses it with LocalHost sources, the Sentinel (P3) with vault + DB sources

## Local TUI run

```mermaid
sequenceDiagram
  autonumber
  actor U as Developer
  participant C as genki local
  participant G as gokt + go
  participant H as genki.host RunHost
  participant A as Agent binary
  participant T as RunView or plain printer

  U->>C: genki local examples/hello --only build
  C->>C: find dir/.genki/gokt.yaml
  alt no .genki project
    C-->>U: usage error, exit 3
  end
  C->>G: gokt --plain build, go build -o .genki/out/agent ./gen/cmd/<program>
  alt build fails
    G-->>C: diagnostics file.kt:line:col
    C-->>U: print diagnostics, exit 3
  end
  C->>H: listen temp dir/run.sock (0600)
  C->>A: spawn GENKI_SOCKET=run.sock, cwd=dir, args --only/--from/--param
  A->>H: hello(graph)
  H-->>A: welcome(runId local-ts, params, workspace=dir, maskList from secrets.local.env)
  loop until run.end
    A->>H: stage.* / step.* / log / artifact
    H->>T: event
    A->>H: request(secret or data)
    H-->>A: response from LocalHost sources
    opt request(input)
      H->>T: Request(input) as prompt bar
      T->>H: y approve / n reject
      H-->>A: response approved, or ok=false when rejected
    end
  end
  opt key c or Ctrl-C
    T->>H: cancel
    H->>A: cancel
  end
  A->>H: run.end(status)
  H->>H: close socket, reap process
  T-->>U: final status, q quits
  C-->>U: exit code = agent exit code
```

- `--plain`, `NO_COLOR` or non-TTY → plain printer, no TUI (spec 09)
- `input` (P4-04): in the RunView the request blocks and shows the prompt bar, `y` approves and `n` rejects (spec 09); q or cancel while it waits rejects it. Without a terminal nobody can be asked: `GENKI_AUTO_APPROVE=1` approves, otherwise the input is rejected, and either way a line `[input] <prompt> auto-approved (...)` / `rejected: no terminal to ask on` is printed. `GENKI_AUTO_APPROVE=1` also skips the prompt in the RunView
- Agent exits without `run.end` or socket lost → run `Failed`, exit 3

## Sentinel internals

```mermaid
flowchart TD
  Api[api: REST + WS hub] --> Svc
  subgraph Svc[services]
    Auth[auth]
    Repos[repos]
    Vault[vault]
    Data[data store]
    Agents[agent registry + builder]
    Sched[scheduler: queue, cron, poller]
    Runner[run supervisor]
  end
  Svc --> Store[store: SQLite + migrations]
  Runner --> Exec[Executor: LocalProcess]
  Runner --> Hub[event hub]
  Hub --> Api
  Hub --> Plugins[plugin listeners]
```

## Constraints

- Sentinel data dir: single root (`GENKI_HOME`, default `/var/lib/genki`)
- Agent never touches SQLite or vault directly
- Containers started by agents carry labels `genki.run=<runId>`, `genki.stage=<stage>`
- Protocol package versioned; `hello.protocol` mismatch → run rejected
