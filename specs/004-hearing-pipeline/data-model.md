# Data Model: Per-hearing pipeline

Builds on V1 (batch store) and V2 (003-batch-submit: `bulk_resulting.hearing_date`, `batch_ref`,
REFUSED batch status, `bulk_resulting_hearing.next_attempt_at`). This feature adds
**V3__hearing_pipeline.sql**: additive and forward-only; its one drop replaces V1's row status check
with a widening (Principle VIII); nothing renamed or retyped.

V3 also creates the two things 002's FR-023 needs: the draft-ownership record and the
VALIDATION_FAILED row status. V3 is their one owner: 003's V2
leaves both out, 002 ships no migration and its ownership read depends on V3 being applied (002's
code may be built first behind that dependency), 004 is the first feature that reads the record,
and 005 and 006 take both from here with this DDL.

## V3: prerequisites

```sql
ALTER TABLE bulk_resulting_hearing DROP CONSTRAINT bulk_resulting_hearing_status_check;
ALTER TABLE bulk_resulting_hearing ADD CONSTRAINT bulk_resulting_hearing_status_check
    CHECK (status IN ('PENDING', 'IN_PROGRESS', 'UNCONFIRMED', 'SUCCESS', 'SHARED_ELSEWHERE',
                      'NOT_ELIGIBLE', 'DRAFT_IN_PROGRESS', 'CONFLICT', 'SLOTS_UNAVAILABLE',
                      'TECHNICAL_FAILURE', 'NOT_SHARED', 'NOT_TAKEN', 'VALIDATION_FAILED'));

CREATE TABLE bulk_draft_owner (
    hearing_id       UUID    NOT NULL,
    hearing_day      DATE    NOT NULL,
    version_written  INTEGER NOT NULL CHECK (version_written >= 1),
    bulk_id          UUID    NOT NULL,
    PRIMARY KEY (hearing_id, hearing_day)
);
```

Column names are those 005 and 006 use. `hearing_day` is the batch's `hearing_date`. No foreign key
to `bulk_resulting`: the record is kept until the hearing day is shared or its draft version moves
on, independent of how long batch detail is retained, so it must outlive the batch row it names and
never block a later purge of batches.

## V3: `bulk_resulting_hearing` (new columns)

