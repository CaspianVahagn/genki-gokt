# 02 · Pipeline DSL and Agent binary

## Goal

A pipeline is a gokotlin program in `.genki/`; compiling it yields the Agent. Same binary runs on a laptop and under the Sentinel.

## DSL surface (target shape)

```kotlin
package main

import genki.dsl.*

fun main() = pipeline("api-service") {
    param("env", default = "staging", choices = listOf("staging", "prod"))

    stage("test") {
        docker("golang:1.26") { sh("go test ./...") }
    }
    parallel {
        stage("lint")  { docker("golangci/golangci-lint:v2") { sh("golangci-lint run") } }
        stage("build") {
            docker("golang:1.26") {
                sh("go build -o out/app ./cmd/app")
                archive("out/app")
            }
        }
    }
    stage("deploy") {
        onlyIf { param("env") == "prod" }
        input("Deploy to prod?")              // waits for approval
        val key = secret("deploy-key")        // on-demand, masked
        val host = data("hosts/prod")
        docker("alpine:3") {
            env("SSH_KEY", key)
            sh("deploy.sh $host")
        }
    }
    post { failure { action("notify", mapOf("channel" to "#ci")) } }
}
```

- Receiver lambdas, named/default args, `listOf`/`mapOf`, string templates: each is a gokotlin showcase point; deviations → findings.
- `sequence { }` (P8): stages that run one after the other, as one node. Inside `parallel { }` it makes a branch of several stages; each direct child of `parallel` is one branch:

```kotlin
parallel {
    sequence { stage("unit") { }; stage("integration") { }; stage("e2e") { } }   // a branch of three stages
    stage("docs") { }                                                           // a branch of one stage
}
```

```mermaid
flowchart LR
  test --> P{parallel}
  P --> unit --> integration --> e2e --> J{join}
  P --> docs --> J
  J --> deploy
```

- A failing stage of a branch ends its own sequence (the stages after it are Skipped, as in the top-level sequence) and cancels the sibling branches (the parallel rule). Stage names stay unique across the whole pipeline; `--describe` prints the node as `{name: "sequence", children, parallel: false}`

## Two phases inside the binary

```mermaid
flowchart TD
  Start([agent start]) --> Args[parse CLI args]
  Args --> Build[Phase 1: evaluate pipeline block → Stage tree]
  Build --> Mode{flag}
  Mode -->|--describe| Describe[print graph JSON, exit 0]
  Mode -->|--run default| Host{GENKI_SOCKET set?}
  Host -->|yes| Sock[SocketHost: connect, hello, await welcome]
  Host -->|no| LocalH[LocalHost: read .genki/secrets.local.env, .genki/data/]
  Sock --> Exec[Phase 2: walk tree, execute stage bodies]
  LocalH --> Exec
  Exec --> Filter{--only / --from given?}
  Filter -->|yes| Mark[mark other stages Skipped]
  Filter -->|no| Walk
  Mark --> Walk[run stages: sequential, parallel via group]
  Walk --> Post[post blocks: always, success, failure]
  Post --> Exit([exit code: 0 ok, 1 failed, 2 cancelled, 3 protocol error])
```

## Agent CLI contract

| Flag | Effect |
|---|---|
| `--describe` | Stage graph as JSON on stdout (the root `StageNode` plus `params`: the names of the declared params, `[]` when none; P7-01); no side effects |
| `--param k=v` (repeatable) | Overrides param defaults; validated against `choices` |
| `--only <stage>` / `--from <stage>` | Partial run for reproduction |
| `--workspace <dir>` | Default: cwd |
| `--no-docker` | `docker {}` bodies run `sh` on host (debug aid) |
| env `GENKI_SOCKET` | Path of run socket → managed / local-TUI mode |

## Stage execution

```mermaid
sequenceDiagram
  autonumber
  participant Ag as Agent
  participant H as Host (Socket or Local)
  participant D as Docker Engine

  Ag->>H: stage.start(name)
  Ag->>D: pull image if missing
  D-->>Ag: ok / error
  Ag->>D: create container (labels, mount workspace at /workspace, env)
  loop each sh step
    Ag->>H: step.start(cmd)
    Ag->>D: exec sh -c cmd, attach stdout/stderr
    D-->>Ag: output chunks
    Ag->>H: log(stage, stream, line) per line, masked
    D-->>Ag: exit code
    alt exit != 0
      Ag->>H: step.end(failed, code)
    else
      Ag->>H: step.end(ok)
    end
  end
  Ag->>D: remove container
  Ag->>H: stage.end(status, durationMs)
```

- One container per `docker {}` block; steps are `exec`s in it (shared filesystem state between steps). The container has an init process (`docker run --init`), so a process that a step leaves behind is reaped when it ends.
- `sh` outside `docker {}` runs on the host process (explicit, logged as `host`).
- Panic inside a stage body → stage `Failed`, message + Kotlin position from `//line` mapping sent as `log(stream=error)`: `<message> (at Pipeline.kt:12)`. The position is the innermost frame of the exception's stack that is not genki library code (a file under `src/main/kotlin/genki/`), shown as its path below `src/main/kotlin/` (`ci/Steps.kt:7` for a file in a subdirectory). A failing step (`sh` exit != 0, a Docker error) points at the `sh` / `docker` call of the pipeline, a `throw` at the throw, a Go runtime panic (index out of range, nil) at the line that panicked. No such frame (a stack of library frames only): the message alone

## Stage tree model

```mermaid
classDiagram
  class Pipeline {
    name: String
    params: List~Param~
    root: Node
    post: PostBlocks
  }
  class Node
  <<interface>> Node
  class StageNode {
    name: String
    condition: fn
    body: fn
  }
  class ParallelNode {
    children: List~Node~
  }
  class SequenceNode {
    children: List~Node~
  }
  class Param {
    name: String
    default: String
    choices: List~String~
  }
  Node <|.. StageNode
  Node <|.. ParallelNode
  Node <|.. SequenceNode
  Pipeline --> Node
  Pipeline --> Param
```

- `Node` is a sealed interface → exhaustive `when` without `else` (showcase).

## Stage states

```mermaid
stateDiagram-v2
  [*] --> Pending
  Pending --> Skipped: condition false / filtered out
  Pending --> Running: scheduled
  Running --> WaitingInput: input() called
  WaitingInput --> Running: approved
  WaitingInput --> Failed: rejected
  Running --> Succeeded: body returned
  Running --> Failed: step exit != 0 / panic
  Running --> Cancelled: cancel received
  WaitingInput --> Cancelled: cancel received
  Pending --> Cancelled: cancel received
  Succeeded --> [*]
  Failed --> [*]
  Skipped --> [*]
  Cancelled --> [*]
```

## Constraints

- Stage names unique within pipeline (checked in Phase 1, error before any side effect)
- Parallel branch failure cancels siblings (`group(ctx)` semantics); configurable `failFast = false` (not yet implemented)
- Post blocks are reported as stages `post.always` / `post.success` / `post.failure` and run on a fresh context, so `always` runs after cancel
- Skipped and cancelled stages still emit `stage.start` + `stage.end`, so every stage has the same event shape
- `secret()` values never printed by DSL; LocalHost masks too
- `--describe` output must be stable (sorted keys) for caching in Sentinel
