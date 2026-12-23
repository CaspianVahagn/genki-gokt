# 09 · TUI and the `genki.tui` DSL

## Goal

A keyboard-first terminal UI that draws the pipeline as a live graph and keeps large logs navigable. It's built on a gokotlin DSL over Bubble Tea.

## DSL layering

```mermaid
flowchart TD
  Screens[genki.cli screens: Repos, Runs, RunView, Agents, Secrets, Users] --> DSL
  subgraph DSL[genki.tui]
    App["tuiApp(initial) { onKey; onMessage; onTick; render }"]
    Model[TuiModel: open class implements tea.Model]
    Views["view builders: column, row, box, text, badge, spinner, table, viewport"]
    Cmds["effects: cmd { }, every(d), batch, quit"]
    Theme[Theme: Lip Gloss styles, NO_COLOR, dark or light]
  end
  DSL --> BT[Bubble Tea v2]
  DSL --> BB[Bubbles v2]
  DSL --> LG[Lip Gloss v2]
```

## DSL target shape

```kotlin
data class RunViewState(val run: RunSnapshot, val focus: String, val follow: Boolean)

val runView = tuiApp(RunViewState(snapshot, focus = "build", follow = true)) {
    onKey { s, k ->
        when (k) {
            "tab"   -> s.copy(focus = s.nextStage()) to none()
            "f"     -> s.copy(follow = !s.follow) to none()
            "c"     -> s to cmd { api.cancel(s.run.id); RunCancelled }
            "q"     -> s to quit()
            else    -> s to none()
        }
    }
    on<LogBatch> { s, m -> s.appendLogs(m) to none() }   // typed handler (member, GK-035 fixed in v0.5.0-alpha)
    onMessage { s, m -> s to none() }                              // fallback for untyped messages
    render { s ->
        column {
            header(s.run)
            pipelineGraph(s.run.stages, focus = s.focus)
            logPane(s.logsFor(s.focus), follow = s.follow)
            keyHints("tab stage", "f follow", "/ search", "c cancel", "q back")
        }
    }
}
```

- `TuiModel` implements `tea.Model` once. Screens never touch Bubble Tea types
- Every Go-invoked lambda runs inside `guardCmd { }` / `guardText { }` (one generic `guard` is blocked by ADR-0003, GK-024), which catch exceptions and turn them into an error banner; a throwing handler keeps the previous state
- `cmd {}` / `every {}` take `() -> Any?`, so no `Unit`/result split is needed (GK-027)

## Screen navigation

```mermaid
stateDiagram-v2
  [*] --> Connect
  Connect --> Dashboard: token ok
  Connect --> Login: no or invalid token
  Login --> Dashboard: login ok
  Dashboard --> Repos: 2 (menu)
  Repos --> Dashboard: 1 (menu) or q
  Dashboard --> Secrets: 3 (menu, admin)
  Dashboard --> RunView: enter on a job or run
  Dashboard --> Runs: enter on a repo
  Dashboard --> BuildLog: enter on an agent
  RunView --> Dashboard: q when opened there
  BuildLog --> Dashboard: q when opened there
  Dashboard --> [*]: q
  Repos --> Runs: enter on repo
  Runs --> RunView: enter on run
  Runs --> StartRun: n new run
  StartRun --> RunView: submitted
  RunView --> InputPrompt: input requested
  InputPrompt --> RunView: approve or reject
  RunView --> Runs: q
  Runs --> Repos: q
  Repos --> Builds: a
  Repos --> RepoForm: n add or e edit (admin)
  RepoForm --> Repos: esc or saved
  RepoForm --> BuildLog: added with source build
  Builds --> BuildLog: b build now
  Repos --> Tokens: o (maintainer)
  Tokens --> TokenAdd: a
  TokenAdd --> TokenShown: created
  TokenAdd --> Tokens: esc
  TokenShown --> Tokens: enter
  Tokens --> Repos: q
  Repos --> Triggers: t
  Triggers --> TriggerAdd: a
  TriggerAdd --> Triggers: saved or esc
  Triggers --> Repos: q
  Builds --> BuildLog: enter
  BuildLog --> Builds: q
  RunView --> BuildLog: l while Preparing
  BuildLog --> RunView: q from a run
  Repos --> Secrets: s admin
  Repos --> Bindings: b
  Bindings --> Repos: q
  Repos --> Users: u admin
  Builds --> Repos: q
  Secrets --> Repos: q
  Users --> Repos: q
```

