-- Reconcile (006): resume marker, give-up and its checks, the job lease and the run cutoff.
ALTER TABLE bulk_resulting_hearing
    ADD COLUMN resumed_at         TIMESTAMPTZ,
    ADD COLUMN given_up_at        TIMESTAMPTZ,
    ADD COLUMN give_up_check      TEXT,
    ADD COLUMN give_up_checked_at TIMESTAMPTZ,
    ADD CONSTRAINT bulk_resulting_hearing_give_up_check_check
        CHECK (give_up_check IS NULL OR give_up_check IN
               ('UNVERIFIED', 'VERIFIED', 'CORRECTED', 'EXPIRED'));

-- Unverified give-ups, least recently checked first.
CREATE INDEX bulk_resulting_hearing_give_up_check_idx
    ON bulk_resulting_hearing (give_up_checked_at)
    WHERE give_up_check = 'UNVERIFIED';

-- The UNCONFIRMED set. The run orders it by deadline itself (see Timing), not by this index.
CREATE INDEX bulk_resulting_hearing_unconfirmed_idx
    ON bulk_resulting_hearing (bulk_id, hearing_id)
    WHERE status = 'UNCONFIRMED';

-- The job lease. Layout compatible with a ShedLock JDBC table; written only by the service's SQL.
CREATE TABLE bulk_job_lock (
    name       VARCHAR(64)  NOT NULL PRIMARY KEY,
    lock_until TIMESTAMPTZ  NOT NULL,
    locked_at  TIMESTAMPTZ  NOT NULL,
    locked_by  VARCHAR(255) NOT NULL
);

-- Pre-commit cutoff check: a transaction that set bulkresulting.run_cutoff is refused if its
-- commit starts after it (a check before the commit record, not a commit deadline; see plan).
CREATE FUNCTION bulk_reconcile_cutoff_check() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF clock_timestamp() >= current_setting('bulkresulting.run_cutoff')::timestamptz THEN
        RAISE EXCEPTION 'reconcile run cut off' USING ERRCODE = 'BR001';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER bulk_resulting_hearing_run_cutoff
    AFTER UPDATE ON bulk_resulting_hearing
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (COALESCE(current_setting('bulkresulting.run_cutoff', true), '') <> '')
    EXECUTE FUNCTION bulk_reconcile_cutoff_check();

CREATE CONSTRAINT TRIGGER bulk_inflight_run_cutoff
    AFTER UPDATE ON bulk_inflight
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (COALESCE(current_setting('bulkresulting.run_cutoff', true), '') <> '')
    EXECUTE FUNCTION bulk_reconcile_cutoff_check();
