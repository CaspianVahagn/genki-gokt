# 05 · Agent builds and the agents directory

## Goal

Every run gets an Agent binary: built from the repo's `.genki/` in a builder container, or uploaded.

## Agents directory

```
$GENKI_HOME/agents/
  <repoId>/
    build-<treeSha256>/agent      built from repo
    build-<treeSha256>/build.log
    build-<treeSha256>/work/      transient: repo/ and genki/ copies the container builds in, out/agent; removed when the build ends
    upload-<binSha256>/agent      uploaded artifact
```

## Resolve agent for a run

```mermaid
flowchart TD
  In([resolve repo, commit]) --> Src{repo.agent_source}
  Src -->|upload| Pinned{repo.pinned_agent_id set and Ready?}
  Pinned -->|yes| Use([use pinned upload])
  Pinned -->|no| None([error: no agent])
  Src -->|build| Tree[hash .genki/ tree at commit]
  Tree --> Has{agent_build with tree_hash Ready?}
  Has -->|yes| Use2([reuse binary])
  Has -->|Building| WaitB[wait on build completion] --> Has
  Has -->|Failed same hash| Fail([error: agent build failed + build id, no rebuild])
  Has -->|none| Build[start build] --> Has
```

## Build on demand (P9)

```mermaid
sequenceDiagram
  autonumber
  actor U as Maintainer
  participant API
  participant G as git
  participant R as AgentRegistry
  U->>API: POST /repos/:id/agents/build (ref?)
  API->>G: checkout into workspaces/build-<random>, credential from the vault (spec 06)
  alt checkout fails
    API-->>U: 422 git_failed (scrubbed)
  else ok
    API->>R: request build of the tree hash
    alt Ready
      R-->>API: the existing agent
      API-->>U: 200 agent
    else Building
      R-->>API: the running build
      API-->>U: 202 agent
    else none, Failed or Retired
      R->>R: new build row (a Failed one is retried)
      R-->>API: the new build
      API-->>U: 202 agent
    end
  end
  API->>API: remove the temporary checkout
```

It proves a new repo end to end (URL, credential, `.genki/`) before its first run. The one-build-per-tree rule holds. Only this call retries a Failed build of the same tree; a run still reports it.

## Build in builder container

```mermaid
sequenceDiagram
  autonumber
  participant Ar as Agent registry
  participant FS as agents/repo/build-hash
  participant D as Docker
  participant BC as Builder container
  participant Hub as Event hub
  participant DB as SQLite

  Ar->>DB: agent_build Building (tree hash)
  Ar->>Hub: agentbuild.updated
  Ar->>FS: copy checkout to work/repo (no .git), library to work/genki
  Ar->>D: run genki-builder image as host uid:gid, bind work/repo, work/genki, work/out, volumes genki-gomod, genki-gokt-cache
  D->>BC: start
  BC->>BC: gokt --yes --plain doctor
  BC->>BC: gokt --yes --plain build
  BC->>BC: GOWORK=off go build -o /out/agent ./gen/cmd/program
  BC-->>Ar: logs (build.log + agentbuild.log)
  alt exit != 0 or timeout
    Ar->>DB: agent_build Failed(first diagnostic line)
  else ok
    Ar->>DB: agent_build Verifying
    Ar->>Ar: run work/out/agent --describe
    alt describe fails
      Ar->>DB: agent_build Failed(describe)
    else
      Ar->>FS: move to build-hash/agent, remove work/
      Ar->>DB: agent_build Ready(binSha, graph json)
    end
  end
  Ar->>Hub: agentbuild.updated
  Ar->>Ar: retention gc
```

