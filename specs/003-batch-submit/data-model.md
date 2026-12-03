# Data Model: Submit a batch for bulk resulting

This feature is the first to write the batch store created by `V1__batch_store.sql`. It adds
**`V2__batch_submit.sql`**: additive and forward-only (constitution Principle VIII), adding only what
the submit writes. V1's tables hold no batch written by a submit before V2 (only tests and fixtures
write them), and V1 is already applied in the development test environment, so V1 is not edited.

## Migration `V2__batch_submit.sql`

```sql
-- The batch's one hearing date. V1's hearing_day is kept, NOT NULL, and written equal to it.
ALTER TABLE bulk_resulting ADD COLUMN hearing_date DATE;
UPDATE bulk_resulting SET hearing_date = hearing_day;
ALTER TABLE bulk_resulting ALTER COLUMN hearing_date SET NOT NULL;
-- 002 reads hearing_day and 004 to 007 read hearing_date: the two never differ.
ALTER TABLE bulk_resulting ADD CONSTRAINT bulk_resulting_hearing_date_check
    CHECK (hearing_date = hearing_day);

-- The template check mode in force at submit. Rows written before V2 take the code default.
ALTER TABLE bulk_resulting ADD COLUMN template_validation_mode TEXT;
UPDATE bulk_resulting SET template_validation_mode = 'enforce';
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
```

