# genki

Self-hosted CI/CD: pipelines are small Kotlin programs, compiled to native binaries, that run the same way on your machine and on the server.

- **Agent**: the pipeline of a repository, a binary built from its `.genki/` directory
- **Sentinel**: the server. It stores repos, runs and encrypted secrets, and starts agents
- **genki**: one binary with the server, the terminal UI and the CLI

Pipelines are written in [gokotlin](https://caspianvahagn.github.io/gokotlin/), a Kotlin dialect that compiles to Go.

## Install

Needs Go 1.26 or newer, Docker, git and a Linux host for the Sentinel.

```bash
go install github.com/CaspianVahagn/gokotlin/gokt@v0.17.0-alpha
git clone --branch v0.1.0 https://github.com/CaspianVahagn/genki-gokt.git
cd genki-gokt/app
gokt build && go build -o genki ./gen/cmd/genki
sudo install genki /usr/local/bin/genki
```

The first build downloads JDK 25 into `~/.gokt`. The finished binary does not need it.

## Usage

### Write a pipeline

In the repository you want to build:

```bash
gokt init .genki
rm .genki/src/main/kotlin/Main.kt
printf 'out/\nsecrets.local.env\n' >> .genki/.gitignore
```

`.genki/gokt.yaml`:

```yaml
source: src/main/kotlin
dependencies:
  - module: github.com/CaspianVahagn/genki-gokt@v0.1.0
program: agent
```

`.genki/src/main/kotlin/Pipeline.kt`:

```kotlin
import genki.dsl.*

fun main() = pipeline("myapp") {
    param("target", default = "staging", choices = listOf("staging", "prod"))

    stage("test") {
        docker("golang:1.26") { sh("go test ./...") }
    }
    parallel {
        stage("vet") {
            docker("golang:1.26") { sh("go vet ./...") }
        }
        stage("build") {
            docker("golang:1.26") { sh("go build -buildvcs=false -o dist/myapp .") }
            archive("dist/myapp")
        }
    }
    stage("deploy") {
        onlyIf { param("target") == "prod" }
        input("Deploy to prod?")
        val key = secret("DEPLOY_KEY")
        docker("alpine:3") {
            env("DEPLOY_KEY", key)
            sh("./deploy.sh")
        }
    }
}
```

### Run it locally

```bash
genki local .                      # live view
genki local . --plain              # plain lines
genki local . --only build         # one stage
genki local . --param target=prod
```

Local secrets come from `.genki/secrets.local.env` (`NAME=value` lines).

### Run it on a Sentinel

```bash
export GENKI_HOME=~/genki-data                   # default /var/lib/genki
genki sentinel admin create --username admin
genki sentinel serve                             # 127.0.0.1:9307
```

In another terminal:

```bash
genki login
genki repo add myapp https://github.com/you/myapp.git --branch main
genki run myapp
genki tui                                        # everything above, and approvals
```

- For a private repository add `--credential-stdin` to `repo add` and enter an access token, or the private key for an SSH URL. It is stored encrypted.
- The Sentinel builds the agent from `.genki/` in a container. Build its image once on the host, in the genki checkout: `builder/build-image.sh`. Commit `.genki/go.mod` and `.genki/go.sum`.
- `$GENKI_HOME/master.key` encrypts all secrets. Back it up: without it they are lost.
- The Sentinel speaks plain HTTP. Put a TLS proxy in front before you open it to a network.
- Agents run on the Sentinel's host with access to Docker. Only add repositories you trust.

## Pipeline DSL

| Call | Where | Effect |
|---|---|---|
| `param(name, default, choices)` | pipeline | declares a run parameter |
| `stage(name) { }` | pipeline, `parallel`, `sequence` | a stage; stages run in the order written |
| `parallel { }` | pipeline | runs its stages at the same time |
| `sequence { }` | `parallel` | stages in order, as one branch |
| `post { always { } success { } failure { } }` | pipeline | steps after the run, one block per line |
| `docker(image) { }` | stage | a container with the workspace mounted; takes `sh`, `env(key, value)` and `archive` |
| `sh(command)` | stage, `docker` | a shell step; outside `docker` it runs on the host. A non-zero exit fails the stage |
| `archive(path)` | stage, `docker` | keeps a file as an artifact |
| `param(name)` | stage | the value of a parameter |
| `secret(name)` | stage | a secret; masked in every log line |
| `data(key)` | stage | a plain configuration value |
| `input(prompt)` | stage | waits until a person approves |
| `onlyIf { condition }` | stage | skips the stage when false |
| `action(name, args)` | stage | calls a plugin of the Sentinel |

## Secrets

```bash
genki secret set DEPLOY_KEY --repo myapp --value-stdin
genki secret bind myapp DEPLOY_KEY
```

A pipeline can only read secrets that are bound to its repository.

## Triggers

```bash
genki trigger add myapp poll main --interval 60      # a run per new commit
genki trigger add myapp cron "0 3 * * *"
```

## Scripts and API

A repo token starts, follows and cancels runs of one repository. It cannot read secrets or approve.

```bash
export GENKI_URL=http://127.0.0.1:9307
export GENKI_TOKEN=$(genki token create myapp --label ci)

genki run myapp --param target=staging               # exits 0 only when the run succeeded

curl -H "Authorization: Bearer $GENKI_TOKEN" "$GENKI_URL/api/repos"     # the repo id
curl -H "Authorization: Bearer $GENKI_TOKEN" -H 'Content-Type: application/json' \
  -d '{"ref": "main", "params": {"target": "staging"}}' "$GENKI_URL/api/repos/1/runs"
```

## Plugins

The Sentinel is also a library. Actions, event listeners and API routes are Kotlin classes in your own Sentinel binary: [examples/custom-sentinel](examples/custom-sentinel/README.md).

## More

- [Guide](docs/tutorial.md): every feature step by step, with the REST calls
- [Specification](docs/spec/): protocol, data model, API
- `genki` without arguments lists all commands

## License

[Apache 2.0](LICENSE)
