# Genki guide: install, create an agent, run it, configure the Sentinel, build agents, triggers

```mermaid
flowchart LR
  Install[1 Install genki] --> Create[2 Create an agent: .genki project]
  Create --> Local[3 Run it locally: genki local]
  Local --> Serve[4 Start the Sentinel, first admin]
  Serve --> Config[5 Users, repos, members]
  Config --> Add[6 Add the agent: build + upload + pin]
  Add --> Run[7 Start a run: genki tui or REST]
  Run --> Vault[8 Secrets, data, input approval, actions]
  Vault --> Build[9 Let the Sentinel build the agent]
  Build --> Trig[10 Poll and cron triggers]
```

Terms:

- **Agent**: one binary built from a repo's `.genki/` project. It holds the pipeline and runs it.
- **Sentinel**: the server. It stores users, repos and runs, clones the repo and starts the agent for each run.
- **Pipeline**: the `pipeline("name") { ... }` block in the agent's `Pipeline.kt`.

## 1. Install

Requirements:

| Tool | Version | Used for |
|---|---|---|
| Go | 1.26 or newer | building genki and agents |
| gokt | v0.17.0-alpha | compiling the Kotlin sources (downloads JDK 25 into `~/.gokt` on first use) |
| Docker | running daemon | the `docker("image") { }` steps of a pipeline |
| git | any | the Sentinel clones repos with the git CLI |

```bash
go install github.com/CaspianVahagn/gokotlin/gokt@v0.17.0-alpha   # puts gokt in $(go env GOPATH)/bin
gokt doctor                                                      # checks Go, JDK, network

git clone --branch v0.2.0 https://github.com/CaspianVahagn/genki-gokt.git ~/src/genki
cd ~/src/genki/app
gokt --plain build && go build -o genki ./gen/cmd/genki
sudo install genki /usr/local/bin/genki                          # or keep it anywhere on PATH
genki                                                            # prints the usage
```

- The first `gokt build` takes about a minute (compiler download, Go bindings). Later builds with no change take under a second.

## 2. Create an agent

An agent is a gokt program project in the `.genki/` directory of the repo it builds. Its `fun main` is the pipeline.

### 2.1 Scaffold the project

```bash
cd ~/src/myapp                 # the repo the pipeline builds
gokt init .genki               # writes go.mod, gokt.yaml, Gradle files, src/main/kotlin/Main.kt
rm .genki/src/main/kotlin/Main.kt
```

### 2.2 `.genki/gokt.yaml`

```yaml
source: src/main/kotlin

# The genki library, fetched as a Go module
dependencies:
  - module: github.com/CaspianVahagn/genki-gokt@v0.2.0

# go build -o out/agent ./gen/cmd/agent
program: agent
```

- To work against a local checkout of genki, use `- path: ../../genki` instead (relative to `.genki/`; an absolute path is rejected).
- `program:` names the directory below `gen/cmd/`. `genki local` reads it.

### 2.3 `.genki/src/main/kotlin/Pipeline.kt`

```kotlin
import genki.dsl.*

fun main() = pipeline("myapp") {
    param("greeting", default = "hello")

    stage("test") {
        docker("alpine:3") { sh("sh -n run.sh") }
    }
    parallel {
        stage("lint") {
            docker("alpine:3") { sh("echo " + param("greeting")) }
        }
        stage("build") {
            docker("alpine:3") { sh("mkdir -p dist && cp run.sh dist/") }
            archive("dist/run.sh")
        }
    }
}
```

Stages run in the order written. A `parallel { }` block runs its stages at the same time. The working directory of every step is the repo root (the workspace).

DSL reference (full spec: `docs/spec/02-pipeline-dsl.md`):

