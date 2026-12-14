-- 004-hearing-pipeline (specs/004-hearing-pipeline/data-model.md). Additive and forward-only; the
-- one drop replaces V1's row status check with a widening that admits VALIDATION_FAILED and keeps
-- every V1 value (constitution Principle VIII). V3 is the one owner of the draft-ownership record and
-- of the VALIDATION_FAILED row status; 002, 005 and 006 take both from here.

ALTER TABLE bulk_resulting_hearing DROP CONSTRAINT bulk_resulting_hearing_status_check;
ALTER TABLE bulk_resulting_hearing ADD CONSTRAINT bulk_resulting_hearing_status_check
    CHECK (status IN ('PENDING', 'IN_PROGRESS', 'UNCONFIRMED', 'SUCCESS', 'SHARED_ELSEWHERE',
                      'NOT_ELIGIBLE', 'DRAFT_IN_PROGRESS', 'CONFLICT', 'SLOTS_UNAVAILABLE',
                      'TECHNICAL_FAILURE', 'NOT_SHARED', 'NOT_TAKEN', 'VALIDATION_FAILED'));

-- Which batch wrote which draft version of a hearing day. No foreign key to the batch: the record
-- outlives the batch row it names.
CREATE TABLE bulk_draft_owner (
    hearing_id       UUID    NOT NULL,
    hearing_day      DATE    NOT NULL,
    version_written  INTEGER NOT NULL CHECK (version_written >= 1),
    bulk_id          UUID    NOT NULL,
    PRIMARY KEY (hearing_id, hearing_day)
);

-- The hearing row as the pipeline's unit of work.
ALTER TABLE bulk_resulting_hearing
    ADD COLUMN claim_owner                TEXT,
    ADD COLUMN claim_token                UUID,
    ADD COLUMN claim_expires_at           TIMESTAMPTZ,
    ADD COLUMN claim_deadline_at          TIMESTAMPTZ,
    ADD COLUMN attempts                   INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN step_started_at            TIMESTAMPTZ,
    ADD COLUMN inflight_slot              SMALLINT REFERENCES bulk_inflight (token_id),
    ADD COLUMN command_correlation_id     TEXT,
    ADD COLUMN share_correlation_ids      TEXT[] NOT NULL DEFAULT '{}',
    ADD COLUMN confirmed_defendant_ids    UUID[] NOT NULL DEFAULT '{}',
    ADD COLUMN repeat_used_correlation_id TEXT,
    ADD COLUMN read_targets               JSONB,
    ADD COLUMN recheck_passed_at          TIMESTAMPTZ;

ALTER TABLE bulk_resulting_hearing ADD CONSTRAINT bulk_resulting_hearing_claim_check
    CHECK ((claim_owner IS NULL AND claim_token IS NULL AND claim_expires_at IS NULL)
        OR (claim_owner IS NOT NULL AND claim_token IS NOT NULL AND claim_expires_at IS NOT NULL));
ALTER TABLE bulk_resulting_hearing ADD CONSTRAINT bulk_resulting_hearing_deadline_check
    CHECK (claim_token IS NULL OR (claim_deadline_at IS NOT NULL AND claim_deadline_at < claim_expires_at));
ALTER TABLE bulk_resulting_hearing ADD CONSTRAINT bulk_resulting_hearing_slot_check
    CHECK (inflight_slot IS NULL OR status IN ('PENDING', 'IN_PROGRESS'));

-- The in-flight slots: token_id is the slot number; hearing_id null means free.
ALTER TABLE bulk_inflight
    ADD COLUMN bulk_id  UUID,
    ADD COLUMN taken_at TIMESTAMPTZ;

ALTER TABLE bulk_inflight ADD CONSTRAINT bulk_inflight_taken_check
    CHECK ((bulk_id IS NULL AND hearing_id IS NULL AND taken_at IS NULL)
        OR (bulk_id IS NOT NULL AND hearing_id IS NOT NULL AND taken_at IS NOT NULL));
ALTER TABLE bulk_inflight ADD CONSTRAINT bulk_inflight_row_fk
    FOREIGN KEY (bulk_id, hearing_id) REFERENCES bulk_resulting_hearing (bulk_id, hearing_id);

CREATE INDEX bulk_resulting_hearing_due_idx
    ON bulk_resulting_hearing (next_attempt_at, bulk_id, hearing_id)
    WHERE status IN ('PENDING', 'IN_PROGRESS');
CREATE INDEX bulk_resulting_hearing_claim_idx
    ON bulk_resulting_hearing (claim_expires_at)
    WHERE claim_token IS NOT NULL;
CREATE UNIQUE INDEX bulk_resulting_hearing_slot_uidx
    ON bulk_resulting_hearing (inflight_slot)
    WHERE inflight_slot IS NOT NULL;
CREATE UNIQUE INDEX bulk_inflight_row_uidx
    ON bulk_inflight (bulk_id, hearing_id)
    WHERE hearing_id IS NOT NULL;
