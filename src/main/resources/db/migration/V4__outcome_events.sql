-- 005-outcome-events (specs/005-outcome-events/data-model.md). Additive only: one new table, two
-- nullable columns on the hearing row and one partial index; no check is changed and nothing is
-- dropped, renamed or deleted.

CREATE TABLE bulk_event_inbox (
    event_id              UUID        NOT NULL,
    event_name            TEXT        NOT NULL,
    correlation_id        TEXT        NOT NULL,
    bulk_id               UUID        NOT NULL,
    hearing_id            UUID        NOT NULL,
    hearing_day           DATE        NOT NULL,
    attempt               INTEGER     NOT NULL,
    step                  TEXT        NOT NULL,
    defendant_id          UUID,
    payload_hearing_id    UUID,
    payload_defendant_id  UUID,
    payload_hearing_day   DATE,
    error_type            TEXT,
    error_code            TEXT,
    last_updated_version  INTEGER,
    rules_evaluated       TEXT[],
    state                 TEXT        NOT NULL DEFAULT 'RECEIVED',
    reason                TEXT,
    failure_count         INTEGER     NOT NULL DEFAULT 0,
    next_apply_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    read_claim_token      UUID,
    received_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    applied_at            TIMESTAMPTZ,
    PRIMARY KEY (event_id, event_name),
    CONSTRAINT bulk_event_inbox_name_check CHECK (event_name IN (
        'public.hearing.draft-result-saved',
        'public.hearing.defendant-attendance-updated',
        'public.events.hearing.hearing-resulted-success',
        'public.hearing.manage-results-failed',
        'public.hearing.share-results-failed',
        'public.hearing.results-validation-failed')),
    CONSTRAINT bulk_event_inbox_step_check CHECK (step IN ('save', 'att', 'share')),
    CONSTRAINT bulk_event_inbox_defendant_check
        CHECK ((step = 'att') = (defendant_id IS NOT NULL)),
    CONSTRAINT bulk_event_inbox_state_check CHECK (state IN ('RECEIVED', 'APPLIED', 'ERROR')),
    CONSTRAINT bulk_event_inbox_failure_count_check CHECK (failure_count >= 0),
    CONSTRAINT bulk_event_inbox_error_type_check
        CHECK (error_type IS NULL OR error_type ~ '^[A-Za-z0-9_-]{1,32}$'),
    CONSTRAINT bulk_event_inbox_error_code_check
        CHECK (error_code IS NULL OR error_code ~ '^[A-Za-z0-9_-]{1,32}$'),
    CONSTRAINT bulk_event_inbox_rules_check
        CHECK (rules_evaluated IS NULL OR cardinality(rules_evaluated) <= 50)
);

-- The sweep (RECEIVED, due, in next_apply_at order) and 007's counts by state read only events not
-- yet APPLIED.
CREATE INDEX bulk_event_inbox_unapplied_idx
    ON bulk_event_inbox (state, next_apply_at, event_id, event_name) WHERE state <> 'APPLIED';

ALTER TABLE bulk_resulting_hearing
    ADD COLUMN first_unconfirmed_at TIMESTAMPTZ,
    ADD COLUMN last_unconfirmed_at  TIMESTAMPTZ;
