# Genki

A self-hosted CI/CD tool: Sentinel server, pipeline Agents and a Bubble Tea TUI in one binary. It is written in gokotlin, a Kotlin dialect that compiles to Go. It is a public product with outside users: correctness, security, stable interfaces and usable docs come first.

## Read first

- `README.md` and `docs/tutorial.md`: what users are told. Keep both true when behaviour, commands or versions change
- `docs/spec/`: the authoritative spec as Mermaid diagrams. `00-decisions.md` is locked; do not contradict it without asking
- `docs/concept.md`: the ideas behind the design
- gokotlin reference for coding agents: https://caspianvahagn.github.io/gokotlin/reference/agents/

## Compatibility

- Users pin versions (`module: github.com/CaspianVahagn/genki-gokt@vX.Y.Z`). The pipeline DSL, the plugin API, REST, the CLI (flags, exit codes, stdout) and the Agent protocol are public interfaces: do not break one without asking
- A released migration is never edited; add a new one
- A pushed version tag is never moved or reused; the Go proxy keeps the first one

## Docs

- User docs hold what a third party needs to install, use and operate genki: no ticket ids, phases or project history
- Local and ignored by git: `tickets/`, `demo/`, `docs/gokotlin-findings.md`, `docs/spec/12-poc-roadmap.md`. Do not link to them from committed files (this file excepted)

## Commands

```bash
gokt --plain build              # Kotlin -> gen/ (run after every edit; fix the first diagnostic first)
gokt --plain test               # kotlin.test via go test, per package
gokt --plain test -- -v -run TestX -race
gokt --plain run -- <args>      # from app/: e.g. cd app && gokt run -- sentinel serve
gokt debug --break File.kt:N    # headless Delve
gokt --plain api-check          # the library's exported Go surface still matches api.txt; after an intended change: gokt --plain api-dump
gokt doctor                     # toolchain check
# the root is the library project (no main); the binary is the program project app/ (dependencies: - path: ..)
cd app && gokt --plain build && go build -o genki ./gen/cmd/genki   # release binary (`program: genki` in app/gokt.yaml)
```