| Call | Where | Effect |
|---|---|---|
| `param(name, default, choices)` | pipeline | declares a run parameter, set with `--param name=value` |
| `stage(name) { }` | pipeline, `parallel` | one stage in the graph |
| `parallel { }` | pipeline | stages that run at the same time |
| `post { always { }; success { }; failure { } }` | pipeline | steps after the run |
| `docker(image) { exec(..); execOutput(..); sh(..); env(k, v); workdir(p); user(u); archive(path) }` | stage | steps in one container, workspace mounted |
| `exec(cmd..., dir, env)` | stage, `docker { }` | a step with no shell: the arguments reach the command as they are; `dir` and `env` are optional, `user` only in `docker { }` |
| `execOutput(cmd..., dir, env)` | stage, `docker { }` | like `exec`, returns the stdout without its trailing line breaks (not logged); over 10 MiB the step fails |
| `sh(cmd)` | stage | a step on the host, no container, through `sh -c` |
| `param(name)` | stage | the value of a parameter |
| `secret(name)` | stage | a secret; its value is masked in every log line |
| `data(key)` | stage | a plain config value |
| `input(prompt)` | stage | waits for approval |
| `onlyIf { cond }` | stage | skips the stage when `cond` is false |
| `archive(path)` | stage | keeps a file as a run artifact |
| `workspace.readText(p)`, `writeText`, `appendText`, `exists`, `glob(pattern)`, `path(p)` | stage | the files of the workspace; a path relative to it, a path that leaves it fails |
| `log(line)` / `warn(line)` | stage | a line of the stage on stdout / a `WARNING:` line on stderr |
| `dockerBuild(tag, dir, dockerfile, buildArgs)` | stage | the image of a Dockerfile in the workspace, built by the daemon and kept after the run; the classic builder: `RUN --mount` and heredocs need BuildKit and fail. Never a secret in `buildArgs`: it stays in the image history |

A stage can keep its work in helper functions, also in other files. A failure in a helper names the helper's line, and the line of the stage that calls it:

```kotlin
// Pipeline.kt
stage("version") { bumpVersion(param("version")) }

// Versions.kt
fun StageScope.bumpVersion(version: String) {
    val text = workspace.readText("gradle.properties")
    workspace.writeText("gradle.properties", text.replace("0.1.0", version))
    if (!workspace.exists("CHANGELOG.md")) warn("no changelog")
}
```

A failure there reads `step 3 exited with 1 (at Versions.kt:24, from Pipeline.kt:52)`.

A pipeline whose image comes from its own Dockerfile builds it first, then runs steps in it:

```kotlin
stage("assets") {
    dockerBuild("my-tool-gh:local", "scripts/docker/gh", buildArgs = mapOf("GH_VERSION" to "2.106.1"))
    docker("my-tool-gh:local") { exec("gh", "--version") }
}
```

The build context is the directory; its `.dockerignore` applies. With `--no-docker` the build is skipped.

Prefer `exec` to `sh` for one command: the arguments reach the command as they are, so nothing needs quoting. Use `sh` for pipes, redirections and `&&`. The log shows a step's command quoted for a shell, so it can be copied. In `docker { }`, `workdir(path)` and `user(name)` set the defaults of all its steps; they and `env` come before the first step.

Where `secret`, `data` and `input` come from:

| Mode | `secret(name)` | `data(key)` |
|---|---|---|
| `genki local`, bare `./out/agent` | `.genki/secrets.local.env` (`NAME=value` lines; keep it out of git) | file `.genki/data/<key>` |
| Sentinel | a secret bound to the repo (`PUT /api/secrets/NAME`, then `PUT /api/repos/:id/secret-bindings/NAME`; names are case-sensitive); unbound: the step fails with `denied` | repo entry, else global entry (`PUT /api/repos/:id/data/KEY`); missing: `not found` |

On the Sentinel:

- `input(prompt)` puts the run in `WaitingInput` until a maintainer answers it in the TUI (`y` / `n`) or with `POST /api/repos/:id/runs/:n/input/:reqId` `{"approve":true}`. Without an answer for 24 h it ends `timeout` and the stage fails.
- `action(name, args)` needs a custom Sentinel binary with an installed `ActionHandler`. An unknown name fails with `unknown action`.
- `examples/hello` runs unchanged once `DEMO_TOKEN` exists and is bound to its repo (section 8). Its log shows `token is ***`.

### 2.4 Build it

```bash
cd ~/src/myapp/.genki
gokt --plain build             # the first build also completes go.mod and go.sum
go build -o out/agent ./gen/cmd/agent
./out/agent --describe         # prints the stage graph as JSON
```

- `gokt init` already ignores `gen/` and `build/`. Add `out/` and `secrets.local.env` to `.genki/.gitignore`.

