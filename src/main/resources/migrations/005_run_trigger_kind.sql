-- P6-01: a run started by a plugin TriggerSource has no trigger row; its source is recorded as `plugin:<kind>` (spec 04, spec 11 RUN).
ALTER TABLE run ADD COLUMN trigger_kind TEXT NOT NULL DEFAULT '';
