# Data Model: Hearing outcome events for bulk resulting

This feature adds one table (`bulk_event_inbox`, the kept events) and two columns on the hearing row,
in the forward-only migration `V4__outcome_events.sql`. It writes the hearing row, the in-flight
slot, the draft-ownership record and the batch, all created by earlier migrations (V1, 003's V2,
004's V3). Statuses and codes are stored as text, as in V1. The hearing-row columns and transitions
are those of 004's [row contract](../004-hearing-pipeline/contracts/row-contract.md), which is the
seam between 004, this feature and 006.

## Migration V4 (`V4__outcome_events.sql`)

Additive only (Principle VIII): one new table, two nullable columns on the hearing row, one partial index. No check
constraint is changed; nothing is dropped, renamed or deleted. The previous release ignores all of
it, so old and new instances can run together during a rolling deploy.

```sql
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

-- The sweep (RECEIVED, due, in next_apply_at order) and 007's counts by state (RECEIVED, ERROR)
-- read only events not yet APPLIED.
CREATE INDEX bulk_event_inbox_unapplied_idx
    ON bulk_event_inbox (state, next_apply_at, event_id, event_name) WHERE state <> 'APPLIED';

ALTER TABLE bulk_resulting_hearing
    ADD COLUMN first_unconfirmed_at TIMESTAMPTZ,
    ADD COLUMN last_unconfirmed_at  TIMESTAMPTZ;
```

No foreign key from the inbox to the batch: a kept event outlives nothing it names (no purge until
retention is specified), and a key would add a lock on the batch row to every receipt.

## `bulk_event_inbox` (kept events)

One row per kept event. Never deleted by this feature.

| Column | Type | Written | Meaning |
|---|---|---|---|
| `event_id`, `event_name` | UUID, text | receipt | `_metadata.id` and `_metadata.name` of the envelope. The pair is the key: a redelivery or a replay from the dead-letter queue finds it and is acknowledged with no effect |
| `correlation_id` | text | receipt | `_metadata.correlation.client` as received, in the bulk format. Used for matching only; never logged |
| `bulk_id`, `hearing_id`, `hearing_day`, `attempt`, `step`, `defendant_id` | | receipt | The parts of the correlation id. `defendant_id` only for `att` |
| `payload_hearing_id`, `payload_defendant_id`, `payload_hearing_day` | | receipt | Read from the payload where the event carries them, to check the payload agrees with the correlation id |
| `error_type`, `error_code` | text | receipt | `manage-results-failed` only: `error.type` (`STATE` or `VERSION`) and `error.code` (a string such as `"101"`). Missing, empty or not a JSON string: the event is ERROR (`MALFORMED_PAYLOAD`). Any non-empty string is accepted and judged (a pair not mapped is TECHNICAL_FAILURE, FR-012); it is stored only when it matches `^[A-Za-z0-9_-]{1,32}$`, otherwise it is judged the same and left null, so free text never reaches the store or the detail |
| `last_updated_version` | integer | receipt | `manage-results-failed` only, when present. Support information; not used to decide |
| `rules_evaluated` | text[] | receipt | `results-validation-failed` only: the rule ids evaluated, when present. Support information: stored only when it is an array of at most 50 strings each matching `^[A-Za-z0-9_.-]{1,64}$`; otherwise null (never ERROR) |
| `state` | text | receipt, application | RECEIVED, APPLIED or ERROR (below) |
| `reason` | text | application | A bounded code (below). Never a payload value or exception text |
| `failure_count` | integer | failure counter | Failed applications, counted durably across restarts and instances |
| `next_apply_at` | timestamptz | receipt, application, failure counter | When the event may next be taken: `now()` at receipt; moved one sweep interval on whenever it is left RECEIVED (waiting, a counted failure), and `read-claim` on when claimed for a 207 read. The sweep takes due events in `next_apply_at`, `event_id`, `event_name` order |
| `read_claim_token` | UUID | application | Set when the event is claimed for a STATE "207" read; the recording transaction applies only with this token. Cleared when the event leaves RECEIVED |
| `received_at`, `applied_at` | timestamptz | receipt, application | Database clock |

Never stored (FR-008, Principle VII): the payload as received, `error.reason`, the `info` /
`metaData` user names, `userId`, `amendedByUserId`, validator messages, `errors`, `warnings`,
offence titles, and any other field.

### Kept-event states

| From | To | When | `reason` |
|---|---|---|---|
| (none) | RECEIVED | The receipt commits | null |
| RECEIVED | RECEIVED | The event names a command the row has not yet recorded as sent and the row is not final (FR-005); not a failure; `next_apply_at` + sweep interval | `AWAITING_COMMAND` |
| RECEIVED | RECEIVED | A STATE "207" needs the shared-results read; `read_claim_token` set, `next_apply_at` + `read-claim` | `READ_CLAIMED` |
| RECEIVED | RECEIVED | An application failed; `failure_count` + 1 below the limit; `next_apply_at` + sweep interval. Counted only while the failed application still holds the event: under its read claim's token, or with none while the event is due (never over a live claim, a wait or a back-off written since) | `APPLY_FAILED` (or `DATABASE_UNAVAILABLE`) |
| RECEIVED | APPLIED | The application committed with a change to the row | `CHANGED` |
| RECEIVED | APPLIED | Judged with no change | `NOT_AN_ANSWER`, `ROW_FINAL`, `ROW_PARKED`, `ROW_MOVED_ON`, `COMMAND_NOT_SENT`, `ALREADY_RECORDED` |
| RECEIVED | ERROR | Payload missing a required field or malformed | `MALFORMED_PAYLOAD` |
| RECEIVED | ERROR | Payload disagrees with the correlation id | `PAYLOAD_MISMATCH` |
| RECEIVED | ERROR | `failure_count` reaches the limit (5) | `FAILED_REPEATEDLY` |

APPLIED and ERROR are final. ERROR is logged once at WARN, by the transaction that writes it.

### Required payload fields

| Event | Fields read | Required |
|---|---|---|
| `public.hearing.draft-result-saved` | `hearingId` | `hearingId` |
| `public.hearing.defendant-attendance-updated` | `hearingId`, `defendantId`, `attendanceDay.day` | `hearingId`, `defendantId` |
| `public.events.hearing.hearing-resulted-success` | `hearingId` when present | none (the payload may be empty) |
| `public.hearing.manage-results-failed` | `hearingId`, `error.type`, `error.code`, `info.hearingDay`, `info.lastUpdatedVersion` (`metaData.*` when `info` is absent) | `hearingId`, `error.type`, `error.code` |
| `public.hearing.share-results-failed` | `hearingId` | `hearingId` |
| `public.hearing.results-validation-failed` | `hearingId`, `hearingDay`, `rulesEvaluated` | `hearingId` |

A required field missing, or any field read that is malformed (not a UUID, not an ISO date, not an
integer; `error.type` or `error.code` empty or not a string), makes the event ERROR
`MALFORMED_PAYLOAD`. A hearing id, hearing day or defendant id in the
payload that differs from the correlation id's makes it ERROR `PAYLOAD_MISMATCH`.

## `bulk_resulting_hearing` (hearing row): what this feature reads and writes

| Column | Origin | Read | Written here |
|---|---|---|---|
| `status` | V1; VALIDATION_FAILED admitted by V3 (004) | yes | SUCCESS, SHARED_ELSEWHERE, NOT_ELIGIBLE, TECHNICAL_FAILURE, VALIDATION_FAILED, UNCONFIRMED; IN_PROGRESS on a late confirmation (FR-017) |
| `step`, `pending_defendant_id`, `version_read`, `attempt` | V1 | yes | `step` = DRAFT_SAVED on a confirmed save; `pending_defendant_id` cleared on a confirmed attendance. `attempt` never |
| `command_correlation_id`, `share_correlation_ids` (the shares that may have been sent), `read_targets` (defendant ids in order; offence ids for the 207 read), `confirmed_defendant_ids` | V3 | yes | the confirmed defendant is appended to `confirmed_defendant_ids`; nothing else. `share_correlation_ids` and `command_correlation_id` are never erased (FR-021). V1's `current_correlation_id` is unused |
| `row_version` | V1 | yes | + 1 on every change (compare-and-set) |
| `claim_owner`, `claim_token`, `claim_expires_at` | V3 | no | cleared on every change |
| `attempts`, `step_started_at` | V3 | no | on a confirmation only: `attempts` = 0, `step_started_at` NULL (the confirmed command's budget ends; the next command's (b) starts a new one, 004's row contract) |
| `repeat_used_correlation_id`, `recheck_passed_at` (written only by 004's read recorded and back-off, never read, since the access re-check was removed: 004 FR-018 and FR-045, dev team decision, 23 Dec 2026; the column stays, Principle VIII) | V3 | `repeat_used_correlation_id` (recorded as sent) | never |
| `next_attempt_at` (due time) | V2 | no | `now()` on a confirmation; null on a move to final or UNCONFIRMED |
| `inflight_slot` | V3 | yes | cleared when the slot is freed |
| `failure_code`, `failure_detail` | V1 | yes | set per the outcome table; cleared on a confirmation and on a late success |
| `shared_by`, `shared_at` | V1 | no | who shared the hearing and when, for SUCCESS and SHARED_ELSEWHERE (dev team decision, 22 Dec 2026; replaces the 21 Dec 2026 rule that a late success clears them). A share success, in time or late: `shared_by` = the batch's `created_by` (bulk shares as the submitter), `shared_at` = the kept event's `received_at` (the envelope's `_metadata.createdAt` is not stored). A STATE "207" read: SUCCESS with the batch's `created_by` and `shared_at` the start of the latest shared date of this batch's lines; SHARED_ELSEWHERE with the first shared line's sharer where hearing gives it and `shared_at` the start of the latest shared date of every line; each start of day Europe/London. A late success over SHARED_ELSEWHERE or a failure writes the share success's values; nothing is cleared |
| `first_unconfirmed_at`, `last_unconfirmed_at` | **V4** | yes | on every park or late move to UNCONFIRMED: `last` = now, `first` = now if null. Kept on a later confirmation |
| `updated_at` | V1 | no | `now()` on every change this feature makes (004's row contract) |

The column names owned by V2 and V3 are the ones 003's and 004's data models fix; the transitions
written here are the "Save confirmed", "Attendance confirmed" and "Final or UNCONFIRMED" rows of
004's row contract, plus the late success and late answer it admits.

**Failure codes written here**: CONFLICT_PENDING, ALL_TARGETS_SHARED_PENDING (UNCONFIRMED parks);
SAVE_RESULTS_NOT_PERMITTED, SHARE_NOT_PERMITTED, HEARING_LOCKED, SHARE_RESULTS_FAILED, NOT_PERMITTED
(NOT_ELIGIBLE); UNRECOGNISED_HEARING_ERROR, REQUEST_REJECTED (TECHNICAL_FAILURE); RESULTS_VALIDATION_FAILED
(VALIDATION_FAILED). None for SUCCESS and SHARED_ELSEWHERE. An UNCONFIRMED row with a null
`failure_code` is an expired wait (006), not a park. A row parked ALL_TARGETS_SHARED_PENDING ends
SUCCESS or SHARED_ELSEWHERE: 006's give-up of one whose lines it cannot attribute writes
SHARED_ELSEWHERE with `failure_code` UNATTRIBUTED (a done hearing in the roll-up, no label), never
NOT_SHARED; a share success still turns it SUCCESS.

**`failure_detail`**: non-identifying facts only, as `key=value` pairs from a fixed set: `step`,
`attempt`, `event` (the short event name), and for UNRECOGNISED_HEARING_ERROR hearing's `type` and
`code` as stored on the kept event; for the STATE "207" read, `dependency=hearing`, `status` or
`kind`.

## Rule order for applying a kept event

Judged against the row as it stands in the applying transaction; the first matching rule wins.
"The command" is the one the event's correlation id names. "Recorded as sent" means the row's
durable record shows it was sent (004's row contract, Send boundary and uncertain sends): the
command `command_correlation_id` names while its step is that command's sent step (whatever the
status), and an attendance whose id is `repeat_used_correlation_id`; in the current attempt, a save
or attendance already recorded as confirmed; attempt 1's save once the row is in a later attempt
(006 resumes a row at most once, so the later attempt is 2 and attempt 1, which always sent its save, is
its only earlier attempt); and a share of any attempt exactly when its id is in `share_correlation_ids` (004 appends it at the
share's (b) and removes it only when that share is shown not sent, so the array holds the shares
that may have reached hearing).

| # | Condition | Result |
|---|---|---|
| 1 | Required field missing or malformed | ERROR `MALFORMED_PAYLOAD` |
| 2 | Payload hearing id, hearing day or defendant disagrees with the correlation id | ERROR `PAYLOAD_MISMATCH` |
| 3 | The event does not answer the step named (table below), or is an attendance answer for a defendant not among the row's `read_targets` once the row is read (bulk sends attendance only for a defendant it read) | APPLIED `NOT_AN_ANSWER` |
| 4 | Not recorded as sent, and the row is final or parked | APPLIED `ROW_FINAL` / `ROW_PARKED` |
| 5 | Not recorded as sent, and the row has moved past the command (earlier attempt, or earlier in the attempt's order save → each defendant's attendance in the order of `read_targets` → share), or `command_correlation_id` is the command's but its step no longer shows it sent (004 rolled an unsent try back) | APPLIED `ROW_MOVED_ON` / `COMMAND_NOT_SENT` |
| 6 | Not recorded as sent, otherwise | stays RECEIVED `AWAITING_COMMAND`; the sweep judges it again |
| 7 | Share success for a recorded share | SUCCESS (FR-016) unless already SUCCESS (`ALREADY_RECORDED`), with `shared_by` = the batch's `created_by` and `shared_at` = the kept event's `received_at` |
| 8 | STATE "207" for a recorded share | the 207 rule (below) |
| 9 | Draft-saved for the recorded save | write the ownership record unless the row is SUCCESS or SHARED_ELSEWHERE, then rules 10 to 12. Attempt 1's save, on a row in its resumed attempt (one resume at most), is judged the same way, at the same version (`version_read` + 1); where the row is still at its own resent save (stepped back to READ and waiting by rule 11's statuses; or at DRAFT_SENT under this attempt's save id, waiting, or parked CONFLICT_PENDING by that resend's VERSION 101 or 102), it is the save confirmation of the outcome table (step DRAFT_SAVED), since hearing refused the resend only because the earlier save had landed; any other park stays parked |
| 10 | Row final or parked | APPLIED `ROW_FINAL` / `ROW_PARKED`, no row change (except rule 9's confirmation of a resent save parked CONFLICT_PENDING) |
| 11 | Row waiting on this command: IN_PROGRESS, or UNCONFIRMED with no park code; step is the command's sent step (for attendance, `pending_defendant_id` is this defendant); `command_correlation_id` is the command's | apply the outcome table |
| 12 | Otherwise (answer already recorded, row moved on) | APPLIED `ROW_MOVED_ON` |

**Which event answers which step**: `save` — draft-result-saved, manage-results-failed; `att` —
defendant-attendance-updated; `share` — hearing-resulted-success, manage-results-failed,
share-results-failed, results-validation-failed.

### Outcome table (rule 11)

| Step | Event | Rejection | Row becomes |
|---|---|---|---|
| save | draft-result-saved | | step DRAFT_SAVED; IN_PROGRESS; due now |
| att | defendant-attendance-updated | | defendant added to the confirmed set; no defendant awaited; IN_PROGRESS; due now |
| save, share | manage-results-failed | VERSION "101", "102" | UNCONFIRMED, CONFLICT_PENDING (park) |
| save, share | manage-results-failed | STATE "201" / "202" / "206" | NOT_ELIGIBLE, SAVE_RESULTS_NOT_PERMITTED / SHARE_NOT_PERMITTED / HEARING_LOCKED |
| save | manage-results-failed | STATE "207" | TECHNICAL_FAILURE, UNRECOGNISED_HEARING_ERROR (a 207 answers only a share) |
| save, share | manage-results-failed | any other pair of non-empty strings | TECHNICAL_FAILURE, UNRECOGNISED_HEARING_ERROR, detail keeps type and code when stored |
| share | share-results-failed | | NOT_ELIGIBLE, SHARE_RESULTS_FAILED |
| share | results-validation-failed | | VALIDATION_FAILED, RESULTS_VALIDATION_FAILED (draft left in place) |

A confirmation clears the failure code and detail and the claim, and sets `attempts` to 0 and
`step_started_at` to NULL; on an UNCONFIRMED row (an expired
wait, FR-017) it moves the row to IN_PROGRESS with no slot, and 004's poller takes one when it next
runs the row. First-UNCONFIRMED time is kept.

### The STATE "207" rule (rule 8)

| Row as found | Result |
|---|---|
| Any final status, or UNCONFIRMED with ALL_TARGETS_SHARED_PENDING | APPLIED `ROW_FINAL` / `ROW_PARKED`; no read |
| Otherwise (IN_PROGRESS in the share's attempt or a later one; UNCONFIRMED with or without CONFLICT_PENDING) | read the day's shared results as the submitter, then: |
| — shared on every offence in the row's `read_targets`, with one or more of this batch's line ids for the hearing (each shared line's `resultLineId` checked by 004's `ResultLineIds` with its `offenceId`, this `bulkId` and hearing, and the batch's template line count) | SUCCESS, `shared_by` the batch's `created_by`, `shared_at` the start of the latest shared date of this batch's lines (Europe/London) |
| — shared on every offence in `read_targets`, none of the lines this batch's | SHARED_ELSEWHERE, `shared_by` and `shared_at` where hearing gives them |
| — shared on only some offences in `read_targets` (partly shared) | UNCONFIRMED, ALL_TARGETS_SHARED_PENDING (as a lagging read) |
| — 401 or 403 | NOT_ELIGIBLE, NOT_PERMITTED |
| — 400, 404, 409, 415 or another 4xx | TECHNICAL_FAILURE, REQUEST_REJECTED |
| — timeout, refused or reset connection, 408, 429, 5xx, unreadable 2xx, or no line shown shared | UNCONFIRMED, ALL_TARGETS_SHARED_PENDING (replacing CONFLICT_PENDING; a resumed attempt stops here) |

"Shared", "partly shared" and "this batch's lines" are 004's shared-day rule (row contract) and
result line ids, reused unchanged. The park ALL_TARGETS_SHARED_PENDING rests on the 207 itself:
bulk's share carries a line for every offence in `read_targets` and no other (004 FR-023), and
hearing answers 207 only when every offence in the command is already shared for the day, so the
park records full coverage of the row's targets even when the read lags (row contract,
Shared-day rule).
The read is made with no transaction open, under the kept event's read claim; the outcome is then
written by compare-and-set only while the event is RECEIVED with that claim token, and a lost
compare-and-set is judged again with the same answer (no second read). A claim that no longer
matches (it expired and another application took the event) writes nothing.

## Effects of a change, in one transaction

Lock order (the same as 004 and 006): kept-event row, batch row (only when the change is to a final
status), in-flight slot, hearing row, then the draft-ownership record.

| Change | Slot | Claim, due | Batch | Ownership record |
|---|---|---|---|---|
| Confirmation | kept (none on a late one) | cleared, due now | none | draft-saved: upsert |
| Park (UNCONFIRMED) | freed | cleared, not due | none (still in flight) | draft-saved on a parked row: upsert |
| Final status | freed | cleared, not due | counts and status recomputed by 004's roll-up rule | none |
| Late success on a final row | none held | already none | recomputed (a COMPLETED, PARTIAL or FAILED batch included) | none |

**Slot release**: 004's predicate, in the same transaction as the row change:
`UPDATE bulk_inflight SET hearing_id = NULL, bulk_id = NULL, taken_at = NULL WHERE token_id = :slot
AND hearing_id = :hearingId AND bulk_id = :bulkId`, where `:slot` is the row's `inflight_slot`; the
row's `inflight_slot` is then cleared. The `bulk_id` term stops a late change to an older batch's
row freeing the same numbered slot when a later batch holds it for the same hearing. Never another
row's slot.

**Hearing-row change**: `UPDATE … WHERE bulk_id = ? AND hearing_id = ? AND row_version = ?`. Zero
rows updated is a lost compare-and-set: the transaction is rolled back and the event judged again
from a fresh read (up to 5 times, then counted as a failed application).

## `bulk_draft_owner` (draft-ownership record)

Created by 004's V3, with the VALIDATION_FAILED widening of V1's hearing-row status check; the DDL
there is this one. The table this feature, 004, 006 and 002's search use:

```sql
CREATE TABLE bulk_draft_owner (
    hearing_id       UUID    NOT NULL,
    hearing_day      DATE    NOT NULL,
    version_written  INTEGER NOT NULL CHECK (version_written >= 1),
    bulk_id          UUID    NOT NULL,
    PRIMARY KEY (hearing_id, hearing_day)
);
```

No foreign key to `bulk_resulting`: the record is kept until the hearing day is shared or its draft
version moves on, independent of the retention of batch detail, so it must outlive the batch row
it names.

Written here on a draft-saved for the recorded save, unless the row is SUCCESS or SHARED_ELSEWHERE:

```sql
INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
VALUES (?, ?, ?, ?)
ON CONFLICT (hearing_id, hearing_day) DO UPDATE
   SET version_written = EXCLUDED.version_written, bulk_id = EXCLUDED.bulk_id
 WHERE bulk_draft_owner.version_written <= EXCLUDED.version_written;
```

`version_written` = the row's `version_read` + 1 (the save's version).

An earlier attempt's draft-saved, answered once the row is in a later attempt, writes the record at the
same version: a resumed attempt never reads the draft again (006, TA decision, 21 Dec 2026: a resume
restarts at the step where the row stopped, and a save never confirmed is resent by stepping back to
READ in a new attempt, keeping `version_read` and `read_targets`), so `version_read` is never
rewritten and `version_read` + 1 names exactly the draft the earlier save wrote. Every save the row
sends is made at `version_read`, so hearing accepts at most one of them.

Accepted trade-off of unparking a resent save's CONFLICT_PENDING: if a clerk saved the draft after
attempt 1's save landed, the row confirmed by attempt 1's draft-saved may send attendance before its
share is refused 102 and parks again. Ownership stays correct (the record names `version_read` + 1,
and search's exact-version check hides the clerk's newer draft), and `first_unconfirmed_at` is kept.

## `bulk_resulting` (batch)

Read at intake (status, hearing date), at the 207 read (submitter `created_by`, template line
count) and on a share success (`created_by`, written as the row's `shared_by`). Written only by the roll-up of 004 (counts and COMPLETED, PARTIAL or FAILED) inside a final
change. A REFUSED batch is never read past intake and never rolled up.

## Configuration

| Property | Env | Default | Rule (checked at start-up; the service refuses to start, naming the setting) |
|---|---|---|---|
| `bulkresulting.events.enabled` | `BULK_EVENTS_ENABLED` | `false` | Starts the listener container. Set `true` in an environment once its broker access exists, and in the tests that start the embedded broker. With `false` no connection to the broker is attempted, so suites and local runs without a broker (001's tests, `docker compose up -d postgres wiremock`) are unaffected |
| `bulkresulting.events.sweep-interval` | `BULK_EVENTS_SWEEP_INTERVAL` | `1m` | positive |
| `bulkresulting.events.max-failed-applications` | `BULK_EVENTS_MAX_FAILED_APPLICATIONS` | `5` | ≥ 1 |
| `bulkresulting.events.sweep-batch-size` | `BULK_EVENTS_SWEEP_BATCH_SIZE` | `100` | ≥ 1 |
| `bulkresulting.events.applier-parallelism` | `BULK_EVENTS_APPLIER_PARALLELISM` | `4` | ≥ 1 |
| `bulkresulting.events.applier-queue-capacity` | `BULK_EVENTS_APPLIER_QUEUE_CAPACITY` | `1000` | ≥ 1; a kept event handed over when the queue is full is left to the sweep |
| `bulkresulting.events.redelivery-pause-cap` | `BULK_EVENTS_REDELIVERY_PAUSE_CAP` | `30s` | positive |
| `bulkresulting.events.read-claim` | `BULK_EVENTS_READ_CLAIM` | `1m` | greater than 004's connect plus read timeout |
| `bulkresulting.events.lock-timeout` | `BULK_EVENTS_LOCK_TIMEOUT` | `2s` | at least 1ms; each of 005's transactions' transaction-local `lock_timeout` |
| `bulkresulting.events.idle-in-transaction-timeout` | `BULK_EVENTS_IDLE_IN_TRANSACTION_TIMEOUT` | `10s` | at least 1ms; each of 005's transactions' transaction-local `idle_in_transaction_session_timeout` |
| `spring.datasource.hikari.maximum-pool-size` | `BULK_DB_MAX_POOL_SIZE` | `20` | the most database connections, shared by 004's pipeline workers, this feature's applier workers, sweep and listener, and the requests; Hikari's own default (10) is not relied on |
| `spring.artemis.broker-url`, `.user`, `.password` | `ARTEMIS_BROKER_URL`, `ARTEMIS_USER`, `ARTEMIS_PASSWORD` | none | set in each environment from Key Vault through the CSI driver; required only when the listener is enabled. With `bulkresulting.events.enabled` true and `spring.artemis.mode` native, a blank broker URL refuses start-up, naming the setting |

The topic (`public.event`), subscription name and selector are constants in code, pinned by a test,
because changing either abandons the waiting events (FR-001).