- **Menu** (P8): every screen but the forms, the RunView and the build log has the menu bar on top (`1 Dashboard  2 Repos  3 Secrets`, `3` only for admins, the open one highlighted); the digit keys switch screens from any of them. `q` on Repos goes to the Dashboard, `q` on the Dashboard quits
- `genki local` starts directly in `RunView`, with a `LocalSource` in place of the WebSocket source
- `genki tui [--url u]` (P3-06): reads `~/.config/genki/credentials`; Connect calls `GET /api/me`. A missing file, a `--url` other than the saved one or a 401 opens Login (url, username, password fields; `POST /api/auth/token`, then the credentials file is written). A network failure stays on Connect (`r` retry, `l` log in). The TUI has no plain mode: without a terminal (or with `NO_COLOR`) `genki tui` prints its usage and exits 3
- Repos is a table (name, default branch, status and number of the latest run, the caller's role), drawn from the one `GET /api/repos` answer (`role`, `latestRun`; no request per repo, P7-01); Runs is a table (number, status, ref, short sha, duration, started by: `user <id>`, or `poll` / `cron` / `plugin:<kind>` for a run a trigger or plugin started (`triggerKind`, a run with a trigger but no kind reads `trigger`), or `-`); `j`/`k`/arrows move, `r` reloads. StartRun has the fields `ref` (prefilled with the default branch, empty = default) and `params` (`k=v` pairs separated by spaces); `enter` moves to the next field and submits on the last, `esc` goes back
- Secrets (P4-04, admin; `s` on Repos, a non-admin gets a notice and stays): a table of `GET /api/secrets` (name, scope = `global` or the repo name, key version; never a value). `a` opens the form name, value, repo (a repo name, empty = global); the value field is masked (bullets) and `enter` on the last field does `PUT /api/secrets/<name>`, which adds or replaces; the value leaves the screen state when the form closes. `d` asks `y/n`, then `DELETE /api/secrets/<name>[?repoId=]`; `r` reloads, `q` back
- Bindings (`b` on a repo of Repos): `GET /api/repos/<id>/secrets` as a table with `[x]`/`[ ]`; `space` or `enter` binds or unbinds the selected secret by name (`PUT` / `DELETE .../secret-bindings/<name>`), the server refuses viewers (403, shown as a notice); `q` back
- Input prompt (P4-04): an open input request shows a bar above the key hints, `⏸ <prompt>  y approve  n reject` (`(+N more)` when several are open). `y` / `n` (while a request is open, `n` is not "next match") post `POST /runs/<n>/input/<reqId>` `{approve}`; the bar reads `answering…` until the Sentinel says so (`input.answered`, or `run.updated` out of WaitingInput) and the keys are offered again when the post fails. The stage of the request shows ⏸ WaitingInput. **Protocol decision**: no new message type. The prompt is the protocol `Request(kind "input", name = prompt, args.stage)` and its end the `Response` with the same id: the WebSocket source translates `input.requested` (and `inputs` of the snapshot) into the Request and `input.answered` into the Response; `genki local` sends the same two when its handler blocks. The RunView reducer therefore stays the one code for both sources, and nothing is added to the wire protocol (spec 03)
- Triggers (P5-03; `t` on a repo of Repos): `GET /api/repos/<id>/triggers` as a table (`[x]`/`[ ]` enabled, kind, spec, interval, next due or last error). Maintainers: `a` opens the form kind (`poll` or `cron`), spec (a branch glob or the 5-field cron expression), interval in seconds (poll only, prefilled 60), params (`k=v` pairs); `enter` on the last field does `POST`, a server refusal (400) is shown as a notice and the form stays; `space` toggles `enabled` (`PATCH`), `d` asks `y/n` then `DELETE`. A viewer sees the table and the keys of a maintainer are refused by the server (403, a notice). `r` reloads, `q` back
- Agent builds (P5-03; `a` on a repo of Repos): `GET /api/repos/<id>/agents` as a table (id, status icon and name, source, short tree hash, error). `enter` opens the build log, `r` reloads, `q` back. The log view loads `GET .../agents/<id>/log`, subscribes to `agentbuild:<id>` and appends the `agentbuild.log` lines; an `agentbuild.updated` to a final status (`Ready`, `Failed`, `Retired`) loads the whole log again and shows the status. Lines with a `file.kt:line:col: error:` (or `warning:`) location are drawn in the error colour (`diagnosticLine`, a pure function of the line), the rest as they are; `j`/`k`/`pgup`/`pgdn` scroll, `f` follows the end, `q` back
- RunView while the run is `Preparing` with an `agentBuildId` (the agent is being built): a line `building agent (build N) ...` replaces the empty graph and `l` opens the build log of that build; `q` in the log returns to the RunView. The line goes when the run leaves Preparing (`run.updated` on the open run)
- RunView over the WebSocket: `subscribe run:<id>` gives the snapshot (stage statuses and `graph`), each stage's `run:<id>:log:<stage>` topic is subscribed with `fromLine` = lines already held, the frames are translated into the protocol messages of the RunView (`Hello`, `StageStart`, `StageEnd`, `Log`, `RunEnd`). The end of a finished run is delivered after its log lines (the screen stops reading at the end); a run whose lines do not arrive within 2 s ends anyway. A dropped connection (close 4008 lagging or any read failure) is dialled again and the logs resubscribed from `fromLine`; five failures in a row end the view with an error line. `c` posts `/cancel`, `q` leaves (and stops the feed), `ctrl+c` cancels a running run and leaves a finished one

- **Add and edit a repo** (P9-03; admin): `n` on Repos opens the form name, URL, branch (prefilled `main`), agent source (`build` or `upload`, prefilled `build`), git credential (masked). `e` opens it for the selected repo without the name (the server cannot rename), the credential empty = unchanged, `-` = remove. The credential is a token for an `https` URL or, for an ssh URL, `@<path>` of a private key file on this computer (its content is sent; a token cannot start with `@`). It is stored as the repo-scoped vault secret `GIT_CREDENTIAL` and named in `gitCredentialSecret`; the TUI never reads it back, the form shows `stored` or `none`. Order when adding: `POST /repos` without a credential, `PUT /secrets/GIT_CREDENTIAL` with the repo id, `PATCH /repos/:id`, then for source `build` `POST .../agents/build` and the build log opens (`q` -> Builds). A failure after the repo exists leaves the form for Repos (reloaded) with the notice `repo added, but <step> failed: <message>`; `e` or `b` finishes the job. The value leaves the state when the form closes, whatever the outcome
- **Build now** (P9-03; maintainer): `b` on Agent builds does `POST .../agents/build` and opens the log of the build; a viewer is not offered it
- **Repo tokens** (P9-04; maintainer): `o` on Repos opens the table label, owner, created, last used, expires (`expired` in the error colour) of `GET /repos/:id/tokens`. `a` opens the form label, expires in days (prefilled 90, 0 = never). The created token is drawn once, unmasked, in a panel of its own with `GENKI_URL=... GENKI_TOKEN=... genki run <repo>`; `enter` leaves it and the token is dropped from the state. `d` asks `y/n`, then revokes; `r` reloads, `q` back
- **Paste** (P9-03): bracketed paste goes into the focused field of every form as one insert; trailing line breaks are cut, a text with line breaks inside is refused with a notice (the fields hold one line). It never triggers a key binding, also outside a form
- **Roles** (P7-01; `RepoDto.role`): the screens of a **viewer** of the repo do not offer, and do not act on, the keys of a maintainer: Repos hides `b` (a pressed key gives the notice `viewers cannot bind secrets`; `s` is shown to admins only), Runs hides `n`, Triggers hides `a`, `space`/`enter` and `d` (the table stays), RunView hides `c` and the input keys (the prompt bar reads `waiting for a maintainer`; `ctrl+c` leaves the screen), and each key gives a notice instead of a request that would be refused with a 403. An unknown role (empty) is not a viewer: the server decides as before. The server still enforces every role (spec 07)
- **RunView header** (P7-01): `<repo> #<n> ─ <state> <m:ss> ─ <ref>@<sha7>` (the ref and commit only for a Sentinel run and when they fit the width). `<state>` is the status of the run as the Sentinel reports it: `Queued`, `Preparing` (`Preparing (building agent)` while the run has an `agentBuildId` and no stage yet), `Running`, `WaitingInput` and the final `Succeeded`, `Failed`, `Cancelled`, `Errored` (with the run's `error` after it, e.g. `invalid params: ...`), `TimedOut`. The timer counts from `startedAt` (the Sentinel sets it when the run leaves the queue; `0:00` while `Queued`) and stops at `finishedAt`, so a finished run shows its real duration whenever it is opened. `genki local` has no status of its own: `Running` until `RunEnd`, then its status, the timer from the first tick to the end. **Protocol decision**: a host-side message `RunMeta(status, error, agentBuildId, startedAt, finishedAt, ref, commitSha, params)`, never sent on the wire by an agent (it is in `genki.protocol` only because `Message` is sealed); the WebSocket source emits it from the snapshot and from `run.updated` / `run.finished` when it changed, and the RunView reducer keeps it. `RunViewState.liveStatus` is empty for a local run
- **Replay line** (P7-01, spec 04 Constraints): a finished Sentinel run offers `r replay` in the hints; `r` toggles `replay: genki local <dir> --param k=v ...` (and the line `at <ref>@<sha7> (check it out in <dir> first)`) above the key hints. `genki local --ref` is not implemented (decision in spec 04)

## Panels and theme (P8)

```mermaid
flowchart TD
  Frame[screen frame: exactly width x height] --> Top[top bar: genki, screen, user @ url / run header + progress bar]
  Frame --> Menu[menu bar: 1 Dashboard 2 Repos 3 Secrets]
  Frame --> Grid[grid of panels: rows of columns, sizes from the terminal]
  Frame --> Hints[key hints, packed into the width]
  Grid --> Panel["panel(title, lines, w, h, focused, scroll)"]
  Panel --> Border["rounded border ╭─ title ─╮, iris when focused, highlightHigh otherwise"]
  Panel --> Clip[lines cut at the inner width with …, padded to it; more lines than rows: a window]
  Panel --> Bar["scrollbar in the right border (┃ thumb) and 'a-b/n' in the bottom border when the lines do not fit"]
```

- **Rose Pine** (main): base `#191724`, surface `#1f1d2e`, overlay `#26233a`, muted `#6e6a86`, subtle `#908caa`, text `#e0def4`, love `#eb6f92`, gold `#f6c177`, rose `#ebbcba`, pine `#31748f`, foam `#9ccfd8`, iris `#c4a7e7`, highlight low / med / high `#21202e` / `#403d52` / `#524f67`. Roles: running and focus = iris, succeeded = foam, failed = love, waiting = gold, titles = rose, info = pine, pending and hints = muted, borders = highlightHigh, the selected table row has the overlay background
- Panels are drawn by `genki.tui` itself (no Lip Gloss layout): every line of a panel has exactly its width (display width, ANSI aware), so panels join side by side by line and the frame never has more lines than rows or a line wider than the terminal (the Constraints audit). Under `NO_COLOR` the borders are drawn and nothing is coloured
- **Progress bar** `progressBar(fraction, width)`: `━` done (iris, gold once over 100 %), `─` left (highlightMed), then the percentage. The run's expected duration is the **average of the repo's last finished `Succeeded` runs** (up to 20, not the open run). No such run (the first run, or a `genki local` run): no bar at all, the header shows the time only. Over the average: the bar is full and the label reads `+m:ss over avg`. A finished run shows its time and `avg m:ss`, no bar

## Dashboard (P8, home screen)

```
genki ─ dashboard                                    admin @ http://localhost:7300  12:04:31
 1 Dashboard   2 Repos   3 Secrets
╭─ Jobs (2 active) ────────────────────────────────╮╭─ Sentinel ───────────────────────────╮
│ ● shop #12      Running   1:23 ━━━━━━━──── 63%   ││ repos 3   runs 41   success 88%      │
│ ⏸ api  #7       WaitingInput  4:02  input        ││ running 1  waiting 1  queued 0       │
╰──────────────────────────────────────────────────╯│ plugins: webhook Running, deploy Ru… │
╭─ Repos ─────────────────────────╮╭─ Agents ──────╰──────────────────────────────────────╯
│ shop   ✓ #11  ■■■■■□■■■■  90%   ││ #4 shop  ✓ Ready     build  3f2c1a                 │
╰─────────────────────────────────╯╰────────────────────────────────────────────────────╯
╭─ Recent runs ──────────────────────────────────────────────────────────────────────────╮
│ shop #12  ● Running    main  3f2c1a  1:23  poll                                        │
╰────────────────────────────────────────────────────────────────────────────────────────╯
tab panel  j/k move  enter open  r refresh  q quit
```

```mermaid
flowchart LR
  Poll[every 2 s while open, r now] --> A["GET /repos"] & B["GET /runs?limit=50"] & C["GET /agents?limit=20"] & D["GET /plugins (admin)"]
  A & B & C & D --> Model[Dashboard state] --> Panels
  Panels --> Jobs["Jobs: runs Queued, Preparing, Running, WaitingInput; progress bar per run (spec Panels)"]
  Panels --> Sent["Sentinel: counts, success rate of the finished runs listed, plugins"]
  Panels --> Rp["Repos: last status, history strip of the last 10 runs (■ coloured by status), success %, avg duration"]
  Panels --> Ag["Agents: agent builds of all repos (id, repo, status, source, tree)"]
  Panels --> Rr[Recent runs: the /runs list]
```

- `tab` / `shift+tab` focus the next / previous panel (iris border), `j`/`k` move the selection inside it (the panel scrolls to keep it visible), `enter` opens the selection: a job or run → RunView (q comes back here), a repo → Runs, an agent → its build log
- Layout: 100 columns or more: two columns per row (Jobs | Sentinel, Repos | Agents, Recent runs across); below: one column (Sentinel as one line in the top bar, Agents left out). The rows share the height by weight and each panel gets at least 1 inner row; at 80x24 everything fits, a long list scrolls in its panel
- A failed refresh shows the notice and keeps the last data; a 401 opens Login

## RunView layout (P8)

```
genki ─ shop #42 ─ ● Running 1:23 ─ main@3f2c1a                     ━━━━━━━━━━━━──────── 63% avg 2:10
╭─ Pipeline (9 stages) ◂ ▸ ──────────────────────────────────────────────────────────────────────╮
│  ✓ test 0:21 ─┬─ ✓ lint 0:09 ─────────────────────────────┬─ ○ deploy                          │
│               └─ ● unit 0:45 ── ○ integration ── ○ e2e ───┘                                    │
╰────────────────────────────────────────────────────────────────────────────────────────────────╯
╭─ Stages ─────────────────╮╭─ unit ─ stdout+stderr ─ 1204 lines ─ follow ● ────────────────────╮
│ ✓ test      0:21    12   ││ 1198  go: downloading github.com/...                              ┃
│▸● unit      0:45  1204   ││ 1203  ok  ./cmd/app                                               ┃
│ ○ e2e                    ││ 1204                                                              │
╰──────────────────────────╯╰──────────────────────────────────────────────────── 1195-1204/1204 ╯
⏸ deploy to prod?  y approve  n reject
tab stage  a all stages  f follow  / search  n/N next  e errors  w wrap  c cancel  q back
```

- Top bar: `genki ─ <repo> #<n> ─ <state> <m:ss> ─ <ref>@<sha7>` (the header of P7-01) with the progress bar right-aligned when there is room when at least 20 columns are left, else it is left out
- **Pipeline panel**: the graph (or the vertical list below 100 columns) in a panel of at most `max(3, (rows - 9) / 2)` inner rows. The focused stage's card is highlighted (overlay background, bold). A graph wider than the panel scrolls horizontally so that the focused card is inside it (`◂` / `▸` in the title when there is more to the left / right); a graph or list taller than the panel scrolls vertically to the focused row (`a-b/n` in the bottom border)
- **Stages panel** (120 columns or more, 28 columns wide, left of the logs): one row per stage (icon, name, duration, line count), the focused one marked `▸`, scrolled to keep it visible. Narrower terminals leave it out (the graph shows the stages)
- **Log panel**: title `<stage> ─ <stream filter> ─ N lines ─ follow ●|held [─ k new lines] [─ /query n matches]`, the lines of the focused stage, a scrollbar in its right border and `first-last/total` in the bottom border. `a` toggles **all stages**: the lines of every stage in arrival order, each with its stage name in front (title `all stages`); `tab` leaves it for the next stage. Scrolling, search (`/`, `n`/`N`), `e` and `w` work the same on it
- Below the panels: the replay lines (r), the input prompt bar, then one status row (the TUI's notice or `building agent (build N) ...  l build log`, empty otherwise) and the key hints. The log panel takes the rows that are left (at least 3 inner rows)

## Pipeline graph rendering

```mermaid
flowchart TD
  G[graph from hello / describe] --> Layout[layout: columns = sequence depth, rows = parallel branches]
  Layout --> Card[stage card: icon, name, duration]
  Card --> Icon{status}
  Icon -->|Pending| I1[○ dim]
  Icon -->|Running| I2[spinner, accent]
  Icon -->|WaitingInput| I3[⏸ yellow]
  Icon -->|Succeeded| I4[✓ green]
  Icon -->|Failed| I5[✗ red]
  Icon -->|Skipped| I6[⤼ dim]
  Icon -->|Cancelled| I7[⊘ grey]
  Layout --> Fit{wider than terminal?}
  Fit -->|yes| Scroll[horizontal scroll, focused stage kept visible]
  Fit -->|no| Draw[draw connectors ─ ┬ ┘]
```

## Log management

```mermaid
flowchart TD
  Src[log.batch messages] --> Ring[per-stage ring buffer: last 10k lines in memory]
  Ring --> Older{scroll above buffer?}
  Older -->|yes| Fetch[GET log?from=line, page 2k] --> Ring
  Older -->|no| View[viewport]
  View --> Follow{follow on?}
  Follow -->|yes| Tail[stick to bottom]
  Follow -->|no| Hold[hold position, show new-lines counter]
  View --> Search["/ search: substring, case-insensitive; n/N jump"]
  View --> Errors[e: jump to next stderr / error / exit!=0 line]
  View --> Filter[stream filter: all, stdout, stderr, genki]
  View --> Wrap[w: wrap toggle; ANSI colors preserved]
```

## Constraints

- 60 fps cap: log batches coalesced per frame
- Works at 80×24; graph collapses to a vertical list below 100 columns. Very long pipelines (20+ stages) and small terminals: every panel clips and scrolls (spec Panels), nothing is drawn outside the frame. Audited by Headless tests (P7-01) for every screen at 80x24, 120x34 and 120x40: no line is wider than the terminal and no frame has more lines than rows. How: key hints are packed into lines of at most the terminal width (a hint is never split), a table row that is wider is cut and ends in `…`, notices, build errors and form help are wrapped (never cut), the log pane takes the rows that are left
- Under `NO_COLOR` no frame of any screen holds an escape sequence (tested for every screen)
- `NO_COLOR`, `--plain`, and non-TTY: no TUI; prints the event stream as plain lines (CI friendly)
- Errors from `file.kt:line:col` (agent builds, `//line` panics) are rendered as highlighted, copyable locations: the build log view colours a line holding `<file>.kt:<line>:<col>: error|warning:` in the error / warning colour and keeps the text unchanged (no wrapping inside the location)
