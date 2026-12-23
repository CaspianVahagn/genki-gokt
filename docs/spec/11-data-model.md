# 11 · Data model (SQLite)

## Goal

All Sentinel metadata lives in one SQLite file. Logs and artifacts are files that rows reference by path.

## ER

```mermaid
erDiagram
  USER ||--o{ API_TOKEN : owns
  REPO |o--o{ API_TOKEN : "scopes (cascade)"
  USER ||--o{ REPO_MEMBER : "member of"
  REPO ||--o{ REPO_MEMBER : has
  REPO ||--o{ TRIGGER : has
  REPO ||--o{ RUN : has
  REPO ||--o{ AGENT_BUILD : has
  REPO ||--o{ SECRET_BINDING : binds
  SECRET ||--o{ SECRET_BINDING : "bound by"
  REPO ||--o{ DATA_ENTRY : "repo scope"
  AGENT_BUILD ||--o{ RUN : executes
  TRIGGER ||--o{ RUN : starts
  USER ||--o{ RUN : "started by"
  RUN ||--o{ STAGE_RUN : has
  RUN ||--o{ ARTIFACT : produces
  RUN ||--o{ INPUT_REQUEST : asks
  RUN |o--o{ RUN : "rerun of"
  SECRET ||--o{ AUDIT_EVENT : "accessed in"
  KEK_VERSION ||--o{ SECRET : wraps

  USER {
    int id PK
    string username UK "lower-cased"
    string password_hash "argon2id"
    bool is_admin
    bool disabled
    datetime created_at
  }
  API_TOKEN {
    int id PK
    int user_id FK
    int repo_id FK "null = login token, else a repo token (P9)"
    string token_sha256 UK
    string label
    datetime created_at "null for tokens from before P9"
    datetime expires_at
    datetime last_used_at
    datetime revoked_at
  }
  REPO {
    int id PK
    string name UK
    string url
    string default_branch
    string pipeline_dir "default .genki"
    string agent_source "build | upload"
    int pinned_agent_id FK
    string git_credential_secret "secret name, nullable"
    int next_run_number
    bool allow_concurrent
    int run_timeout_s
    bool keep_failed_workspace
  }
  REPO_MEMBER {
    int repo_id PK, FK
    int user_id PK, FK
    string role "maintainer | viewer"
  }
  TRIGGER {
    int id PK
    int repo_id FK
    string kind "poll | cron | plugin:x"
    string spec "branch glob or cron expr"
    string params_json
    int interval_s
    string last_seen_sha "poll: JSON map branch -> sha; empty = not polled yet"
    datetime next_due_at "unix ms"
    bool enabled
    string last_error "empty = last run of the trigger fine"
    int fail_count "poll backoff exponent"
  }
  AGENT_BUILD {
    int id PK
    int repo_id FK
    string source "build | upload"
    string tree_sha256 "build only"
    string bin_sha256
    string path "agent binary"
    string status "Building | Verifying | Ready | Failed | Retired"
    string graph_json
    string error
    datetime created_at
  }
  RUN {
    int id PK
    int repo_id FK
    int number "UK with repo_id"
    int agent_build_id FK
    int trigger_id FK "nullable"
    int started_by FK "nullable"
    int rerun_of FK "nullable"
    string trigger_kind "migration 005: plugin:x for a plugin TriggerSource run, else empty"
    string ref
    string commit_sha
    string params_json
    string status
    string error
    datetime queued_at
    datetime started_at
    datetime finished_at
  }
  STAGE_RUN {
    int id PK
    int run_id FK
    string name "UK with run_id"
    string parent_path "graph position"
    int ord
    string status
    int line_count
    string log_path
    datetime started_at
    datetime finished_at
  }
  ARTIFACT {
    int id PK
    int run_id FK
    string path
    int size
    string sha256
  }
  INPUT_REQUEST {
    int id PK
    int run_id FK
    string stage
    string prompt
    string status "open | approved | rejected | timeout | cancelled"
    int answered_by FK
    datetime answered_at
  }
  SECRET {
    int id PK
    string name "UK with scope_repo_id"
    int scope_repo_id FK "null = global"
    blob ciphertext
    blob nonce
    blob wrapped_dek
    int kek_version FK
    datetime updated_at
  }
  SECRET_BINDING {
    int repo_id PK, FK
    int secret_id PK, FK
  }
  DATA_ENTRY {
    int id PK
    int scope_repo_id FK "null = global"
    string key "UK with scope"
    string value
  }
  KEK_VERSION {
    int version PK
    blob check_value
    bool current
    datetime created_at
  }
  AUDIT_EVENT {
    int id PK
    string actor "user:x | run:id | plugin:x"
    string action
    int secret_id FK "nullable, nulled when the secret is deleted"
    string secret_name "migration 002, survives the delete"
    int repo_id "migration 002, nullable, no FK"
    string outcome
    datetime at
  }
```

- Migration `002_audit_context` adds `audit_event.secret_name` and `audit_event.repo_id`
- Migration `003_input_cancelled` rebuilds `input_request` so `status` may also be `cancelled` (an input still open when its run was cancelled)
- Migration `005_run_trigger_kind` adds `run.trigger_kind` (`plugin:<kind>`; a plugin run has no trigger row, `trigger_id` stays null)
- Also `plugin_kv(plugin, key, value)` (key unique per plugin; the `KvStore` a plugin gets binds its name) and `schema_version(version)`; both standalone, no relations

## Files beside SQLite

```
$GENKI_HOME/
  genki.db  (WAL mode)
  master.key  (0600, if not in env)
  agents/<repoId>/...            see 05: build-<treeSha256>/{agent,build.log}, upload-<binSha256>/agent
  workspaces/<runId>/             transient
  logs/<runId>/<stage>.ndjson     {"n":1,"ts":..,"s":"stdout","l":"..."}
  artifacts/<runId>/<path>
```

## Constraints

- `PRAGMA journal_mode=WAL`, `foreign_keys=ON`, `busy_timeout=5000`
- Single writer goroutine for run/stage status updates; reads are concurrent
- Retention: runs older than `retention_days` (default 30) → files deleted, row kept with `status` + summary
- Migrations: embedded `migrations/NNN_name.sql` via `@GoEmbed`, applied in a transaction at boot
