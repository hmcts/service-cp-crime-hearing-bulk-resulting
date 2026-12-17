-- 003-batch-submit: what the submit writes (specs/003-batch-submit/data-model.md). Additive and
-- forward-only; the one drop replaces V1's batch status check with a widening that keeps every V1
-- value (constitution Principle VIII).

-- The batch's one hearing date. V1's hearing_day is kept, NOT NULL, and written equal to it.
ALTER TABLE bulk_resulting ADD COLUMN hearing_date DATE;
UPDATE bulk_resulting SET hearing_date = hearing_day WHERE hearing_date IS NULL;
ALTER TABLE bulk_resulting ALTER COLUMN hearing_date SET NOT NULL;
-- 002 reads hearing_day and 004 to 007 read hearing_date: the two never differ.
ALTER TABLE bulk_resulting ADD CONSTRAINT bulk_resulting_hearing_date_check
    CHECK (hearing_date = hearing_day);

-- The template check mode in force at submit. Rows written before V2 take the code default.
ALTER TABLE bulk_resulting ADD COLUMN template_validation_mode TEXT;
UPDATE bulk_resulting SET template_validation_mode = 'enforce' WHERE template_validation_mode IS NULL;
ALTER TABLE bulk_resulting ALTER COLUMN template_validation_mode SET NOT NULL;
ALTER TABLE bulk_resulting ADD CONSTRAINT bulk_resulting_template_validation_mode_check
    CHECK (template_validation_mode IN ('enforce', 'log-only', 'off'));

-- The telemetry reference used in place of a withheld bulkId; null when the bulkId may be logged.
ALTER TABLE bulk_resulting ADD COLUMN batch_ref UUID;
CREATE UNIQUE INDEX bulk_resulting_batch_ref_uidx ON bulk_resulting (batch_ref)
    WHERE batch_ref IS NOT NULL;

-- REFUSED: a submit that took no hearing. A widening of V1's check: every V1 value is kept.
ALTER TABLE bulk_resulting DROP CONSTRAINT bulk_resulting_status_check;
ALTER TABLE bulk_resulting ADD CONSTRAINT bulk_resulting_status_check
    CHECK (status IN ('IN_PROGRESS', 'COMPLETED', 'PARTIAL', 'FAILED', 'REFUSED'));

-- When the row is next due; null when it is not (NOT_TAKEN, and the moves later slices make).
ALTER TABLE bulk_resulting_hearing ADD COLUMN next_attempt_at TIMESTAMPTZ;
