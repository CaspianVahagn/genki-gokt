# custom-sentinel: a Sentinel with a webhook notifier and a deploy action

A gokt program project that builds its own Sentinel binary, `mysentinel`, with two plugins installed (spec: `docs/spec/10-plugins.md`):

| Plugin | Extension points | What it does |
|---|---|---|
| `WebhookNotifier` (`webhook`) | `EventListener` | posts `{"text": "repo 1 #2 Succeeded (4s)"}` to a Slack-style webhook on `run.finished`, and `run 2 is waiting for approval: deploy?` on `input.requested` |
| `DeployPlugin` (`deploy`) | `ActionHandler`, `ApiRoutes` | the action `deploy` records `{env, sha, runId, number, at}` in the plugin KV and returns `deployed <sha> to <env>`; `GET /api/plugins/deploy/last?env=prod` returns the last deployment as JSON |

The whole `Main.kt`:

```kotlin
fun main(args: Array<String>) {
    sentinel(args.toList()) {
        config { maxConcurrentRuns = 4 }
        install(WebhookNotifier(), config = mapOf("urlSecret" to "SLACK_WEBHOOK_URL", "notifyInput" to "true"))
        install(DeployPlugin())
    }
}
```

`mysentinel serve` is `genki sentinel serve` with the plugins; `mysentinel admin` and `mysentinel vault` work as in the stock binary.

## Build

Needs gokt v0.17.0-alpha and Go 1.26 or newer, as in the repo README.

```bash
cd examples/custom-sentinel
gokt --plain build && go build -o mysentinel ./gen/cmd/mysentinel
gokt --plain test -- -race -count=1        # the plugin tests (no Sentinel, a local webhook receiver)
```

The project depends on the genki library with `dependencies: - path: ../..` and `program: mysentinel` in `gokt.yaml`. `go.mod` and `go.sum` are committed complete (copied from `app/`, module renamed), which a first build of a new consumer needs. The example is listed in the repo's `go.work` for the Go tools.

## Run it

```bash
export GENKI_HOME=/tmp/mygenki
printf 'a-long-password\na-long-password\n' | ./mysentinel admin create --username admin --password-stdin
./mysentinel serve --addr 127.0.0.1:9400 &
genki login http://127.0.0.1:9400 --username admin
printf 'https://hooks.example.com/services/T000/B000/XXXX' | genki secret set SLACK_WEBHOOK_URL --value-stdin
```

- The webhook URL is a global secret: the plugin reads it with `ctx.vault.secret("SLACK_WEBHOOK_URL")` on each event, so a change of the secret takes effect at once. The URL is never logged, and a failed request logs a fixed text, because Go's error text quotes the URL.
- The secret's name is the plugin config `urlSecret`. The environment variable `GENKI_PLUGIN_WEBHOOK_URLSECRET` overrides it, and `GENKI_PLUGIN_WEBHOOK_NOTIFYINPUT=false` turns the approval message off.
- Without that secret the plugin logs `the secret SLACK_WEBHOOK_URL is not set` and sends nothing. Without `urlSecret` its `init` throws and the plugin is Disabled, the Sentinel still serves.
- The message shows the repo id: an event carries `repoId`, and a plugin has no repo lookup.

## The pipeline

`pipeline/.genki` is a small agent project (committed with a complete `go.mod` and `go.sum`):

```kotlin
fun main() = pipeline("deploy-demo") {
    stage("deploy") {
        input("deploy?")
        val result = action("deploy", mapOf("env" to "prod"))
        sh("echo " + result)
    }
}
```

Put a copy of it in a git repo as `.genki/`, add the repo, upload the agent and start a run (the tutorial, sections 5 and 6, has the details):

```bash
cd pipeline/.genki && gokt --plain build && go build -o out/agent ./gen/cmd/agent && cd ../..
genki agent upload demo pipeline/.genki/out/agent --pin     # the repo `demo` exists, agentSource upload
curl -s -X POST -H "Authorization: Bearer $TOKEN" -d '{}' http://127.0.0.1:9400/api/repos/1/runs
```

The run waits in `WaitingInput` and the webhook gets the approval message. Approve it in `genki tui` (`y`) or over REST:

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" -d '{"approve":true}' http://127.0.0.1:9400/api/repos/1/runs/1/input/1
curl -s -H "Authorization: Bearer $TOKEN" "http://127.0.0.1:9400/api/plugins/deploy/last?env=prod"
# {"env":"prod","sha":"501de80e...","runId":1,"number":1,"at":1797018040109}
```

The step prints `deployed <sha> to prod`, the run ends `Succeeded`, and the webhook receives `repo 1 #1 Succeeded (4s)`. The route needs a token (401 without), and answers 404 for an env that was never deployed.

## Writing your own

- A plugin is a class with a unique `name` that implements `Plugin` or one of its extensions: `ActionHandler`, `EventListener`, `TriggerSource`, `ApiRoutes`. One class may implement several. `import genki.sentinel.*` is enough.
- `init(ctx)` gets the plugin's `store` (key/value, namespaced), `vault` (global secrets, audited), `log` and `config`. A throw in `init` disables only that plugin.
- `onEvent` runs on a goroutine of its own, so a slow webhook does not block the Sentinel; events that do not fit its buffer are dropped and counted.
- The tests build a `PluginContext` from fakes (`KvStore`, `VaultReader` and `Logger` are interfaces), so no Sentinel is needed: see `src/test/kotlin/PluginsTest.kt`.