Agent flags (an unknown flag prints the usage and exits 3):

| Flag | Effect |
|---|---|
| `--describe` | print the graph, run nothing |
| `--param k=v` | set a parameter (repeatable) |
| `--only <stage>` | run one stage, skip the rest |
| `--from <stage>` | skip the stages before this one |
| `--workspace <dir>` | workspace directory (default: the current directory; run the agent from the repo root) |
| `--no-docker` | run `docker { }` steps on the host |

## 3. Run it locally

```bash
genki local ~/src/myapp                          # build + run, live graph and logs (q quits after the end)
genki local ~/src/myapp --plain                  # plain lines, for CI and scripts
genki local ~/src/myapp --only build             # one stage
genki local ~/src/myapp --param greeting=servus
```

- `genki local` runs `gokt build` and `go build` itself, so step 2.4 is only needed for the binary you upload.
- Keys in the live view: `tab` next stage, `f` follow, `/` search, `c` or `ctrl+c` cancel, `q` quit. While a stage waits in `input(prompt)` a bar with a pause icon shows `<prompt>  y approve  n reject`.
- In `--plain` mode (or without a terminal) nobody can be asked: `input` is rejected, unless `GENKI_AUTO_APPROVE=1` is set, and a line `[input] <prompt> rejected: no terminal to ask on` or `... auto-approved (GENKI_AUTO_APPROVE=1)` says which. `GENKI_AUTO_APPROVE=1` skips the bar in the live view too.
- Exit code: 0 succeeded, 1 failed, 2 cancelled, 3 usage error, build error or lost agent.

## 4. Start the Sentinel

```bash
export GENKI_HOME=/var/lib/genki                 # data dir, created 0700; default /var/lib/genki
genki sentinel admin create --username admin     # prompts the password twice
genki sentinel serve                             # listens on 127.0.0.1:9307; --addr 0.0.0.0:9307 for other hosts
```

- For scripts: `printf 'secret\n' | genki sentinel admin create --username admin --password-stdin`.
- Until the first user exists, every route except `/api/health` answers 503 `setup_required`.
- `SIGINT` / `SIGTERM` cancel the running runs and stop the server. After a crash, runs that were running are marked `Errored` (sentinel restart) and queued runs start again.
- At most 2 runs run at once. A custom Sentinel binary can change this (`sentinel(args) { config { maxConcurrentRuns = 4 } }`, `docs/spec/10-plugins.md`).

`$GENKI_HOME` layout:

```
genki.db                          users, tokens, repos, runs (SQLite, WAL)
agents/<repoId>/upload-<sha>/agent  uploaded agent binaries
workspaces/<runId>/               clone of the repo during a run
logs/<runId>/<stage>.ndjson       stage logs
master.key                        the vault's master key (0600), created at the first start
```

- The first `genki sentinel serve` creates `master.key`, a base64 key that encrypts every secret, and prints its path.
- Back it up. Without it the secrets cannot be read, and the Sentinel refuses to start with `vault locked`.
- To keep the key out of the data dir, set `GENKI_MASTER_KEY` to the same base64 text. The variable wins over the file.
- `genki sentinel vault rotate --new-key-file <path>` re-wraps all secrets under a new key. Stop the Sentinel first, then move the new file to `master.key` or point `GENKI_MASTER_KEY` at it.

## 5. Configure: users, repos, members

### 5.1 Log in

```bash
genki login                                      # http://127.0.0.1:9307; give the URL for another host
```

Without a URL, `genki login` and `genki tui` use `http://127.0.0.1:9307`. The token is written to `~/.config/genki/credentials` (mode 0600). The CLI and the TUI read it from there. For `curl`:

```bash
URL=http://127.0.0.1:9307
TOKEN=$(sed -n 's/.*"token":"\([^"]*\)".*/\1/p' ~/.config/genki/credentials)
api() { curl -sS -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' "$@"; }
```

### 5.2 Users (admin only)

```bash
api -X POST $URL/api/users -d '{"username":"dana","password":"...","isAdmin":false}'
api $URL/api/users
api -X PATCH $URL/api/users/2 -d '{"disabled":true}'          # also "isAdmin", "password"
```

