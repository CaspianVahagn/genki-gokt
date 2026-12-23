# examples/long

A 21-stage pipeline for the TUI's panels and scrolling (spec 09, P8). After `checkout`, `deps` and `compile` it forks into two branches of very different length, then runs six release stages:

```mermaid
flowchart LR
  checkout --> deps --> compile --> P{parallel}
  P --> unit --> integration --> contract --> e2e-setup --> e2e-chrome --> e2e-firefox --> perf --> security-scan --> sbom --> coverage --> J{join}
  P --> lint --> docs --> J
  J --> package --> sign --> publish --> smoke-test --> deploy-staging --> notify
```

Every step is a host shell (no Docker), so it runs anywhere in about 35 s. The branches use `sequence { }` inside `parallel { }` (spec 02).

```bash
cd app && gokt --plain build && go build -o genki ./gen/cmd/genki && cd ..
app/genki local examples/long                    # the RunView: tab walks the stages, a shows all stages
app/genki local examples/long --plain            # plain lines (CI)
app/genki local examples/long --param target=prod
```

Under a Sentinel it works as an uploaded agent: `cd examples/long/.genki && gokt --plain build && go build -o out/agent ./gen/cmd/agent`, then `genki agent upload <repo> examples/long/.genki/out/agent --pin` on a repo with `agentSource: upload`.
