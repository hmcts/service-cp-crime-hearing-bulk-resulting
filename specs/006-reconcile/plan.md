# Implementation Plan: Reconcile: waits, give-up and unconfirmed hearings

**Branch**: `dev/006-reconcile` and the branches stacked on it | **Date**: 2026-12-03 | **Spec**: [spec.md](spec.md)
**Input**: Feature specification from `specs/006-reconcile/spec.md`

## Summary

Adds the rule a pipeline poller applies when an event wait runs out (one attendance repeat, else
UNCONFIRMED), and a scheduled reconcile job that settles UNCONFIRMED hearings from hearing's own
record, resumes an unshared hearing once at the step where it stopped (sending an unconfirmed save
again while hearing's draft is still at the version read), gives up after the budget into NOT_SHARED
("Failed to share"), re-checks unverified give-ups, and frees orphaned in-flight slots. It adds no
endpoint and no response field: it builds against `api-cp-crime-hearing-bulk-resulting` **0.4.0**
(the release 003 pins) and changes nothing in it.

Depends on **002** (labels, leftover-draft recognition), **003** (batch, submitter, `hearing_date`,
`next_attempt_at`, `batch_ref`), **004** (poller, claims, slots, cap, event wait, `SharedDayRule`,
`ResultLineIds`, `BatchRollup`, the draft classification of the shared `cp/hearing/DraftAnswerParser`
into `search.HearingDraft` with `DraftOwners.namesBatchAt` (the draft rule itself is private to 004's
`ReadStep`, so 006 applies the same two pieces, not a shared class), call outcomes, attendance repeat, the `ExpiredWaitRule` and `UnconfirmedMove` ports, the dispatch gate)
and **005** (parks, UNCONFIRMED times, the ownership record on a confirmed save, late answers and
late successes through 004's `OutcomeSource` port). Ships after 005. It needs nothing of 007, which
supplies the beans behind 006's hook port (Logging).

Approach in one line per part:

- **Expired waits** run in 004's poller, not on the schedule: 006 supplies the beans behind 004's
  two ports, `ExpiredWaitRule` (the pure decision) and `UnconfirmedMove` (the write); 004 records
  and sends a repeat. 004's start-up refuses dispatch `on` while either bean is 004's default, so
  006's two beans are in every context where dispatch may be on.
- **One run at a time** through a lease row on the database clock (`lockAtMostFor` 4 min 15 s,
  `lockAtLeastFor` 30 s), acquired and released by the service's own SQL so the run holds the exact
  identity of its own acquisition.
- **The run's turn is enforced by the database**: each change holds the lease row `FOR SHARE` where
  it still matches this acquisition, so no other run can acquire while it is open, and a deferred
  constraint trigger, the last check before commit, refuses a change whose commit starts after the
  run's cutoff (lease expiry less a 30 s margin).
- **Every decision is a compare-and-set** on `row_version` plus predicates on one database time taken
  after the row locks, so a worker, an event or a late answer that changes the row first always
  wins, and the instance clock is never used.
- **Reads as the submitter**: `hearing.get-share-result-v2` for every row read, and
  `hearing.get-draft-result-v2` only for a resume or save-resend candidate (data-model.md, "When
  each read is made"); 10 s timeout, one attempt, at most 10 in flight, `CJSCPPUID` = the batch's
  `created_by`.

## Technical Context

**Language/Version**: Java 25
**Primary Dependencies**: Spring Boot 4.1 (scheduling, JDBC, Flyway); 004's `cp.HearingReadClient`
(implements `pipeline.port.HearingQueries` over the package-private `cp.PipelineQueryHttp`, a Spring
`RestClient` on the JDK HTTP client), reused as a second instance of reconcile's own, built through
its public constructor with reconcile's timeouts, so no 004 class changes for the reads beyond those Logging names
(T013b's, T100e's and T092g's); cp-auth-rules-filter 1.0.7
(unchanged; reconcile has no inbound request). No new library.
**Storage**: PostgreSQL 15 or later; Flyway **V5** (`V5__reconcile.sql`, see
[data-model.md](data-model.md)). V2 to V4 are 003 to 005's.
**Prerequisites before V5**: VALIDATION_FAILED admitted and `bulk_draft_owner` created (no foreign
key to the batch) by 004's V3, their one owner, which also meets 002 FR-023; 002 ships no migration.
**Testing**: JUnit 5, AssertJ, Mockito; Testcontainers PostgreSQL 15 with two or three runners on
one database, migrated by Flyway from V1; WireMock for hearing's two queries
**Target Platform**: AKS via the shared `springboot-app` chart; every pod schedules reconcile, one
runs it
**Project Type**: web service (background job in it)
**Performance Goals**: threshold workload per run (SC-002): up to 10 orphaned slots, 10 reserved
give-up checks and 100 overdue UNCONFIRMED rows, inside the 225 s between acquisition and cutoff.
A give-up check is one read (share result). An overdue row is one read too: past `D` its budget has
ended, so it is no resume candidate and gets no draft read. A resume or save-resend candidate (within
its budget) takes two reads, the share result then the draft, one after the other; candidates come
after the overdue rows in deadline order and are carried forward when time runs out (FR-007).
Budget with starting values: 10 s to start + 20 s of slot changes + 11 rounds of 10 reads in flight
× 13 s (one read at its 2 s connect and 10 s read timeouts plus a 1 s change) = 173 s.
**Constraints**: no command to any CP context (FR-008); no system user; no personal data, user id
or body in a log line; every time decision on the database clock; additive migration that leaves
the previous release working during a rolling deploy
**Scale/Scope**: at most the cap's worth of hearings in flight (10); UNCONFIRMED rows in the tens
to low hundreds; one job, two hearing queries, one migration

### Assumed defaults and open questions

| Item | Default taken | Closed by |
|---|---|---|
| FR-026 starting values: event wait, interval, give-up budget, reconcile read settings and verification period (spec FR-026, Assumptions) | 60 s (004's setting), 5 min, 30 min; 10 s read timeout, 10 reads in flight, 10 give-up checks per run, 24 h | decided: dev team decision, 23 Dec 2026, to be confirmed by performance testing on STE-42 |
| Ownership evidence (spec FR-020; the FR-028 point below, shared with 002 and 004) | Resume past the save only rows whose save 005 confirmed; a save resend needs no record (spec FR-017a); no ownership write here | decided (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026) |
| A give-up on a partly shared day (this plan) | NOT_SHARED, `give_up_check` UNVERIFIED, so later checks can still correct it | decided by spec US3 scenario 1 ("partly shared, Then the same, unverified") and quickstart.md's `31 ''` partly-shared row |
| A refused read on an ALL_TARGETS_SHARED_PENDING row (this plan, spec FR-012) | A failed read, so the park ends SUCCESS or SHARED_ELSEWHERE as 005 FR-015 requires | this plan |
| Hearing's access rules for the two queries | Hearing authorises each query independently by the submitter's groups; neither is guaranteed by bulk's own submit rule (see consumed-apis.md) | the release gate (004's Dependencies), which includes both reconcile reads by a bulk-only submitter with the same `CJSCPPUID` |
| A non-2xx read other than 401 or 403 (400, 404, 409 …) | A failed read: row unchanged, or an unverified give-up at the deadline; never TECHNICAL_FAILURE (004 and 005 make the same answers TECHNICAL_FAILURE REQUEST_REJECTED; each caller classifies the shared client's `QueryResult.Rejected`, 004's consumed-apis.md) | decided: dev team decision, 23 Dec 2026 (a 404 for good is given up UNVERIFIED and re-checked until its verification period ends) |
| A refused read (401/403) on a CONFLICT_PENDING row | NOT_ELIGIBLE (NOT_PERMITTED), as on any UNCONFIRMED row not parked ALL_TARGETS_SHARED_PENDING | this plan, from FR-012 |

Decided and applied (no longer open): a give-up of a row parked ALL_TARGETS_SHARED_PENDING ends
SHARED_ELSEWHERE with failure code UNATTRIBUTED (done in the roll-up, no label, dashboard only, no
alert; a late share success still makes it SUCCESS); such a row is never checked again, so the
give-up checks cover NOT_SHARED rows only.

Decided 21 Dec 2026 (TA decision) and applied: a resume continues at the step where the row
stopped, in a new attempt after the settle delay, and never reads the draft again: `version_read`,
`read_targets`, `confirmed_defendant_ids` and `share_correlation_ids` are kept, and only
`pending_defendant_id`, `command_correlation_id` and the repeat marker are cleared; step
ATTENDANCE_SENT with no defendant awaited when any defendant is confirmed, else DRAFT_SAVED, so
004's `StepPlanner` sends the next unconfirmed defendant in read order, or the share once all are
(was: restart at DRAFT_SAVED from the first defendant). A save with no confirmation is sent again
(save resend) when the draft read shows hearing's draft still at `version_read`: the row goes back to
READ in attempt + 1, and 004 sends the save at `version_read + 1`; a draft at `version_read + 1`
with no confirmation is given up as before (fail closed; was: every unconfirmed save given up). The
reason: a missing event most likely means hearing was down, not that an event was lost; resending is
safe because hearing refuses a second share with STATE "207" before its version check, a share does
not change the draft version, and a resent save is refused with VERSION "101" once anything is saved
since. Attendance already confirmed is not resent, as it could overwrite a clerk's change.

What 005 (PR #35) relies on, held here as constraints: **one resume only** (005's rule 9 treats
attempt 1 as the only earlier attempt; a second resume would first need a `save_correlation_ids`
column on the hearing row); a row waiting for its resent save (at DRAFT_SENT or READ, or parked
CONFLICT_PENDING by the resend's own 101 or 102), whose save 005 confirms when attempt 1's
draft-saved arrives late, recording ownership at `version_read + 1`, is not given up or made
CONFLICT before its settle delay has passed again (spec FR-018a); and the lock order below.

**FR-028** (shared with 002 and 004, stated identically in their plans; spec FR-020):
Decided (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026): the evidence a resumed attempt's ownership write and 006's give-up and give-up-check writes must hold before recording a version, and before resuming from that draft, is evidence of the specific save bulk sent, that is hearing's correlated draft-saved applied by 005; without it no ownership is recorded and nothing is resumed: a resumed claim whose record does not name the batch ends DRAFT_IN_PROGRESS, a row whose save was never confirmed is given up NOT_SHARED at its deadline unless hearing's draft is still at the version read, when 006 resends the save once (006 FR-017a), and the hearing stays hidden while its draft is unrecorded (fail closed). No looser "version and line ids match" rule is adopted. 005's rule of 21 Dec 2026 stands: attempt 1's late draft-saved records ownership and confirms the resent save, as it is still a correlated draft-saved of a save bulk sent. On this decision 006 resumes past the save only rows
whose save 005 confirmed (step past DRAFT_SENT, `bulk_draft_owner` already naming this batch at
`version_read + 1`) and writes no `bulk_draft_owner` from a draft match, at give-up or at the
give-up check; 004's claim of a resumed attempt then only checks the record, and if no record
matches the row becomes DRAFT_IN_PROGRESS with nothing sent. A save resend (spec FR-017a) is not a
draft match: it needs hearing's draft still at `version_read`, records nothing, and is not checked
by 004's claim (it has no ownership yet); 005 writes the record when it confirms the resent save. The looser alternative (a draft at
exactly `version_read + 1` whose keys are all this batch's line ids is enough) is not adopted, so
there is no draft-match resume, no give-up upsert here and no upsert in 004. Writer tests cover a competing clerk save and a crash after (b) and before the send, on the
decided evidence; 006's land with 006. Records are never deleted to repair an earlier choice.

## Design decisions

### Run, lock and fence (FR-005, FR-006, FR-010)

- `ReconcileScheduler` fires at a fixed rate (`interval`), first after one interval, on reconcile's
  own one-thread task scheduler (`reconcileTaskScheduler`, not a default candidate, as 005's
  `outcomeEventSweepScheduler`; neither Spring Boot's scheduler, which 004's `PipelinePoller` uses, nor
  005's), stopped with the context (dev team decision, 24 Dec 2026): the context's own closed event
  stops a run under way (each pass, row and read's worker looks for the stop first, and a wait on a read
  still unanswered wakes within a 100 ms slice), the scheduler's stop waits for it, which ends promptly
  at any read timeout or cutoff, and its lease is released before the connection pool closes. A failed release is never swallowed (constitution Principle IV):
  after a run that ended it is thrown, and the task scheduler records it; after a run that threw it is
  logged once and added to the run's own failure as suppressed, which is thrown on, so it never hides it
  (dev team decision, 24 Dec 2026; the lease lapses at its `lock_until` either way). It fires only while 004's `PollGate` port is open (the
  gate 004's poller uses; 007 supplies a replacement bean) and the context is not closing. It does
  **not** consult 004's `DispatchGate`: reconcile sends no command, so it keeps settling, giving up
  and freeing slots while dispatch is off. A firing that cannot acquire the lease is skipped.
- `JdbcRunLock` acquires `bulk-reconcile` in **one statement** that returns the lease: an upsert on
  `bulk_job_lock` setting `locked_at = clock_timestamp()`, `lock_until = locked_at +
  lockAtMostFor`, `locked_by = '<host>/<runId>'` (a new UUID per run), only where the existing
  `lock_until <= clock_timestamp()`, `RETURNING locked_at, lock_until, locked_by`. No row returned
  = not acquired. The returned values are the run's `RunLease`; nothing is read back by name.
  **Cutoff** = `lock_until − runMargin`. The run also notes the monotonic time at acquisition, so
  "time left" is measured without the instance clock.
- **Release** in `finally`: `UPDATE bulk_job_lock SET lock_until = GREATEST(locked_at +
  lockAtLeastFor, clock_timestamp()) WHERE name, locked_by, locked_at, lock_until` all equal this
  lease. A stale runner whose lease was taken over matches nothing and leaves the successor's lease
  untouched.
- **Read admission**: a read starts only if connect timeout + read timeout fit before the cutoff,
  judged just before sending. A read that outlives the cutoff is never acted on.
- **Change fence** (`RunFence`, every change; no remote call open):
  1. `set_config('bulkresulting.run_cutoff', <cutoff>, true)`, and `lock_timeout`,
     `statement_timeout` and `idle_in_transaction_session_timeout` set to the time left, so a
     stalled change cannot hold the lease row for long;
  2. `SELECT … FROM bulk_job_lock … FOR SHARE` matching `name`, `locked_by`, `locked_at` and
     `lock_until` of this lease and `clock_timestamp() < cutoff`; no row = cut off;
  3. the change (row locks in the order below, one decision time, compare-and-set);
  4. commit. V5's deferred constraint trigger on `bulk_resulting_hearing` and `bulk_inflight`
     (data-model.md) runs at the start of the commit and raises SQLSTATE `BR001` when
     `clock_timestamp()` has reached the transaction's `run_cutoff`, so a change whose commit
     starts after the cutoff, whatever the pause before it, is refused. Other writers never set
     the setting, so the trigger is not queued for them.

  **What FR-006 gets.** The trigger is a pre-commit check, not a commit deadline: PostgreSQL runs
  deferred triggers before it records the commit, so a server-side stall between the check and
  the commit record (a slow WAL flush, a paused database) can record a commit after the cutoff.
  The plan does not claim otherwise. FR-006 is met by two guarantees together:
  1. **No overlap with another run, absolutely.** The change holds the lease row `FOR SHARE`
     until it commits or rolls back, and another instance's acquiring upsert must lock that row,
     so it waits; its `locked_at = clock_timestamp()` and `lock_until <= clock_timestamp()` test
     are evaluated after the wait. A successor's run therefore starts only after every change of
     the previous run has ended, however long the stall.
  2. **The run's own turn, bounded by the margin.** No change starts its commit after the cutoff,
     and the cutoff is 30 s (`run-margin`) before `lock_until`; only a stall of the commit record
     itself longer than the margin can carry a commit past the lease expiry, and even then (1)
     keeps it before any other run.

  The run's turn therefore ends at the later of `lock_until` and the end of its last open change;
  no change of the run lands after another run has started. A hard commit deadline would need the
  database to refuse a commit record by time, which PostgreSQL does not offer; it is not needed for
  FR-006 under this reading.
- A change refused by the fence (no matching lease row, `BR001`, or a timeout at the cutoff) stops
  the run as **`cut_off`**; the rest is carried forward. The orphaned-slot free never meets a
  timeout on its slot: it locks the slot `FOR UPDATE SKIP LOCKED` and skips a busy one (One run,
  pass 1). A deadlock (40P01) or serialisation failure
  (40001) is retried in a new fenced transaction up to 3 times while time is left (006's own bound).
  Any other database failure stops the run as **`failed`**; a run that ends otherwise is
  **`completed`**.

### One run (FR-007, FR-011)

`runStart` = the lease's `locked_at` (database time).

1. Free orphaned slots: each taken slot no PENDING or IN_PROGRESS row records. Each free locks its
   slot `FOR UPDATE SKIP LOCKED`: a slot whose lock another session holds is skipped at once and
   carried forward to the next run, never waited on to the cutoff, so the run goes on to its checks
   (FR-007: work not reached does not stop give-ups being checked; dev team decision, 30 Dec 2026).
2. Expire unverified give-ups past their verification period (no read; warning line each), then
   check up to the run's reserved number of unverified give-ups whose period has not ended, with
   `give_up_checked_at < runStart`, least recently checked first (sizing below). Ended ones are left
   out on the query's one clock reading, before its limit applies, so they take no reserved place;
   one whose period ended after the run's expiries were read is expired by the next run.
3. Take every UNCONFIRMED row, ordered by give-up deadline `D` computed in SQL, then `bulk_id`,
   `hearing_id`; read and settle, resume or give up each, with at most `reads-in-flight` reads at
   once.
4. With time left, check further unverified give-ups, chosen as in pass 2.

Every read or give-up sets `give_up_checked_at` to a time at or after `runStart`, so a row checked
in pass 2, or given up in pass 3, is excluded from pass 4: each row is read at most once per run
(FR-011).

**Reserved checks, sized from what the queue needs** (FR-021a, US3 scenario 11; dev team decision,
29 Dec 2026). The number of unverified give-ups alone is not enough to size the checks: spread over
the runs in a whole period and counted again each run, the share shrinks as checks verify give-ups,
while the time left to those not read yet runs out, so with every check verifying, about 2,800 of
7,750 give-ups made together would never be read. The run sizes from each unread give-up's place in
the queue and the runs left to it. After the run's expiries, on the database clock:

- a give-up is unread while it has not been checked since it was given up: `give_up_checked_at =
  given_up_at` (the give-up writes both from one `t`);
- over all NOT_SHARED, UNVERIFIED rows whose period has not ended, in the checks' own order
  (`give_up_checked_at`, `bulk_id`, `hearing_id`), k is a row's place, counting every row ahead of it,
  read or not;
- its runs left = ⌊(`given_up_at` + `verification-period` − now) ÷ (`interval` + `lock-at-most-for`)⌋,
  at least 1;
- needed = the largest ⌈k ÷ runs left⌉ over the unread rows, 0 when there are none;
- the run reserves min(`give-up-checks-max-per-run`, max(`give-up-checks-per-run`, needed)) checks,
  least recently checked first.

A row checked and still unverified goes to the back of the queue, so no row is ever put ahead of an
unread one: a run that makes the checks needed leaves each unread row a place that fits the runs it
has left. R = ⌊`verification-period` ÷ (`interval` + `lock-at-most-for`)⌋ runs are guaranteed within
any period (155 at the starting values: 24 hours, runs at most 9 minutes 15 seconds apart; the
start-up rule `verification-period` ≥ `interval` + `lock-at-most-for` keeps R at least 1). Supported
backlog: R × `give-up-checks-max-per-run`, 7,750 at the starting values (50 a run): as long as no more
than that are unverified at once, each give-up is read within its period, whether the checks verify or
fail and whatever the UNCONFIRMED backlog. The guarantee of R runs, and so the supported backlog, holds
only when what is left of the period after R times (`interval` + `lock-at-most-for`) covers the time a
run takes to reach its last reserved check: 375 s at the starting values, against a 225 s window.
When less is left, as when the period is an exact multiple of (`interval` + `lock-at-most-for`), one run
fewer is guaranteed and the supported backlog is (R − 1) × `give-up-checks-max-per-run`.
At 50 reserved checks the worst-case run (every read at
the 10 s timeout) is 10 s to start + 20 s of slot changes + 15 rounds of 10 reads × 13 s (2 s connect + 10 s read + 1 s change) =
225 s, exactly the 225 s window, with
the 100 overdue UNCONFIRMED rows of the threshold workload still read: a check and an overdue row
are one read each (an overdue row is past its budget, so no draft read). A resume or save-resend
candidate takes two reads, share then draft (2 × (2 s + 10 s) + 1 s at the timeouts); candidates are ordered
after the overdue rows by `D` and are carried forward when time runs out, so they are not inside
this bound. Beyond the supported backlog,
a give-up not reached before its period ends is expired unverified at that run's pass 2 (warning
line; 007's `give_up_unverified_expired`, dashboard only): the behaviour is stated, not silent.
Pass 4 uses any time left for further checks.

Work not reached before the cutoff is left unchanged for the next run; no row is given up without
a share-result read made on the run that gives it up. The rules for each change are in
[data-model.md](data-model.md); the reads are in [contracts/consumed-apis.md](contracts/consumed-apis.md).

### Expired waits (FR-001 to FR-004)

006 implements both of 004's ports as written in 004's row-contract.md (package `pipeline.port`)
and changes no class in `pipeline`. 004's poller calls them on a claimed row at DRAFT_SENT,
ATTENDANCE_SENT with a defendant, or SHARE_SENT, past its deadline with no outcome:

- **`ReconcileExpiredWaitRule implements ExpiredWaitRule`**:
  `ExpiredWaitDecision decide(Step step, String currentCorrelationId, String repeatMarker)`, pure,
  writes nothing. ATTENDANCE_SENT and `repeatMarker` not equal to `currentCorrelationId` →
  **REPEAT** (004 records and sends it, 004 FR-030; an attendance timed out after sending counts
  as sent); anything else → **UNCONFIRM**. It never returns WAIT.
- **`JdbcReconcileStore implements UnconfirmedMove`**:
  `boolean moveToUnconfirmed(HearingRowRef row, int rowVersion, UUID claimToken)`, called by 004
  on UNCONFIRM. 004 calls the port directly, outside `JdbcHearingRows.underClaim`
  (`PipelineWorker.expiredWait`), and the port carries no bounds, so 006's adapter opens and bounds
  its own transaction, as 004 plan.md's Transaction bounds name it, with no 004 change: its first
  statement sets `idle_in_transaction_session_timeout` to 004's idle limit (`pipeline.idle-limit`),
  and before each statement `lock_timeout` and `statement_timeout` are set again by the server to
  what is left of the row's `claim_deadline_at − clock_timestamp()` (at least 1 ms), so a move that
  waited most of its allowance on the slot lock has only the rest for its later statements. Once the
  CAS is won, the slot release's allowance runs to `claim_deadline_at` plus 004's write reserve
  (`pipeline.write-reserve`), as 004's items (2) and (4) say, so a CAS won close to the deadline still
  leaves time for the release; a release ended there is rolled back with the CAS, and the move is lost as
  below, its claim left to expire. One difference from 004's item (2), deliberate: up to and including
  the CAS the allowance runs to `claim_deadline_at` itself, not to the deadline less the write reserve.
  The move need not stop early, because it makes no call to hearing and its CAS checks the deadline
  itself. A move
  stalled between two statements has its session ended by the server (SQLSTATE `25P03`), and that,
  like a lock or statement timeout or a deadlock, is a lost move (rolled back, `false`), classified
  by the first SQLSTATE as `RunFence` classifies it (`55P03`, `57014`, `40P01`, `25P03`; any other
  failure propagates). Its safety does not rest on those bounds: the CAS on `claim_token` and
  `claim_deadline_at > t` (004's write fence) loses whenever the claim's processing deadline has
  passed. It never runs under 006's run lease or cutoff (it does not set
  `bulkresulting.run_cutoff`, so V5's trigger is never queued for it). One transaction, lock order
  slot → row (the batch → slot → row → ownership order with no batch lock: the roll-up is
  unchanged):
  1. read the row's `inflight_slot` unlocked; lock that slot (`token_id` = it, holder `hearing_id`
     and `bulk_id` matching), then the hearing row `FOR UPDATE`, and re-check that `inflight_slot`
     is unchanged (changed: lost, roll back);
  2. **then** read `t = clock_timestamp()`, so a wait on either lock is never counted as claim time;
  3. CAS the row: `row_version = rowVersion`, `status = 'IN_PROGRESS'`, step one of the three,
     `claim_token = claimToken` and `claim_deadline_at > t` (004's write fence: the processing
     deadline, always earlier than `claim_expires_at`, so it also implies a live claim). `now()`
     (transaction start) is never used: a transaction that waited on a lock past the processing
     deadline must lose, even while the claim itself is still live;
  4. applied → free the slot (matched on `token_id`, `hearing_id` and `bulk_id`; all three holder
     columns cleared) and, in the same transaction, set `status = 'UNCONFIRMED'`, clear the claim,
     `next_attempt_at` and `inflight_slot`, set `last_unconfirmed_at = t` and, if null,
     `first_unconfirmed_at = t`, `updated_at = now()`, bump `row_version`; return `true`. Lost (row
     changed or processing deadline passed at `t`) → roll back, return `false`.

It makes no observer call. Once it returns `true` (committed), 004 calls
`PipelineObserver.movedToUnconfirmed`. On `false` 004 handles it as any lost write (004 plan,
Compare-and-set): it ends the run without releasing its claim, which expires; the row is judged
afresh on its next claim.

004 ships `WaitAgainExpiredWaitRule` (always WAIT) and `UnreachableUnconfirmedMove` (throws if
called), both `@ConditionalOnMissingBean`. 006's two beans make both defaults step aside; they stay
in 004's code, unchanged and still tested by 004. 006's beans are unconditional (no setting turns
them off), because 004's start-up refuses dispatch `on` while either port has 004's default.
`ReconcileWiringIT` asserts that the context holds exactly 006's two beans for the ports and that
dispatch `on` then starts; `on` also needs 005's outcome source active
(`PipelineDefaultsAutoConfiguration` refuses it with an `InactiveOutcomeSource`), so that IT enables
events with an embedded broker (T026). 004 plan.md's `ExpiredWaitWiringIT` is not a class of its
own here: its cases are covered by `ExpiredWaitIT`, `ReconcileWiringIT` and `MixedOutcomeRestartIT`
(T024, T026 and T053). The pipeline never writes UNCONFIRMED itself
(004 FR-033). The seam is in [contracts/slice-seams.md](contracts/slice-seams.md).

### Concurrency (FR-009)

- Lock order: lease row → batch → in-flight slot → hearing row → draft-ownership record (004's
  order batch → slot → row → ownership, with the lease row first); each transaction takes only the
  locks it needs, in that order (data-model.md, Writes): a give-up or other final status batch →
  slot → row compare-and-set → batch roll-up; the move to UNCONFIRMED slot → row compare-and-set
  only; a resume or save resend slot → row. 005 relies on this order.
- Every write that changes a row's status, step or failure code sets `updated_at = now()` in the
  same statement. Every slot release frees the slot matched on `token_id`, `hearing_id` and
  `bulk_id` and clears the row's `inflight_slot` in the same transaction; a resume that takes a
  slot sets both sides.
- `command_correlation_id` is treated as sent only while the step shows it sent; share ids are
  possibly sent exactly when listed in `share_correlation_ids`, which 004 trims on a not-sent
  rollback and the resume keeps.
- Reconcile changes only UNCONFIRMED rows (no claim by construction), NOT_SHARED rows under a
  give-up check (final, never claimed) and orphaned slots. A resume additionally requires no live
  claim. Every changed row is left unclaimed.
- Every final status it writes releases nothing (an UNCONFIRMED row holds no slot) and rolls up
  the batch through 004's `BatchRollup` in the same transaction (FR-014); SHARED_ELSEWHERE
  (UNATTRIBUTED) counts as done.
- A lost compare-and-set is dropped; the row is judged again on the next run.

### Settings (FR-026)

Typed under `bulkresulting.reconcile` in its own record, `config.ReconcileProperties`
(`@ConfigurationProperties("bulkresulting.reconcile")`, as 004's `PipelineProperties` and 005's
`OutcomeEventsProperties` are), not inside 003's `BulkResultingProperties`. Starting values: user
decision, 23 Dec 2026, to be confirmed by performance testing on STE-42 (spec FR-026). The rules live in `reconcile.ReconcileSettingsRules` (core,
inside the coverage gate); `config.ReconcileSettingsValidator` only calls them at start-up and
refuses to start naming the setting. None is published by `GET /config`.

| Setting | Env | Default |
|---|---|---|
| `interval` | `BULK_RECONCILE_INTERVAL` | 5m |
| `give-up-budget` | `BULK_RECONCILE_GIVE_UP_BUDGET` | 30m |
| `lock-at-most-for` | `BULK_RECONCILE_LOCK_AT_MOST_FOR` | 255s (4 min 15 s; dev team decision, 24 Dec 2026) |
| `lock-at-least-for` | `BULK_RECONCILE_LOCK_AT_LEAST_FOR` | 30s |
| `run-margin` | `BULK_RECONCILE_RUN_MARGIN` | 30s |
| `connect-timeout` | `BULK_RECONCILE_CONNECT_TIMEOUT` | 2s |
| `read-timeout` | `BULK_RECONCILE_READ_TIMEOUT` | 10s |
| `reads-in-flight` | `BULK_RECONCILE_READS_IN_FLIGHT` | 10 |
| `give-up-checks-per-run` | `BULK_RECONCILE_GIVE_UP_CHECKS_PER_RUN` | 10 |
| `give-up-checks-max-per-run` | `BULK_RECONCILE_GIVE_UP_CHECKS_MAX_PER_RUN` | 50 |
| `verification-period` | `BULK_RECONCILE_VERIFICATION_PERIOD` | 24h |
| settle delay | 004's `bulkresulting.pipeline.event-wait` | 60s |

Rules: every duration positive and every count at least 1; `lock-at-least-for` < `lock-at-most-for`
< `interval`; `connect-timeout` + `read-timeout` + `run-margin` < `lock-at-most-for`;
`give-up-budget` > event wait; `verification-period` ≥ `interval` + `lock-at-most-for` (so R ≥ 1);
`give-up-checks-per-run` ≤ `give-up-checks-max-per-run`; the worst-case run at the maximum (start +
slot changes + ⌈(maximum + 100) ÷ `reads-in-flight`⌉ rounds of (`connect-timeout` + `read-timeout`
+ 1 s), as a read can take its connect and its read time) at most `lock-at-most-for` − `run-margin`,
so `lock-at-most-for` must be at least `run-margin` + the worst-case run. At the starting values the
worst case is 30 s + 15 × 13 s = 225 s, which a lease of 4 min 15 s holds exactly (dev team decision,
24 Dec 2026; 4 min leaves 210 s and is refused). The worst case is counted in `long`, and a sum or a
run longer than the longest `Duration` breaks the rule it is compared in, naming that rule's
setting, never wrapping or failing with an unnamed exception. The default is written `255s`, as
Spring Boot's simple duration format takes one unit only (`4m15s` does not bind). The rounds count one read for each reserved check and each of the
100 overdue rows (no draft read past the budget); a resume or save-resend candidate's two reads
(share then draft) come after them in deadline order and are carried forward, so they are not in
the bound (Reserved checks, above).

### Logging (FR-021, FR-027)

006 writes SLF4J lines with the messages and fields below, its MDC fields spelt as 007's telemetry
contract names them (bulkId, or `batchRef` where 003 FR-033a withholds it, hearing id, `job`,
`runId`); never a user id (submitter's or sharer's), a body or personal data. It imports no 007
type (the seam model of 004's and 007's plans). It owns one hook port, `ReconcileObserver`, with a
no-op default (`@ConditionalOnMissingBean`), called inside the change's transaction for a give-up,
a give-up correction and an unverified give-up's period end, and once at the end of each run with
its run id, `runResult`, start, end and counts (`runFinished(UUID runId, RunOutcome, Instant start,
Instant end, RunCounts)`; the settled counts iterate in status order and cannot be changed). A call inside the transaction may still be rolled back (the `BR001`
check, the roll-up); 007's bean records under a savepoint and writes its lines after commit, and
buffers hook calls to act only in `afterCommit` (007 plan.md, Decisions items 10 and 13). 006's own WARN and INFO lines for a change are written
only after it commits (a `TransactionSynchronization.afterCommit`, or once the fenced transaction
has returned `Done`), so no line names a change that did not land. `hearingGivenUp` carries the resulting status and failure code
(NOT_SHARED with OUTCOME_NOT_CONFIRMED, or SHARED_ELSEWHERE with UNATTRIBUTED) and the last command
reference only when the step shows that command sent (004's `pipeline.CommandRef`, never the
correlation id: an attendance's defendant by its position, a withheld bulkId as its `batchRef`, and none
for a save or share of a batch whose bulkId is shown or an id that cannot be parsed), and whether the
give-up's draft read was made (`draftRead`), as 007's hook-calls.md names them. 007's bean records from those calls the
`hearing_not_shared` (NOT_SHARED only), `late_success` and `give_up_unverified_expired` operational
events, the job status and the job measurements; 006 writes neither and 007 changes no 006 class.
007's tables are created by 007's `V6__operational_telemetry.sql`, after V5.

Alerting is 007's: an alert pages only when an engineer must act at once. Of 006's signals, a
NOT_SHARED give-up (`hearing_not_shared`) and reconcile no longer completing runs (job status)
page; an UNATTRIBUTED give-up, a correction, an expired unverified give-up and every count are
shown on the dashboard only. 006 marks no signal with a route: the routes, the recipients (deployment
configuration) and the 15-minute notification bound are 007's.

| Line | Level | Fields | `ReconcileObserver` call (007 records) |
|---|---|---|---|
| `job run finished` (`job` = reconcile) | INFO (WARN when `failed`) | `runId`, start, end, `runResult` (`completed`, `cut_off`, `failed`), counts: settled by status (one field, `settled`, holding status to count, as 007's telemetry.md writes `calls` and `settings`), resumed, saves resent, given up (verified, unverified), checks made, verified, corrected, expired, carried forward, slots freed, reads failed, reads refused; on `failed` only, `sqlState`, the cause as one bounded value (the SQLSTATE `RunFence` classified the failed change by, `unknown` when it carried none; for a failure outside a fenced change, such as a store query failing, the SQLSTATE it carries, or `none` when it carries none; never exception text) | `runFinished` (job status, `bulk.job.runs`) |
| `hearing given up` | WARN | `bulkId`, `hearingId`, `step` (the last: `read`, `save`, `att` or `share`), `attempt`, `toStatus`, `failureCode` (OUTCOME_NOT_CONFIRMED or UNATTRIBUTED), `parkingReason` (if any), `giveUpVerified` (NOT_SHARED only) | `hearingGivenUp` (`hearing_not_shared` for NOT_SHARED; UNATTRIBUTED: counters only) |
| `give-up corrected` | INFO | `bulkId`, `hearingId`, `fromStatus`, `toStatus` | `giveUpCorrected` (`late_success`) |
| `give-up unverified at period end` | WARN | `bulkId`, `hearingId`, `step` (the last, as above), `parkingReason` (if any) | `giveUpExpired` (`give_up_unverified_expired`) |
| `hearing read failed` | WARN | bulkId, hearing id, operation, HTTP status or failure kind, elapsed | none (004's `CallObserver` on the client) |
| `Reconcile row left unchanged: the stored batch template is not a JSON array` | ERROR | `batch` (bulkId, or `batchRef` where 003 FR-033a withholds it), `column` (`bulk_resulting.template`); no stored value | none |

A row whose batch template is not a JSON array (003 FR-028 lets one through; it gives no line count,
data-model.md, Columns used) is read but never decided, so it is never settled, given up or marked
NOT_ELIGIBLE and stays UNCONFIRMED: each run that reads it writes the ERROR line above, as 003 FR-028
names a corrupted batch, so the stuck row is seen and support can repair the batch (dev team decision,
24 Dec 2026, as the option that changes no decision).

A failed or refused read is logged once by 004's shared `cp.PipelineQueryHttp` (its WARN
`Dependency hearing query failed` line, kept as it is, as 005 plan.md accepts for its 207 read), and
`ReconcileHearingReader` adds 006's own `hearing read failed` line with the reconcile fields; the
run line counts it. For the reads, 004's classes change in three ways only: T013b's `HearingReadClient.shareLines` reads a
missing or null `resultLines` as unreadable, so 004's read step ends such a row TECHNICAL_FAILURE
(UNREADABLE_RESPONSE) with no back-off; T100e's reads a `sharedDate` that is not exactly `yyyy-MM-dd` the
same way (dev team decision, 29 Dec 2026); and T092g's (dev team decision, 25 Dec 2026: option (a)):
`PipelineQueryHttp.get` writes no line and calls no `attemptEnded` for a failed call whose thread is
interrupted, as the read pool's `shutdownNow()` interrupts a read still open as a run ends, so a read
006 abandons records no false hearing failure; its result and the interrupt flag are unchanged, and an
uninterrupted failure still logs once and records its attempt. The call hook (`CallObserver`) tags reconcile's reads
with 004's step `read` (`HearingReadClient.STEP`); the tag stays `read` (dev team decision, 23 Dec 2026: no 004 change; 007 may tell reconcile's reads apart by operation).

### Testing

Test classes and levels (unit = JUnit + Mockito; WireMock = client test against stubs; IT =
Testcontainers PostgreSQL 15, migrated from V1, plus WireMock). Every reconcile IT ends with a
WireMock verification that no `POST` (no command) reached any stub (FR-008, US6 scenario 4).

| Covers | Class | Level |
|---|---|---|
| US1.1–1.3, SC-001 (with a 3 s event wait; starting values in non-functional testing); 004 plan.md's `ExpiredWaitWiringIT` cases (with T053) | `ExpiredWaitIT` (with 004's poller; includes a move whose processing deadline passes while it waits on a test-held row lock and its claim is still live at `t`: lost, nothing written, slot still held, 004 ends its run; a committed move: slot free and `inflight_slot` NULL together, `updated_at` changed, 004's `movedToUnconfirmed` called once and no `ReconcileObserver` call), `ReconcileExpiredWaitRuleTest` (REPEAT / UNCONFIRM over 004's three arguments), `ReconcileWiringIT` (006's beans replace both 004 defaults; with 005's outcome source active, dispatch `on` starts with them; a reconcile run settles a row while dispatch is `off`) | IT, unit |
| US1.4, US3.2, US3.6 (search listing) | `ReconcileSearchIT` (with 002's search) | IT |
| US2.1–2.5 | `ReconcileSettleIT`, `ReconcileDeciderTest`, over two target offences: SHARED (this batch's, others'), PARTLY_SHARED (not settled; CONFLICT from CONFLICT_PENDING after the delay; never resumed; ALL_TARGETS_SHARED_PENDING waits), NOT_SHARED; a shared line for an offence outside `read_targets` ignored; `updated_at` set on every status change | IT, unit |
| US2.6, read outcomes, submitter's `CJSCPPUID`, strict body rules | `ReconcileHearingReaderTest`: raw share lines (every line with a UUID `offenceId`, a missing one a failed read, as 004's `HearingReadClient` reads them); the draft answer through the shared `DraftAnswerParser` as a `HearingDraft` (the hearing UI's compressed draft is another writer's draft, never a failed read); `ReconcileDeciderTest` judges the lines (`SharedDayRule`, `ResultLineIds`) and treats a refused read on an ALL_TARGETS_SHARED_PENDING row as a failed read | WireMock, unit |
| US3.1, 3.3–3.7, 3.9–3.11 | `ReconcileGiveUpIT` (a partly shared day at the deadline: NOT_SHARED, UNVERIFIED; a give-up at DRAFT_SENT writes no ownership record; an ALL_TARGETS_SHARED_PENDING give-up, whether the read showed nothing, part or failed: SHARED_ELSEWHERE, UNATTRIBUTED, no `give_up_check`, done in the roll-up, `hearingGivenUp` with that status and code), `ReconcileRunnerTest` (reserved checks between the least and the maximum, sized by what the store says the queue needs, worked out after the expiries; once per run), `JdbcReconcileStoreIT` (the checks needed: unread and read rows mixed, ended periods left out, staggered give-up times), and a saturated run in `ReconcileGiveUpIT` at the same proportions with short settings, so R is small (for example a verification period of a few intervals): R × `give-up-checks-max-per-run` unverified give-ups and a larger overdue UNCONFIRMED backlog, reads stubbed, run after run on a test clock (the worst-case timing at the maximum is the settings rule above, unit-tested; no 8,000-row build-time IT), every give-up checked within its period, once with every check failing and once with every check verifying, and the UNCONFIRMED pass still reaching rows each run; at the supported backlog plus a margin the ones not reached expire unverified with a warning line | IT, unit |
| US3.8, US3.10 (late success), US3.12 | `ReconcileLateSuccessIT` (with 005's listener; an UNATTRIBUTED row turned SUCCESS by a late share success and never changed back, `shared_by` the batch's `created_by` and `shared_at` the kept event's `received_at`) | IT |
| US4.1–4.10, FR-017a, FR-018a, FR-020 | `ReconcileResumeIT`: on the decided evidence, a row whose save 005 confirmed is resumed, keeping `version_read`, `read_targets`, `confirmed_defendant_ids` and `share_correlation_ids`; stuck at attendance for the second of two defendants (ATTENDANCE_SENT, no defendant awaited; only the second defendant's attendance, then the share, sent); stuck at attendance for the first (DRAFT_SAVED); stuck at share (only the share sent again, under a new id; a 207 answered settles through 005); save resend: a row at DRAFT_SENT with hearing's draft at `version_read` (and with the `targets` answer, `version_read` 0) goes to READ in attempt + 1 and the save is sent at `version_read + 1`, with no ownership record written or checked; a row at DRAFT_SENT with the draft at `version_read + 1` and no record is not resumed and is given up NOT_SHARED at `D`; a resent save answered VERSION "101" parks CONFLICT_PENDING and is not made CONFLICT before the settle delay has passed again; a competing clerk save at the same version is not resumed; a second resume never made; a crash after (b) and before the send; no draft-match resume (FR-028: no looser match is adopted) | IT |
| US5.1–5.2 | `OrphanedSlotIT` (holder columns and `inflight_slot` cleared in one transaction) | IT |
| US6.1–6.3, 6.5, SC-005 | `ReconcileLockIT`: three runners; a runner killed mid-run; a stale runner returning after another pod acquires (no write lands, its release leaves the successor's lease); a change held across the cutoff by a test row lock; a pause after the last statement and before commit, past the cutoff (commit refused with `BR001` on PostgreSQL 15); a successor's acquisition attempted while a change holds the lease row (it waits and acquires only after that change ends); a deadlock retry near the cutoff; a read delayed past the cutoff; the instance clock ten minutes ahead | IT |
| US6.6 (settings) | `ReconcileSettingsRulesTest` | unit |
| US6.6 (run line), SC-006, FR-021, FR-027, Principle VII | `ReconcileLoggingIT`: log capture of the five lines with their fields; no line holds a user id, body or name | IT |
| SC-002 | `ReconcileThresholdIT`: the threshold workload with 0.5 s stubbed answers, all handled in one run; the 5 s timing in non-functional testing | IT |
| SC-003 | Fault-injection suite (killed instance, lost, late and replayed events, clerk sharing, slot re-taken, cap lowered): no double share, one final status each, counts match rows, ownership record never goes back, no slot above the cap | IT |
| SC-003, joint with 004 and 005 | 004's `MixedOutcomeRestartIT`, in which 006 takes part: three hearings through the real submit, 005's listener and 006's writers, one worker stopped at the committed send boundary; the batch ends PARTIAL with counts equal to the rows and every slot released (both sides), and 004's `PipelineInvariants` query passes | IT |
| V5 | `MigrationV5IT`: the real chain V1 → V5 with rows present; the previous release's statements still succeed; the trigger is not queued for a write without the setting | IT |

Red-run convention (constitution II): each test task first lands the compile-safe seams (ports,
records, empty adapters), so the recorded red run is a failing assertion, never a compile error.

## Constitution Check

Constitution 1.2.0.

- **I. Contract First**: no endpoint or model change; the hearing queries are consumed and read
  into records holding only `resultLines[].resultLineId`, `offenceId`, `sharedDate`, `delegatedPowers.userId`
  and the draft's `version`. PASS
- **II. TDD**: every rule above has a failing test first; the lock and cutoff behaviour is proved
  in integration tests against a real PostgreSQL, not mocks; the settings rules sit in a covered
  package; coverage gate unchanged. PASS
- **III. Ports and Adapters**: `reconcile` (core) owns `ReconcileStore`, `HearingRecordReader` and
  `RunLock` and imports no JDBC or HTTP type; adapters live in `batch`, `cp` and `scheduling`; the cp
  reader returns raw share lines and the draft classification, and the core `ReconcileDecider` applies
  `SharedDayRule` and `ResultLineIds`. PASS
- **IV. Explicit Failure**: a failed read is classified into a read outcome, logged once and
  counted, and leaves the row for the next run, as FR-012 requires; a database failure stops the
  run as failed; nothing is swallowed. The bounded retry (3) of a deadlock or serialisation failure
  is this plan's, as 004's is; the spec names no retry. With no request to answer, each failure
  is recorded on the row or left for the next run and logged, as Principle IV's clause for a path
  with no request to answer (1.2.0) states. PASS
- **V. Acting as the User**: reads carry the submitter's id stored on the batch; no system user,
  no fallback. There is no inbound request; Principle V (1.2.0) has such a path act as the
  batch's submitter. PASS
- **VI. Court Consistency**: not touched (submit's rule). PASS
- **VII. Privacy in Telemetry**: lines carry ids, counts, statuses and HTTP facts only; sharer and
  submitter ids are stored, never logged; a log-capture test proves it. PASS
- **VIII. Estate Conventions**: Gradle; Flyway V5 additive (new nullable columns, a new table, a
  trigger function and two triggers, new indexes, no drop or rename, no data change); British
  English. PASS
- **IX. Public Repository**: no hostnames, names or environment values; settings are placeholders.
  PASS
- **X. Scope**: only what 006's spec names; AEC slot release, booking ids and the recovery of a
  submit that died while reserving are deferred to a later AEC slice. PASS
- **Technology Stack**: the persistence line (1.2.0) already names `V5__reconcile.sql` with the
  give-up columns and `bulk_job_lock`. No library is added. PASS

## Project Structure

### Documentation (this feature)

```text
specs/006-reconcile/
├── spec.md
├── plan.md                  this file
├── data-model.md            V5, columns used, transitions, change rules
├── quickstart.md
└── contracts/
    ├── consumed-apis.md     hearing's two queries
    └── slice-seams.md       what 006 supplies to and uses from 002 to 005
```

### Source Code

```text
src/main/java/uk/gov/hmcts/cp/bulkresulting/
├── reconcile/                     core: no JDBC, HTTP or Spring Web imports
│   ├── ReconcileExpiredWaitRule   implements pipeline.port.ExpiredWaitRule (004's port): FR-002 pure decision
│   ├── ReconcileRunner            one run: order, admission, reserved checks, once-per-run, counts, outcome
│   ├── ReconcileDecider           settle / CONFLICT / resume / save resend / give-up / give-up-check outcomes
│   ├── ReconcileSettings          the settings as the core reads them, 004's event wait included
│   ├── ReconcileSettingsRules     the FR-026 consistency rules
│   ├── GiveUpCheck                give_up_check values: UNVERIFIED, VERIFIED, CORRECTED, EXPIRED
│   ├── GiveUpEvent, CorrectionEvent, ExpiryEvent   what ReconcileObserver is told of a give-up, a correction, an expiry
│   ├── RunCounts, RunOutcome      what a run did and how it ended
│   ├── RunLease, ReadOutcome (sealed: ShareLines(List<ShareLine>), DraftAnswer(HearingDraft), Failed, Refused)
│   ├── UnconfirmedRow, GiveUpCheckRow   candidate snapshots (row version, step, times, batch submitter, date)
│   ├── HearingReadKey             what a read needs of a row; both snapshots provide it
│   ├── RowDecision, ReconcileStatus, ReconcileFailureCode   a row's decision and the values it writes
│   ├── ReconcileStore, HearingRecordReader, RunLock, ReconcileObserver   ports
│   └── NoOpReconcileObserver      default for ReconcileObserver, bound by config.ReconcileDefaultsAutoConfiguration
├── batch/
│   ├── JdbcReconcileStore         candidate queries, fenced CAS changes, orphaned slots; implements pipeline.port.UnconfirmedMove;
│   │                              in package batch, so it reuses the package-private BatchRollup.rollUp / freeSlot and
│   │                              BatchLocks.lockBatch / lockSlot; its own slot taking (004's rule, re-implemented)
│   └── RunFence                   cutoff setting, timeouts, lease-row match
├── cp/
│   └── ReconcileHearingReader     HearingRecordReader over its own 004 HearingReadClient instance
│                                  (public constructor, reconcile timeouts; HearingReadClient uses the
│                                  package-private PipelineQueryHttp); returns raw share lines and the
│                                  HearingDraft classification (DraftAnswerParser); 006's read-failure line
├── scheduling/
│   ├── ReconcileScheduler         fixed-rate firing, gated by 004's PollGate port only (not DispatchGate)
│   └── JdbcRunLock                RunLock: acquire with RETURNING, release by lease identity
└── config/
    ├── ReconcileProperties        @ConfigurationProperties("bulkresulting.reconcile") record (not in BulkResultingProperties)
    ├── ReconcileSettingsValidator start-up refusal, delegates to ReconcileSettingsRules
    ├── ReconcileConfiguration     beans: the settings validator; then reconcile's own HearingReadClient (not a
    │                              HearingQueries bean), runner, run lock
    └── ReconcileDefaultsAutoConfiguration   NoOpReconcileObserver under @ConditionalOnMissingBean, listed in
                                   META-INF/spring/...AutoConfiguration.imports
src/main/resources/
├── application.yaml               bulkresulting.reconcile block
└── db/migration/V5__reconcile.sql
```

**Structure Decision**: the single-project layout of 001. The core rules sit in a new `reconcile`
package behind ports; the store, fence and lock are adapters next to the existing `batch` and `cp`
adapters. Shared rules are reused from earlier slices, never copied, where they are reachable: 004's
`SharedDayRule`, `ResultLineIds`, `BatchRollup` and `BatchLocks` (package-private, reached because
`JdbcReconcileStore` is in `batch`), `DraftOwners.namesBatchAt`, `HearingReadClient` (over its
package-private `PipelineQueryHttp`) and the shared `cp/hearing/DraftAnswerParser`. Two rules are
private to 004 classes and are re-implemented, not shared, to change no 004 code: the slot taking
in `JdbcHearingRows`' claim (lowest free slot at or below the cap, pinned by T043's cap-lowered
case) and the draft rule in `ReadStep` (see [contracts/slice-seams.md](contracts/slice-seams.md)). 006 writes no draft-ownership record: 005 is the
only writer of `bulk_draft_owner` (FR-028).

## Complexity Tracking

| Item | Why needed | Simpler alternative rejected because |
|---|---|---|
| Database-enforced turn (lease row held `FOR SHARE` until each change ends, deferred constraint trigger as the last check before commit, timeouts per change) | FR-006: no change may land after another run starts, however slowly the run proceeds, and none may start committing after the cutoff | Checking the time in Java before commit, or relative timeouts alone, let a pause land a change after the cutoff and alongside a successor. The trigger is a pre-commit check, not a commit deadline (see Run, lock and fence) |
| The service's own lease SQL instead of a lock library | The run must hold the exact identity of its acquisition and release only that; a library that acquires without returning the lease forces a read-back that can capture a successor's lease | Read-back by job name validates the wrong acquisition after a pause |
| Per-row read failures carried forward, not raised (Principle IV) | FR-012: one hearing's failure must not stop the run; the give-up bounds the wait | Failing the whole run on one read would starve every other row |
| `give_up_check` state column instead of a single verified flag | FR-021a needs four states (unverified, verified, corrected, expired), and the index of rows to check is on one of them | Two flags allow combinations with no meaning and make the check query harder to index |