### 5.3 Repos (admin only to create and change)

```bash
api -X POST $URL/api/repos -d '{
  "name": "myapp",
  "url": "https://git.example.com/team/myapp.git",
  "defaultBranch": "main",
  "agentSource": "upload",
  "allowConcurrent": false,
  "runTimeoutS": 3600
}'
api $URL/api/repos
api -X PATCH $URL/api/repos/1 -d '{"runTimeoutS":1800}'
api -X PATCH $URL/api/repos/1 -d '{"agentSource":"build"}'      # or "upload"; there is no genki command for it
```

| Field | Default | Meaning |
|---|---|---|
| `name` | required | unique name, used by `genki agent upload` |
| `url` | required | anything `git clone` accepts: `https://`, `ssh://`, `file:///path/repo.git` |
| `defaultBranch` | `main` | ref of a run that names none |
| `agentSource` | `build` | `build`: the Sentinel builds the agent from `.genki/` (section 9). `upload`: you upload and pin binaries (section 6) |
| `allowConcurrent` | `false` | `false`: runs of this repo wait for each other |
| `runTimeoutS` | `3600` | a longer run is cancelled and ends `TimedOut` |
| `gitCredentialSecret` | none | name of the vault secret git uses for this repo; `""` removes it |

A private repo needs a credential. The TUI adds the repo and its credential in one form: `n` on Repos (`e` edits it later). From the command line (admin):

```bash
genki repo add myapp https://git.example.com/team/myapp.git --agent-source upload --credential-stdin   # paste the token, then ctrl+d
genki repo list                                                                                       # the repos you may see
```

`genki repo add` creates the repo, stores the credential as the repo's secret `GIT_CREDENTIAL` and names it in the repo. `--credential-secret NAME` names an existing secret instead (`genki secret set NAME ...`). A credential is never an argument. `--branch` and `--agent-source` set the fields of the table above; `repo add` does not start a build. If a step fails after the repo exists, the command says what is left (for example `repo myapp added, but storing the credential failed: ...`) and exits 1.

The same with REST, for a repo that exists already. The Sentinel uses the credential to clone, fetch and poll:

```bash
genki secret set GIT_TOKEN --repo myapp --value-stdin            # paste the token, then ctrl+d
api -X PATCH $URL/api/repos/1 -d '{"gitCredentialSecret":"GIT_TOKEN"}'
```

- `https://` URL: a token, or `user:token` where the host needs a user name. `ssh://` or `git@host:path`: the private key, without a passphrase (`genki secret set GIT_KEY --value-stdin < ~/.ssh/deploy_key`).
- The secret needs no binding for this. A pipeline that pushes reads it with `secret("GIT_TOKEN")`, and that needs one (section 8.1).
- The credential goes to the git process only: not into the URL, `.git/config`, the logs or the agent.
- The agent build does not get it: a `module:` dependency of `.genki/` must be publicly readable.

### 5.4 Members (admin only)

```bash
api -X PUT $URL/api/repos/1/members/2 -d '{"role":"maintainer"}'   # or "viewer"
api $URL/api/repos/1/members
api -X DELETE $URL/api/repos/1/members/2
```

| Action | viewer | maintainer | admin |
|---|---|---|---|
| list runs, read logs | yes | yes | yes |
| start, cancel, rerun a run | | yes | yes |
| upload and pin an agent | | yes | yes |
| add, change, delete triggers | | yes | yes |
| list triggers, agent builds and their logs | yes | yes | yes |
| users, repos, members | | | yes |

A user who is not a member gets 404 for the repo, as if it did not exist.

## 6. Add the agent to the Sentinel

The Sentinel runs the agent binary on its own host. Build it for that host (`GOOS=linux`, `GOARCH=amd64` or `arm64`):

```bash
cd ~/src/myapp/.genki
gokt --plain build
GOOS=linux GOARCH=amd64 go build -o out/agent ./gen/cmd/agent
genki agent upload myapp out/agent --pin
```

