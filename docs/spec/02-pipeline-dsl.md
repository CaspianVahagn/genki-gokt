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
- Files and log lines (P10-02): `workspace` on the stage has `path(p)`, `readText(p)`, `writeText(p, text)`, `appendText(p, text)`, `exists(p)` and `glob(pattern)` (the matches relative to the workspace, sorted; none is an empty list). Paths are relative to the workspace: an absolute path, or one that leaves it with `..`, is a `PipelineException` (lexical check). `workspace` works in `docker { }` too: a container step's writes are seen. `log(line)` logs on stream `stdout`, `warn(line)` on `stderr` with `WARNING: ` in front; a text of several lines is several log lines. Both mask secrets
- Images from a Dockerfile (P10-03): `dockerBuild(tag, dir, dockerfile = "Dockerfile", buildArgs = mapOf())` on the stage builds the directory `dir` (a path of the workspace; outside it is a `PipelineException`) with the daemon's classic builder (no BuildKit): the directory is streamed to the daemon as the build context, the build's output is logged, and the image is tagged `tag` and kept after the run (the layer cache), with the labels `genki.run` and `genki.stage`. One step: `step.start` with `docker build -t <tag> <dir>`. A failed build fails the stage with the daemon's message; a Dockerfile with `RUN --mount` or a heredoc fails with a message that says BuildKit is needed. The `.dockerignore` of the directory is honoured (`!` re-includes); the Dockerfile and the `.dockerignore` are always sent. File modes and symlinks are kept. `buildArgs` are in the image's history: a secret does not belong there. With `--no-docker` the build is skipped with a log line on stream `host`
- Build context and BuildKit (P10-03): the Dockerfile is the cleaned path (`./Dockerfile` is `Dockerfile`) and is always sent, even from a directory that `.dockerignore` ignores; the other files of such a directory are not sent. The BuildKit hint is decided by the daemon's message (`requires BuildKit`, or a heredoc on a COPY / ADD line that fails as `no source files were specified`), never by the text of the Dockerfile alone.
- Commands without a shell (P10-01): `exec(command..., dir, env)` runs its arguments as they are (no `sh`, no quoting needed); `execOutput(..)` does the same and returns the stdout of the command without its trailing line breaks. Both exist on the stage (host) and in `docker { }` (a container step; `user` there only). A `List<String>` overload takes a command built in Kotlin. `docker { }` also has `workdir(path)` (default `/workspace`) and `user(name)` (`uid:gid` or a name; default the image's user): the defaults of all its steps, `sh` included. `dir` is relative to the block's workdir; the path is cleaned (`..` is resolved). On the host (`--no-docker`, and the stage's own `exec` / `execOutput`) a relative `dir` is relative to the workspace, `/workspace` is the workspace, and the stage's own `exec` may take an absolute host path. Under `--no-docker` a container directory of a `docker { }` block (its `workdir` or a step's `dir`, cleaned) that is not `/workspace` or below it is a `PipelineException` that names the path, and no step of it runs.
- Host paths (P10-01 review): under `--no-docker` a container directory outside the workspace is refused before its step starts; the stage's own `exec` takes a relative `dir` relative to the workspace (`../x` is the sibling of the workspace).
- `env` of a step is added to the block's; the step's value wins. `workdir`, `user` and `env` must come before the first step of the block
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
- `exec` / `execOutput` run the argv as given (no shell). Their step's `cmd` and its `$ ` log line show the command quoted for a shell: an argument of only `[A-Za-z0-9_\-./:=@%+,]` as is, any other argument (and the empty one) in single quotes, with `'` written as `'\''`. A line break in an argument is shown as `\n` / `\r`, so the step is one log line. A value of `env` is never shown; a `secret()` value in an argument is masked in the step's `cmd` as in every log line.
- `execOutput` stdout is not logged (its stderr is). Over 10 MiB of stdout the output is dropped and the step fails at its end with a message that says so.
- A step always ends: `step.end` is sent also when the command does not exist (`127`, the log names the command; in a container the daemon's error is the log line) or the stage is cancelled (`-1`).
- `--no-docker`: a `docker { }` step runs on the host like `sh`, `exec` included; `user` is ignored with a log line on stream `host`.
- Panic inside a stage body → stage `Failed`, message + Kotlin position from `//line` mapping sent as `log(stream=error)`: `<message> (at Pipeline.kt:12)`.
  A failure in a helper of another file (a helper called from the stage body) names the innermost frame of the helper and, when the pipeline's own file (the one that calls `pipeline(..)`) has a frame inside the stage body, the innermost of those: `<message> (at Containers.kt:24, from Pipeline.kt:52)`. The frames of the stage body end at the engine's `runBody`: a `pipeline(..)` call on the same stack is not one of them. No frame in the pipeline's file: the first form alone (stages in another file, a parallel stage that never enters the pipeline's file). The position is the innermost frame of the exception's stack that is not genki library code (a file under `src/main/kotlin/genki/`), shown as its path below `src/main/kotlin/` (`ci/Steps.kt:7` for a file in a subdirectory). A failing step (`sh` exit != 0, a Docker error) points at the `sh` / `docker` call of the pipeline, a `throw` at the throw, a Go runtime panic (index out of range, nil) at the line that panicked. No such frame (a stack of library frames only): the message alone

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
