-- P9-01: repo-scoped API tokens (spec 07, spec 11 API_TOKEN). repo_id null = a login token; created_at is null for tokens from before P9.
ALTER TABLE api_token ADD COLUMN repo_id INTEGER REFERENCES repo(id) ON DELETE CASCADE;
ALTER TABLE api_token ADD COLUMN created_at INTEGER;
CREATE INDEX api_token_repo ON api_token (repo_id);