```mermaid
sequenceDiagram
  participant C as genki agent upload
  participant S as Sentinel
  C->>S: POST /api/repos/:id/agents (binary, X-Genki-Sha256)
  S->>S: check sha256, linux ELF, run agent --describe
  alt check fails
    S-->>C: 400 (digest) or 422 (not an agent)
  else ok
    S-->>C: 201 agent id (200 when the same binary is already there)
    C->>S: PUT /api/repos/:id/pinned-agent (with --pin)
  end
```

- Every run of the repo uses the pinned agent. Upload and pin again after each pipeline change.
- `api $URL/api/repos/1/agents` lists the uploads with their graphs.
- Without a pinned agent a run ends `Errored` with "no agent".

## 7. Start a run

With the TUI:

```bash
genki tui                       # or: genki tui --url http://127.0.0.1:9307
```

- Repos: `enter` opens a repo's runs, `t` its triggers (section 10), `a` its agent builds (section 9), `b` the secret bindings of the repo, `s` the Secrets screen (admin).
- Runs: `n` starts a run (ref and `k=v` params), `enter` opens a run, `q` goes back.
- Run view: the same keys as `genki local`. `c` cancels the run on the Sentinel. A waiting `input` shows a bar with `y approve  n reject` (section 8).

With REST:

```bash
api -X POST $URL/api/repos/1/runs -d '{"ref":"main","params":{"greeting":"servus"}}'
api $URL/api/repos/1/runs/1                                  # {run, stages, graph}
api "$URL/api/repos/1/runs/1/stages/build/log?from=0"        # log lines
api -X POST $URL/api/repos/1/runs/1/cancel
api -X POST $URL/api/repos/1/runs/1/rerun                    # same commit and params
```

Run states: `Queued`, `Preparing` (clone, and the agent build when the repo has `agentSource: build`), `Running`, then one of `Succeeded`, `Failed`, `Cancelled`, `Errored`, `TimedOut` (`docs/spec/04-runs-and-triggers.md`).

### 7.1 From a script

A token made for one repo runs the repo's pipelines from a script or CI, without the credentials file of `genki login`. A maintainer makes it:

```bash
TOKEN=$(genki token create myapp --label ci --expires-days 30)   # the token alone on stdout; the rest on stderr
GENKI_URL=$URL GENKI_TOKEN=$TOKEN genki run myapp --ref main --param greeting=servus
echo "exit $?"
```

- `genki run <repo> [--ref r] [--param k=v]... [--detach]` starts a run and prints its lines (the plain lines of `genki local --plain`). The last line is `run #<n> <status>`, with the run's error after it when there is one.
- Exit codes: 0 `Succeeded`; 1 any other end (`Failed`, `Cancelled`, `Errored`, `TimedOut`), or a run whose end cannot be told; 2 bad arguments. When the live feed gives up while the run goes on, the status is read again over REST, so the exit code is the run's status and not the state of the connection.
- `--detach` prints `run #<n> of <repo> started` and exits 0 without following the run.
- ctrl+c stops following and exits 1. The run goes on; `genki tui` shows it.
- `GENKI_TOKEN` is used before the credentials file. `GENKI_URL` names its Sentinel (default `http://127.0.0.1:9307`); the URL of the credentials file is never used with the token. `GENKI_URL` without a token is ignored.
- A repo token may start, cancel and rerun the runs of its repo, and read the repo's runs and agent builds. It may not read or set secrets, bind them, upload or pin an agent, change triggers, answer an input request or make tokens (403, or 404 for another repo).
- An approval stays with a person. A run that waits for one prints `waiting for approval: <prompt> (answer it in genki tui)`; the answer is `y` or `n` in `genki tui`.
- `genki token list myapp` shows the tokens without their text; `genki token revoke myapp <id>` ends one at once. A token expires after 90 days unless `--expires-days` says otherwise (0 = never, at most 3650).

## 8. Secrets, data, input approval and actions

```mermaid
flowchart LR
  Admin[admin: genki secret set] --> Vault[(vault: encrypted)]
  Maint[maintainer: genki secret bind] --> Bind{bound to the repo?}
  Vault --> Bind
  Run[run: secret NAME] --> Bind
  Bind -->|yes| Mask[value to the agent, masked in every log line]
  Bind -->|no| Denied[step fails: denied]
```

### 8.1 Secrets

