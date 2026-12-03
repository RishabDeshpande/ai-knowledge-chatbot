-- V3: claim-level evidence verification (Phase 2). Additive only: nullable columns, existing rows untouched.
-- Matches the schema Hibernate derives from UsageRecord / EvalResult (checked by SchemaMigrationTest).

ALTER TABLE usage_record ADD COLUMN verification_status VARCHAR(30);
ALTER TABLE usage_record ADD COLUMN claims_total INTEGER;
ALTER TABLE usage_record ADD COLUMN claims_supported INTEGER;
ALTER TABLE usage_record ADD COLUMN claims_flagged INTEGER;

ALTER TABLE eval_result ADD COLUMN verification_status VARCHAR(30);
ALTER TABLE eval_result ADD COLUMN verification_json TEXT;

ALTER TABLE chat_message ADD COLUMN verification_json TEXT;
