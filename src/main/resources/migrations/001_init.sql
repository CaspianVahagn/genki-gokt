-- 001_init: full Sentinel schema, spec 11-data-model.md.
-- Conventions: bool = INTEGER 0/1, datetime = INTEGER unix milliseconds (UTC), blobs = BLOB.

CREATE TABLE user (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  username      TEXT    NOT NULL UNIQUE COLLATE NOCASE,
  password_hash TEXT    NOT NULL,
  is_admin      INTEGER NOT NULL DEFAULT 0,
  disabled      INTEGER NOT NULL DEFAULT 0,
  created_at    INTEGER NOT NULL
);

CREATE TABLE api_token (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  user_id       INTEGER NOT NULL REFERENCES user(id),
  token_sha256  TEXT    NOT NULL UNIQUE,
  label         TEXT    NOT NULL DEFAULT '',
  expires_at    INTEGER,
  last_used_at  INTEGER,
  revoked_at    INTEGER
);

CREATE TABLE repo (
  id                     INTEGER PRIMARY KEY AUTOINCREMENT,
  name                   TEXT    NOT NULL UNIQUE,
  url                    TEXT    NOT NULL,
  default_branch         TEXT    NOT NULL DEFAULT 'main',
  pipeline_dir           TEXT    NOT NULL DEFAULT '.genki',
  agent_source           TEXT    NOT NULL DEFAULT 'build' CHECK (agent_source IN ('build', 'upload')),
  pinned_agent_id        INTEGER REFERENCES agent_build(id),
  git_credential_secret  TEXT,
  next_run_number        INTEGER NOT NULL DEFAULT 1,
  allow_concurrent       INTEGER NOT NULL DEFAULT 0,
  run_timeout_s          INTEGER NOT NULL DEFAULT 3600,
  keep_failed_workspace  INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE repo_member (
  repo_id INTEGER NOT NULL REFERENCES repo(id) ON DELETE CASCADE,
  user_id INTEGER NOT NULL REFERENCES user(id) ON DELETE CASCADE,
  role    TEXT    NOT NULL CHECK (role IN ('maintainer', 'viewer')),
  PRIMARY KEY (repo_id, user_id)
);

CREATE TABLE trigger (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  repo_id       INTEGER NOT NULL REFERENCES repo(id) ON DELETE CASCADE,
  kind          TEXT    NOT NULL,
  spec          TEXT    NOT NULL DEFAULT '',
  params_json   TEXT    NOT NULL DEFAULT '{}',
  interval_s    INTEGER,
  last_seen_sha TEXT,
  next_due_at   INTEGER,
  enabled       INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE agent_build (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  repo_id     INTEGER NOT NULL REFERENCES repo(id) ON DELETE CASCADE,
  source      TEXT    NOT NULL CHECK (source IN ('build', 'upload')),
  tree_sha256 TEXT,
  bin_sha256  TEXT,
  path        TEXT,
  status      TEXT    NOT NULL,
  graph_json  TEXT,
  error       TEXT,
  created_at  INTEGER NOT NULL
);

CREATE TABLE run (
  id             INTEGER PRIMARY KEY AUTOINCREMENT,
  repo_id        INTEGER NOT NULL REFERENCES repo(id) ON DELETE CASCADE,
  number         INTEGER NOT NULL,
  agent_build_id INTEGER REFERENCES agent_build(id),
  trigger_id     INTEGER REFERENCES trigger(id) ON DELETE SET NULL,
  started_by     INTEGER REFERENCES user(id) ON DELETE SET NULL,
  rerun_of       INTEGER REFERENCES run(id) ON DELETE SET NULL,
  ref            TEXT,
  commit_sha     TEXT,
  params_json    TEXT    NOT NULL DEFAULT '{}',
  status         TEXT    NOT NULL,
  error          TEXT,
  queued_at      INTEGER NOT NULL,
  started_at     INTEGER,
  finished_at    INTEGER,
  UNIQUE (repo_id, number)
);

CREATE TABLE stage_run (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  run_id      INTEGER NOT NULL REFERENCES run(id) ON DELETE CASCADE,
  name        TEXT    NOT NULL,
  parent_path TEXT    NOT NULL DEFAULT '',
  ord         INTEGER NOT NULL DEFAULT 0,
  status      TEXT    NOT NULL,
  line_count  INTEGER NOT NULL DEFAULT 0,
  log_path    TEXT,
  started_at  INTEGER,
  finished_at INTEGER,
  UNIQUE (run_id, name)
);

CREATE TABLE artifact (
  id     INTEGER PRIMARY KEY AUTOINCREMENT,
  run_id INTEGER NOT NULL REFERENCES run(id) ON DELETE CASCADE,
  path   TEXT    NOT NULL,
  size   INTEGER NOT NULL DEFAULT 0,
  sha256 TEXT    NOT NULL
);

CREATE TABLE input_request (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  run_id      INTEGER NOT NULL REFERENCES run(id) ON DELETE CASCADE,
  stage       TEXT    NOT NULL,
  prompt      TEXT    NOT NULL,
  status      TEXT    NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'approved', 'rejected', 'timeout')),
  answered_by INTEGER REFERENCES user(id),
  answered_at INTEGER
);

CREATE TABLE kek_version (
  version     INTEGER PRIMARY KEY,
  check_value BLOB    NOT NULL,
  current     INTEGER NOT NULL DEFAULT 0,
  created_at  INTEGER NOT NULL
);

CREATE TABLE secret (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  name          TEXT    NOT NULL,
  scope_repo_id INTEGER REFERENCES repo(id) ON DELETE CASCADE,
  ciphertext    BLOB    NOT NULL,
  nonce         BLOB    NOT NULL,
  wrapped_dek   BLOB    NOT NULL,
  kek_version   INTEGER NOT NULL REFERENCES kek_version(version),
  updated_at    INTEGER NOT NULL
);
-- UK (name, scope_repo_id) where NULL = global: SQLite treats NULLs as distinct, so index the scope with a sentinel.
CREATE UNIQUE INDEX secret_name_scope ON secret (name, ifnull(scope_repo_id, 0));

CREATE TABLE secret_binding (
  repo_id   INTEGER NOT NULL REFERENCES repo(id) ON DELETE CASCADE,
  secret_id INTEGER NOT NULL REFERENCES secret(id) ON DELETE CASCADE,
  PRIMARY KEY (repo_id, secret_id)
);

CREATE TABLE data_entry (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  scope_repo_id INTEGER REFERENCES repo(id) ON DELETE CASCADE,
  key           TEXT NOT NULL,
  value         TEXT NOT NULL
);
CREATE UNIQUE INDEX data_entry_key_scope ON data_entry (key, ifnull(scope_repo_id, 0));

CREATE TABLE audit_event (
  id        INTEGER PRIMARY KEY AUTOINCREMENT,
  actor     TEXT    NOT NULL,
  action    TEXT    NOT NULL,
  secret_id INTEGER REFERENCES secret(id) ON DELETE SET NULL,
  outcome   TEXT    NOT NULL,
  at        INTEGER NOT NULL
);

CREATE TABLE plugin_kv (
  plugin TEXT NOT NULL,
  key    TEXT NOT NULL,
  value  TEXT NOT NULL,
  PRIMARY KEY (plugin, key)
);