A secret is stored by an admin, bound to a repo by a maintainer, and read by `secret(name)` in a stage. The value goes in over stdin and never comes out of the API:

```bash
printf '%s' 's3cr3t-value' | genki secret set DEMO_TOKEN --value-stdin    # global: any repo may bind it
printf '%s' 'repo-only' | genki secret set DEPLOY_KEY --repo myapp --value-stdin   # scoped to one repo
genki secret bind myapp DEMO_TOKEN                                       # maintainer of myapp
genki secret unbind myapp DEMO_TOKEN
genki secret list                                                         # name, scope, key version (admin)
```

- A value is never an argument (`--value` is refused), so it stays out of `ps` and the shell history. One trailing line break of stdin is dropped.
- Names are case-sensitive: `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`. `examples/hello` asks for `DEMO_TOKEN`.
- `genki secret set` again with the same name replaces the value.
- Masking: the value, its base64 and URL-encoded forms are replaced by `***` in every log line, REST response and WebSocket frame. `examples/hello` on the Sentinel prints `token is ***`.
- A secret that is not bound to the repo: the step fails with `denied` and the audit log (`GET /api/audit`, admin) records it.

In the TUI: `s` on the Repos screen opens Secrets (admins; others get a notice). `a` adds or replaces (name, value in a masked field, optional repo name), `d` deletes after `y`, `q` goes back. `b` on a repo opens its bindings: `space` binds or unbinds the selected secret. The value is never drawn.

### 8.2 Data

Data is plain text for a stage's `data(key)`: global (admin writes) or per repo (maintainer writes); the repo entry wins.

```bash
printf '%s' 'prod.example.org' | genki data set hosts/prod --value-stdin
printf '%s' 'eu' | genki data set region --repo myapp --value-stdin
genki data get hosts/prod
```

Do not put secrets in data: it is not encrypted and not masked.

### 8.3 Input approval

`input("deploy?")` in a stage puts the run in `WaitingInput` (the stage card shows a pause icon). A maintainer answers it:

- In the TUI run view a bar with the prompt and `y approve  n reject` appears. `y` approves, `n` rejects (a reject fails the stage). The bar goes when the Sentinel has the answer.
- With REST:

```bash
api -X POST $URL/api/repos/1/runs/1/input/1 -d '{"approve":true}'   # 409 when it was answered already
api $URL/api/repos/1/runs/1                                          # "inputs": the requests still open
```

- No answer within 24 h: the stage fails with `timeout`. Cancelling the run while it waits ends it `Cancelled`. A viewer cannot answer (403).

### 8.4 Actions

`action(name, args)` in a stage calls Kotlin code that runs inside the Sentinel, with the Sentinel's credentials (a deploy, a notification). The stock binary has no actions; unknown names fail with `unknown action`. A custom Sentinel installs them. It is a gokt program project with `dependencies: - module: github.com/CaspianVahagn/genki-gokt@v0.2.0` and `program: mysentinel`, like the agent in section 2:

```kotlin
import genki.sentinel.*
import genki.sentinel.runs.RunInfo

class GreetAction : ActionHandler {
    override val name = "greet"
    override val actionName = "greet"

    override fun handle(run: RunInfo, args: Map<String, String>): String =
        "hello " + (args["who"] ?: "you") + " from run #" + run.number.toString()
}

fun main(args: Array<String>) {
    sentinel(args.toList()) { install(GreetAction()) }
}
```

- Run `./mysentinel serve` in place of `genki sentinel serve`. A pipeline calls `action("greet", mapOf("who" to "world"))`; the handler's return value is the step's result.
- A handler that throws or takes longer than 60 s fails the step, not the Sentinel.
- `RunInfo` has `runId`, `repoId`, `number`, `ref` and `commitSha`.
- The same `install` takes plugins that listen to events, add API routes under `/api/plugins/<name>/` or start runs. [examples/custom-sentinel](../examples/custom-sentinel/README.md) is a complete one: a Slack-style webhook notifier, a `deploy` action with a key/value record and a route, tests, and the pipeline that uses them. More in `docs/spec/10-plugins.md`.

## 9. Let the Sentinel build the agent

