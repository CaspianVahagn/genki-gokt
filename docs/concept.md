# Genki: concept

> Genki (元気): lively, healthy. A CI/CD tool that stays light, starts fast, and lets you run any pipeline on your own machine exactly as the server runs it.

This document is the prose companion to the diagram spec in [`docs/spec/`](spec/). It explains the *why* and the overall shape. The spec files hold the precise flows, protocols, data model and state machines, and each section below links to them.

## 1. Why Genki exists

Jenkins proved that a self-hosted automation server with code-defined pipelines is useful. It also showed the cost: a JVM server, a plugin ecosystem with fragile version coupling, Groovy pipelines that only really run inside the controller, and a "commit, push, wait, read the log, repeat" debugging loop.

Genki keeps the good idea (pipelines as code, run by a server you own) and removes the friction:

- **Pipelines are real programs.** A pipeline is a small gokotlin project in the repository's `.genki/` directory. Compiling it gives a native binary, the *Agent*. The Agent is the pipeline: there is no interpreter or hidden controller-side semantics.
- **Local reproduction is the default.** The same Agent binary runs on a laptop (`gokt run`, `genki local`) and under the server. You can set breakpoints with `gokt debug --break Pipeline.kt:42`. A failed run in the TUI shows the exact command to replay it locally.
- **Light to operate.** It is one binary and one SQLite file, with Docker as the only runtime dependency.
- **Extensible without a plugin marketplace.** The server is also a library. You extend it by writing a few lines of Kotlin and building your own binary.

