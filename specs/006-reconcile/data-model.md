# Data Model: Reconcile

Reconcile keeps no copy of hearing's data. It adds four columns to the hearing row, a job-lease
table, a commit-time cutoff check and two indexes in one additive migration, **V5** (V2 to V4 are
003 to 005's). Everything else it reads or writes was added by an earlier slice.

**Prerequisites**: V5 runs on the real chain V1 → V4, in which 004's V3 admits VALIDATION_FAILED
and creates `bulk_draft_owner` (their one owner, no foreign key to the batch; it also meets 002
FR-023). `MigrationV5IT` migrates from V1, never from a
hand-prepared schema.

## Flyway V5: `V5__reconcile.sql`

```sql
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
```

Additive only: nullable columns, a new table, a function and two triggers, new indexes; no drop,
rename or data change. The previous release ignores the new columns, never sets
`bulkresulting.run_cutoff` (so the triggers are never queued for its writes) and runs no reconcile.
Every reconcile change updates a hearing row or a slot row, so every one is covered.

The two indexes are built without `CONCURRENTLY` (Flyway runs the script in one transaction); each
briefly blocks writes to `bulk_resulting_hearing`, which holds at most a few thousand rows, during a
rolling deploy. The lease columns are `TIMESTAMPTZ` and every lease comparison uses
`clock_timestamp()` directly; no UTC conversion is needed.

No row is backfilled. No release writes UNCONFIRMED without its UNCONFIRMED times (005 adds both
with V4), so the fallback `COALESCE(first_unconfirmed_at, updated_at)` is defensive only; any
reconcile change that keeps a row in flight persists the effective times first (see Resume).

## Columns added by V5 (`bulk_resulting_hearing`)

| Column | Type | Set by | Meaning |
|---|---|---|---|
| `resumed_at` | TIMESTAMPTZ | resume, save resend | Set once; a row with it is never resumed again, even after a late answer moved it back in progress (FR-018) |
| `given_up_at` | TIMESTAMPTZ | give-up | When the row was given up: NOT_SHARED (OUTCOME_NOT_CONFIRMED), whose verification period starts then, or SHARED_ELSEWHERE (UNATTRIBUTED) |
| `give_up_check` | TEXT | give-up, give-up check | See "Give-up check states"; NULL on an UNATTRIBUTED give-up |
| `give_up_checked_at` | TIMESTAMPTZ | give-up, give-up check | Last check, whatever its outcome; a NOT_SHARED give-up counts as the first |

## Columns used from earlier slices

| Table | Columns | Owner | Use here |
|---|---|---|---|
| `bulk_resulting` | `bulk_id`, `created_by` (the submitter), `status`, `hearing_count`, `done_count`, `failed_count`, `not_taken_count` | V1 | `CJSCPPUID` on every read; roll-up |
| `bulk_resulting` | `template` | V1 | Read only, for the template line count (`jsonb_array_length(template)` where `jsonb_typeof(template) = 'array'`, else none: a template that is not an array, which 003 FR-028 lets through, gives a null count, never 0, and its row is left unchanged and counted, with one ERROR line a run naming its batch and the column (plan.md, Logging); T078) that `ResultLineIds.isThisBatchs` needs to recognise this batch's lines |
| `bulk_resulting` | `hearing_date`, `batch_ref` | V2 (003) | The day read; log reference when the bulkId is withheld |
| `bulk_resulting_hearing` | `hearing_id`, `status`, `step`, `version_read`, `attempt`, `pending_defendant_id`, `row_version`, `failure_code`, `failure_detail`, `shared_by`, `shared_at`, `updated_at` | V1 | Read, compare-and-set, written as below; `updated_at` = `now()` in every statement that changes the status, step or failure code (004's row contract; 003's batch reads show it as `updatedAt`). V1's `current_correlation_id`, `lease_owner`, `lease_until` are unused |
| `bulk_resulting_hearing` | `next_attempt_at` | V2 (003) | Cleared on UNCONFIRMED; set on a resume |
| `bulk_resulting_hearing` | `claim_owner`, `claim_token`, `claim_expires_at`, `claim_deadline_at`, `attempts`, `step_started_at`, `inflight_slot`, `command_correlation_id`, `share_correlation_ids`, `confirmed_defendant_ids`, `repeat_used_correlation_id`, `read_targets` | V3 (004) | Claim checked and cleared; slot freed or taken; on a resume or save resend the current command's fields are reset and `read_targets`, `confirmed_defendant_ids` and `share_correlation_ids` kept; `read_targets` gives the target offences and this batch's line ids. See "Sent commands" |
| `bulk_resulting_hearing` | `first_unconfirmed_at`, `last_unconfirmed_at` | V4 (005) | Deadline and settle delay; set by the move to UNCONFIRMED |
| `bulk_inflight` | `token_id` (slot number), `hearing_id` | V1 | Slot holder |
| `bulk_inflight` | `bulk_id`, `taken_at` | V3 (004) | Slot holder; set on a resume's slot taking, cleared on every release |
| `bulk_draft_owner` | `hearing_id`, `hearing_day`, `version_written`, `bulk_id` | V3 (004) | Read for a resume (written by 005 on a confirmed save); never written here (plan.md, FR-028) |

## Statuses and codes written

| From | To | Failure code | When |
|---|---|---|---|
| IN_PROGRESS (step sent, wait expired) | UNCONFIRMED | unchanged (none) | 004's poller on UNCONFIRM, through 006's `UnconfirmedMove`; CAS includes `claim_token` and `claim_deadline_at > t` (004's write fence) |
| UNCONFIRMED (any) | SUCCESS | cleared; `shared_by` the batch's `created_by`, `shared_at` the start of the latest shared date of this batch's lines (dev team decision, 22 Dec 2026) | SHARED, one or more shared lines this batch's |
| UNCONFIRMED (any) | SHARED_ELSEWHERE | cleared; `shared_by`, `shared_at` where given | SHARED, none of the shared lines this batch's |
| UNCONFIRMED, CONFLICT_PENDING | CONFLICT | none; 005's detail kept | NOT_SHARED or PARTLY_SHARED, settle delay passed |
| UNCONFIRMED, not ALL_TARGETS_SHARED_PENDING | NOT_ELIGIBLE | NOT_PERMITTED | Either read refused (401/403) |
| UNCONFIRMED, not parked | IN_PROGRESS (resume), step ATTENDANCE_SENT or DRAFT_SAVED | unchanged | See "Resume" |
| UNCONFIRMED, not parked, step DRAFT_SENT | IN_PROGRESS (save resend), step READ | unchanged | See "Save resend" |
| UNCONFIRMED, not ALL_TARGETS_SHARED_PENDING | NOT_SHARED | OUTCOME_NOT_CONFIRMED; a CONFLICT_PENDING park (reached only on a failed read, since (c) settles it otherwise) kept in detail | Deadline passed and not settled |
| UNCONFIRMED, ALL_TARGETS_SHARED_PENDING | SHARED_ELSEWHERE | UNATTRIBUTED; `shared_by`, `shared_at` NULL; park kept in detail | Deadline passed and not settled (NOT_SHARED, PARTLY_SHARED, failed or refused read) |
| NOT_SHARED (`UNVERIFIED`) | SUCCESS | cleared; `shared_by` the batch's `created_by`, `shared_at` the start of the latest shared date of this batch's lines | A check shows SHARED with this batch's lines |

SHARED, PARTLY_SHARED and NOT_SHARED are the answers of 004's `SharedDayRule` (Settling). Every
statement above that changes the status, step or failure code sets `updated_at = now()`. Nothing
else changes a final row (FR-015). A late share success (005 FR-016) can change any of them,
SHARED_ELSEWHERE (UNATTRIBUTED) included, and always wins; it writes the batch's `created_by` and the
kept event's `received_at` as `shared_by` and `shared_at`.

## Writes: locks, slots and sent commands

- **Lock order**: lease row (scheduled job only) → batch → in-flight slot → hearing row →
  `bulk_draft_owner`, 004's order with the lease row first. Each transaction takes only the locks
  it needs, in that order: `UnconfirmedMove` slot → row compare-and-set only (the row's
  `inflight_slot` read unlocked first, the slot locked, then the row, and `inflight_slot` re-checked
  unchanged under the row lock); a resume or save
  resend slot → row; a final settlement or give-up (NOT_SHARED and every other final status) batch →
  slot → row compare-and-set → batch roll-up (an UNCONFIRMED row holds no slot, so the slot lock is
  taken only when the row records one); an orphaned slot slot → rows. 005 relies on this order.
- **Slot release**: every release by 006 (`UnconfirmedMove`, the orphaned-slot pass, a resume that
  rolls back) frees the slot matched on `token_id`, `hearing_id` and `bulk_id`, clearing
  `hearing_id`, `bulk_id` and `taken_at`, and sets that row's `inflight_slot` NULL in the same
  transaction. A resume that takes a slot sets both sides in one transaction.
- **Where the code is reused**: `JdbcReconcileStore` lives in package `batch`, so it may call 004's
  package-private `BatchLocks.lockBatch` / `lockSlot` (and `lockRow`, added there by T099e) and `BatchRollup.rollUp` / `freeSlot` (which
  match a slot on `bulk_id` and `hearing_id`; a row holds at most one slot, so this is the same
  slot as the `token_id` match). The slot taking of a resume or save resend is not reusable: the
  rule (lowest free slot at or below the cap, `FOR UPDATE SKIP LOCKED`) is private to
  `JdbcHearingRows`' claim and 004's `InflightSlots` port has only `ensure`, so 006 re-implements
  the same rule in its own store, changing no 004 class, and T043's cap-lowered case pins it.
- **Sent commands** (004's row contract, Send boundary): `command_correlation_id` is read as a sent
  command only while `step` is that command's sent step; otherwise it is not sent, and no line or
  hook call names it as the last command. A share is possibly sent exactly when its id is in
  `share_correlation_ids` (004 removes an id on its not-sent rollback); a resume keeps the array.

## Timing (all on the database clock)

Each change takes its row locks first, then reads `clock_timestamp()` once as the decision time
`t`, and uses `t` both in its predicates and for every time it writes (`given_up_at`,
`give_up_checked_at`, `resumed_at`, `next_attempt_at`, UNCONFIRMED times); `updated_at` alone is
set to `now()`, as 004's row contract fixes for every writer. `now()` (transaction start) is never
used for a decision, including the write-fence test of the move to UNCONFIRMED
(`claim_deadline_at > t`, 004's processing deadline, `t` read after the slot and row locks), so a
transaction that waited on a lock past the deadline loses even while the claim is still live. The cutoff check at the start of commit is the trigger's own
`clock_timestamp()`; it bounds when a commit may start, not when PostgreSQL records it (plan, Run,
lock and fence).

- **First / last UNCONFIRMED**: `F` = `COALESCE(first_unconfirmed_at, updated_at)`, `L` likewise.
  005's parks write these times with `now()` (its transaction start,
  `JdbcOutcomeTransactions.park`) and 006's move with `t = clock_timestamp()` after the locks: both
  are the database clock (FR-010 holds); an `L` from a park is a few milliseconds early.
- **Settle delay passed**: `t >= L + eventWait`. `L` is the latest move to UNCONFIRMED, 005's parks
  included, so a row parked CONFLICT_PENDING by its resent save's own VERSION "101" or "102" waits
  the settle delay again before (c) or (e) (FR-018a).
- **Give-up deadline**: `D = GREATEST(F + giveUpBudget, L + eventWait)`; the budget is never reset.
- **Resume allowed**: settle delay passed and `t < F + giveUpBudget`.
- **Verification period ended**: `t >= given_up_at + verificationPeriod`.
- **Cutoff**: the lease's `lock_until − runMargin`, compared with `clock_timestamp()` (both
  `TIMESTAMPTZ`).
  It governs the scheduled job's changes only. `UnconfirmedMove` is called by 004's worker outside
  `JdbcHearingRows.underClaim` (`PipelineWorker.expiredWait`), so 006's adapter opens and bounds its
  own transaction: `lock_timeout` and `statement_timeout` computed by the server from the row's
  `claim_deadline_at − clock_timestamp()`, plus 004's write reserve for the slot release once the CAS is
  won; the CAS on `claim_token` and `claim_deadline_at > t`
  keeps it safe whatever the bounds. It never sets `bulkresulting.run_cutoff` and never touches the
  lease row.

**Candidate order**: the UNCONFIRMED query selects the whole UNCONFIRMED set, computes `D` in SQL
and orders by `D`, `bulk_id`, `hearing_id`; any page limit applies after that order. A row that
became UNCONFIRMED again after a late answer is ordered by its own `D`, not by `F`.

## When each read is made (FR-011)

At most once per row per run, as the submitter:

- **Share result**: every UNCONFIRMED row taken in the run, and every give-up check.
- **Draft**, only after a share read that succeeded showing NOT_SHARED, and only for a **resume
  candidate**: not parked, `resumed_at` null, settle delay passed, budget not ended, and either
  (on the decided ownership evidence, plan.md FR-028) step past DRAFT_SENT with `bulk_draft_owner`
  for (hearing, `hearing_date`) naming this `bulk_id` at `version_read + 1`, which the candidate
  query reads from the database before any call, or step DRAFT_SENT (a **save-resend candidate**,
  no record needed: the draft read decides, see "Save resend").

A failed share read means no draft read on that run. A row past `D` has ended its budget, so it
is never a candidate and gets one read only; a candidate gets two, the share result then the draft.
The draft answer is classified by the shared `cp/hearing/DraftAnswerParser` into `search.HearingDraft`
(`Versioned`, `None`, `NotBulks`) and judged by 006's `ReconcileDecider` with the ownership flag the
candidate query reads (re-checked through `DraftOwners.namesBatchAt` in the resume's transaction) (004's own draft rule is private to its
`ReadStep`; [contracts/consumed-apis.md](contracts/consumed-apis.md)).

## Settling an UNCONFIRMED row (FR-013)

After the share-result read, the first rule that holds:

| | Condition | Result | Before settle delay? |
|---|---|---|---|
| a | SHARED, one or more shared lines this batch's | SUCCESS, with `shared_by` and `shared_at` as 004's read step writes them | yes |
| b | SHARED, none this batch's | SHARED_ELSEWHERE | yes |
| c | CONFLICT_PENDING, NOT_SHARED or PARTLY_SHARED | CONFLICT | no |
| d | Resumable or a save resend (below; NOT_SHARED only, never PARTLY_SHARED) | resume or save resend | no |
| e | Deadline `D` passed | give-up: NOT_SHARED, or SHARED_ELSEWHERE (UNATTRIBUTED) for ALL_TARGETS_SHARED_PENDING | no |
| – | Otherwise | unchanged | – |

The answer is 004's `SharedDayRule.judge(shareLines, targetOffenceIds, thisBatchsLine)`, applied by
the core `ReconcileDecider` to the raw share lines the reader returns, with the offence ids in the
row's `read_targets` (004 row contract, Shared-day rule): a line with a
`sharedDate` is a shared line; **SHARED** when every target offence has one (this batch's when one
of them is, by `ResultLineIds` over the line's `offenceId`, the row and the template), **PARTLY_SHARED**
when some shared line exists but some target offence has none, **NOT_SHARED** when none is shared.
A shared line for an offence outside the target set counts for neither side. PARTLY_SHARED is not
shared for (c) and (e) and never resumes (d). A row parked ALL_TARGETS_SHARED_PENDING is settled only
by (a), (b) or (e): PARTLY_SHARED and NOT_SHARED are read lag, waited out until (e). A refused read
(either query) gives NOT_ELIGIBLE (NOT_PERMITTED), except on an ALL_TARGETS_SHARED_PENDING row,
where it is a failed read; a failed read leaves the row unchanged, unless (e) applies, when it is
given up unverified (NOT_SHARED) or UNATTRIBUTED (ALL_TARGETS_SHARED_PENDING).

## Resume (FR-016 to FR-018a)

On the decided ownership evidence (plan.md, FR-028): resume a candidate (above) when the day is
NOT_SHARED and the draft is bulk's own at `version_read + 1` (`HearingDraft.Versioned` at that
version, and `DraftOwners.namesBatchAt` true for this batch at that version). The resume continues at the step where the row stopped and never reads the draft again for its
version or offences (TA decision, 21 Dec 2026). One fenced transaction, lock order lease row → slot →
row (→ `bulk_draft_owner FOR SHARE`, re-checking it still names this batch at
that version):

- take the lowest free slot numbered at or below the cap, if any (the rule of 004's
  `JdbcHearingRows` claim, re-implemented in 006's store; see "Where the code is reused"), `FOR
  UPDATE SKIP LOCKED`; set the slot's `hearing_id`, `bulk_id` and `taken_at = t`, and the row's
  `inflight_slot` (both sides in this transaction);
- CAS the row where `row_version` matches, `status = 'UNCONFIRMED'`, not parked, `resumed_at IS
  NULL`, no live claim (`claim_token IS NULL OR claim_expires_at <= t`), settle delay passed and
  budget not ended;
- set `status = 'IN_PROGRESS'`, `step = 'ATTENDANCE_SENT'` when `confirmed_defendant_ids` is not
  empty (no defendant awaited), otherwise `step = 'DRAFT_SAVED'`; `attempt = attempt + 1`; clear
  `pending_defendant_id`, `command_correlation_id` and `repeat_used_correlation_id`, and, as for
  any new command, `attempts`, `step_started_at` and the claim; `next_attempt_at = t`;
  `resumed_at = t`; `first_unconfirmed_at = F` and `last_unconfirmed_at = L` (persisting the
  effective times before `updated_at` changes); `updated_at = now()`; keep `version_read`,
  `read_targets`, `confirmed_defendant_ids` and `share_correlation_ids`; `row_version + 1`.

004's `StepPlanner` then sends the attendance of the first defendant in read order not in
`confirmed_defendant_ids`, or the share once all are confirmed (004 row contract, First action of a
run, step 6): a row stopped at attendance carries on from the defendant it was waiting for, and a
row stopped at its share sends only the share, under a new share id that is appended to
`share_correlation_ids`. Attendance already confirmed is not sent again, so a clerk's later change
to it is kept.

A lost CAS rolls the whole transaction back, so the slot and `inflight_slot` are both left as they
were. A resumed row with no slot stays due and takes one when a poller claims it (004 FR-010), once
dispatch is on. 004's claim of the resumed attempt only checks the record (004 FR-028); if no record
names this batch at `version_read + 1`, the row becomes DRAFT_IN_PROGRESS and nothing is sent.

## Save resend (FR-017a)

A **save-resend candidate** (above: step DRAFT_SENT, no confirmation, no ownership record needed)
whose share-result read shows NOT_SHARED is decided by the draft read, classified by the shared
parser:

| Draft read | Result |
|---|---|
| The day's version (`HearingDraft.Versioned` or `None` at that version; `None(0)` for the `targets` answer, so `version_read` 0) equals `version_read`: bulk's save never landed | save resend, below |
| A draft at `version_read + 1` with no confirmation | not resumed: bulk cannot prove it wrote it; given up at `D` (Give-up), with no ownership write (fail closed; the draft-ownership decision, TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026) |
| Another writer's draft (the compressed form), any other version | not resumed |
| A failed read | the row unchanged, or given up unverified at `D` |

One fenced transaction, lock order lease row → slot → row (no `bulk_draft_owner`: the row has no
ownership yet):

- take a slot as for a resume;
- CAS the row as for a resume, with `step = 'DRAFT_SENT'` added;
- set `status = 'IN_PROGRESS'`, `step = 'READ'`, `attempt = attempt + 1`; clear
  `command_correlation_id`, `pending_defendant_id`, `repeat_used_correlation_id`, `attempts`,
  `step_started_at` and the claim; `next_attempt_at = t`; `resumed_at = t`; `first_unconfirmed_at
  = F` and `last_unconfirmed_at = L`; `updated_at = now()`; keep `version_read`, `read_targets`,
  `confirmed_defendant_ids` (empty) and `share_correlation_ids`; `row_version + 1`.

004's first action for READ is the save, at `version_read + 1` under the new attempt's correlation
id; the read step is not repeated. Hearing refuses the save with VERSION "101" if anything was saved
since, and 005 parks the row CONFLICT_PENDING. 004's resumed-attempt ownership check does not apply
to this row (it has none yet); 005 writes the record when it confirms the resent save. A save resend
counts as the row's one resume (`resumed_at`).

**What 005 relies on** (005 data-model rules 9 and 10; FR-018, FR-018a):

- **One resume only.** 005 treats attempt 1 as the only earlier attempt whose save can still be
  confirmed; a second resume would first need a `save_correlation_ids` column on the hearing row.
- **A late save of attempt 1.** 005 confirms the resent save when attempt 1's draft-saved arrives
  late, with the row waiting at DRAFT_SENT or READ for the resend, or parked CONFLICT_PENDING by the
  resend's own VERSION "101" or "102", and records ownership at `version_read + 1`. Such a park sets
  `last_unconfirmed_at`, so the row is neither CONFLICT (c) nor given up (e) until the settle delay
  has passed again (Timing).

## Give-up (FR-019 to FR-021)

One fenced transaction, lock order lease row → batch → slot (only when the row records one) → row
compare-and-set → batch roll-up:

- CAS the row where `row_version` matches, `status = 'UNCONFIRMED'` and `D` has passed at `t`;
- **not parked, or CONFLICT_PENDING** (only on a failed read: (c) settles it otherwise):
  `status = 'NOT_SHARED'`, `failure_code = 'OUTCOME_NOT_CONFIRMED'`, the park (if any) kept in
  `failure_detail`, `given_up_at = t`,
  `give_up_checked_at = t`, step kept; `give_up_check` = `VERIFIED` when the share-result read
  succeeded showing NOT_SHARED, otherwise `UNVERIFIED` (a failed read, or PARTLY_SHARED);
- **ALL_TARGETS_SHARED_PENDING** (only a row 005 parked on hearing's 207 to bulk's own share, which
  is positive evidence that every target offence is shared: 004 row contract, Shared-day rule):
  `status = 'SHARED_ELSEWHERE'`, `failure_code = 'UNATTRIBUTED'`,
  the park kept in `failure_detail`, `shared_by` and `shared_at` NULL, `given_up_at = t`,
  `give_up_check` NULL (never checked again); counted as done by the roll-up; no label in search;
  the observer call carries the status and code, and 007 records it for the dashboard only;
- `updated_at = now()`;
- no `bulk_draft_owner` write: 005 alone writes it, on hearing's correlated draft-saved for the
  save bulk sent (plan.md, FR-028);
- roll up the batch (004's `BatchRollup`).

## Give-up check states (FR-021a)

| State | Checked | Moves to |
|---|---|---|
| `UNVERIFIED` | at most once per run, least recently checked first | `VERIFIED` (NOT_SHARED), `VERIFIED` (SHARED, none of this batch's lines: stays NOT_SHARED), `CORRECTED` (SHARED with this batch's lines: row SUCCESS, `shared_by` the batch's `created_by`, `shared_at` the start of the latest shared date of this batch's lines, Europe/London), unchanged (PARTLY_SHARED, or a failed or refused read), `EXPIRED` (period ended) |
| `VERIFIED`, `CORRECTED`, `EXPIRED` | never | – |

A run reserves checks before the UNCONFIRMED pass (sized from the give-ups not read yet and the
runs left to them, between `give-up-checks-per-run` and `give-up-checks-max-per-run`: plan.md, One run) and uses any time left
after it; both passes take only rows whose verification period has not ended (one that ended after the
run's expiries were read is expired by the next run) and with `give_up_checked_at` before the run's start
(the lease's `locked_at`), so a row checked or given up in this run is not read again in it. Every check records
`give_up_checked_at = t`, whatever the outcome; a failed or refused read records only that. A
correction rolls up the batch again. Each check is a CAS on `row_version` with `status =
'NOT_SHARED'`, so a late success that changed the row first wins; a correction sets `updated_at =
now()`.

## Orphaned slots (FR-023)

For each `bulk_inflight` row with `hearing_id` set: in one fenced transaction, lock the slot row
`FOR UPDATE SKIP LOCKED` (a slot whose lock another session holds is skipped, left as it is and
carried forward to the next run, never waited on), confirm it still holds the same `hearing_id`, `bulk_id` and `taken_at` that were read,
and, under that lock, that no PENDING or IN_PROGRESS row has `inflight_slot` = this slot; then free
it matched on `token_id`, `hearing_id` and `bulk_id`, clearing `hearing_id`, `bulk_id` and
`taken_at` together, and in the same transaction set `inflight_slot` NULL on the holder's row
(`bulk_id`, `hearing_id`) where it still names this slot. Slots above a lowered cap are freed the
same way. An orphan is only a taken slot that no PENDING or IN_PROGRESS row records: V3's slot check
allows `inflight_slot` on no other row, so that last statement normally changes nothing; it keeps
the release rule the same for every writer.

## Lease row (`bulk_job_lock`)

One row, `name = 'bulk-reconcile'`, written only by `JdbcRunLock`: acquired by one upsert
returning `locked_at`, `lock_until` and `locked_by` (`<host>/<runId>`), released by an update that
matches all four columns of that lease. The run's fence matches the same four. The later purge
feature can use the same table under its own name.