With `agentSource: build` (the default for a new repo) nobody uploads a binary. When a run starts, the Sentinel hashes the `.genki/` directory of the commit. A build with the same hash is reused. Otherwise it builds the agent in a Docker container and the run waits in `Preparing`.

```mermaid
sequenceDiagram
  participant R as Run
  participant S as Sentinel
  participant B as genki-builder container
  R->>S: start (agentSource build)
  S->>S: tree hash of .genki/
  alt a Ready build has this hash
    S-->>R: use it (milliseconds)
  else
    S->>B: gokt build, go build, agent --describe
    B-->>S: build log (agentbuild.log), binary, graph
    S-->>R: Ready, the run continues; Failed ends the run Errored
  end
```

One-time setup on the Sentinel host:

```bash
cd ~/src/genki
builder/build-image.sh                    # builds the image genki-builder:v0.17.0-alpha (needs Docker and the golang:1.27 image)
genki sentinel serve
```

- The image holds Go and `gokt`. The JDK, the compiler jars and the Go modules are downloaded into two Docker volumes (`genki-gokt-cache`, `genki-gomod`) by the first build and kept.
- Only for a `path:` dependency: set `GENKI_LIBRARY_DIR=~/src/genki` for `genki sentinel serve`. It is what `../../genki` means inside the build: the container has the repo checkout at `/work/repo` and a copy of the library at `/work/genki`, so `dependencies: - path: ../../genki` in `.genki/gokt.yaml` resolves, as it does on your machine when the repo and genki sit side by side (`~/src/myapp` and `~/src/genki`). Without the variable a pipeline with a `path:` dependency cannot be built.
- Commit `.genki/go.mod` and `.genki/go.sum`, so builds are reproducible. The first `gokt build` completes both, also in the build container; run `genki local` once so they stay in step with your imports.
- Time: about 110 s for the very first build (downloads), 30 s when the caches are warm and the `.genki/` changed, nothing when it did not.
- A compile error fails the build: the run ends `Errored` with the first `file.kt:line:col: error:` line as its message. The same build is not tried again until `.genki/` changes.

Build the agent now, without a run (maintainer):

```bash
genki agent build myapp --ref main        # follows the build log; exit 0 only when the build is Ready
```

Look at the builds:

```bash
genki agent builds myapp                  # #id  status  source  tree hash  error
genki agent log myapp 3                   # the whole build log
genki tui                                 # Repos, then a: builds, enter: the log, b: build now (maintainer)
```

In the TUI the build log is live while the build runs and `file.kt:line:col: error:` lines are coloured. A run that waits for its agent shows `building agent (build N) ...` in the run view; `l` opens that build's log and `q` goes back to the run.

## 10. Poll and cron triggers

A trigger starts runs without anyone pressing a key. Maintainers change them, viewers read them.

```bash
genki trigger add myapp poll main --interval 60                 # git ls-remote every 60 s; a new commit on main starts a run
genki trigger add myapp poll 'release/*' --param env=staging    # a branch glob; the params go to every run it starts
genki trigger add myapp cron "*/15 * * * *"                     # every 15 minutes, 5 fields (minute hour day month weekday)
genki trigger list myapp
genki trigger rm myapp 2
```

| Kind | Spec | Rule |
|---|---|---|
| `poll` | branch glob (`main`, `release/*`; `*` does not cross a `/`) | every `--interval` seconds (default 60, at least 30) the remote is asked for its branches. The first look after the trigger is added only records what is there. A branch whose commit changed since starts one run at that commit |
| `cron` | 5-field expression | a run at each due time. Times missed while the Sentinel was down are not replayed |

- `GENKI_POLL_MIN_INTERVAL_S` lowers the 30 s minimum on a Sentinel you test with (`GENKI_POLL_MIN_INTERVAL_S=2`). Leave it alone in production.
- A poll that cannot reach the repo records the error on the trigger (`genki trigger list` shows `last error:`) and waits twice as long, up to 30 minutes, then resets after the first success.
- A run from a trigger shows no starter in the run list and carries `triggerId` in the REST API. It goes through the same queue as a manual run.
- In the TUI: Repos, `t`. `a` adds (kind, spec, interval, params), `space` switches a trigger on or off, `d` deletes after `y`.
- Private repos are polled with their `gitCredentialSecret` (section 5.3).
