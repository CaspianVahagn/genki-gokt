# 07 · Users, tokens, roles

## Goal

Local accounts with API tokens; per-repo roles gate every API call and WebSocket subscription.

## Login (TUI)

```mermaid
sequenceDiagram
  autonumber
  actor U as User
  participant T as genki CLI
  participant API
  participant DB as SQLite

  U->>T: genki login https://ci.example
  T->>U: prompt username, password
  T->>API: POST /api/auth/token (username, password, label)
  API->>DB: user by username
  alt unknown or disabled or argon2id mismatch
    API-->>T: 401 (constant-time, same message)
  else ok
    API->>API: token = random 32B, prefix gk_
    API->>DB: insert api_token(sha256(token), label, user)
    API-->>T: 201 token (shown once)
    T->>T: write ~/.config/genki/credentials 0600
  end
```

Credentials file `~/.config/genki/credentials` (dir 0700, file 0600), one JSON object: `{"url":"https://ci.example","token":"gk_...","user":"alice"}`. `genki tui` reads it; a new login overwrites it.

## Request authorization

```mermaid
flowchart TD
  Req([HTTP / WS request]) --> Hdr{Authorization: Bearer gk_...?}
  Hdr -->|missing| R401([401])
  Hdr -->|present| Look{sha256 matches active token?}
  Look -->|no / expired / revoked| R401
  Look -->|yes| Admin{user.is_admin?}
  Admin -->|yes| Allow([allow])
  Admin -->|no| Scope{route is repo-scoped?}
  Scope -->|no, admin-only route| R403([403])
  Scope -->|yes| Role{repo_member role}
  Role -->|none| R404([404: hide existence])
  Role -->|viewer| ReadOnly{read action?}
  ReadOnly -->|yes| Allow
  ReadOnly -->|no| R403
  Role -->|maintainer| Allow
```

## Repo tokens (P9)

A token made for one repo, for scripts and CI (`genki run`). It belongs to the user who made it and can only do less than that user.

```mermaid
flowchart TD
  T([request with a repo token of repo R, owner U]) --> Own{U active, token not expired or revoked?}
  Own -->|no| R401([401])
  Own -->|yes| Kind{what is asked?}
  Kind -->|"not repo-scoped (users, secrets, audit, plugins, plugin routes, global data, POST /repos, topic repos)"| R403([403])
  Kind -->|"lists: /repos, /runs, /agents"| Only([only R])
  Kind -->|GET /me| Me([user, isAdmin false, repoId R])
  Kind -->|another repo| R404([404: hide existence])
  Kind -->|"repo R: a viewer read, topics of R"| Read{"U is admin or member of R?"}
  Read -->|no| R404
  Read -->|yes| Allow([allow])
  Kind -->|"repo R: start, cancel, rerun a run"| Run{"U is admin or maintainer of R now?"}
  Run -->|not a member| R404
  Run -->|viewer| R403
  Run -->|yes| Allow
  Kind -->|"repo R: any other write or admin action"| R403
```

- Deny by default: a route opts in to repo tokens for writes (start, cancel, rerun); every other maintainer or admin route answers 403, also when the owner is an admin. In particular a repo token cannot answer an input request (a person approves), read or bind secrets, upload or pin an agent, change triggers, or make tokens
- The owner's role is looked up on every request: a removed member's or disabled user's tokens stop working at once for REST and for new subscriptions. An open WebSocket keeps the topics it has already subscribed until it closes (the same for login tokens)
- A repo token may start a run of any ref of its repo, with the secrets bound to the repo
- A run started with a repo token has `startedBy` = the owner
- The plaintext is shown once, in the answer of the create call; lists carry label, owner and times only. Creating and revoking are audited (`token.create`, `token.revoke`, no token text)
- Deleting the repo deletes its tokens

## Permission matrix

| Action | viewer | maintainer | admin |
|---|---|---|---|
| list runs, read logs, artifacts | ✓ | ✓ | ✓ |
| start / cancel / rerun run, answer input | | ✓ | ✓ |
| manage triggers, upload agent, build agent, pin agent | | ✓ | ✓ |
| create, list, revoke repo tokens (P9) | | ✓ | ✓ |
| bind secrets to repo (by name), list the bindable secrets, write repo data | | ✓ | ✓ |
| create/rotate secret values, global data, list secrets, read the audit trail | | | ✓ |
| users, repos, members, plugins | | | ✓ |

## Bootstrap

- `genki sentinel admin create --username x` (CLI on host, prompts password) creates first admin
- No users in DB → API returns 503 `setup required` except health
- `genki sentinel admin create --username x [--password-stdin]` prompts twice without echo (a terminal), or reads one line from stdin

## Constraints

- unique username, case-insensitive
- argon2id via `golang.org/x/crypto/argon2` (t=3, m=64MiB, p=2)
- tokens stored hashed only; `last_used_at` updated at most 1/min
- token optional `expires_at`; a repo token expires after 90 days unless the caller says otherwise