- Read `gen/**/*.go` to see what a construct compiles to. Never edit `gen/`, and never commit it
- Go deps: `go get <module>` then `import go.<path.with.dots>.*`. After a version bump build once with `--no-cache`. A new Go dependency of the library reaches the consumers (`app/`, the examples) on their next `gokt build`, `go.mod` and `go.sum` included
- Toolchain: gokt v0.17.0-alpha, the CLI and the plugin version must match (plugin version in the root build.gradle.kts only; `gokotlin/rt` in every `go.mod`: root, `app/`, `examples/hello/.genki`, `examples/long/.genki`, `examples/custom-sentinel` (+ `pipeline/.genki`), `demo/shop-pipeline`, bump all; then `./gradlew --stop` once (skipped in the v0.11.0 bump); `DEFAULT_BUILDER_IMAGE` in `Builder.kt` and `builder/build-image.sh`), Go 1.26+ (dev host 1.27), JDK 25 in `~/.gokt` (build time only)
- One Gradle build: `app/` is a subproject (`include("app")` between the `gokt:projects` markers in settings.gradle.kts); `go.work` lists `.` and `./app` for the Go tools (`gokt add` keeps its `go` line at the newest module's). `./gradlew :app:goktRun --args="..."` works too (Gradle needs `JAVA_HOME=~/.gokt/jdk/temurin-25` when no JDK 25 is on the PATH)

## Layout

Two gokt projects (D23, D24): the repo root is the **library** (no `fun main`, a dependency cannot have one), `app/` is the **program** project (`dependencies: - path: ..`) with the single `genki` binary and its subcommands:

| Package | Role |
|---|---|
| `genki.protocol` | Agent <-> host NDJSON messages (spec 03) |
| `genki.dsl` | pipeline DSL, LocalHost/SocketHost, docker runner (spec 02) |
| `genki.tui` | Kotlin DSL over Bubble Tea / Bubbles / Lip Gloss (spec 09) |
| `genki.sentinel` | Sentinel library: services, store, vault, API, plugins (specs 04–08, 10, 11) |
| `genki.cli` (in `app/`) | `main`: `sentinel serve`, `login`, `tui`, `local` |

Library tests go in `src/test/kotlin/<same package>/` at the root (`app/` tests in `app/src/test/kotlin`) (`@Test` top-level funs, `kotlin.test`).

## gokotlin dialect reminders

- `Int` is 64-bit; `String.length` counts bytes (use `runeCount()`); Map/Set order is unspecified (sort keys)
- Not available: `Regex` (use `go.regexp`), `String.format` (use `go.fmt`), reflection, inner/local classes, `java.*`, most `kotlinx.*`. `Array.drop/take/first/last` exist; `joinToString`, `toMap`, `toMutableMap` exist; `List.subList/takeLast/dropLast`, `String.toLongOrNull`, `ByteArray + ByteArray`, `copyOfRange` exist (v0.7.0-alpha); a `vararg` `Array` has `map` / `filter` / `forEach` / `any` (v0.7.1-alpha); `trimIndent`/`trimMargin` (v0.8.0-alpha); `Map.map` / `mapNotNull` / `flatMap` / `filterValues` / `any` / `count` with `(k, v) ->` (v0.8.1-alpha)
- A function returning `Pair` / `Triple` has Go multiple results (v0.11.0-alpha, P-349): `val (a, b) = f()` is `a, b := F()`; a Go type that implements a Kotlin interface declares its marker method `IsX_()` (P-354); a Kotlin member that implements a Go interface method has the exported twin `Write_` / `Init_` (P-345), so a Kotlin call of it needs no Go bridge
- Concurrency: `gokotlin.concurrent` (`select`, `group(ctx)`, durations); `go {}`, `Chan`, `RecvChan`, `SendChan` are in package `kotlin`, never import them (GK-014, GK-044). Do not add kotlinx.coroutines
- Annotations live in package `gokotlin`: `import gokotlin.GoTags` (GK-004), plus `GoEmbed`, `GoName`, ...
- An exception escaping a Kotlin lambda that Go calls is a Go panic. Catch it inside callbacks (Bubble Tea, http handlers). Exception: a lambda Go calls as `func(...) error` returns the thrown exception as that error (v0.8.0-alpha)
- `Unit` can't be a function-type type argument of a non-inline generic (GK-017). Provide `foo {}` and `fooResult {}` variants, or make the helper `inline` (`withTempDir { }`, `db.transaction { }` take Unit blocks)
- `go {}` is default-imported (package `kotlin`), do not import it (GK-014). Go out-params: `rows.scan(ptr(v))` on a `var` (GK-011)
- Go `[]byte` is `ByteArray`, also in `Any` slots (`database/sql` args, `rows.scan(ptr(ba))`, `fmt`, `json`): `s.toByteArray()` out, `bytes.decodeToString()` back (`s.bytes()` is a `List<Byte>`, not for Go calls). A nil-able `dst []byte` takes `null`. `GoError` → `.message` (GK-015)
- Prefer the stdlib DSLs (v0.8.0-alpha, all `inline`, real Go types stay visible) over raw stubs: `gokotlin.exec` (`command(ctx, "git", *args) { dir = ..; inheritEnv(..) }`, `outputText`, `combinedText`, `runExitCode`), `gokotlin.fs` (`readText`, `readTextOrNull`, `writeText`, `writeAtomic`, `walk`, `withTempDir`, `exists`), `gokotlin.json` (`x.toJson()`, `s.decodeJson(T())`, `s.decodeJson<List<T>>()`), `gokotlin.sql` (`queryAll`/`queryFirstOrNull`/`queryValue<T>`/`forEachRow` with `scan(ptr(v))` in the block, a nullable column into `var x: Long? = null`, `db.transaction { }`), `gokotlin.http` client (`client { timeout = .. }.postJson(url, v)`, `GoError.httpStatus`), `gokotlin.httptest` (`withTestServer(mux) { srv -> }`). Data classes need default params for decoding (GK-010)
- Defined Go map/slice types are made empty and filled: `Filters().add(...)`, `Header().set(...)`. `(T, error)` results, `context` constructors and well-known stdlib symbols (`os.Stdin`, base64 encodings, `hmac.New`, `os.ReadDir` entries, `Request.url`, ...) are non-null; other never-nil Go symbols go in `bind.nonNull` in `gokt.yaml` instead of `!!`. `background()` is `go.context.background` only
- Reified dispatch: `if (m is T) f(m)` (smart cast, a Go type assertion) is the house style; `as T` / `as? T` work too. Inline reified members of generic classes are fine (`on<LogBatch> { }`)
- Import Go packages with `.*`, by member, or as a qualifier (`import go.crypto.sha256` then `sha256.new()`, v0.8.0-alpha); types still need a member import. Import the extension `withCancel`/`withTimeout` by name (the error names the import)
- Test helpers shared by several packages' tests go in `src/testFixtures/kotlin/<package of the code they use>/` (only `gokt test` compiles them; a fixture in a package its own tests import would be a cycle). The library's fixtures reach `app/` tests too (v0.8.1-alpha). `gokt run` returns the program's exit code. `gokt test -- -v ./gen/<pkg>/` narrows to one package
- `gokotlin.http` requests: `r.json(target, maxBytes)`, `r.query(name)` (null when absent)
- Docker tests need a running daemon (`DOCKER_HOST` or the default socket); `gokt test` (not `go test`) includes test sources
- Name clashes are renamed with a `_2` suffix (GK-005). Use `@GoName` for public API; an exported overload needs one (the library build warns, `api-dump`/`--export-check` refuse `Create_String_String_String`)
- TUI frames (P8): panels come from `genki.tui` Panels.kt (`panel`, `hjoin`, `tablePanel`, `progressBar`), never Lip Gloss layout; every line must be exactly the panel width (`fitLine`, `dispWidth` are ANSI aware, `cutTo`/`runeCount` are not). The RunView's rows come from `runLayout` only. Bubble Tea v2 emits `CSI Z`: a pyte screen needs the CBT patch of `demo/record.py`
- File modes: `FileMode("600".toInt(8))` (Go `0o600`). Bubble Tea keys above the Char range are bound: `KeyUp`, `KeyPgDown`, ...

## gokotlin issues

- When a gokotlin bug or gap forces a workaround, put `// GK-NNN: <short reason>` there, add an entry to `docs/gokotlin-findings.md` (template in the file) and tell the user. Nothing needs logging when gokotlin works as expected
- `GK-NNN` in the code and below refers to that file. It is local, so the comment must explain the workaround on its own

## Conventions

- Spec first: if behaviour isn't in `docs/spec/`, update the diagram (and run `node ~/.claude/skills/uml-driven-spec/scripts/spec-lint.mjs docs/spec`) before coding it
- Secrets never reach logs, WebSocket messages or REST responses (spec 06)
- Every change of behaviour has a test. Before a commit: `gokt --plain test -- -race` at the root and in `app/`, and `gokt --plain api-check`
