-- 003_input_cancelled: an input request that was open when its run was cancelled ends 'cancelled' (the CHECK of 001 did not allow it).
-- SQLite cannot alter a CHECK: the table is rebuilt (nothing references input_request).
CREATE TABLE input_request_new (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  run_id      INTEGER NOT NULL REFERENCES run(id) ON DELETE CASCADE,
  stage       TEXT    NOT NULL,
  prompt      TEXT    NOT NULL,
  status      TEXT    NOT NULL DEFAULT 'open' CHECK (status IN ('open', 'approved', 'rejected', 'timeout', 'cancelled')),
  answered_by INTEGER REFERENCES user(id),
  answered_at INTEGER
);
INSERT INTO input_request_new (id, run_id, stage, prompt, status, answered_by, answered_at)
  SELECT id, run_id, stage, prompt, status, answered_by, answered_at FROM input_request;
DROP TABLE input_request;
ALTER TABLE input_request_new RENAME TO input_request;
CREATE INDEX input_request_run ON input_request (run_id, status);