| Column | Type | Null / default | Meaning |
|---|---|---|---|
| `claim_owner` | TEXT | null | Instance holding the execution claim |
| `claim_token` | UUID | null | New per claim; every worker write checks it |
| `claim_expires_at` | TIMESTAMPTZ | null | DB `clock_timestamp()` + claim length (2 min); claimable again after it |
| `claim_deadline_at` | TIMESTAMPTZ | null | DB `clock_timestamp()` + processing deadline (90 s), set in the claim; every worker write requires `claim_deadline_at > clock_timestamp()` |
| `attempts` | INTEGER | NOT NULL 0 | Tries of the current step (back-off) |
| `step_started_at` | TIMESTAMPTZ | null | Start of the current step (15-minute budget) |
| `inflight_slot` | SMALLINT | null, FK `bulk_inflight (token_id)` | Slot held. Cleared in the same transaction as every release of that slot, by any writer (004, 005, 006) |
| `command_correlation_id` | TEXT | null | Correlation id of the current command (`bulkId:hearingId:hearingDay:attempt:step[:defendantId]`) |
| `share_correlation_ids` | TEXT[] | NOT NULL `'{}'` | Every share id that may have reached hearing, all attempts: appended (if absent) by the share's (b), removed only by that share's not-sent rollback, otherwise never cleared, final rows included (late success, 005 FR-016) |
| `confirmed_defendant_ids` | UUID[] | NOT NULL `'{}'` | Attendance confirmed (written by 005; kept across 006's resume, so a resumed attempt sends attendance only for the defendants not yet confirmed) |
| `repeat_used_correlation_id` | TEXT | null | Attendance-repeat marker |
| `read_targets` | JSONB | null | `[{caseId, defendants:[{defendantId, masterDefendantId, offenceIds:[…]}]}]`, hearing's order; ids only |
| `recheck_passed_at` | TIMESTAMPTZ | null | When the access re-check passed |

Constraints added:

- `bulk_resulting_hearing_claim_check`: `claim_owner`, `claim_token` and `claim_expires_at` are all
  null or all set (unchanged, so 005's and 006's claim clearing is unaffected).
- `bulk_resulting_hearing_deadline_check`: `claim_token IS NULL OR (claim_deadline_at IS NOT NULL
  AND claim_deadline_at < claim_expires_at)`. Every claim overwrites `claim_deadline_at`; a value
  left after a claim is cleared is inert, since every fenced write also matches the claim token.
- `bulk_resulting_hearing_slot_check`: `inflight_slot IS NULL OR status IN ('PENDING','IN_PROGRESS')`.

V1 columns used: `status`, `step`, `version_read` (L), `attempt`, `pending_defendant_id`,
`row_version`, `failure_code`, `failure_detail`, `shared_by`, `shared_at`, `updated_at`. V2:
`next_attempt_at`. `shared_by` and `shared_at` record who shared the hearing and when, written by the
read step for SUCCESS (the batch's `created_by`, `shared_at` the start of the latest shared date of this
batch's lines) and SHARED_ELSEWHERE (the first shared line's sharer, `shared_at` the start of the latest
shared date of every line), each start of day Europe/London (Sachin, technical decision, 22 Dec 2026;
005 writes them for a share success too). Left unused: `lease_owner`, `lease_until`, `current_correlation_id`.

## V3: `bulk_inflight` (new columns)

| Column | Type | Meaning |
|---|---|---|
| `bulk_id` | UUID null | Batch of the hearing row holding the slot |
| `taken_at` | TIMESTAMPTZ null | When taken |

`token_id` (SMALLINT) is the slot number; `hearing_id` null means free. `owner` and `lease_until`
unused. Slots 1..N, up to the cap, are inserted at start-up (`ON CONFLICT DO NOTHING`), never deleted; the cap is
refused above 32767 so every slot number fits the type. Constraints added:

- `bulk_inflight_taken_check`: `bulk_id`, `hearing_id` and `taken_at` are all null or all set.
- `bulk_inflight_row_fk`: `(bulk_id, hearing_id)` references `bulk_resulting_hearing (bulk_id,
  hearing_id)`, so a slot names an existing hearing row.

## Slot integrity (both sides)

A taken slot and its row's `inflight_slot` are written and cleared together, in one transaction.
The database enforces: a row records an existing slot (FK); no two rows record one slot
(`bulk_resulting_hearing_slot_uidx`); no two slots name one row (`bulk_inflight_row_uidx`); each
side is fully set or fully clear (checks). What a constraint cannot express (slot S names row R
exactly when R records S) is enforced by the writers: every take and release asserts that each
statement changed exactly one row and rolls the whole transaction back otherwise, and the
`PipelineInvariants` test query checks it after every multi-instance test. 006's orphaned-slot
pass frees a slot no live row records.

## V3: indexes

- `bulk_resulting_hearing_due_idx` on `(next_attempt_at, bulk_id, hearing_id)` WHERE status IN
  ('PENDING','IN_PROGRESS').
- `bulk_resulting_hearing_claim_idx` on `(claim_expires_at)` WHERE `claim_token IS NOT NULL`.
- `bulk_resulting_hearing_slot_uidx` UNIQUE on `(inflight_slot)` WHERE `inflight_slot IS NOT NULL`.
- `bulk_inflight_row_uidx` UNIQUE on `(bulk_id, hearing_id)` WHERE `hearing_id IS NOT NULL`.

## Status changes written here (FR-041)

| From | To | When | Code |
|---|---|---|---|
| PENDING | IN_PROGRESS | First claim with a slot | none |
| PENDING / IN_PROGRESS | NOT_ELIGIBLE | Re-check refused (batch sweep) | PERMISSION_WITHDRAWN |
| PENDING (unclaimed, no slot) | TECHNICAL_FAILURE | Template pass: the batch's template links are broken | TEMPLATE_LINK |
| IN_PROGRESS | SUCCESS / SHARED_ELSEWHERE | Read finds the day shared | none |
| IN_PROGRESS | NOT_ELIGIBLE | Read checks; partly shared day; 401/403 | MULTI_DAY, WRONG_DATE, WRONG_COURT, HAS_APPLICATION, NO_OFFENCES, PARTLY_SHARED, NOT_PERMITTED |
| IN_PROGRESS | DRAFT_IN_PROGRESS | Someone else's draft (compressed form included); a resumed attempt's claim finding no ownership record for this batch at L + 1 (default of plan.md's FR-028 point; never a save resend at READ) | none |
| IN_PROGRESS | TECHNICAL_FAILURE | Rejected, unreadable, budget spent; at the save, a result definition or definition prompt (or a child's rule type) missing on the hearing date | REQUEST_REJECTED, UNREADABLE_RESPONSE, DEPENDENCY_UNAVAILABLE, TEMPLATE_LINK |

UNCONFIRMED is written only through 006's `UnconfirmedMove` bean (row-contract.md), never by 004's
own code.

Every write that changes a row's status, step or failure code sets `updated_at` = `now()` in the
same statement (003's `updatedAt`); 005 and 006 do the same.

`failure_detail`: `step=<step>;dependency=<name>;status=<http status>` or
`;failure=<timeout|connection-refused|reset|send-window|unreadable|shared-flag-without-lines|permission-withdrawn>`
(`send-window`: the write guard's own exception, a command not sent). `<name>` is `hearing`,
`usersgroups` or, for the save's notepad definitions read, `referencedata`. The save also writes
`step=save;dependency=referencedata;failure=<definition-missing|definition-mismatch|definition-prompt-missing|one-of-prompt|hidden-address-prompt|child-rule-missing>`
with TECHNICAL_FAILURE (TEMPLATE_LINK), before any command is sent; its back-off can carry
`failure=deadline` (the notepad answers not in by the run's answer-by time) or `failure=interrupted`; and a command not sent because the
pre-send check found too little time left writes `step=<step>;failure=pre-send-check` (no dependency).
`permission-withdrawn` is written only with `step=read;dependency=usersgroups` (FR-018, FR-018b): the
access re-check's row and every row its permission sweep withdraws carry the same detail. A back-off writes it
as the cause so far; a final move keeps or replaces it; 005 clears it on a confirmation.
Every final move: `next_attempt_at` NULL, claim cleared, `inflight_slot` NULL, slot released,
roll-up; `share_correlation_ids`, `command_correlation_id`, `attempt` and `step` kept.

## Steps (`step`, V1 check unchanged)

NULL (not read) → READ → DRAFT_SENT → (005) DRAFT_SAVED → ATTENDANCE_SENT (per defendant, with
`pending_defendant_id`) → SHARE_SENT. ATTENDANCE_SENT with no `pending_defendant_id` means the
last defendant was confirmed. 006's resume sets DRAFT_SAVED, or ATTENDANCE_SENT with no defendant
awaited when any defendant is confirmed; its save resend sets READ.

## Batch roll-up (FR-014)

Recomputed from the rows in the final-move transaction (batch row locked first):
`hearing_count` all rows; `not_taken_count` NOT_TAKEN; `done_count` SUCCESS + SHARED_ELSEWHERE
(SHARED_ELSEWHERE with 006's UNATTRIBUTED included); `failed_count` every other final status,
NOT_TAKEN excluded. Once no row is PENDING, IN_PROGRESS or UNCONFIRMED, with taken =
`hearing_count − not_taken_count`: COMPLETED (done = taken), PARTIAL (0 < done < taken) or FAILED
(done = 0).

## `bulk_draft_owner`: checked, or written, for a resumed attempt (FR-028)

Which branch applies is the open point in plan.md (Spec NEEDS CLARIFICATION, FR-028), stated
identically in 002 and 006. **Default**: in the claim transaction of a resumed attempt's first
command (at DRAFT_SAVED, or at ATTENDANCE_SENT with no defendant awaited; never a save resend at
READ, which has no ownership yet) the record is read `FOR SHARE`; it must name this `bulk_id` with `version_written` = L + 1
(written by 005 from hearing's correlated draft-saved), otherwise the row becomes DRAFT_IN_PROGRESS
and nothing is sent; nothing is written here. **Alternative** (a version and line-id match is
enough), with the same rule 005 uses:

```sql
INSERT INTO bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
VALUES (:hearingId, :hearingDate, :versionRead + 1, :bulkId)
ON CONFLICT (hearing_id, hearing_day) DO UPDATE
   SET version_written = EXCLUDED.version_written, bulk_id = EXCLUDED.bulk_id
 WHERE bulk_draft_owner.version_written <= EXCLUDED.version_written;
```

Read by the draft rule (`version_written` equals the draft's `version` → bulk's own).

## Settings

| Property | Env | Default |
|---|---|---|
| `bulkresulting.inflight.max-hearings` | `BULK_INFLIGHT_MAX_HEARINGS` | 10 |
| `bulkresulting.pipeline.poll-interval` | `BULK_PIPELINE_POLL_INTERVAL` | 2s |
| `bulkresulting.pipeline.workers` | `BULK_PIPELINE_WORKERS` | 10 |
| `bulkresulting.pipeline.claim` | `BULK_PIPELINE_CLAIM` | 2m |
| `bulkresulting.pipeline.processing-deadline` | `BULK_PIPELINE_PROCESSING_DEADLINE` | 90s |
| `bulkresulting.pipeline.send-window` | `BULK_PIPELINE_SEND_WINDOW` | 5s |
| `bulkresulting.pipeline.write-reserve` | `BULK_PIPELINE_WRITE_RESERVE` | 5s |
| `bulkresulting.pipeline.idle-limit` | `BULK_PIPELINE_IDLE_LIMIT` | 1s |
| `bulkresulting.pipeline.event-wait` | `BULK_PIPELINE_EVENT_WAIT` | 60s |
| `bulkresulting.pipeline.backoff-steps` | `BULK_PIPELINE_BACKOFF_STEPS` | 5s,10s,20s,40s |
| `bulkresulting.pipeline.backoff-repeat` | `BULK_PIPELINE_BACKOFF_REPEAT` | 2m |
| `bulkresulting.pipeline.backoff-budget` | `BULK_PIPELINE_BACKOFF_BUDGET` | 15m |
| `bulkresulting.pipeline.connect-timeout` | `BULK_PIPELINE_CONNECT_TIMEOUT` | 2s |
| `bulkresulting.pipeline.read-timeout` | `BULK_PIPELINE_READ_TIMEOUT` | 15s |
| `bulkresulting.pipeline.dispatch` | `BULK_PIPELINE_DISPATCH` | `off` (`off`, `on`, `unguarded`; plan.md, Dispatch gate) |

Start-up refuses, naming the setting: cap or workers < 1; cap > 32767; a non-positive duration;
processing deadline ≥ claim; processing deadline + write reserve + idle limit ≥ claim; idle limit ≥
write reserve; 3 × (connect + read) + write reserve + idle limit ≥ processing deadline (the save's
notepad answers are needed by the deadline less the write reserve and the idle limit); send window ≥ event wait;
send window > connect + read; connect timeout > send window; a dispatch value other than `off`,
`on` or `unguarded`; `on` while 004's default expired-wait pair or outcome source is in place. None
is returned by `GET /config`.
The processing deadline is enforced during each run as plan.md states.
