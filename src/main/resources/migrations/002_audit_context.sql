-- 002_audit_context: audit rows keep the secret name (secret_id is nulled when the secret is deleted) and the repo they concern.
-- repo_id has no foreign key: the trail outlives the repo.
ALTER TABLE audit_event ADD COLUMN secret_name TEXT NOT NULL DEFAULT '';
ALTER TABLE audit_event ADD COLUMN repo_id INTEGER;
