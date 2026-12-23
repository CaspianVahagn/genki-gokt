# 00 · Decisions

Locked 2026-12-10. Change only by explicit revisit. `ASSUMED` rows were decided by the spec author, not the user; confirm or override.

## Context

- Genki is a self-hosted CI/CD tool, written in gokotlin.
- Target: single host, small teams, Jenkins replacement with local reproducibility.

## Decision table

| # | Topic | Decision | Source |
|---|---|---|---|
| D1 | Implementation language | **All gokotlin** (Sentinel, TUI/CLI, DSL, protocol). Go stdlib/libs via `import go.*` | user |
| D2 | Topology | Single host. Sentinel spawns agent binaries as subprocesses; Docker on same host. `Executor` interface kept so remote is possible later | user |
| D3 | Plugins | Compile-time. Sentinel is a gokotlin library; custom `main` installs plugins and is built into own binary | user |
| D4 | UI | TUI only (Bubbletea). Sentinel is API-first (HTTP + WebSocket) | user |
| D5 | Agent ↔ Sentinel | Per-run Unix domain socket, NDJSON, request/response by `id` + event stream | user |
| D6 | Sentinel → clients | One multiplexed WebSocket per client; REST for commands | user |
| D7 | Agent production | Build from repo inside **builder container** (`gokt build` + `go build`), or **upload** prebuilt binary into `agents/` | user |
| D8 | Vault | Master key (KEK) from `GENKI_MASTER_KEY` or key file; per-secret DEK, AES-256-GCM envelope; versioned KEK rotation | user |
| D9 | Secret delivery | On demand over run socket, checked against repo bindings, audited, masked in logs | user |
| D10 | Triggers | Manual (TUI/API), polling, cron. No inbound webhooks | user |
| D11 | Auth | Local users (argon2id) + API tokens; global `admin` flag; per-repo role `maintainer` / `viewer` | user |
| D12 | Storage | SQLite for metadata. Logs and artifacts as files on disk | user (SQLite) / ASSUMED (files) |
| D13 | SQLite driver | `modernc.org/sqlite` (pure Go, no cgo) via `database/sql` | ASSUMED |
| D14 | Migrations | SQL files embedded with `@GoEmbed`, tiny in-house migrator (`schema_version` table) | ASSUMED |
| D15 | Docker access | Docker Engine Go SDK `github.com/moby/moby/client` (v0.6.x; `docker/docker/client` is deprecated) through gokotlin bindings. `DOCKER_HOST` or the default daemon socket (`WithHostFromEnv`), API version negotiated (GK-112 fixed in gokt v0.8.1-alpha) | ASSUMED |
| D16 | Git access | `git` CLI subprocess; credentials from vault via `GIT_SSH_COMMAND` / askpass | ASSUMED |
| D17 | HTTP server | `gokotlin.http` DSL; WebSocket via `github.com/coder/websocket` | ASSUMED |
| D18 | TUI stack | Bubbletea v2 + Bubbles (viewport, list, textinput, spinner) + Lip Gloss | ASSUMED (Bubbletea user) |
| D19 | Concurrency | `gokotlin.concurrent` (`go {}`, `Chan`, `select`, `group`), no kotlinx.coroutines | ASSUMED (gokotlin guidance) |
| D20 | Log storage format | NDJSON per stage file `logs/<run>/<stage>.ndjson`; SQLite holds line counts only | ASSUMED |
| D21 | Pipeline location in repo | `.genki/` = gokotlin project (`gokt.yaml`, `src/main/kotlin/Pipeline.kt`) | ASSUMED |
| D22 | Agent cache key | sha256 of `.genki/` tree at commit; same hash reuses binary | ASSUMED |
| D23 | Repo layout | Two gokt projects in one repo. Root = **library** project (Go module `github.com/CaspianVahagn/genki-gokt`, packages `genki.protocol`, `genki.dsl`, `genki.host`, `genki.tui`, `genki.sentinel`, no `fun main`). `app/` = **program** project (`genki.cli`, one `fun main` → single `genki` binary with subcommands) with `dependencies: - path: ..`. Revised 2026-12-10: gokt v0.4.0 forbids a dependency that declares `fun main` | user (revised from ASSUMED) |
| D24 | DSL consumption by `.genki/` pipelines and custom sentinels | Separate gokt projects with `gokt.yaml` `dependencies:` (ADR-0045): `path:` to the genki root in this repo (examples), `module: github.com/CaspianVahagn/genki-gokt@vX` for remote repos. Spike S1 result | user, spike S1 |
| D25 | TUI layer | Own Kotlin DSL `genki.tui` over Bubble Tea v2 / Bubbles / Lip Gloss, modelled on gokotlin's `bubbletea_showcase` (`TuiModel`, `tuiApp { onKey; onMessage; render }`) | user |
| D26 | gokotlin version | gokt v0.11.0-alpha (Kotlin 2.4.21), Go 1.27 on dev host; upgraded from v0.3.0-alpha and v0.4.0-alpha 2026-12-10, v0.5.0-alpha 2026-12-10, v0.6.0-alpha 2026-12-11, v0.6.2-alpha 2026-12-12, v0.7.0-alpha, v0.7.1-alpha and v0.8.0-alpha 2026-12-13, v0.8.2-alpha 2026-12-14. Root and `app/` are one Gradle build (P-169/P-170) | observed |

## Rejected alternatives

| Rejected | For | Why |
|---|---|---|
| Go core + gokotlin DSL | D1 | Defeats POC purpose. Gaps get logged as findings instead of avoided |
| Distributed workers now | D2 | Worker registration and binary shipping triple scope; `Executor` seam is enough |
| Runtime plugins (go-plugin / gRPC) | D3 | Extra processes and ABI; compile-time matches "pull as library" |
| Web UI | D4 | TUI is the product; web UI can be a plugin later via `ApiRoutes` |
| HTTP callbacks from agent | D5 | Token plumbing, per-line overhead; socket is local-only and identical in local mode |
| stdout event stream | D5 | Mixes user output and protocol; no clean request/response |
| SSE | D6 | One-way; cancel/approve need back channel |
| Sentinel host builds natively | D7 | Requires JDK 25 + Go on host; builder image isolates toolchain |
| age encryption | D8 | Envelope with AES-GCM gives cheap KEK rotation; stdlib only |
| Pluggable KMS | D8 | Out of POC scope; envelope layer leaves a seam |
| Secrets as env at start | D9 | Whole-run exposure; no audit per access |
| Git webhooks | D10 | Needs inbound reachability; polling sufficient for single host |
| OIDC | D11 | Plugin later |
| Logs in SQLite | D12 | Write amplification on high-volume streams; files tail cheaply |
| `mattn/go-sqlite3` | D13 | cgo; complicates builder and cross-compile |
| `docker` CLI shelling | D15 | Weaker showcase of Go interop; parsing CLI output |
| go-git | D16 | Large binding surface for little gain; good later spike |
| One gokt project at the root (old D23) | D23 | a project with `fun main` cannot be a dependency (gokt v0.4.0), so pipelines could not consume the DSL |
| Library in `lib/`, app at root | D23 | the root Go module would not be the library, so `module: github.com/CaspianVahagn/genki-gokt@vX` would not name it |
| Vendoring DSL sources into `.genki/` | D24 | copies drift; the upstream `dependencies:` feature would go unexercised |
| Raw Bubble Tea calls in screens | D25 | Go-callback panics, `tea.Cmd` plumbing in every screen; DSL keeps screens declarative and showcases gokotlin DSL ability |
| gorilla/websocket | D17 | Archived history; coder/websocket is context-native |