- Builder image `genki-builder:<gokt version>` (`builder/Dockerfile`, `builder/build-image.sh`): Go 1.27 (golang image), `gokt`. The JDK 25 and the gokt jars (about 1 GB) are downloaded into the cache volume by the first `gokt doctor`; the image itself stays small
- **Library as a checkout:** a pipeline normally names the library as `module:`. It may use `dependencies: - path: ../../genki` instead (the repo checkout is `/work/repo`, so `/work/repo/.genki/../../genki` is `/work/genki`). The Sentinel config `builderLibraryDir` (env `GENKI_LIBRARY_DIR`) is the genki library checkout; a copy of it (without `gen/`, `build/`, `.gradle/`, `.kotlin/`, `.git`, `app/`, `docs/`, `tickets/`, `examples/`, `go.work*`) is bound at `/work/genki`. When the repo is the genki repo itself, `examples/hello/.genki` (`../../..`) resolves to `/work/repo`. A `module:` dependency needs no library. Without `builderLibraryDir` nothing is mounted at `/work/genki`
- gokt writes `gen/`, `go.mod` and `go.sum` into the project and the library: it builds in the copies, never in the run workspace or the host library checkout
- The container runs as the Sentinel's uid:gid so that no file below `$GENKI_HOME` is root-owned. `HOME=/cache/home` is on `genki-gokt-cache`, `GOMODCACHE=/cache/gomod` on `genki-gomod`. The image creates both directories mode 1777, which a new named volume inherits (an empty named volume is otherwise root-owned)
- The program is `program:` of `.genki/gokt.yaml`; without it the build fails
- `.genki/go.mod` and `go.sum` should be committed (what a local `gokt build` leaves), so that builds are reproducible; a fresh `gokt init` project with only the `rt` requirement builds too, its first build completes both (gokt v0.7.1-alpha)
- Containers carry the label `genki.agentbuild=<build id>`; the build timeout (`buildTimeoutS`, default 900) removes the container and fails the build
- The first line of the log matching `file.kt:line:col: error:` becomes `agent_build.error` (else `exit <code>`, `timeout` or `describe: ...`); the same line is shown to the run in `run.error`
- Build diagnostics `file.kt:line:col: error:` parsed and highlighted in TUI

## Upload

```mermaid
sequenceDiagram
  autonumber
  actor U as Maintainer
  participant API
  participant Ar as Agent registry
  participant DB as SQLite

  U->>API: POST /api/repos/:id/agents (binary, sha256 header)
  API->>API: authz maintainer
  API->>Ar: store(stream)
  Ar->>Ar: write temp, verify sha256, chmod 0755
  alt sha mismatch
    Ar-->>API: 400
  else
    Ar->>Ar: run --describe
    alt describe fails / not linux-amd64|arm64 ELF
      Ar-->>API: 422
    else
      Ar->>DB: agent_build source=upload Ready
      Ar-->>API: 201 agentId
    end
  end
  API-->>U: result
  U->>API: PUT /api/repos/:id/pinned-agent (optional)
```

## Agent build states

```mermaid
stateDiagram-v2
  [*] --> Building: source=build
  [*] --> Verifying: source=upload
  Building --> Verifying: binary produced
  Building --> Failed: compile error, timeout, sentinel restart
  Verifying --> Ready: describe ok
  Verifying --> Failed: describe error
  Ready --> Retired: gc / unpinned and older than retention
  Failed --> Retired: gc (older than the 10 newest Failed)
  Retired --> [*]
```

## Constraints

- One concurrent build per (repo, tree hash): the registry keeps a done-channel per hash; every resolve of that hash waits on it (`select` with the run's context)
- The tree hash is sha256 over the sorted entries of `.genki/` at the checkout: relative path, executable bit and content (a symlink: its target). The top-level `gen/`, `out/`, `build/`, `.gradle/` and `.kotlin/` are left out. Timestamps, owner and other mode bits do not count, so the hash is the same in every clone of a commit. The library checkout is not part of the hash (a changed library needs a changed `.genki/` or a Retired build to be rebuilt)
- Resolve of a Ready build whose file is gone marks it Retired and builds again; a Retired build counts as none
- A run waiting for a build stays `Preparing`; its `agent_build_id` is set as soon as the build exists (`run.updated`), so a client can follow `agentbuild:<id>`. Cancelling the waiting run ends the wait (`Cancelled`) and does not stop the build, other runs may wait on it
- A Failed build of the same hash is not rebuilt: the run is `Errored` with `agent: agent build failed (build <id>): <error>`. A change of `.genki/` is a new hash. Retiring the Failed row (gc) allows a new attempt
- Graph from `--describe` stored on agent_build; TUI shows pipeline shape before first run
- Retention: keep the last 10 Ready per repo (uploads and builds) plus pinned plus any referenced by an active run (Preparing, Running, WaitingInput); the others are Retired and their directory (`build-<hash>/`, `upload-<sha>/`) is deleted. Failed builds: the 10 newest are kept, older ones are Retired and deleted. Runs at boot and after each build
- Restart recovery: a `Building` or `Verifying` row at boot -> Failed `sentinel restarted`; its container (label `genki.agentbuild`) and `work/` are removed