Genki is written in [gokotlin](https://caspianvahagn.github.io/gokotlin/), a Kotlin dialect that compiles to readable Go: the server, the TUI and the DSL.

## 2. The three pieces

**Sentinel**: the long-running server. It holds the *vault* (encrypted secrets and plain configuration data), knows the repositories and users, schedules runs, builds or accepts Agent binaries, starts Agents with their arguments, answers their requests, stores logs, and streams everything live to clients. It is API-first: REST for commands and a WebSocket for live updates.

**Agent**: a standalone binary compiled from a repository's pipeline code. It runs stages in Docker containers, can run shell commands, and asks its host for secrets, data, approvals or plugin actions while it runs. It knows nothing about SQLite, users or the vault. It only talks to the *host* that started it.

**genki CLI and TUI**: the terminal client. It connects to a Sentinel and renders pipelines as live graphs with navigable logs. It can also act as the host itself, running a local pipeline with the same UI and no server.

All three are packages of one gokotlin project, shipped as a single `genki` binary with subcommands (`genki sentinel serve`, `genki tui`, `genki local`). The reason is a gokotlin constraint: one `fun main` per project. Architecture: [01-architecture](spec/01-architecture.md).

## 3. Pipelines as code: the DSL

A pipeline reads like a declarative description, yet it is plain Kotlin:

```kotlin
fun main() = pipeline("api-service") {
    stage("test") { docker("golang:1.26") { sh("go test ./...") } }
    parallel {
        stage("lint")  { docker("golangci/golangci-lint:v2") { sh("golangci-lint run") } }
        stage("build") { docker("golang:1.26") { sh("go build ./..."); archive("out/app") } }
    }
    stage("deploy") {
        input("Deploy to prod?")
        val key = secret("deploy-key")
        docker("alpine:3") { env("SSH_KEY", key); sh("./deploy.sh") }
    }
}
```

The Agent works in two phases. First it evaluates the `pipeline { }` block into a stage tree, without side effects. That tree can be printed with `--describe`, so the Sentinel and the TUI can show a pipeline's shape before it ever runs. Then it executes the tree: sequential stages in order, `parallel` branches concurrently, each `docker { }` block in its own container with the workspace mounted. Flags such as `--only build` or `--from deploy` give partial runs for reproduction.

Details: [02-pipeline-dsl](spec/02-pipeline-dsl.md).

## 4. One protocol, three ways to run

The Agent never needs to know who started it. When `GENKI_SOCKET` is set, it connects to that Unix socket and speaks a small newline-delimited JSON protocol: it reports stage, step and log events, sends requests (secret, data, input, action), and receives answers and cancellations. When the variable is unset, an in-process *LocalHost* answers the same requests from `.genki/secrets.local.env` and `.genki/data/`.

That gives three modes with identical pipeline behaviour:

| Mode | Started by | Host | Output |
|---|---|---|---|
| Bare | `gokt run` / `./agent` | in-process LocalHost | plain log lines; debugger-friendly |
| Local TUI | `genki local` | genki CLI | full TUI, no server |
| Managed | Sentinel | Sentinel | TUI via WebSocket, persisted logs, vault |

Protocol, handshake, cancellation and failure handling: [03-run-protocol](spec/03-run-protocol.md).

## 5. How a run happens on the Sentinel

Runs start manually from the TUI or API, from a *poll* trigger that sees a new commit on a matching branch, or from a *cron* trigger. There are no inbound webhooks, so a Sentinel works behind NAT without extra setup. A run is queued. When a slot is free, a supervisor checks out the commit, resolves an Agent binary, opens a per-run socket and spawns the Agent. It then persists and fans out every event until the Agent reports the end of the run. Restarts, timeouts and cancellations are all explicit states.

Details: [04-runs-and-triggers](spec/04-runs-and-triggers.md).

## 6. Where Agents come from

The Sentinel keeps an `agents/` directory per repository. An Agent can come from two places:

- **Built from the repository.** The Sentinel hashes the `.genki/` tree at the run's commit. If no binary exists for that hash yet, it compiles one inside a *builder container* that carries Go, a JDK and `gokt`, so the host itself needs only Docker. Identical pipeline code is never rebuilt.
- **Uploaded.** A maintainer uploads a prebuilt binary and optionally pins it. This suits teams that build pipelines in their own CI or want strict control.

Either way, the binary must answer `--describe` before it is accepted. Details: [05-agent-builds](spec/05-agent-builds.md).

## 7. Secrets, data and access

Secrets are encrypted with envelope encryption. Each secret has its own data key, and the data key is wrapped by a master key that is never stored in the database, which makes key rotation cheap. An Agent receives a secret only by asking for it, only if the repository is bound to that secret, and every access is audited. Secret values are masked in logs, including their base64 and URL-encoded forms, before logs are written or streamed. The vault also holds plain *data* entries (hosts, versions, feature flags) that pipelines read with `data("key")`.

Users are local accounts with API tokens. A global admin flag and per-repository roles (maintainer, viewer) cover the permission model. Details: [06-vault](spec/06-vault.md), [07-users-auth](spec/07-users-auth.md), REST and WebSocket surface in [08-api-realtime](spec/08-api-realtime.md), storage in [11-data-model](spec/11-data-model.md).

## 8. The TUI

The terminal UI is the product's face. The run view draws the pipeline as a graph of stage cards: sequential stages left to right, parallel branches stacked, with status icons, spinners and durations. Below the graph sits the log pane of the focused stage. It follows output live, keeps position when you scroll, searches, jumps to the next error, filters streams, and pages older lines from the server on demand, so a million-line build stays responsive.

Screens are built with **`genki.tui`**, a small Kotlin DSL over Bubble Tea, Bubbles and Lip Gloss. It follows the approach of gokotlin's huh guide and its Bubble Tea showcase: one class implements `tea.Model`, and screens are written as `tuiApp(state) { onKey { }; onMessage { }; render { } }` over immutable data-class state. Details: [09-tui](spec/09-tui.md).

## 9. Extending Genki

The Sentinel is a library. The stock binary is the library with no plugins. A custom Sentinel is a small gokotlin program:

```kotlin
fun main(args: Array<String>) = sentinel(args) {
    install(SlackNotifier(webhookSecret = "slack-webhook"))
    install(K8sDeployAction())
}
```

Plugins listen to events, answer `action(...)` calls from pipelines (so a pipeline can trigger a deployment that uses credentials it never sees), add trigger sources, or mount extra HTTP routes. They are compiled in, so there are no version-skew or ABI problems. Details: [10-plugins](spec/10-plugins.md).

## 10. Scope and non-goals

- Single host. The Sentinel and Docker run on the same machine. An `Executor` seam leaves room for remote workers later.
- No web UI. The API-first design allows one later, for example as a plugin.
- No inbound webhooks and no OIDC.
- No Kubernetes-native execution. Deploying *to* Kubernetes from a pipeline is fine.

All decisions and rejected alternatives: [00-decisions](spec/00-decisions.md).

## Spec index

| File | Topic |
|---|---|
| [00-decisions](spec/00-decisions.md) | Stack, decisions, rejected alternatives |
| [01-architecture](spec/01-architecture.md) | Components, execution modes, module layout |
| [02-pipeline-dsl](spec/02-pipeline-dsl.md) | DSL, Agent CLI contract, stage execution and states |
| [03-run-protocol](spec/03-run-protocol.md) | Socket protocol, requests, cancellation |
| [04-runs-and-triggers](spec/04-runs-and-triggers.md) | Triggers, scheduler, supervisor, run states |
| [05-agent-builds](spec/05-agent-builds.md) | Builder container, uploads, agents directory |
| [06-vault](spec/06-vault.md) | Encryption, secret requests, rotation, data store |
| [07-users-auth](spec/07-users-auth.md) | Login, tokens, roles |
| [08-api-realtime](spec/08-api-realtime.md) | REST resources, WebSocket topics |
| [09-tui](spec/09-tui.md) | TUI DSL, screens, graph, logs |
| [10-plugins](spec/10-plugins.md) | Library embedding, extension points |
| [11-data-model](spec/11-data-model.md) | SQLite ER, files on disk |