The status check replacement is the only drop. **Not in V2**: new hearing-row statuses (the submit
writes PENDING and NOT_TAKEN, both in V1); RESERVING, `reserve_until` and REFUSED rows (the deferred
AEC slice); the due-row index, claims and slot columns (004's V3); the draft-ownership record
`bulk_draft_owner` and the VALIDATION_FAILED row status (004's V3, their one owner); the event inbox
(005); 007's operational tables (their version awaits a decision recorded in 007's plan).

## `bulk_resulting` (batch): what the submit writes

| Column | Type | Written |
|---|---|---|
| `bulk_id` | UUID PK | the request's `bulkId` |
| `created_by` | UUID | the submitter's `CJSCPPUID`, as later slices act as them |
| `created_at` | TIMESTAMPTZ | database default `now()` |
| `request_hash` | TEXT | SHA-256 lowercase hex of the canonical request (plan) |
| `court_centre_id` | UUID | the request's court centre |
| `hearing_date` (V2), `hearing_day` (V1) | DATE | the request's hearing date, both equal; later slices read `hearing_date` |
| `filter` | JSONB | null: the request carries no search filter |
| `template` | JSONB | the template lines as sent, in order, absent optional fields left out |
| `attendance_type` | TEXT | `IN_PERSON`, `BY_VIDEO` or `NOT_PRESENT` (the default) |
| `court_clerk` | JSONB | `{"userId", "firstName", "lastName"}` from usersgroups |
| `aec_session` | JSONB | null (AEC deferred) |
| `template_validation_mode` (V2) | TEXT | `enforce`, `log-only` or `off` |
| `batch_ref` (V2) | UUID | set only when the `bulkId` is withheld from telemetry |
| `status` | TEXT | IN_PROGRESS, or REFUSED when no hearing was taken |
| `hearing_count` | INTEGER | every requested hearing (one row each) |
| `not_taken_count` | INTEGER | NOT_TAKEN rows |
| `done_count`, `failed_count` | INTEGER | 0; 004 rolls them up (`failed_count` holds "not done") |

`template` is the only place prompt values are stored. Each stored line keeps `lineId`,
`childLineIds`, `resultDefinitionId`, `shortCode`, `resultLabel`, `level`, `category`,
`nonStandaloneAncillaryResult` (boolean), `autoPopulateBooleanResult` (a result definition id as a
UUID string, as 0.2.0 types it) and `prompts[]` (`id`,
`promptRef`, `label`, `value`, `welshValue`) as the contract names them. The line index is the array
position.

## `bulk_resulting_hearing` (row): what the submit writes

| Column | Taken | Not taken |
|---|---|---|
| `bulk_id`, `hearing_id` | the batch, the hearing | the batch, the hearing |
| `case_ids` | `hearing.prosecutionCases[].id`, in hearing's order | same |
| `status` | PENDING | NOT_TAKEN |
| `taken_by_bulk_id` | null | the batch holding the hearing in flight |
| `next_attempt_at` (V2) | `now()` (transaction time) | null |
| `updated_at` | default `now()` | default `now()` |

Every other V1 column keeps its default (`step` null, `attempt` 0, `row_version` 0). No defendant
id, name or offence is stored.

## Statuses and transitions written here

| Entity | From | To | When |
|---|---|---|---|
| Batch | (new) | IN_PROGRESS | at least one hearing taken |
| Batch | (new) | REFUSED | no hearing taken (every row NOT_TAKEN); final |
| Row | (new) | PENDING | taken: no other in-flight row for the hearing; due at once |
| Row | (new) | NOT_TAKEN | another batch holds the hearing PENDING, IN_PROGRESS or UNCONFIRMED; final |

All in one transaction. Every other refusal (400, 401, 403, 409 `BULK_ID_REUSED`, 422, 502, 503)
writes nothing; the take's transaction is bounded by lock, statement and idle timeouts, and after
an uncertain commit the answer follows what the store holds (plan, Taking the hearings). Later slices move rows from PENDING and roll the batch up to COMPLETED, PARTIAL or
FAILED; nothing moves a batch out of REFUSED or a row out of NOT_TAKEN.

## Indexes relied on

| Index | Origin | Use here |
|---|---|---|
| `bulk_resulting` primary key (`bulk_id`) | V1 | one batch per `bulkId`, concurrent submits included; replay read |
| `bulk_resulting_hearing_in_flight_uidx`: unique `hearing_id` where status is PENDING, IN_PROGRESS or UNCONFIRMED | V1 | decides every take (the `ON CONFLICT` arbiter); finds the holding batch |
| `bulk_resulting_hearing_latest_outcome_idx` (`hearing_id`, `updated_at`) where status is not NOT_TAKEN | V1 | keeps NOT_TAKEN rows out of the "Failed to share" label |
| `bulk_resulting_court_created_idx` (`court_centre_id`, `created_at`) | V1 | `GET /batches?court&days` |
| `bulk_resulting_hearing` primary key (`bulk_id`, `hearing_id`) | V1 | `GET /batches/{bulkId}` rows |
| `bulk_resulting_batch_ref_uidx` | V2 | keeps each `batch_ref` unique; support resolves a logged `batchRef` to its `bulkId` by a database query (no endpoint of 0.2.0 takes or returns `batchRef`, and none is built here), then reads the batch with `GET /batches/{bulkId}` |

## Columns later slices read from this feature

| Column | Read by |
|---|---|
| `created_by`, `template`, `court_clerk`, `attendance_type`, `hearing_date` | 004 (the pipeline acts as the submitter with these) |
| `batch_ref` | 004 to 007 (log lines and command references) |
| `next_attempt_at` | 004 (claims due rows), 005 and 006 (set and clear it) |
| `template_validation_mode` | support, through `GET /batches/{bulkId}` |

## In-memory records (core)

- `Submission`: `bulkId`, `courtCentreId`, `hearingDate`, `hearingIds`, `template`
  (`List<TemplateLine>`), `attendanceType`.
- `TemplateLine`: `lineId`, `childLineIds`, `resultDefinitionId`, `shortCode`, `resultLabel`,
  `level`, `category`, `nonStandaloneAncillaryResult` (`Boolean`, absent read as false by
  `LINE_FIELD`), `autoPopulateBooleanResult` (`Optional<UUID>`, compared as an id, never as a
  boolean), `prompts` (`List<TemplatePrompt>`: `id`, `promptRef`, `label`, `value`, `welshValue`).
- From the CP APIs: `SubmitterProfile` (`userId`, `firstName`, `lastName`); `HearingFacts`
  (`hearingId`, `courtCentreId`, sitting dates, case ids, defendant and master defendant ids, the
  last two for the telemetry decision only); `ResultDefinitionFacts` (`id`, `shortCode`, `label`,
  `level`, `category`, `financial`, groups, `excludedFromResults`); `NotepadDefinition`
  (`resultDefinitionId`, optional; `nonStandaloneAncillaryResult`; `autoPopulateBooleanResult`, an
  optional UUID; `conditionalMandatory`; prompt choices; child result definitions;
  `excludedFromResults`).
- Results: `TemplateProblem` (`lineIndex`, `check`, `field`, `expected`, `sent`, `hearingDate`),
  `TemplateDifference` (`lineIndex`, `check`, `field`, `hearingDate`, telemetry reference; no
  value), `SubmitSummary` (the `SubmitObserver` call's fields, in the plan) and
  `SubmitResult` (`bulkId`, `takenCount`, `notTakenHearingIds`, or none taken with every id).
- Reads: `BatchView` (the batch's fields of `BatchDetail` and its rows; every row with `hearingId`,
  `status`, `caseIds` and `updatedAt`, a taken row adding `step` and `failureCode` when set, a
  NOT_TAKEN row adding `takenByBulkId`) and `BatchSummaryView`.
