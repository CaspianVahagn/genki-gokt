-- P5-02: the failure log and backoff of a trigger (spec 04 "Trigger details", spec 11 TRIGGER).
ALTER TABLE trigger ADD COLUMN last_error TEXT    NOT NULL DEFAULT '';
ALTER TABLE trigger ADD COLUMN fail_count INTEGER NOT NULL DEFAULT 0;
