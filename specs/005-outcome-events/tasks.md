# Tasks: Hearing outcome events for bulk resulting (the save, share and rejection outcomes)

**Input**: `specs/005-outcome-events/` — spec.md, plan.md, data-model.md, contracts/hearing-public-events.md,
contracts/consumed-apis.md; 004's row contract (`specs/004-hearing-pipeline/contracts/row-contract.md`)
**Branch**: `dev/005-outcomes`, from `main` at `c56890a` (PR #32 merged; `./gradlew build` green in
the worktree, 2m 48s)
**Tests**: mandatory (constitution Principle II). Every behaviour task is a pair: a **red** test task
that lands its compile-safe seams so the recorded red run is a failing assertion, never a compile
error; then a **green** task quoting the green run. A task that only pins code already built says so
and records its first run as green. Tick a task with its commit SHA once its test passes in a full
`./gradlew build`.

**Paths**: `{main}` = `src/main/java/uk/gov/hmcts/cp/bulkresulting`,
`{test}` = `src/test/java/uk/gov/hmcts/cp/bulkresulting`.

**Built** (commit `b0b30b8`, PR #32), kept as done:
- [x] Subscription, envelope reading, listener, error handler and outcome source (FR-001, FR-002, FR-006) (`b0b30b8`)
- [x] Intake: foreign drop with no read, one lookup, keep with `ON CONFLICT DO NOTHING` (FR-003, FR-004, FR-005, FR-007, FR-008) (`b0b30b8`)
- [x] V4: `bulk_event_inbox`, `first_unconfirmed_at`, `last_unconfirmed_at` (`b0b30b8`)
- [x] Rules 1 to 3 (receipt checks, step check) and the attendance rules 4 to 6 and 10 to 12 (`b0b30b8`)
- [x] The applier's compare-and-set, re-judging on a lost one, failure counting to ERROR, and the sweep (FR-009) (`b0b30b8`)

Today a save or share event is kept as RECEIVED with reason `RULE_NOT_BUILT` and re-judged by every
sweep. This feature replaces that wait with the rules below, so those events are applied by the next
sweep after deployment with no manual step (T006's backlog case).

**Decisions taken for this task list** (recorded in plan.md by T024):
- Draft ownership (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026): recorded only once hearing's draft-saved confirms bulk's own
  save. This feature is the only writer of `bulk_draft_owner`; 004's resume claim and 006 read it.
  A save hearing applied whose draft-saved never arrives records no ownership: the row goes
  UNCONFIRMED (006) and stays hidden from bulk search while its draft is unrecorded (fail closed).
  No looser "version and line ids match" rule is added.
- 004's roll-up is reached through a public entry in `batch` (today `BatchRollup` is package-private);
  its rule and SQL are unchanged, and 004's send path is not touched.
- The existing `OutcomeRulesTest` and `OutcomeEventsIT` cases that assert `RULE_NOT_BUILT` for a save
  answer pin behaviour this feature's spec replaces (FR-012, FR-013); they are changed to the spec's
  outcome in the task that builds it, and the change is named in that task's tick. No other existing
  assertion changes.
- Decision names follow plan.md where it names them (`Park`, `Settle`, `LateSuccess`,
  `NeedsSharedRead`); the save confirmation is `ConfirmSave`, beside the built `ConfirmAttendance`.
- **US2 sc 6** is covered on `main`: 002's T035 to T038 bind `JdbcBulkDraftVersions` in production
  and delete `NoBulkDraftVersions` (PR #39, merged as `c361563`). This feature's earlier label checks
  use hearings with no draft (draft read stubbed empty), written while that was unmerged. US2 sc 6 is
  asserted by 002's
  `OwnershipSearchJourneyIT` (002 T045): this feature's listener writes the ownership record from
  hearing's correlated draft-saved (T006) and the production search reads it.
- Joint suites write rows as 004 and 006 write them, per 004's row contract (plan.md, Test approach);
  no 006 code is built here.

## Phase 1: Setup

- [x] T001 Record the baseline in this file's header (done above: `c56890a`, full build green). The
  task list itself landed as `fcf2469` (docs only), the base of this range (`fcf2469`)

## Phase 2: Foundational (blocks every story)

- [x] T002 Red: `{test}/config/OutcomeEventsConfigurationTest.java`: with no bean of its own the
  context holds the no-op `OutcomeEventObserver`; a supplied bean replaces it
  (`@ConditionalOnMissingBean`). Seams: `{main}/events/port/OutcomeEventObserver.java` with every
  method of 007's hook-calls.md as a default no-op (`messageReceived(eventName, kept, lag)`,
  `writeLost()`, `finalChange(StatusChange, errorType, errorCode)`, `lateSuccess(StatusChange)`,
  `parked(StatusChange)`, `confirmationApplied(step, sinceSent)`), `NoOpOutcomeEventObserver`.
  Also red for T003's calls: `EventIntakeTest` (every message taken told with kept and lag, lag absent
  with no `createdAt`), `OutcomeEventApplierTest` (`writeLost` once per lost compare-and-set) and
  `EnvelopeReaderTest` (`_metadata.createdAt` read, absent or unreadable null, never a failure).
  Further seams: `{main}/config/OutcomeEventsDefaultsAutoConfiguration.java` (an auto-configuration,
  as 004's `PipelineDefaultsAutoConfiguration`, so a replacement always wins; the seam's bean has no
  condition), `ReceivedEvent.createdAt` (a four-argument constructor kept), the intake taking the
  observer and a `Clock`, the applier taking the observer. Red (`./gradlew test --tests
  '*OutcomeEventsConfigurationTest' --tests '*EventIntakeTest' --tests '*OutcomeEventApplierTest'
  --tests '*EnvelopeReaderTest' -Dtest.noFailFast=true`): 34 tests, 4 failed: the supplied observer
  did not replace the default (`AssertionError`, the context refused the second definition), 2
  `WantedButNotInvoked` (`messageReceived`, `writeLost`), 1 `AssertionFailedError` (`createdAt` null) (`fd2d5ba`)
- [x] T003 Green: `NoOpOutcomeEventObserver` wired `@ConditionalOnMissingBean` in
  `{main}/config/OutcomeEventsConfiguration.java`; the intake calls `messageReceived` and the applier
  `writeLost` (no change to what they decide). As built: the default is wired in
  `OutcomeEventsDefaultsAutoConfiguration` (registered in `AutoConfiguration.imports`), not in
  `OutcomeEventsConfiguration`, because `@ConditionalOnMissingBean` is reliable only in an
  auto-configuration (004's pattern) and the observer must exist whatever the events setting; the
  envelope reads `_metadata.createdAt` for the lag. Green: 34 tests, 0 failed; `OutcomeEventsIT` 10
  tests, 0 failed with the default bean; Checkstyle and PMD clean (`c3e2ac4`)
  Review round 1 fix: the event name told to `messageReceived` is bounded (one of the six wire names,
  else `other`, as 007's `bulk.events.received` tag expects). Red (`./gradlew test --tests
  '*EventIntakeTest'`): 6 tests, 1 failed, `ArgumentsAreDifferent` (the raw name was told) (`a0f9226`);
  green: 6 tests, 0 failed (`17eb1a2`); full build green, 1196 tests, 0 failed
- [x] T004 Red: `{test}/integration/JdbcOutcomeTransactionsIT.java` (Testcontainers): the row as the
  applying transaction reads it carries `share_correlation_ids`, `version_read`, `inflight_slot`,
  `step_started_at`, `first_unconfirmed_at` and `read_targets` with each defendant's offence ids; the
  batch facts (`created_by`, `hearing_date`, status, template line count, `batch_ref`). Seams: the new
  `HearingRowState` components and `{main}/events/OutcomeBatchFacts.java`, filled with nulls/empties.
  Also red for T005's entry: the same suite locks, frees the slot held and rolls the batch up through
  it (COMPLETED), and with no slot held rolls up only (FAILED). Further seams: the batch facts carried
  as the row state's `batch` component (the rules' signature unchanged); `{main}/batch/OutcomeRollup.java`
  (`lockBatchAndSlot`, `freeSlotAndRollUp`) doing nothing; `OutcomeRulesTest`'s two row builders pass
  the new components (no assertion changed). Red (`./gradlew test --tests '*JdbcOutcomeTransactionsIT'
  --tests '*OutcomeRulesTest' -Dtest.noFailFast=true`): 19 tests, 4 failed, all in
  `JdbcOutcomeTransactionsIT` on assertions (share ids empty, `batch_ref` null, slot not held, batch
  still IN_PROGRESS); `OutcomeRulesTest` 15 of 15 passed (`6d98ba3`)
- [x] T005 Green: `JdbcOutcomeTransactions` reads them; `{main}/batch/` gains a public roll-up entry
  over `BatchRollup.freeSlotAndRollUp` with 004's lock order and rule unchanged. As built: one read
  joins the row to its batch; `read_targets` is read with each defendant's offence ids and master
  defendant, as 004's row store reads it; `{main}/batch/OutcomeRollup.java` locks the batch
  `FOR UPDATE`, then the row's slot, and after the caller's compare-and-set calls
  `BatchRollup.freeSlotAndRollUp` unbounded (005's applying transaction has no claim deadline);
  `BatchRollup` itself unchanged. Not yet called by the applier (T007, T009 and T011 call it). Green
  (same command, with `OutcomeEventsIT`): 29 tests, 0 failed. Full `./gradlew build
  -Dtest.noFailFast=true`: exit 0, 1195 tests, 0 failed; Checkstyle, PMD and the coverage gate passed
  (report: line 98.2%, branch 92.9%) (`9e68d70`)
  Review round 1 refactors, touching 004's `JdbcHearingRows` without changing its behaviour:
  `e63b072` moves the `read_targets` parse into `{main}/batch/ReadTargetsJson.java`, shared with
  `JdbcOutcomeTransactions` (the private `readTargets` keeps its null check and the parse is the same
  code); `2c424e9` moves `finalMove`'s two lock queries into `{main}/batch/BatchLocks.java`, used by
  `finalMove` and `OutcomeRollup` (the same SQL in the same order, batch then slot, with
  `bounds.next()` still between the two locks). 004's send path and `BatchRollup` are unchanged. No
  test changed; full `./gradlew build -Dtest.noFailFast=true` on `84e0bdf`: exit 0, 1196 tests, 0 failed

## Phase 3: User Story 3 — a confirmed save moves the hearing on, and records bulk's ownership (P1)

**Goal**: rule 9 and the save row of the outcome table; FR-013, FR-014, FR-017; the only writer of
`bulk_draft_owner`. **Independent test**: a row waiting at its save; a draft-saved with the save's
correlation id makes it DRAFT_SAVED and due now, and writes the ownership record.

- [x] T006 [US3] Red: `{test}/events/OutcomeRulesTest.java` group `Save`: "recorded as sent" for a
  save (command id at DRAFT_SENT whatever the status; confirmed earlier in the attempt; attempt 1's
  save once the row is in a later attempt); rule 9 writes ownership unless SUCCESS or
  SHARED_ELSEWHERE, then rules 10 to 12; row waiting → `ConfirmSave` (step DRAFT_SAVED, IN_PROGRESS,
  due now, failure and claim cleared, `attempts` 0, `step_started_at` NULL, version written =
  `version_read` + 1); NOT_SHARED + late draft-saved → ownership only, row unchanged (US3 sc 5);
  expired-wait UNCONFIRMED (no park code) → IN_PROGRESS with no slot, first UNCONFIRMED time kept
  (US3 sc 3, FR-017); a confirmed save's second draft-saved → ownership again, no row change; not
  recorded → rules 4 to 6, an early draft-saved applied once the row records the save (US3 sc 6). The
  existing `RULE_NOT_BUILT` save assertion changes to the spec's outcome.
  `{test}/integration/OutcomeEventsIT.java` group `SaveConfirmed`: through the broker, the row
  DRAFT_SAVED and due, `bulk_draft_owner` holding hearing, day, version and batch, the next poll
  sending the first attendance (WireMock journal); a record with a higher version never replaced;
  a worker's write at the row version it claimed, made after the confirmation, loses its
  compare-and-set and writes nothing (FR-013); a save applied with no draft-saved ever arriving: no
  ownership record, and the hearing stays hidden from bulk search (fail closed); **backlog**: six kept
  draft-saved events seeded RECEIVED `RULE_NOT_BUILT` on six DRAFT_SENT rows (as STE-42 holds them)
  are applied by the next sweep with no manual step, each row DRAFT_SAVED with its ownership record,
  and the pipeline carries them on to attendance and share. Seams: `Decision.ConfirmSave`,
  `Decision.RecordOwnership` (no row change), `OutcomeRules` returning the existing wait
  As written: the existing `RULE_NOT_BUILT` save assertions are replaced, as the header allows:
  `OutcomeRulesTest.AttendanceRules.a_save_or_share_answer_should_wait_for_its_rules` becomes
  `SaveRules.a_saves_late_draft_saved_after_the_row_moved_on_should_record_ownership_only` (attempt 1's save
  on a row at its first attendance → `RecordOwnership(ROW_MOVED_ON)`), and
  `OutcomeEventsIT.a_save_answer_should_be_kept_and_wait_for_its_rules_never_counted_as_failed`
  becomes `a_saves_late_draft_saved_after_the_row_moved_on_should_record_ownership_only_never_counted_as_failed`
  (APPLIED `ROW_MOVED_ON`, the ownership record at version 1, the row unchanged, no failure counted).
  No other existing assertion changed. Also `{test}/integration/JdbcOutcomeTransactionsIT.java`:
  `confirmationApplied` told the confirmed step (DRAFT_SENT, ATTENDANCE_SENT) and the time since
  `step_started_at` (null when unset); a save confirmation or ownership write judged on a row since
  changed is LOST and writes nothing; an ownership write leaves the row and marks the event APPLIED
  with its reason. Further seams: `JdbcOutcomeTransactions` takes the observer and a `Clock` (its two
  existing call sites in that suite pass the no-op observer); the new decisions recorded as nothing.
  Red (`./gradlew test --tests '*OutcomeRulesTest' --tests '*OutcomeEventsIT' --tests
  '*JdbcOutcomeTransactionsIT' -Dtest.noFailFast=true`): 50 tests, 22 failed: `OutcomeRulesTest$SaveRules`
  11 (10 `AssertionFailedError`, the save still `Wait[reason=RULE_NOT_BUILT]`; 1 `Expecting code to
  raise a throwable`), `JdbcOutcomeTransactionsIT` 3 (`Wanted but not invoked: confirmationApplied`;
  `expected: LOST but was: DONE`; the ownership record empty), `OutcomeEventsIT` 8 (7
  `ConditionTimeoutException` awaiting APPLIED, the events still RECEIVED `RULE_NOT_BUILT`; the
  backlog's `Expecting … RECEIVED:RULE_NOT_BUILT:0 … to contain only APPLIED:CHANGED:0`); the
  fail-closed case passed on its first run (a pin: no event, no record, hidden as in flight) (`ec003a2`)
- [x] T007 [US3] Green: the save rules in `OutcomeRules`; `JdbcOutcomeTransactions` confirms the save
  by compare-and-set and upserts `bulk_draft_owner` (`ON CONFLICT … WHERE version_written <=`) in the
  same transaction, lock order kept; `confirmationApplied` told with `sinceSent`; `RULE_NOT_BUILT`
  no longer produced (the constant kept for rows already stored with it)
  As built: a draft-saved is judged by rules 4 to 6 when its save is not recorded as sent (the
  attendance's `notRecorded`, unchanged), otherwise rule 9 then 10 to 12: SUCCESS or SHARED_ELSEWHERE
  `ROW_FINAL` with no record; final or parked `RecordOwnership(ROW_FINAL|ROW_PARKED)`; waiting
  `ConfirmSave`; otherwise `RecordOwnership(ROW_MOVED_ON)`; version written = `version_read` + 1, a
  recorded save with no version read a fault (counted, nothing written). `ConfirmSave` is 004's "Save
  confirmed" compare-and-set (the attendance confirmation's columns, step DRAFT_SAVED), then the
  upsert; `RecordOwnership` holds the row `FOR SHARE` at the version judged (a row changed since is a
  lost compare-and-set, judged again) and upserts with no row change. `confirmationApplied` is told
  the sent step (DRAFT_SENT or ATTENDANCE_SENT, so the attendance confirmation is told too) and the
  time since `step_started_at` on an injected clock. Scope: `RULE_NOT_BUILT` is no longer produced for
  a draft-saved; a save's rejection and every share answer still wait with it until T009, T011 and
  T013 build their rules (the least change; nothing else judges them yet). Green (the red command):
  50 tests, 0 failed. Full `./gradlew build -Dtest.noFailFast=true`: exit 0, 1217 tests, 0 failed;
  Checkstyle, PMD and the coverage gate passed. Coverage, regenerated on `06e1809` in CI order
  (`./gradlew jacocoTestReport check`; the report holds `judgeSave`, `recordedSave`, `confirmSave`,
  `recordOwnership` and `upsertOwnership`): line 3649/3714, 98.2%; branch 1435/1546, 92.8%. The
  figures first quoted here (line 3601/3666, branch 1394/1501) came from a report written before
  T007's classes and were T005's (`06e1809`)
  Review round 1 pins (each passed on its first run, being existing behaviour; the `RulesNotBuilt` and
  share-answer pins were shown to fail by turning the rule they pin into `NoChange`, 6 failed, then
  restored): `OutcomeRulesTest`
  `RulesNotBuilt` (a save's manage-results-failed and each of the four share answers stay
  `Wait[RULE_NOT_BUILT]`; T009, T011 and T013 replace these with their spec outcomes) and
  `OutcomeEventsIT` `a_share_answer_should_be_kept_waiting_for_its_rules_and_change_no_row`
  (`be40aca`); `SaveRules` attempt 2's draft-saved on a row in attempt 3 is `NoChange[ROW_MOVED_ON]`
  (only attempt 1's save is recorded as sent in a later attempt, data-model rule order) (`5922aa2`),
  shown to fail by widening `saveRecordedAsSent`'s earlier-attempt test to `id.attempt() <
  row.attempt()` (1 failed: expected `NoChange[ROW_MOVED_ON]`, was `RecordOwnership[ROW_MOVED_ON, 7,
  4]`), then restored. The figures first quoted for `4d0f2fa` (1224 tests; line 3651/3714, branch
  1437/1546) had no build results left on disk to check them; they are superseded by round 2's run
  below.
  Review round 2: `SaveRules` split into one scenario a method, named `judge_<scenario>_should_<expectation>`
  (12 methods to 19, every assertion kept; `a_saves_late_draft_saved_after_the_row_moved_on_...` keeps
  the name T006's tick gives it) (`14894a5`). Pin: `OutcomeEventsIT`
  `a_draft_saved_for_a_recorded_save_with_no_version_read_should_be_counted_and_write_nothing` (a
  DRAFT_SENT row holding the save's id with `version_read` NULL: `failure_count` 1, the row unchanged,
  no ownership record) (`cd50122`); it passed on its first run, being existing behaviour, and was
  shown to fail with the unit fault pin by making `versionWritten` return 1 for a missing version read
  (2 failed), then restored. Full `./gradlew clean build jacocoTestReport -Dtest.noFailFast=true` on
  `cd50122` (results and report left in `build/`): exit 0, 182 result files, 1232 tests, 0 failed, 0
  skipped; Checkstyle, PMD and the coverage gate passed; line 3661/3714, 98.6%; branch 1438/1546, 93.0%.
  Repeated as `./gradlew build -Dtest.noFailFast=true` then `./gradlew jacocoTestReport` on `41189a7`
  (docs only since `cd50122`; these are the results and report left in `build/`): exit 0, 1232 tests,
  0 failed; line 3661/3714, 98.6%; branch 1439/1546, 93.1% (one branch more than the run before, a
  branch reached only under some thread timings)
  Review round 3, decided 21 Dec 2026 (fail closed): the code review showed that an earlier attempt's
  draft-saved, judged once the row is in a later attempt, recorded ownership at the row's current
  `version_read` + 1. Each attempt's read rewrites that column, so the record could name a draft
  saved since by a user and let it through search. Such a draft-saved now writes no record and
  changes no row: `ROW_FINAL`, `ROW_PARKED` or `ROW_MOVED_ON` as the row stands. data-model rule 9
  and FR-014 say so (`c9b13bb`). Red (`ad7fd76`): `OutcomeRulesTest` `SaveRules` attempt 1's save on
  a row in attempt 2 that has moved on, that waits on attempt 2's save (the correlation-id branch of
  `waitingOnSave` the test-coverage review found untested), that is final, or that is parked; `OutcomeEventsIT`
  `an_earlier_attempts_late_draft_saved_should_leave_the_later_attempts_save_waiting_and_record_no_ownership`.
  5 failed (each `RecordOwnership[…, versionWritten=4]` where `NoChange` was expected; the IT's
  ownership record not empty). The round-1 test
  `judge_attempt_ones_save_once_the_row_is_in_a_later_attempt_should_record_ownership_only`, written
  in this range, now asserts the decided outcome under the name `…_should_change_nothing_and_record_no_ownership`.
  Green (`b3cb99c`): the red command passes; full `./gradlew build jacocoTestReport
  -Dtest.noFailFast=true` exit 0, 1236 tests, 0 failed; Checkstyle, PMD and the coverage gate passed;
  line 3672/3725, 98.6%; branch 1446/1554, 93.1%. (A run before it hung in one context's Flyway
  connection to Postgres and was stopped; the rerun is the one quoted.)
  Review round 3 LOW, closed before T008 as a pin: `JdbcOutcomeTransactionsIT`
  `a_lost_attendance_confirmation_should_not_tell_the_observer_and_should_be_judged_again` (a
  `ConfirmAttendance` at a stale row version is LOST, the observer told nothing, the row and the
  event unchanged; judged again at the current version it is DONE and `confirmationApplied` is told
  once). It passed on its first run (`./gradlew test --tests '*JdbcOutcomeTransactionsIT'`: 8 tests, 0
  failed), being existing behaviour, and was shown to fail by moving `confirmAttendance`'s observer
  call ahead of its compare-and-set check (1 failed, `NoInteractionsWanted`), then restored (`9895d2a`)

**Checkpoint**: a save is confirmed only by hearing's draft-saved, and only then is bulk's ownership
recorded; STE-42's waiting events carry on after deployment.

## Phase 4: User Story 2 — rejections are recorded and labelled (P1)

**Goal**: the rejection rows of the outcome table (FR-012, FR-015, FR-017, FR-019 to FR-024).

- [x] T008 [US2] Red: `{test}/events/RejectionMappingTest.java`: every `(type, code, step)`: VERSION
  "101"/"102" → park CONFLICT_PENDING; STATE "201"/"202"/"206" → NOT_ELIGIBLE
  SAVE_RESULTS_NOT_PERMITTED / SHARE_NOT_PERMITTED / HEARING_LOCKED; STATE "207" on a save →
  TECHNICAL_FAILURE UNRECOGNISED_HEARING_ERROR; on a share → the 207 rule; any other non-empty pair →
  TECHNICAL_FAILURE UNRECOGNISED_HEARING_ERROR with type and code in the detail when storable and
  without them otherwise; share-results-failed → NOT_ELIGIBLE SHARE_RESULTS_FAILED;
  results-validation-failed → VALIDATION_FAILED RESULTS_VALIDATION_FAILED. `OutcomeRulesTest` group
  `Rejections`: rules 4 to 6 and 10 to 12 for save and share rejections; a park keeps the step and
  sets first/last UNCONFIRMED; a rejection on an expired-wait UNCONFIRMED row settles or parks it,
  keeping its first UNCONFIRMED time (FR-017); draft-saved and VERSION "101" for one save in both
  orders change the row once and write the ownership record either way (US3 sc 5); final or parked
  rows unchanged by every other answer (US4 sc 4). `OutcomeEventsIT` group `Rejections` (SC-001):
  each row through the broker in the shape hearing sends it — status, failure code and detail, slot
  freed (and only this batch's), row neither claimed nor due, `command_correlation_id` and
  `share_correlation_ids` unchanged (FR-021), batch rolled up in the same change, the label and
  in-flight count as 002's search reads them for a hearing with no draft (US2 sc 1 to 4), a later
  batch's outcome replacing the label (US2 sc 5), VALIDATION_FAILED with no hearing command in the
  WireMock journal (draft left in place); a failure injected into the roll-up rolls back the row,
  slot and ownership record, and the event stays RECEIVED and is counted (FR-020). Seams:
  `{main}/events/RejectionMapping.java`, `Decision.Settle`, `Decision.Park`
  As written: `RejectionMappingTest` (every pair on each step; a STATE "207" on a share is left to rule 8
  as `AllTargetsShared`; the failure detail is `step`, `attempt` and the short event name, plus the
  stored `type` and `code` only for UNRECOGNISED_HEARING_ERROR, each when storable; the observer's pair
  only for a mapped one; a non-rejection refused). `OutcomeRulesTest` `Rejections` (21). The
  `RulesNotBuilt` pins are replaced as the header allows, each by the spec outcome for the same input:
  the save's manage-results-failed becomes
  `Rejections.judge_a_save_rejection_on_the_row_the_rules_not_built_pin_used_should_settle`
  (NOT_ELIGIBLE SAVE_RESULTS_NOT_PERMITTED), and the share pin's manage-results-failed,
  share-results-failed and results-validation-failed cases become
  `Rejections.judge_a_share_rejection_on_the_row_the_rules_not_built_pin_used_should_be_command_not_sent`
  (that row holds no share id in `share_correlation_ids`, so rule 5 applies); `RulesNotBuilt` keeps the
  share success (T011) and adds a STATE "207" share pin (T013). `JdbcOutcomeTransactionsIT`: a settle
  (slot freed, claim and due time cleared, batch rolled up, `finalChange` told with the mapped pair), a
  park (step kept, slot freed, first and last UNCONFIRMED set, batch left open, `parked` told), an
  expired-wait row's first UNCONFIRMED time kept by both, and both lost on a row since changed.
  `OutcomeEventsIT` `Rejections` (17): every settle row of the table through the broker (a sibling row
  of the batch and another batch's row each keep their slot; `inFlightCount` one lower), the two
  VERSION parks, an expired-wait row settled, the last open row rolling the batch up to FAILED, a later
  batch's outcome replacing the label (US2 sc 5), and a failure injected into the roll-up (a synthetic
  `NOT VALID` check on `bulk_resulting`, dropped in `finally`) rolling everything back with the event
  RECEIVED and counted, then applied by the sweep. Further seams: `JdbcOutcomeTransactions` takes
  `OutcomeRollup` (wired in `OutcomeEventsConfiguration` with the pipeline's observer); the new
  decisions recorded as nothing (a `default` case). Red (`./gradlew test --tests '*RejectionMappingTest' --tests
  '*OutcomeRulesTest' --tests '*JdbcOutcomeTransactionsIT' --tests '*OutcomeEventsIT'
  -Dtest.noFailFast=true`): 136 tests, 69 failed, every one on an assertion: `RejectionMappingTest` 27
  (24 `AssertionFailedError`, the seam's `Park[null, null]`; 3 `Expecting code to raise a throwable`),
  `OutcomeRulesTest$Rejections` 21 (`AssertionFailedError`, the rejection still
  `Wait[RULE_NOT_BUILT]`), `JdbcOutcomeTransactionsIT` 4 (the row unchanged; `expected: LOST`),
  `OutcomeEventsIT$Rejections` 17 (`ConditionTimeoutException`, the events still RECEIVED
  `RULE_NOT_BUILT`); `SaveRules` 22 of 22 and `RulesNotBuilt` 2 of 2 passed (`abc8fc6`)
- [x] T009 [US2] Green: `RejectionMapping`; the rules; `JdbcOutcomeTransactions` settles (batch →
  slot → row → roll-up, in one transaction, slot release by 004's predicate) and parks (slot freed,
  not due, first/last UNCONFIRMED); `finalChange` and `parked` told in the transaction
  As built: `RejectionMapping.map(name, correlation id, type, code)` as stored on the kept event (an
  unstorable type or code is null, so never a mapped pair; the immutable lookups are never asked for a
  null). `OutcomeRules`: a save's manage-results-failed and a share's manage-results-failed,
  share-results-failed and results-validation-failed are judged by rules 4 to 6 when not recorded as
  sent (a share is recorded exactly when its id is in `share_correlation_ids`), otherwise rule 10, rule
  11 (`Settle` or `Park` from the mapping, for the row waiting on that command, IN_PROGRESS or an
  expired-wait UNCONFIRMED) or rule 12. `movedPast`'s defendant-order test now applies only to an
  attendance (a share not recorded, in its attempt, at a later defendant's attendance waits rather than
  being called moved on; no attendance or save outcome changes). Still `Wait[RULE_NOT_BUILT]`, pinned in
  `RulesNotBuilt`: a share success (T011) and a share's STATE "207" (T013).
  `JdbcOutcomeTransactions`: `Settle` locks the batch then the slot (`OutcomeRollup.lockBatchAndSlot`),
  makes the compare-and-set (status, code, detail; claim and due time and `inflight_slot` cleared;
  `command_correlation_id`, `share_correlation_ids` and `first_unconfirmed_at` untouched), tells
  `finalChange` (writer `event`, the batch's `batch_ref` as log reference when set, hearing's pair only
  when mapped), then frees the slot and rolls the batch up (`freeSlotAndRollUp`); `Park` locks the slot
  only (`OutcomeRollup.lockSlot`, new), makes the compare-and-set to UNCONFIRMED keeping the step and
  setting `first_unconfirmed_at` if unset and `last_unconfirmed_at` now, tells `parked`, then frees the
  slot (`OutcomeRollup.freeSlot`, new, over 004's `BatchRollup.freeSlot` with the same predicate) with
  no roll-up. 004's send path, `BatchRollup` and `BatchLocks` are unchanged. Green (the red command):
  136 tests, 0 failed; Checkstyle and PMD clean (`4aa33e1`). Full `./gradlew build
  -Dtest.noFailFast=true` on `4aa33e1`: exit 0; then `./gradlew jacocoTestReport` on the same commit
  (results and report left in `build/`): 186 result files, 1303 tests, 0 failed, 0 skipped; Checkstyle,
  PMD and the coverage gate passed; line 3765/3815, 98.7%; branch 1520/1618, 93.9% (the report holds
  `RejectionMapping` and `recordedRejection`)
  Review round 1, pins of existing behaviour (each passed on its first run and was shown to fail under a
  mutation, then the code restored): `OutcomeRulesTest$Rejections`
  `judge_an_answer_not_recorded_on_a_row_at_its_attempts_share_under_another_command_should_be_moved_on`
  (a share rejection and an attendance not recorded as sent, the row at its attempt's share under
  another command: `ROW_MOVED_ON`; fails with `movedPast`'s share branch made false) and
  `OutcomeRulesTest$AttendanceRules`
  `judge_an_answer_not_recorded_with_no_defendant_pending_should_follow_the_last_confirmed_in_the_order_read`
  (no defendant pending: moved on before the last confirmed defendant, waiting after it or when none is
  confirmed; fails with `lastConfirmed` returning null) (`bffa47c`; `./gradlew test --tests
  '*OutcomeRulesTest'`: 61 tests, 0 failed; mutated, 2 failed on assertions). FR-020's ownership
  record: no applied path writes the ownership record and rolls the batch up in one transaction (a
  settle writes no ownership; a save confirmation and an ownership write roll nothing up), so the
  roll-up injection's empty ownership check holds trivially; `OutcomeEventsIT$SaveConfirmed`
  `a_failure_in_the_ownership_write_should_roll_back_the_confirmation_and_leave_the_event_received`
  proves it where it is written (a synthetic `NOT VALID` check on `bulk_draft_owner`, dropped in
  `finally`: the row unchanged, no record, the event RECEIVED and counted, then applied by the sweep;
  fails when the write's failure is contained by a savepoint) (`9c04ed9`; `./gradlew test --tests
  '*OutcomeEventsIT'`: 39 tests, 0 failed). Full `./gradlew build -Dtest.noFailFast=true` on `2fd1b71`:
  exit 0; then `./gradlew jacocoTestReport` on the same commit: 186 result files, 1306 tests, 0
  failed, 0 skipped; Checkstyle, PMD and the coverage gate passed; line 3768/3815, 98.8%; branch
  1527/1618, 94.4% (`movedPast` every line covered, `lastConfirmed` both branches)

## Phase 5: User Story 1 — a bulk-shared hearing is recorded as shared (P1)

**Goal**: rule 7, FR-016, FR-023's late success.

- [x] T010 [US1] Red: `OutcomeRulesTest` group `ShareSuccess`: recorded share = id in
  `share_correlation_ids` (any attempt); SUCCESS from IN_PROGRESS, UNCONFIRMED, each park, NOT_SHARED
  and every failure status, failure cleared; `ALREADY_RECORDED` on SUCCESS; an id not in the array:
  rule 4 (final/parked), 5 (`COMMAND_NOT_SENT` for a rolled-back share) or 6 (wait); a waiting early
  success applied once the row records the share, or APPLIED with no change once the row goes final
  first (US1 sc 7). `OutcomeEventsIT` group `ShareSuccess`: an empty-payload success → SUCCESS, slot
  freed, `inFlightCount` one lower, no search lists it (US1 sc 1); the second success of one share
  (the `{hearingId}` one) changes nothing (US4 sc 1); a late success on a NOT_SHARED row from an
  earlier attempt's kept share id, and a FAILED batch becoming COMPLETED on it (US1 sc 2, US6 sc 2);
  batch 1's late success after batch 2 took the hearing and the same slot number leaves batch 2's
  row, slot and count unchanged (US1 sc 3). Seam: `Decision.LateSuccess`
  As written: `OutcomeRulesTest` `ShareSuccess` (10): the awaited success, and an earlier attempt's
  on a row resumed IN_PROGRESS, `Settle(SUCCESS)` with no failure code or detail (the in-time path,
  `finalChange`); an expired-wait UNCONFIRMED row, each park, NOT_SHARED and every other final status
  (SHARED_ELSEWHERE included, FR-016 "whatever its status") `LateSuccess`; SUCCESS `NoChange(ALREADY_RECORDED)`;
  not recorded, rules 4 to 6; US1 sc 7 both ways. The `RulesNotBuilt` share-success pin
  (`judge_a_share_success_should_wait_as_rule_not_built`) is replaced, as the header allows, by
  `ShareSuccess.judge_a_success_on_the_row_the_rules_not_built_pin_used_should_be_command_not_sent`
  (the same row and event: its share id is not in `share_correlation_ids`, so rule 5 applies);
  `RulesNotBuilt` keeps the STATE "207" pin (T013). `OutcomeEventsIT`: the pin
  `a_share_answer_should_be_kept_waiting_for_its_rules_and_change_no_row` is replaced by
  `a_share_success_should_make_the_row_success_never_counted_as_failed` (the same row and event:
  APPLIED `CHANGED`, SUCCESS, `row_version` + 1, no failure counted); group `ShareSuccess` (6): the
  empty-payload success (SUCCESS, failure cleared, claim and due time cleared, slot freed, batch
  COMPLETED, `inFlightCount` one lower, shared by bulk in every user's snapshot, no hearing command);
  the second success of one share (`ALREADY_RECORDED`, row and batch unchanged); attempt 1's late
  success on a NOT_SHARED row in attempt 2 (failure cleared, label gone, FAILED batch COMPLETED); batch
  1's late success after batch 2 took the hearing in slot 3 (batch 2's row, batch, slot and user B's
  count unchanged); an early success waiting `AWAITING_COMMAND`, then applied by the sweep once the row
  records the share, or APPLIED `ROW_FINAL` with no change once the row went final first. The batch
  store helpers `laterBatch`, `otherRow`, `holdSlot`, `batch` and `search` and their constants move from
  `Rejections` to the suite, unchanged, for both groups. `JdbcOutcomeTransactionsIT`: a late success on
  NOT_SHARED (failure cleared, FAILED batch COMPLETED, `lateSuccess` told from NOT_SHARED, no
  `finalChange`); on a parked row (first UNCONFIRMED time kept, batch COMPLETED, `lateSuccess` told from
  UNCONFIRMED); an in-time `Settle(SUCCESS)` (slot freed, `finalChange` told, no `lateSuccess`; passes
  on its first run, the settle path being built in T009); a late success at a stale version LOST,
  nothing written, the observer told nothing. Seams: `Decision.LateSuccess(rowVersion)`,
  `OutcomeRules.ALREADY_RECORDED`, `JdbcOutcomeTransactions` recording a `LateSuccess` as nothing. Red
  (`./gradlew test --tests '*OutcomeRulesTest' --tests '*OutcomeEventsIT' --tests
  '*JdbcOutcomeTransactionsIT' -Dtest.noFailFast=true`): 131 tests, 20 failed, every one on an
  assertion: `OutcomeRulesTest$ShareSuccess` 10 (`AssertionFailedError`, the success still
  `Wait[RULE_NOT_BUILT]`), `OutcomeEventsIT` 7 (`ConditionTimeoutException` awaiting APPLIED or
  `AWAITING_COMMAND`, the events still RECEIVED `RULE_NOT_BUILT`), `JdbcOutcomeTransactionsIT` 3 (the
  row unchanged; `expected: LOST but was: DONE`) (`5d6f68b`)
- [x] T011 [US1] Green: the share-success rule; `JdbcOutcomeTransactions` records SUCCESS (slot freed
  if held, roll-up recomputed whatever the batch's status, `lateSuccess` told when the row was not
  IN_PROGRESS)
  As built: `OutcomeRules` judges a share success by rule 7 when its id is in `share_correlation_ids`
  (any attempt): SUCCESS `NoChange(ALREADY_RECORDED)`; IN_PROGRESS (at any step, a resumed attempt
  included) `Settle(SUCCESS)` with no failure code, detail or pair, through T009's settle path (batch,
  then slot, then the compare-and-set, `finalChange`, slot freed, roll-up); any other status
  `LateSuccess`. Not recorded, rules 4 to 6 (the existing `notRecorded`). `JdbcOutcomeTransactions`
  records a `LateSuccess` as a final change: `OutcomeRollup.lockBatchAndSlot`, the compare-and-set to
  SUCCESS (failure code and detail, claim, due time and `inflight_slot` cleared;
  `command_correlation_id`, `share_correlation_ids` and the UNCONFIRMED times kept), `lateSuccess` told
  from the status replaced (and not `finalChange`: 007's bean counts `bulk.hearings.finished` from it
  when that status was not final, 007 data-model), then `freeSlotAndRollUp`, whose roll-up recomputes
  counts and, with no row open, the status of a batch already COMPLETED, PARTIAL or FAILED (FR-023).
  004's send path, `BatchRollup` and `BatchLocks` are unchanged. `RULE_NOT_BUILT` is now produced only
  for a share's STATE "207" (T013). Green (the red command): 131 tests, 0 failed (`bcdf412`). The
  first full build failed on PMD only (an `if (x != y) … else` in `judgeShare`; three objects made in
  test loops), every test passing; `6741e90` reorders the branch and hoists the expected values, no
  assertion changed. Full `./gradlew build -Dtest.noFailFast=true` on `6741e90`: exit 0; then
  `./gradlew jacocoTestReport` on the same commit (results and report left in `build/`): 188 result
  files, 1325 tests, 0 failed, 0 skipped; Checkstyle, PMD and the coverage gate passed; line
  3793/3839, 98.8%; branch 1537/1629, 94.4% (the report holds `recordedSuccess` and `lateSuccess`)
  Review round 1: tests added to pin behaviour already built, so no red run exists for them.
  `OutcomeRulesTest$ShareSuccess`'s failure list now holds every final non-SUCCESS status of V3's check
  (CONFLICT, DRAFT_IN_PROGRESS and SLOTS_UNAVAILABLE added; NOT_TAKEN left out, a row not taken sends no
  share) (`d579a60`). To show it bites, a rule special-casing CONFLICT was tried and not committed: the
  test failed on `[CONFLICT]` (`AssertionFailedError`). `JdbcOutcomeTransactionsIT` (+4, `7e46e75`): a late
  success on a PARTIAL batch (SUCCESS and NOT_SHARED rows) makes it COMPLETED, done 2 and failed 0; with a
  third row still TECHNICAL_FAILURE it stays PARTIAL, done 2 and failed 1; on a COMPLETED batch (from
  SHARED_ELSEWHERE) it stays COMPLETED, done 2; on an expired-wait UNCONFIRMED row (null failure code)
  SUCCESS, first UNCONFIRMED time kept, batch COMPLETED, `lateSuccess` told from UNCONFIRMED and no
  `finalChange`. data-model.md says a late success keeps `shared_by` and `shared_at` (`91edfc4`). Full
  `./gradlew build -Dtest.noFailFast=true` on `91edfc4`: exit 0; then `./gradlew jacocoTestReport` on the
  same commit: 188 result files, 1329 tests, 0 failed, 0 skipped; line 3793/3839, 98.8%; branch
  1537/1629, 94.4%
  Decided 21 Dec 2026: a late success clears a SHARED_ELSEWHERE row's `shared_by` and `shared_at`
  (data-model.md's row updated). Red (`1a4b01c`): `JdbcOutcomeTransactionsIT`
  `a_late_success_on_a_shared_elsewhere_row_should_clear_who_shared_it_and_when`, 1 failed (`no_sharer`
  false, expected true). Green (`085f8d1`): the late-success compare-and-set sets both to NULL. Full
  `./gradlew build jacocoTestReport -Dtest.noFailFast=true` on `085f8d1`: exit 0, 1402 tests, 0 failed,
  0 skipped; Checkstyle, PMD and the coverage gate passed; line 3884/3930, 98.8%; branch 1576/1666, 94.6%

## Phase 6: User Story 1 — STATE "207" (P1)

**Goal**: rule 8, FR-018, FR-026, the 207 rule of data-model.md, consumed-apis.md's one read.

- [x] T012 [US1] Red: `OutcomeRulesTest` group `AllTargetsShared`: judged first with no read (final,
  or parked ALL_TARGETS_SHARED_PENDING → no change); otherwise a read is needed, including a resumed
  row and a CONFLICT_PENDING park (US1 sc 6); with the answer: every `read_targets` offence shared and
  one of this batch's lines (`ResultLineIds` with the template line count) → SUCCESS; none of this
  batch's → SHARED_ELSEWHERE with `shared_by`, `shared_at` (start of day, Europe/London); partly or
  nothing shared, or a failure that may pass → park ALL_TARGETS_SHARED_PENDING replacing
  CONFLICT_PENDING; 401/403 → NOT_ELIGIBLE NOT_PERMITTED; another 4xx → TECHNICAL_FAILURE
  REQUEST_REJECTED; 207 and VERSION "102" for one share in either order end the same (SC-006).
  `{test}/integration/SharedReadIT.java` (WireMock + Testcontainers + broker): path
  `/hearing-query-api/query/api/rest/hearing/hearings/{id}/{day}/share-results`, Accept
  `application/vnd.hearing.get-share-result-v2+json`, `CJSCPPUID` = the batch's `created_by`, no
  correlation id, the pipeline's timeouts; each row of consumed-apis.md's outcome table (this batch's
  lines; mixed; others only; partly; none; 401, 403; 400, 404, 409, 415; timeout, reset, 408, 429,
  5xx, unreadable 2xx); a final row makes no read (empty journal); one read per application under the
  read claim; a lost compare-and-set re-judged with the same answer and no second read; the failed
  read logged once without a body. Seams: `Decision.NeedsSharedRead`,
  `OutcomeTransactions.claimForRead` and `recordWithAnswer(key, token, …)`
  As written: `OutcomeRulesTest` group `AllTargetsShared` (30): no read for every final status or an
  ALL_TARGETS_SHARED_PENDING park; `NeedsSharedRead` for the awaited share, a resumed row, a
  CONFLICT_PENDING park and an expired wait; not recorded, rules 4 to 6; with the answer (rows read with
  O1 and O2, a two-line template): this batch's lines only or mixed with others' → `Settle(SUCCESS)`;
  others' only (a line id built for a template index beyond the count included) →
  `SharedElsewhere(sharer, day)`; partly shared, nothing shared, 408, 429, 5xx, timeout, reset, refused
  connection, unreadable → `Park(ALL_TARGETS_SHARED_PENDING)`, replacing CONFLICT_PENDING; 401/403 →
  NOT_ELIGIBLE NOT_PERMITTED; 400, 404, 409, 415, 422 → TECHNICAL_FAILURE REQUEST_REJECTED (detail
  `step`, `attempt`, `event`, then `dependency=hearing` and `status` or `kind`); the answer on a row gone
  final or parked ALL_TARGETS_SHARED_PENDING meanwhile, no change; 207 and VERSION "102" in both orders,
  for a shared and a lagging answer (SC-006). The `RulesNotBuilt` pin
  `judge_a_share_state_207_should_wait_as_rule_not_built` is replaced, as the header allows, by
  `AllTargetsShared.judge_a_207_on_the_row_the_rules_not_built_pin_used_should_be_command_not_sent` (the
  same row and event: its share id is not in `share_correlation_ids`, so rule 5 applies); the
  `RulesNotBuilt` group is gone, every pin in it now replaced by its spec outcome.
  `OutcomeEventApplierTest$SharedRead` (6): claim, read as the claim's submitter, record under its token,
  in that order; the recording judged with the answer read; a lost recording judged again with the same
  answer and no second read; five lost, one read, counted once; a refused claim, no read and nothing
  counted; a read that throws, counted. `JdbcOutcomeTransactionsIT` (+7): a claim holds the event
  RECEIVED `READ_CLAIMED` with its token, not due for the claim, naming hearing, day and `created_by`; a
  second claim refused while the first holds, taken once it expired, with a new token; no claim on an
  event no longer RECEIVED (passes on its first run: the seam claims nothing); a recording under the
  claim applies and clears the token; one with another token writes nothing (SKIPPED); a lost one keeps
  the claim; SHARED_ELSEWHERE writes `shared_by` and `shared_at` (the start of the shared day,
  Europe/London), frees the slot, rolls the batch up and tells `finalChange`.
  `OutcomeEventsConfigurationTest` (+2): a read claim not exceeding connect plus read timeout refuses
  start-up, naming `bulkresulting.events.read-claim` (data-model, Configuration).
  `{test}/integration/SharedReadIT.java` (23; broker, WireMock, Testcontainers; pipeline read timeout
  2s): every row of consumed-apis.md's outcome table, each read asserted once on the exact path, Accept
  `application/vnd.hearing.get-share-result-v2+json`, `CJSCPPUID` = the batch's `created_by` and no
  `CPPCLIENTCORRELATIONID`, with no hearing command; a final row and an ALL_TARGETS_SHARED_PENDING park
  make no read (empty journal); a CONFLICT_PENDING park is read and settled; during a delayed read the
  event is RECEIVED `READ_CLAIMED`, not due, a sweep run makes no second read, and a row changed meanwhile
  is judged with the same answer (one read, `row_version` + 2); a failed read logged once, without its
  body, the submitter or the correlation id. Seams: `Decision.NeedsSharedRead`,
  `Decision.SharedElsewhere`, `SharedReadClaim`, `OutcomeTransactions.Result.NEEDS_READ`,
  `claimForRead` (claims nothing) and `recordWithAnswer` (SKIPPED), `OutcomeRules.judgeWithSharedRead`
  (judges as without the answer), the applier taking 004's `HearingQueries`, `JdbcOutcomeTransactions`
  taking the read claim, `OutcomeEventsConfiguration.requireReadClaim` (checks nothing). Red
  (`./gradlew test --tests '*OutcomeRulesTest' --tests '*OutcomeEventApplierTest' --tests
  '*OutcomeEventsConfigurationTest' --tests '*JdbcOutcomeTransactionsIT' --tests '*SharedReadIT'
  -Dtest.noFailFast=true`): 170 tests, 67 failed, every one on an assertion:
  `OutcomeRulesTest$AllTargetsShared` 30 (`AssertionFailedError`, the 207 still `Wait[RULE_NOT_BUILT]`),
  `OutcomeEventApplierTest$SharedRead` 6 (4 `WantedButNotInvoked`, 1 `VerificationInOrderFailure`, 1
  `AssertionFailedError`: no claim taken), `JdbcOutcomeTransactionsIT` 6 (`AssertionError`, no claim),
  `OutcomeEventsConfigurationTest` 2 (`AssertionError`, nothing thrown), `SharedReadIT` 23
  (`ConditionTimeoutException` awaiting APPLIED, the events still RECEIVED `RULE_NOT_BUILT`) (`8418099`)
- [x] T013 [US1] Green: the applier's 207 path — claim in one transaction (`read_claim_token`,
  `next_apply_at` + `read-claim`), the read with no transaction open through 004's
  `HearingQueries.shareResult` and `SharedDayRule`, the outcome recorded only while the event is
  RECEIVED with that token
  As built: `OutcomeRules` judges a share's STATE "207" by rule 8 once its share is recorded as sent (not
  recorded, rules 4 to 6, as every other answer): a final row `ROW_FINAL`, an ALL_TARGETS_SHARED_PENDING
  park `ROW_PARKED`, otherwise `NeedsSharedRead`; `judgeWithSharedRead` judges the same event with the
  answer, through `{main}/events/SharedReadOutcome.java` (004's `SharedDayRule` over `read_targets`'
  offences, a line this batch's by 004's `ResultLineIds` with the template line count, both unchanged;
  `shared_by` the first shared line's sharer and the day the latest shared date, as `SharedDayRule` gives
  them); 401/403 `NOT_PERMITTED` and other non-2xx 4xx/3xx `REQUEST_REJECTED` carry no hearing pair to
  `finalChange` (the failure is the read's, not hearing's 207). `RejectionMapping.detail` (the detail
  prefix, unchanged) is now public for it. The applier: `applyOnce` returns `NEEDS_READ` with nothing
  written; `claimForRead` then takes the claim in its own short transaction (a new token, reason
  `READ_CLAIMED`, `next_apply_at` = now + `read-claim`, only while RECEIVED and no live claim holds it,
  returning hearing, the batch's hearing date and `created_by`); the read goes through 004's
  `HearingQueries.shareResult` (its `HearingReadClient`: the pipeline's timeouts, no retry, the failed
  call logged once by 004's `PipelineQueryHttp` without a body); `recordWithAnswer` applies only while the
  event is RECEIVED with that token (a different token SKIPPED, nothing written), re-judging a lost
  compare-and-set with the same answer, five judgements in all. Deviation from plan.md's wording ("the
  judging transaction claims the event"): the claim is the next transaction after the judging one, so
  the port need not return the token from `applyOnce`; the recording re-judges against the row as it then
  stands, so a change in between is harmless. `JdbcOutcomeTransactions` writes `SharedElsewhere` as a
  final change (batch, slot, compare-and-set with `shared_by` and `shared_at` as 004's `finishShared`
  writes them, `finalChange`, slot freed, roll-up); SUCCESS, NOT_ELIGIBLE and TECHNICAL_FAILURE go
  through T009's settle and the park through T009's park (ALL_TARGETS_SHARED_PENDING replacing
  CONFLICT_PENDING). `OutcomeEventsConfiguration.requireReadClaim` refuses start-up unless
  `read-claim` exceeds 004's connect plus read timeout. `RULE_NOT_BUILT` is no longer produced (the
  constant kept for events stored with it). 004's send path, `BatchRollup`, `BatchLocks` and the
  attendance rules are unchanged. Green (the red command): 170 tests, 0 failed; Checkstyle and PMD clean
  (one `PMD.UnusedLocalVariable` on `record`, as 004's `ReadStep.use`: every decision is named so a new
  one fails to compile, and a needed read writes nothing). The green commit also names `SharedReadIT`'s
  repeated "IN_PROGRESS" as a constant for PMD (no assertion changed) (`3cf3e2c`). Full `./gradlew build
  -Dtest.noFailFast=true` on `3cf3e2c`: exit 0; then `./gradlew jacocoTestReport` on the same commit
  (results and report left in `build/`): 190 result files, 1397 tests, 0 failed, 0 skipped; Checkstyle,
  PMD and the coverage gate passed; line 3882/3930, 98.8%; branch 1571/1666, 94.3% (the report holds
  `SharedReadOutcome` and `claimForRead`)
  Review round 1 (tests pinning behaviour already built, so green on their first run; no production
  change): `JdbcOutcomeTransactionsIT` (+2): a SHARED_ELSEWHERE judged on a stale `row_version` is LOST
  with nothing written (no `shared_by` or `shared_at`, the slot still held, the batch not rolled up, the
  observer not told) and the event still RECEIVED with its token; a judgement asking for another read
  under the claim throws `IllegalStateException` and writes nothing. `OutcomeRulesTest$AllTargetsShared`
  (+1): an answer on a recorded-share row with no `read_targets` throws. `SharedReadIT` (+1): 422 →
  TECHNICAL_FAILURE REQUEST_REJECTED. `claimForRead`'s Javadoc states why its inner join finds the batch.
  Run (`./gradlew test --tests '*JdbcOutcomeTransactionsIT' --tests '*OutcomeRulesTest' --tests
  '*SharedReadIT'`): `JdbcOutcomeTransactionsIT` 29, `OutcomeRulesTest` 100, `SharedReadIT` 24, 0 failed (`80e108b`,
  `ec4d743`, `3c33554`). Full `./gradlew build -Dtest.noFailFast=true` on `3c33554`: exit 0; then
  `./gradlew jacocoTestReport` on the same commit: 190 result files, 1401 tests, 0 failed, 0 skipped;
  Checkstyle, PMD and the coverage gate passed; line 3884/3930, 98.8%; branch 1575/1666, 94.5%
  (`recordWithAnswer`'s guard and the lost SHARED_ELSEWHERE branch now covered; `SharedReadOutcome`
  15/15 branches)

## Phase 7: User Stories 4 and 6 — pins across the new rules

- [x] T014 [US6] `OutcomeEventsIT` group `Rollup`: a batch of 5 with 1 NOT_TAKEN ending SUCCESS,
  SHARED_ELSEWHERE, NOT_ELIGIBLE and VALIDATION_FAILED → PARTIAL 2 done, 2 not done, 1 not taken
  (US6 sc 1); one row UNCONFIRMED keeps IN_PROGRESS (sc 2); a REFUSED batch's event dropped at intake
  (sc 3); redeliveries of the new outcomes change nothing twice (US4 sc 1). Red only if a gap is
  found; otherwise recorded as pins
  As built (no gap found, so pins; no production change): `OutcomeEventsIT$Rollup` (4), every outcome
  through the broker and 004's roll-up reached through `OutcomeRollup` (`BatchRollup`'s rule and SQL
  unchanged): a batch of 5 (1 NOT_TAKEN, 4 shares recorded as sent, each holding a slot) settled by a
  share success, a STATE "207" read as shared by another batch only, a share-results-failed and a
  results-validation-failed: IN_PROGRESS 2 done, 1 failed, 1 not taken while one row is open, then
  PARTIAL 5 hearings, 2 done, 2 failed, 1 not taken, every slot freed, one shared-results read and no
  hearing command (US6 sc 1); a VERSION "102" park applied before the other row's success leaves the
  batch IN_PROGRESS, 1 done (US6 sc 2; the late success half of sc 2 is `ShareSuccess`'s
  `a_late_success_from_an_earlier_attempts_share_...`); a REFUSED batch, as 003 writes it (its NOT_TAKEN
  row naming the holder), named by a draft-saved, a success, a STATE "207", a STATE "206", a
  share-results-failed and a results-validation-failed: none kept (only the later marker for the holding
  batch), the batch and its row unchanged, no ownership record and no read (US6 sc 3); the same five
  new outcomes (save confirmation, success, SHARED_ELSEWHERE, NOT_ELIGIBLE, VALIDATION_FAILED) delivered
  again with their event ids: the rows, kept events, batch counts and ownership record unchanged and the
  shared-results read made once (US4 sc 1). Pin run (`./gradlew test --tests '*OutcomeEventsIT'
  -Dtest.noFailFast=true`): 49 tests, 0 failed (`Rollup` 4, green on the first run). Shown to fail under
  temporary mutations, reverted before the commit (`./gradlew test --tests '*OutcomeEventsIT$Rollup'
  -Dtest.noFailFast=true`): `BatchRollup` counting only SUCCESS as done and UNCONFIRMED as not open, and
  `JdbcIntakeLookup` without `b.status <> 'REFUSED'`: 4 tests, 4 failed, every one on an assertion
  (sc 1 and US4 sc 1 `done_count` 1, expected 2; sc 2 status PARTIAL, expected IN_PROGRESS; sc 3 7
  kept, expected 1); `JdbcKeptEventStore`'s `ON CONFLICT ... DO NOTHING` turned into an update putting
  the event back to RECEIVED: the redelivery pin failed on its kept events (`AssertionFailedError`)
  (`a2c94d9`). Full `./gradlew build -Dtest.noFailFast=true` on `a2c94d9`: exit 0; then `./gradlew
  jacocoTestReport` on the same commit (results and report left in `build/`): 191 result files, 1406
  tests, 0 failed, 0 skipped; Checkstyle, PMD and the coverage gate passed; line 3884/3930, 98.8%;
  branch 1575/1666, 94.5% (unchanged: pins only)

## Phase 8: Resilience, concurrency, privacy and migration (plan.md's test table)

- [x] T015 [US4] Red: `{test}/integration/OutcomeResilienceIT.java` (Testcontainers, embedded broker,
  WireMock): the termination points of plan.md (before the receipt commits; after it and before the
  acknowledgement; during application before commit; after the 207 read before the recording commit;
  just after the application commits; after a failed application rolls back and before the count),
  each by stopping the context at a hook, then restarting: each event applied once and the row, slot,
  ownership record and batch counts changed once (US4 sc 6, SC-003); dead-letter replay applied once
  (US4 sc 2); the subscriber stopped mid-batch with events published meanwhile, then started: every
  answer applied once and the batch completes (US4 sc 3, SC-004, a first-rollout backlog included);
  the failure count surviving a restart and ERROR at exactly the fifth with one WARN line (US4 sc 7);
  two instances each taking an event once; the 207 read claim with two instances (one read) and
  expiring after an instance stops during the read; sweep fairness (more than one run's worth of
  waiting events, then an applicable one applied in the next run); an unreadable message
  dead-lettered after 5 deliveries (US5 sc 3). Seams: the termination hooks (test-only beans the
  adapters call at each named point; no-op in production)
  As written: `OutcomeResilienceIT` (15; Testcontainers PostgreSQL, WireMock, and
  `{test}/support/EmbeddedBroker.java`: an Artemis broker over TCP outside every instance, security
  off, 5 deliveries then `DLQ`, the subscription provisioned as each environment's broker configuration
  does). Each instance is a whole application context of the service on the one database and broker;
  the suite's `TerminationPoints` bean stops the instance's listener and throws an `Error` out of the
  point it names (past every catch of the service, so an open transaction rolls back and nothing after
  the point happens), the context is closed, and a new context is the restarted instance. `Termination`
  (7): before the receipt commits (nothing stored, the message redelivered, the restart applies it
  once); after the receipt and before the acknowledgement (stored and applied once, the redelivery
  acknowledged with no effect, a sweep repeats nothing, the ownership record written once); during the
  application, for a share success and a draft-saved (RECEIVED, nothing counted, row, slot, ownership
  record and batch unchanged; the restart's sweep applies it once); after the STATE "207" read before
  its recording commits (RECEIVED `READ_CLAIMED`, uncounted, not taken while the claim holds, then,
  the claim expired, read once more and applied once); just after the application commits (no
  redelivery or sweep repeats it); after a failed application rolls back and before its count (not
  counted, retried and applied once). Pins (8, green on their first run): an event that cannot be stored
  dead-lettered after 5 deliveries with nothing stored, a replay applied once and a second copy changing
  nothing (US4 sc 2); an unreadable message dead-lettered after 5 deliveries, each log line naming only
  its `CPPNAME` and class names, never the body (US5 sc 3); the subscriber stopped mid-batch, three
  answers published meanwhile, all applied once on restart and the batch COMPLETED (US4 sc 3, SC-004);
  a first-rollout backlog on a freshly provisioned subscription drained once through two instances; two
  instances each taking an event once (6 events, 2 consumers); the failure count surviving a restart
  (3 on the first instance, 2 on the restarted one), ERROR `FAILED_REPEATEDLY` at exactly the fifth with
  one `Kept event in ERROR` line and the row, slot and batch unchanged (US4 sc 7); the STATE "207" claim
  with two instances (the read held by a WireMock transformer while both instances' appliers and sweeps
  try: one read, applied once); sweep fairness (batch size 3, four waiting events ahead of an applicable
  one: applied by the second run). Seams: `{main}/events/port/TerminationPoints.java` (the six points,
  a no-op default) and `NoOpTerminationPoints`, the default bean in
  `OutcomeEventsDefaultsAutoConfiguration` (`@ConditionalOnMissingBean`); `JdbcKeptEventStore`,
  `JdbcOutcomeTransactions` (its sweep interval and read claim now one `Timings` record) and
  `HearingOutcomeListener` taking the hook (their earlier constructors kept, with the no-op), called
  nowhere yet. Red (`./gradlew test --tests '*OutcomeResilienceIT' -Dtest.noFailFast=true`): 15 tests,
  7 failed, every one of `Termination` on an assertion (`AssertionFailedError`: the instance never
  stopped at its point, no call site); the 8 pins passed (`4d97414`)
- [x] T016 [US4] Green: whatever the resilience cases show missing (the hooks' call sites in
  `JdbcKeptEventStore`, `JdbcOutcomeTransactions` and the listener at least)
  As built: the call sites. `JdbcKeptEventStore.keep` writes the receipt in its own short transaction
  (plan.md, Intake: "inserted ... in a short transaction"; it was an auto-committed insert) and tells
  `BEFORE_RECEIPT_COMMIT` after the insert, before the commit; `countFailure` tells
  `BEFORE_FAILURE_COUNT` before its transaction. `JdbcOutcomeTransactions` tells `DURING_APPLICATION`
  (or `AFTER_SHARED_READ` when recording under a read claim) after an application's writes, before its
  commit, and `AFTER_APPLICATION_COMMIT` once one has committed. The listener tells
  `AFTER_RECEIPT_BEFORE_ACKNOWLEDGEMENT` once the intake has returned. Nothing else changed: what is
  decided and written is the same, and production's bean does nothing at any point. The receipt's
  transaction is the one gap the suite found: with the call alone after the auto-committed insert, the
  first case failed (`./gradlew test --tests '*OutcomeResilienceIT$Termination.stopped_before_the_receipt*'`:
  `AssertionFailedError`, 1 event stored, expected 0), reverted before the commit. Green (`./gradlew test
  --tests '*OutcomeResilienceIT' --tests '*OutcomeEventsIT' --tests '*SharedReadIT' --tests
  '*JdbcOutcomeTransactionsIT' -Dtest.noFailFast=true`): 118 tests, 0 failed (`OutcomeResilienceIT` 15,
  `OutcomeEventsIT` 49, `SharedReadIT` 24, `JdbcOutcomeTransactionsIT` 30); Checkstyle and PMD clean.
  The 8 pins shown to fail under temporary mutations, each reverted before the commit (`./gradlew test
  --tests '*OutcomeResilienceIT' -Dtest.noFailFast=true` and single-method runs): the listener container
  not durable (the stopped subscriber: 4 messages waiting, expected 3; the first-rollout backlog never
  applied, `ConditionTimeoutException`); `countFailure` making ERROR above the limit (failure count 6,
  expected 5); `claimForRead` taking a claim whatever holds it (the event applied while the first read
  was held, expected RECEIVED); a wait leaving `next_apply_at` where it was (the applicable event still
  RECEIVED after the second run); an unreadable envelope acknowledged (never dead-lettered,
  `ConditionTimeoutException`); a duplicate receipt put back to RECEIVED (the replay's second copy
  applied again: reason `ALREADY_RECORDED`, expected `CHANGED`); a fixed client id on the container
  factory (the second instance refused by the broker: 2 consumers never reached,
  `ConditionTimeoutException`) (`bf3b8ab`)
- [x] T017 [US4] Red: `{test}/integration/OutcomeConcurrencyIT.java` (joint with 004's poller and
  workers against WireMock; rows moved as 006 writes them per 004's row contract, with SQL, no 006
  code): test 35 (no lost change, no deadlock, counts equal to the rows, an answer for defendant 1
  judged while the row moved to defendant 2 leaves it unchanged; US4 sc 5, FR-021); US3 sc 4 and
  SC-008 (a worker paused after its pre-send check: the request goes out once and its call result
  loses; paused before the check: nothing sent); US1 sc 6 (a resumed attempt's worker paused after
  its check, the earlier attempt's success or 207 applied: exactly that one request, no further
  command); the save confirmed after one not-sent rollback (`attempts` 1), applied while UNCONFIRMED:
  `attempts` 0, next claim sends the first attendance. Seams: the worker pause latches (test beans)
  As written: `OutcomeConcurrencyIT` (8; `@SpringBootTest` with the subscription on an embedded broker,
  Testcontainers PostgreSQL, WireMock for hearing's commands and reads). Each instance is a row store
  and `PipelineWorker` of its own over the one database, built as `FaultIT` builds them; outcomes are
  taken through the context's `EventIntake` as the subscription takes them; 006's writes are SQL
  compare-and-sets per 004's row contract. The pause latches are the suite's own row store, a
  `JdbcHearingRows` holding the worker just before or just after `mayStillSend` until released (no
  production seam). `BusyWorker` (2): D1's attendance repeat paused after its check while D1's answer
  is applied and the next poll sends D2's attendance (the repeat goes out once, its result loses, the
  answer it draws is APPLIED `ROW_MOVED_ON` and changes nothing); paused before its check (nothing
  sent, the next poll sends D2's). `ResumedAttempt` (4: attendance or share of attempt 2 under way,
  attempt 1's success or STATE "207" with nothing shared applied): exactly that one request, the next
  poll runs nothing, the row changed once (SUCCESS, or UNCONFIRMED parked), its slot freed, the
  worker's write lost, and the answer the request drew changes nothing; one shared-results read for
  the 207, none for the success. The save confirmed while UNCONFIRMED after one not-sent rollback
  (`attempts` 1): IN_PROGRESS DRAFT_SAVED, `attempts` 0, `step_started_at` NULL, and the next claim
  sends D1's attendance. Test 35: six rows, two instances polling, an answering thread (each command
  answered twice under one event id, every D1 answer again under a new id once the row awaits D2) and
  006's writes (one row's D1 wait ended to UNCONFIRMED with its slot freed before its answer; one row
  given up NOT_SHARED after its share was sent, before its success): every row SUCCESS with D1 and D2
  confirmed, no slot held, the batch `COMPLETED:6:6:0`, 18 commands each sent once, every first
  answer APPLIED `CHANGED`, every late D1 answer APPLIED without a change, nothing unapplied or
  counted as failed. Every case passed on its first run (`./gradlew test --tests '*OutcomeConcurrencyIT'
  -Dtest.noFailFast=true`: 8 tests, 0 failed), so they are pins, each shown to fail under temporary
  mutations reverted before the commit: the applier leaving the claim, `attempts` and
  `step_started_at` in place, with the pre-send check passing every row (all 8 failed: test 35 `TimeoutException`, `BusyWorker` an assertion each, the
  save while UNCONFIRMED left RECEIVED `APPLY_FAILED`); the applier leaving the claim alone
  (`ResumedAttempt` 4 failed, `row_version` 2, expected 3); the applier keeping `attempts` and
  `step_started_at` (the UNCONFIRMED save: `attempts` 1, expected 0); a duplicate receipt put back to
  RECEIVED (test 35: the redelivered answers not APPLIED `CHANGED`)
- [x] T018 [US4] Green: whatever the concurrency cases show missing; 004's send path changes only if
  a case proves 004's own row contract unmet, and then stop and ask
  As built: nothing. No case showed a gap, so no production code changed and 004's send path is
  untouched; the pins of T017 are this task's green (`./gradlew test --tests '*OutcomeConcurrencyIT'
  -Dtest.noFailFast=true checkstyleTest pmdTest`: 8 tests, 0 failed; Checkstyle and PMD clean)
  (`6a1062d`). Full build on `6a1062d` (`./gradlew build -Dtest.noFailFast=true`): exit 0, 1429 tests,
  0 failed, Checkstyle, PMD and the coverage gate green; JaCoCo report regenerated on that commit:
  line 98.91% (3919 of 3962), branch 94.74% (1584 of 1672)
- [x] T019 Pins: `{test}/integration/OutcomePrivacyIT.java` (SC-007): fixtures with users' names and
  ids, `error.reason` text, validator messages, offence titles and a long or free-text
  `rulesEvaluated`, for all six events; every stored column, failure detail and captured log line
  asserted (the defendant id only in `correlation_id`, `defendant_id` and `payload_defendant_id`;
  `shared_by` never logged). Red only if a gap is found
  As written: `OutcomePrivacyIT` (3; `@SpringBootTest`, embedded broker, Testcontainers PostgreSQL,
  WireMock for the STATE "207" read). Each event is published in hearing's envelope with a context
  user id and the payload as hearing sends it, every name and text an invented `Synthetic-...` or
  `SYNTHETIC-...` marker: a draft-saved in the older save's shape (`defendantId`, `offenceId`,
  `targetId`); a save refused with a free-text `error.code` (TECHNICAL_FAILURE, the code not stored);
  an attendance confirmed and one mismatched (ERROR `PAYLOAD_MISMATCH`, the WARN line); a share success
  with a `sharedBy` name; VERSION "102" and STATE "206" with `error.reason` and `info`'s user names; a
  share-results-failed with `amendedByUserId`; two results-validation-failed with `userId`, validator
  messages, offence titles, a defendant name, id and URN, one with a free-text `rulesEvaluated` and one
  with 51 rule ids (neither stored). The 207 case: a read answering with another batch's line and the
  sharer's id and name (SHARED_ELSEWHERE, the id in `shared_by` only) and a read refused 400 with a body
  carrying the marker, the sharer's id and a name (TECHNICAL_FAILURE `REQUEST_REJECTED`, the failure
  logged without the body). Asserted: every column of `bulk_event_inbox`, `bulk_resulting_hearing`
  (but `shared_by`), `bulk_draft_owner`, `bulk_resulting` and `bulk_inflight` (`row_to_json`) holds no
  marker and no user id; the kept event outside its three matching columns holds no defendant id; every
  `failure_detail` is `key=value` pairs of the fixed keys and holds no defendant id; every line logged
  meanwhile on any thread, through the root logger with the service's loggers at TRACE (message,
  arguments, MDC, key-value pairs and the throwable chain), holds no marker, user id (the sharer's
  included), defendant id or correlation id as received; no metric tag holds any of them; no hearing
  command was sent. A third case guards the scan (it finds the batch and hearing ids where they are
  stored). Every case passed on its first run (`./gradlew test --tests '*OutcomePrivacyIT'
  -Dtest.noFailFast=true checkstyleTest pmdTest`: 3 tests, 0 failed; Checkstyle and PMD clean), so they
  are pins, shown to fail under temporary mutations reverted before the commit: `EnvelopeReader`
  keeping any string as a rule id and the shared-results client logging the answer's body at DEBUG
  (2 of 3 failed: the free-text `rulesEvaluated` stored, expected 0; the body marker in a log line); the
  ERROR line also logging the correlation id (1 failed: a defendant id and a correlation id in a log
  line). No gap, so no production change (`d64ecfd`)
- [x] T020 Pins: `{test}/integration/MigrationV4IT.java`: V4 over V3 with rows present; V1 to V4
  from empty, then a VALIDATION_FAILED outcome and a confirmed-save ownership write; the previous
  release's queries run against V4 (Principle VIII)
  As written: `MigrationV4IT` (3; `@SpringBootTest` with the subscription on an embedded broker,
  Testcontainers PostgreSQL). The context migrates `public` from empty; the upgrade runs through
  Flyway's API in a schema of its own on the same server. V4 over V3: V1 to V3 applied, then a batch, an
  IN_PROGRESS row at its share holding slot 3 and claimed, a SUCCESS, a VALIDATION_FAILED and a
  NOT_TAKEN row and an ownership record written as 003 and 004 write them; V4 applied: history
  `1, 2, 3, 4`, every row of `bulk_resulting`, `bulk_resulting_hearing`, `bulk_inflight` and
  `bulk_draft_owner` unchanged column for column (`to_jsonb`, the two new columns aside), both new
  columns empty, the inbox empty and a receipt's defaults (`RECEIVED`, count 0, due now). V1 to V4 from
  empty: history `1, 2, 3, 4`, then a results-validation-failed and a draft-saved taken through the
  service's intake: the row VALIDATION_FAILED `RESULTS_VALIDATION_FAILED` with its slot freed, the saved
  row DRAFT_SAVED and its ownership record (day, version read + 1, batch), both kept events APPLIED
  `CHANGED`. The previous release's queries: V2 to V4 shipped together (`b0b30b8`), so the previous
  release is `07ae875`, whose only queries are the search's four reads in `BatchStateRepository`; they
  are run as that release wrote them, with its status lists, against V4 holding 005's rows (a VERSION
  "102" park, a success and a validation failure written through the intake): in flight the parked
  row, shared by bulk the success, failed to share the validation failure, the submitter's in-flight
  count 1. In both schemas the inbox's name, step and state checks equal `OutcomeEventName`,
  `CommandStep` and `KeptEventState`, and the row status check admits every status 005 writes. Every
  case passed on its first run (`./gradlew test --tests '*MigrationV4IT' --tests '*SchemaEnumsIT'
  -Dtest.noFailFast=true checkstyleTest pmdTest`: 7 tests, 0 failed; Checkstyle and PMD clean), so they
  are pins, shown to fail under temporary mutations reverted before the commit: V4 also admitting a
  `SKIPPED` state and bumping every `version_written`, and the park writing TECHNICAL_FAILURE (3 of 3
  failed: the state check not the enum; `bulk_draft_owner` changed by the upgrade; the parked row
  TECHNICAL_FAILURE, expected UNCONFIRMED); V4 giving `first_unconfirmed_at` a default of `now()`
  (1 failed: the new columns set on 4 rows, expected 0). No gap, so no production change (`d27507b`)

## Phase 9: End to end

- [x] T021 Red: `{test}/integration/BulkJourneyIT.java` (Testcontainers, embedded broker, WireMock,
  submit enabled, dispatch `unguarded` until 006 supplies the expired-wait pair, then `on`): `POST /batches` → the poller and worker read the hearing → save
  (WireMock answers; the test publishes draft-saved with the correlation id the save command
  carried, taken from the WireMock journal) → attendance → attendance-updated → share →
  hearing-resulted-success → the row SUCCESS, the batch COMPLETED, the ownership record written, no
  slot held, the hearing gone from search. Red only if a gap is found between the slices; otherwise
  recorded as a pin
  As written: `BulkJourneyIT` (1; `@SpringBootTest` on a random port, submit and events enabled, the
  subscription on an embedded broker, Testcontainers PostgreSQL, WireMock with the local stack's
  `docker/wiremock` answers for the court, listing, reference data, share state and progression, plus
  the hearing, the submitter's profile, the notepad definition and hearing's commands). Dispatch is
  `unguarded`, not `on`: `on` refuses start-up while 004's default expired-wait pair is in place, and
  that pair is 006's to supply (not built here); the suite instead waits for 005's outcome source to be
  active before the first poll, the half of `on`'s guard this feature owns. The journey: the hearing
  listed by `GET /hearings` before the submit; `POST /batches` 202; hidden while in flight; poll: READ;
  poll: the save sent, its draft-saved published with the correlation id the save carried (from the
  WireMock journal), DRAFT_SAVED; each defendant in turn: poll, the attendance sent, its
  attendance-updated published; poll: the share sent, its success published twice as hearing raises it
  (an empty payload, then the hearing id). Then: exactly four commands (save, both attendances, share)
  each carrying its correlation id and the submitter's `CJSCPPUID`; the row SUCCESS, no failure code,
  no slot held; the batch `COMPLETED` 1 of 1 done; the ownership record (day, version read + 1, batch);
  the kept events `CHANGED` four times and `ALREADY_RECORDED` for the second success; the hearing gone
  from search while hearing's read model still reports the day unshared, and the in-flight count 0. No
  gap between the slices: it passed on its first run (`./gradlew test --tests '*BulkJourneyIT'
  -Dtest.noFailFast=true checkstyleTest pmdTest`: 1 test, 0 failed; Checkstyle and PMD clean), so it is
  a pin, shown to fail under temporary mutations reverted before the commit: search's shared-by-bulk
  statuses without SUCCESS (the hearing still listed after the share); the confirmed save writing no
  ownership record (the record empty, expected one). No production change (`2f09c9a`). Full build on
  `2f09c9a` (`./gradlew build -Dtest.noFailFast=true`): exit 0; Checkstyle, PMD and the coverage gate
  green; then `./gradlew jacocoTestReport` on the same commit: 199 result files, 1436 tests, 0 failed,
  0 skipped; line 99.02% (3923 of 3962), branch 94.80% (1585 of 1672)
  Review round 1 (test-only, no production change): the journey waits for the expected count of kept
  events, every one APPLIED, before its next poll (`6d06161`; before, an empty inbox passed the wait,
  racing delivery); every CP call of the journey, reads included, carries the submitter's `CJSCPPUID`
  (`f435003`); the share's two successes are judged as an unordered pair, since their receipts can
  share a timestamp (`419208e`); `OutcomePrivacyIT` keeps its appender attached until two polls
  250 ms apart see no new line (`3c72c30`); display names on the privacy and journey cases
  (`2835403`). Follow-up for 006: once it supplies the expired-wait pair, switch `BulkJourneyIT` to
  `bulkresulting.pipeline.dispatch=on`. Full build on `2835403` (`./gradlew build
  -Dtest.noFailFast=true`): exit 0; then `./gradlew jacocoTestReport` on the same commit: 199 result
  files, 1436 tests, 0 failed, 0 skipped; line 99.02% (3923 of 3962), branch 94.80% (1585 of 1672)
  Follow-up done by 006 (its tasks.md T054): `BulkJourneyIT` runs with `bulkresulting.pipeline.dispatch=on`.

## Phase 10: Polish

- [x] T022 Red: `OutcomeEventsIT` group `Logging`: an event ending ERROR is logged once at WARN with
  event id and name, bulkId (or `batchRef` when withheld) and hearing id (FR-010; today only the name
  and reason are logged); each outcome's line carries the FR-025 fields (event name and id, bulkId or
  `batchRef`, hearing id, attempt, step, command reference, statuses, failure code, hearing's type
  and code only for a mapped pair, an unmapped pair as UNRECOGNISED_HEARING_ERROR) and never the
  correlation id as received, a user id or name, `error.reason` text or a defendant id;
  `failure_detail` holds only the fixed keys; no hearing command path is called by any 005 suite
  (FR-026)
  As written: `OutcomeEventsIT$Logging` (4), each line read by its MDC as 007's telemetry contract
  names the fields (`eventId`, `eventName`, `bulkId` or `batchRef`, `hearingId`, `step`, `attempt`,
  `commandRef`, `fromStatus`, `toStatus`, `failureCode`, `hearingErrorType`, `hearingErrorCode`); the
  lines about an event are those whose MDC `eventId` names it. An attendance kept ERROR
  `PAYLOAD_MISMATCH` at receipt: one line, WARN, `Kept event in ERROR`, with its name, bulkId, hearing,
  step and attempt, no `batchRef`. A share-results-failed failing its roll-up to the limit on a batch
  whose bulkId is withheld: ERROR `FAILED_REPEATEDLY`, one line, WARN, by `batchRef` with no `bulkId`,
  `commandRef` `batchRef:hearing:day:1:share`, and no line holding the bulkId. Five outcomes: a save's
  STATE 201 (NOT_ELIGIBLE `SAVE_RESULTS_NOT_PERMITTED`, type and code logged), a share's STATE 999
  (TECHNICAL_FAILURE `UNRECOGNISED_HEARING_ERROR`, no type or code), a share's VERSION 102 (UNCONFIRMED
  `CONFLICT_PENDING`, type and code), an attendance confirmed (`commandRef` `bulkId:hearing:day:1:att:1`,
  the defendant's position) and a share success (SUCCESS): one INFO line each, with both statuses; no
  line holds a correlation id as received, the submitter's id, a defendant id or the `error.reason`
  text; every `failure_detail` is `key=value` pairs of the fixed keys; no hearing command sent. A share
  success on a withheld batch: `batchRef` in place of `bulkId`, in the `commandRef` too. Test support:
  `CapturedLogs.capture()` fixes each event's MDC on the logging thread (`prepareForDeferredProcessing`;
  read later, the MDC would be the reading thread's) and waits for quiet; `OutcomePrivacyIT`'s appender
  now fixes the MDC the same way, so its scan of the MDC sees what the listener threads put there (a
  strengthening: before, it read the test thread's empty MDC). Red (`./gradlew test --tests
  '*OutcomeEventsIT' --tests '*OutcomePrivacyIT' -Dtest.noFailFast=true`): 56 tests, 4 failed, each
  `AssertionError` `[one line about the event] Expected size: 1 but was: 0` (no line carries the
  event's id); every other case of both suites passed. Checkstyle and PMD on the tests clean (`e734386`)
- [x] T023 Green: the log lines and MDC fields in `JdbcKeptEventStore` and `JdbcOutcomeTransactions`
  As built: `events/persistence/OutcomeLogLine` (package-private) puts a line's fields in the MDC for
  that line only, spelt as 007's telemetry.md names them, and puts back what the MDC held. Fields:
  `eventName`, `eventId`; `bulkId`, or `batchRef` alone where the batch's `batch_ref` is set (003
  FR-033a); `hearingId`, `step` (the correlation id's token), `attempt`; `commandRef` (004 FR-043:
  the bulkId replaced by the `batchRef` where withheld, an attendance's defendant by its position, from
  1, among the row's read defendants), written only where it differs from the correlation id as received
  (an attendance, or any command of a withheld batch): for a save or share of a batch whose bulkId is
  shown it would be the correlation id as received, which FR-025 forbids, so that line carries the
  parts instead; `fromStatus`, `toStatus` (equal when the row is unchanged); `failureCode` (the one
  written); `hearingErrorType`, `hearingErrorCode` only for a pair the outcome table maps
  (`RejectionMapping.isMappedPair`: VERSION 101 or 102, STATE 201, 202 or 206, STATE 207 on a share), an
  unmapped pair showing only as `failureCode` UNRECOGNISED_HEARING_ERROR. Every line is written once its
  transaction commits, never for a rolled-back one: `JdbcOutcomeTransactions` keeps the decision that
  committed and writes `Kept event applied` (INFO), `Kept event waiting` (INFO) or `Kept event in ERROR`
  (WARN), the message interpolating only the event's name and the bounded reason, before the
  `AFTER_APPLICATION_COMMIT` termination point; `JdbcKeptEventStore` writes `Kept event in ERROR` (WARN)
  for an event kept in ERROR at receipt (its row and batch read in the receipt's transaction, only for
  such an event, so a RECEIVED receipt reads nothing more) and for one made ERROR `FAILED_REPEATEDLY` (the
  count's `UPDATE … RETURNING` joined to the row and batch in the same statement). The applier's own
  lines (an application failed, a failure counted) are unchanged and carry no `eventId`, so an event
  ending ERROR has exactly one line naming it. Green (`./gradlew test --tests '*OutcomeEventsIT' --tests
  '*OutcomePrivacyIT' --tests '*OutcomeResilienceIT' --tests '*JdbcOutcomeTransactionsIT' --tests
  '*SharedReadIT' -Dtest.noFailFast=true checkstyleMain pmdMain checkstyleTest pmdTest`): 125 tests, 0
  failed; Checkstyle and PMD clean (`5d752a1`)
- [x] T024 Docs: `events/package-info.java` and `OutcomeRules` javadoc (rules 7 to 9 and the outcome
  table built; `RULE_NOT_BUILT` kept only as a historic reason); plan.md "as built" notes (the
  ownership decision, the public roll-up entry, the observer default, US2 sc 6 waiting on 002's
  T038); `quickstart.md` checked against the built behaviour; `CLAUDE.md` feature summary
  As written: `events/package-info.java` describes the whole rule order as built, the logging and the
  observer, with `RULE_NOT_BUILT` historic; `OutcomeRules`' class javadoc says every rule and table row
  is built; `events/persistence/package-info.java` names `OutcomeLogLine`. plan.md gains "As built":
  the ownership decision (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026); an earlier attempt's late draft-saved recording no ownership
  (fail closed, 21 Dec 2026); a late success clearing `shared_by` and `shared_at` (21 Dec 2026);
  `OutcomeRollup`; the observer default and `OTHER_EVENT`; the read claim in its own short transaction
  after judging (a deviation from the plan's wording); the receipt in its own transaction; the
  `TerminationPoints` port and its no-op default; the read-claim start-up check; the logging as built,
  `commandRef` included; the open question for 007 (`finalChange` told before a roll-up that may roll
  back); `BulkJourneyIT` on `dispatch=unguarded` until 006; US2 sc 6 waiting on 002's T038.
  `quickstart.md` checked against the build and corrected: the compose stack has no broker (run one
  locally), the event body inline (no fixture file exists), the tests wait for the subscription to be
  active (no probe barrier), the suites to run and the expected log line named. `CLAUDE.md`'s feature
  list says 005 is built on its branch to T024, with what is open (`0359422`). Full build on `0359422`
  (`./gradlew build -Dtest.noFailFast=true`; the first run hung in a Spring context's Postgres
  connection and was stopped, the rerun): exit 0; Checkstyle, PMD and the coverage gate green; then
  `./gradlew jacocoTestReport` on the same commit: 200 result files, 1440 tests, 0 failed, 0 skipped;
  line 98.97% (4041 of 4083), branch 94.33% (1631 of 1729)
  Review round 1 remediation (T022 to T024): `RejectionMappingTest$MappedPair` pins
  `isMappedPair` (every mapped pair, STATE 207 on a share only, a type or code not storable, any event
  other than manage-results-failed) and `OutcomeEventsIT$Logging` adds a save's STATE 207, logged as
  UNRECOGNISED_HEARING_ERROR with no `hearingErrorType` or `hearingErrorCode` (`67ce012`; pins of
  built behaviour, green on first run: 106 tests, 0 failed). `OutcomeLogLine.IN_ERROR` is the one
  in-ERROR text for both stores (`7d97f06`). `OutcomeLogLineTest` (no `commandRef` for an attendance
  with no targets read or whose defendant was not read; an overwritten MDC value put back) and
  `JdbcOutcomeTransactionsIT` (an error decision: one WARN line with its ids; a failure counted to
  the limit on an id not in bulk form: one WARN line with `eventId` and `eventName` only) pin the
  remaining branches (`9869872`). Red (`fd33adc`; `./gradlew test --tests '*OutcomeLogLineTest'
  --tests '*JdbcOutcomeTransactionsIT' --tests '*OutcomeEventApplierTest' --tests '*OutcomeEventsIT'
  -Dtest.noFailFast=true`): 102 tests, 1 failed,
  `a_failure_counted_to_the_limit_should_be_logged_at_info_the_store_writing_the_one_warn_line`
  `expected: INFO` (was WARN). Green (`03117b1`): the applier's `counted as failed` line is INFO once
  the count makes the event ERROR, WARN below the limit; `./gradlew test --tests
  '*OutcomeEventApplierTest' --tests '*OutcomeResilienceIT' --tests '*OutcomePrivacyIT'
  -Dtest.noFailFast=true checkstyleMain pmdMain checkstyleTest pmdTest`: 31 tests, 0 failed,
  Checkstyle and PMD clean. plan.md "As built" records it (`47c2c2f`). Full build on `47c2c2f`
  (`./gradlew build -Dtest.noFailFast=true`): exit 0; then `./gradlew jacocoTestReport` on the same
  commit: 202 result files, 1474 tests, 0 failed, 0 skipped; line 99.17% (4052 of 4086), branch
  94.97% (1644 of 1731)
  Review round 2 remediation (T022 to T024): `JdbcOutcomeTransactionsIT` pins the Java copy of the
  confirmations' CASE (a save and an attendance confirmed on an UNCONFIRMED row log `fromStatus`
  UNCONFIRMED and `toStatus` IN_PROGRESS, equal to the stored status) and the waiting, ownership,
  late-success and shared-elsewhere lines' level, message and statuses against the stored row
  (`e7847ba`; pins of built behaviour). Shown to bite: with the Java CASE and the late-success status
  drifted, `./gradlew test --tests '*JdbcOutcomeTransactionsIT' -Dtest.noFailFast=true`: 37 tests,
  2 failed (`expected: "IN_PROGRESS"`, was UNCONFIRMED; `expected: "SUCCESS"`, was SHARED); restored:
  37 tests, 0 failed, Checkstyle and PMD on test sources clean. Full build on `a4fd6fa`
  (`./gradlew build -Dtest.noFailFast=true`): exit 0; Checkstyle, PMD and the coverage gate green;
  then `./gradlew jacocoTestReport` on the same commit: 202 result files, 1479 tests, 0 failed,
  0 skipped; line 99.17% (4052 of 4086), branch 94.97% (1644 of 1731)
- [x] T025 Final phase review over T002 to T024 and a full `./gradlew build`; push
  `dev/005-outcomes`; open the PR into `main`
  As done: every phase (T001 to T005, T006 and T007, T008 and T009, T010 and T011, T012 and T013,
  T014, T015 to T018, T019 to T021, T022 to T024) passed its own review (code review, test coverage and spec
  compliance all passed), and the commits made between reviews (`ad7fd76`, `b3cb99c`, `c9b13bb`,
  `830ba29`, `1a4b01c`, `085f8d1`, `b9d1eff`) were reviewed in the next review's range. No separate
  review over the whole range was run. Full `./gradlew clean build jacocoTestReport
  -Dtest.noFailFast=true` on `ee9b0f7` (the code of this commit): exit 0, 1479 tests, 0 failed, 0
  skipped; Checkstyle, PMD and the coverage gate passed; line 4052/4086, 99.2%; branch 1644/1731,
  95.0%. Slice-wide checks on `fcf2469..ee9b0f7`: no wildcard import, field injection, `System.out`
  or `printStackTrace`; every new suppression states its reason; no host name or e-mail address
  added; no tool attribution in any commit. 004's package `batch` changed only by the two recorded
  refactors (`e63b072`, `2c424e9`) and the new `OutcomeRollup`; `pipeline` is unchanged. Pushed to
  `dev/005-outcomes`; PR #35 into `main`.
  After the PR's first CI run: `OutcomeConcurrencyIT`'s joint case timed out on the two-core runner,
  because its loops ran on the common pool (one thread there); reproduced locally with
  `-Djava.util.concurrent.ForkJoinPool.common.parallelism=1`, fixed by giving the suite its own
  threads (`6db2889`), then passing under the same setting. SonarCloud's one bug (an `Optional.get` in
  `JdbcKeptEventStore`'s failure count) rewritten without it (`72903da`). Full `./gradlew clean build
  jacocoTestReport -Dtest.noFailFast=true` on `72903da`: exit 0, 1479 tests, 0 failed, 0 skipped;
  line 4051/4085, 99.2%; branch 1642/1729, 95.0%.
  PR review, rule 9 (21 Dec 2026): review round 3's "an earlier attempt's late draft-saved records no
  ownership" rested on a later attempt's read rewriting `version_read`. None does: a resume restarts
  at the step where the row stopped, and a save never confirmed is resent by stepping back to READ in a
  new attempt that keeps `version_read` and `read_targets` (006, decided 21 Dec 2026). So
  `version_read` + 1 names the earlier save's draft, and the old rule left a row whose resend hearing
  refused (VERSION 101, because the earlier save had landed) parked CONFLICT_PENDING and hidden although
  bulk wrote the draft. An earlier attempt's draft-saved is now judged as the current attempt's would
  be: ownership at `version_read` + 1 unless SUCCESS or SHARED_ELSEWHERE; a row still at its resent
  save (READ or DRAFT_SENT), waiting or parked CONFLICT_PENDING, is confirmed (`ConfirmSave`, step
  DRAFT_SAVED). An earlier attempt's save counts as recorded as sent for attempt 1 always, and for a
  later earlier attempt only while the row is at its save (every attempt before a row still at its save
  sent one). data-model rule 9 and "Recorded as sent", the ownership section, FR-014 and plan.md "As
  built" say so. `OutcomeRulesTest` `SaveRules`: the four round-3 pins now expect ownership or
  confirmation; new cases for a row waiting on its resent save (attempts 1 and 2 earlier), about to
  resend (READ), an expired wait at the resend, parked CONFLICT_PENDING after a 101 on the resend
  (confirm), parked at its share (ownership only), final (ownership only) and SUCCESS or
  SHARED_ELSEWHERE (no change); `Rejections` pins an earlier attempt's 101 on a row waiting on its
  resend as `ROW_MOVED_ON`. `OutcomeEventsIT`: the round-3 IT now confirms the resent save with the
  record at version 4, and a parked CONFLICT_PENDING row is confirmed (`f8d8514`). `./gradlew test
  --tests '*OutcomeRulesTest' --tests '*OutcomeEventsIT' --tests '*JdbcOutcomeTransactionsIT' --tests
  '*OutcomeConcurrencyIT' --tests '*SharedReadIT' -Dtest.noFailFast=true`: 0 failed. Full `./gradlew
  clean build jacocoTestReport -Dtest.noFailFast=true`: exit 0, 1485 tests, 0 failed, 0 skipped;
  line 4055/4089, 99.2%; branch 1658/1747, 94.9%.
  PR review, failure count and read claims (21 Dec 2026): `countFailure` matched any RECEIVED event
  and cleared `read_claim_token`, so an instance whose 207 read claim had expired could wipe another
  instance's live claim, count a failure and discard that instance's answer. The applier now passes the
  claim token it held (`countFailure(key, claimToken)`): with a token the count applies only while the
  event holds it; with none only while no live claim is held (`read_claim_token IS NULL OR
  next_apply_at <= now()`, `claimForRead`'s test). A count that matches nothing on an event still
  RECEIVED answers `NOT_COUNTED` (logged at INFO by the applier, nothing changed); one no longer
  RECEIVED still answers `SETTLED`. plan.md's Transaction boundary line says so. Tests:
  `OutcomeEventApplierTest` (the token passed after five lost recordings and after a read that
  throws; `NOT_COUNTED` logs no "counted as failed" line); `JdbcOutcomeTransactionsIT` (A paused at
  `BEFORE_FAILURE_COUNT` under an expired claim, B claims, A's count is `NOT_COUNTED`, B's recording
  DONE with `failure_count` 0; no token against a live claim and then an expired one; a count under
  the claim still held) (`fcfb511`). Full `./gradlew clean build jacocoTestReport
  -Dtest.noFailFast=true`: exit 0, 1489 tests, 0 failed, 0 skipped; line 4068/4102, 99.2%; branch
  1661/1751, 94.9%.
  PR review, due check (21 Dec 2026): `lockEvent` locked any RECEIVED event when no claim token was
  passed, although this plan says RECEIVED and due, so another instance's sweep or a redelivery through
  the intake could apply an event backing off after a failure, waiting `AWAITING_COMMAND` or under a
  live 207 read claim. A tokenless application now needs `next_apply_at <= now()`; a recording under
  its own token is unchanged. `claimForRead` likewise claims only a due event (no live claim, back-off
  or wait), and a tokenless `Decision.Wait` clears an expired `read_claim_token` so the new wait
  cannot revive an old claim. A newly kept event is still applied at once: V4's `next_apply_at`
  defaults to `now()` and the receipt does not set it. No existing test applied a not-yet-due event
  directly; none was changed. `JdbcOutcomeTransactionsIT`: an event backing off is not judged or
  applied (`SKIPPED`, `failure_count` unchanged) and is applied once due; a claim on a backing-off
  event is refused until due; a wait clears an expired claim (`5e8639a`). Full `./gradlew clean
  build jacocoTestReport -Dtest.noFailFast=true`: exit 0, 1492 tests, 0 failed, 0 skipped; line
  4068/4102, 99.2%; branch 1662/1751, 94.9%.
  PR review refinements (21 Dec 2026). Rule 9 (`378c8fc`): only attempt 1 counts as an earlier
  attempt (006 resumes a row at most once, so the resumed attempt is 2), as before; `waitingOnSave`
  stays strict, so an earlier attempt's rejection never settles or parks the resend; the unpark applies
  only to a draft-saved for attempt 1 on a row at DRAFT_SENT under this attempt's save id, UNCONFIRMED
  CONFLICT_PENDING (never ALL_TARGETS_SHARED_PENDING or a park on another command), and a row stepped
  back to READ for the resend is confirmed too; a same-attempt 101 then draft-saved stays `ROW_PARKED`
  (US3 sc 5). Both orders pinned: the earlier success before the resend's 101 confirms and the 101 is
  then `ROW_MOVED_ON`; after it, the parked row is confirmed. FR-015, US4 sc 4 and data-model rule 10
  name the exception; the trade-off (a clerk's later save can leave an unparked row sending attendance
  before its share is refused 102 and parks again; ownership stays exact, `first_unconfirmed_at` kept)
  is in data-model and plan.md. Due check (`5eaa2c7`): a tokenless `Decision.Wait` clears
  `read_claim_token` unconditionally; `JdbcOutcomeTransactionsIT` pins an event not yet due under a
  live claim skipped with no token and recorded under its own token before the deadline. Full
  `./gradlew clean build jacocoTestReport -Dtest.noFailFast=true`: exit 0, 1497 tests, 0 failed, 0
  skipped; line 4072/4106, 99.2%; branch 1664/1755, 94.8%.
  PR review, null step (21 Dec 2026): 004's first claim sets attempt 1 while `step` is still NULL, and
  `saveRecordedAsSent`'s `PAST_THE_SAVE.contains(row.step())` threw on it, so a draft-saved or save
  rejection judged in that window counted a failure (and could reach ERROR `FAILED_REPEATEDLY`)
  instead of waiting `AWAITING_COMMAND` (rule 6). A null step is now not past the save; every other
  step check in `OutcomeRules` already compared with `==`. `OutcomeRulesTest`: a draft-saved and a
  save's VERSION 101 on an attempt-1 row with no step wait. `OutcomeEventsIT`: the early-save case
  asserts `failure_count` 0 again, and both answers on a claimed, unread row wait with no failure
  counted. Red with the rules unchanged: 2 failed (the two new cases). Full `./gradlew clean build
  jacocoTestReport -Dtest.noFailFast=true` (`86a019d`): exit 0, 1499 tests, 0 failed, 0 skipped;
  line 4073/4107, 99.2%; branch 1668/1759, 94.8%.
  PR review, read claim on a settled row (21 Dec 2026): `applyOnce` judged a 207 as `NEEDS_READ`,
  and if the share's success settled the row before `claimForRead`, the claim was still taken and
  `get-share-result-v2` read for a final row. The claim's single statement now also needs the row
  open (`HearingRowState.OPEN`, now public) and not parked ALL_TARGETS_SHARED_PENDING (rule 8's no-read
  rows). With no claim taken the applier judges the event again (`ROW_FINAL` once the row is final);
  a 207 that still needs the read is left to the claim's holder (skipped, nothing counted). plan.md "As
  built" says so. Tests: `OutcomeEventApplierTest` (a refused claim judges again, no read, nothing
  counted); `JdbcOutcomeTransactionsIT` (the row made SUCCESS between `applyOnce` and the claim: no
  claim, no read (the queries mock untouched, the suite has no WireMock), APPLIED `ROW_FINAL`,
  `failure_count` 0; claims refused on a final row and on an ALL_TARGETS_SHARED_PENDING park)
  (`3aca4ec`). Full `./gradlew clean build jacocoTestReport -Dtest.noFailFast=true`: exit 0,
  1502 tests, 0 failed, 0 skipped; line 4076/4110, 99.2%; branch 1673/1763, 94.9%.
  PR review, payload fields (21 Dec 2026): `EnvelopeReader` read the defendant id, error, info version
  and `rulesEvaluated` from all six events, so a malformed field outside an event's row made a valid
  event ERROR `MALFORMED_PAYLOAD`, and a draft-saved's defendant id was stored in
  `payload_defendant_id`. Each event now reads only its row of data-model's Required payload fields
  (switched on the name, as the hearing day was); fields not read are never parsed or stored. No rule
  used the extra fields (`receiptCheck` compares the defendant only for an attendance id; the required
  checks read only each event's own fields). `EnvelopeReaderTest`: a draft-saved carrying a non-UUID
  defendant id, a numeric error code and other stray fields reads its hearing id only, not malformed; a
  valid defendant id on a draft-saved is not kept; manage-results-failed reads error and `info` (and
  `metaData` as before); success and share-results-failed read the hearing id only; a validation
  failure ignores fields outside its row; an attendance still marks a malformed defendant id.
  `OutcomePrivacyIT`: `payload_defendant_id` is NULL for the draft-saved and set for the attendance
  (`3d30a59`). Full `./gradlew clean build jacocoTestReport -Dtest.noFailFast=true`: exit 0,
  1509 tests, 0 failed, 0 skipped; line 4075/4109, 99.2%; branch 1672/1763, 94.8%.
  PR review, listener connection factory (21 Dec 2026): with `spring.jms.cache.enabled` unset, Boot
  exposes a `CachingConnectionFactory`, which `publicEventsContainerFactory` passed straight to the
  listener container, though this plan says the factory is unwrapped from the cache as Boot's own
  listener factory does. It now passes `ConnectionFactoryUnwrapper.unwrapCaching(connectionFactory)`
  (public in spring-boot-jms 4.2.0; anything else passes through). Nothing else in the service uses
  JMS: no `JmsTemplate` or other `ConnectionFactory` consumer (004 sends its commands over HTTP).
  `OutcomeEventsConfigurationTest`: a caching factory's target is the container's factory; a plain
  factory is used unchanged (`cd3a6e8`). Full `./gradlew clean build jacocoTestReport
  -Dtest.noFailFast=true`: exit 0, 1511 tests, 0 failed, 0 skipped; line 4075/4109, 99.2%; branch
  1672/1763, 94.8%.
  PR review, unknown defendant (21 Dec 2026): `movedPast` compared indices in `read_targets`, so an
  attendance answer for a defendant bulk never read was `ROW_MOVED_ON` at ATTENDANCE_SENT but waited
  `AWAITING_COMMAND` at DRAFT_SAVED, retried each sweep. Once the row is read, such an answer is now
  applied `NOT_AN_ANSWER` (rule 3), the row unchanged, nothing counted; before the read the rules are
  unchanged. `movedPast` no longer relies on a -1 index. data-model rule 3 says so. Tests:
  `OutcomeRulesTest` (a defendant not read at DRAFT_SAVED, ATTENDANCE_SENT and SHARE_SENT is
  `NOT_AN_ANSWER`; before the read it waits as before); `OutcomeEventsIT` (applied `NOT_AN_ANSWER`
  through the broker, the row unchanged, `failure_count` 0) (`b77de9e`). Full `./gradlew clean
  build jacocoTestReport -Dtest.noFailFast=true`: exit 0, 1516 tests, 0 failed, 0 skipped; line
  4080/4114; branch 1681/1773.
  Review refinements to the read claim, null step and payload fields (21 Dec 2026). Read claim
  (`53de3b8`): the row test written in the claim's statement excluded an expired-wait UNCONFIRMED row
  (a NULL `failure_code` made `NOT (... AND failure_code = ...)` NULL); it is now a second statement in
  the claim's short transaction, `IS NOT DISTINCT FROM`, locking the hearing row `FOR SHARE` after the
  kept event (the lock order), so a share success not yet committed is waited for and seen; with the
  row settled the claim is rolled back and nothing taken. A CONFLICT_PENDING park still gets its read.
  `JdbcOutcomeTransactionsIT`: claims taken on an expired wait and a CONFLICT_PENDING park; a claim
  racing an uncommitted share success waits on the row lock and takes nothing. Null step and payload
  (`6958765`): `OutcomeEventsIT`'s null-step case now records the send and sweeps, both events
  APPLIED with `failure_count` 0 and the record at version 4; a draft-saved carrying a malformed
  `defendantId` is kept, confirms the save and stores no defendant. Full `./gradlew clean build
  jacocoTestReport -Dtest.noFailFast=true`: exit 0, 1519 tests, 0 failed, 0 skipped; line 4090/4124;
  branch 1691/1783.
- [X] T025 follow-up: an applying transaction that loses a lock is run again whole — a deadlock (40P01) or serialisation failure (40001) up to 3 times, a lock wait past `lock_timeout` (55P03) once — classified by the SQLSTATE on the cause chain (`TransientLockRetry`). Each of 005's transactions, the failure count's included, sets `lock_timeout` (`bulkresulting.events.lock-timeout`, 2s) and `idle_in_transaction_session_timeout` (`bulkresulting.events.idle-in-transaction-timeout`, 10s) transaction-local in one statement, each at least 1ms; no `statement_timeout` (plan.md, As built). Each try's result and log line are built afresh; observer calls stay in the transaction (007 hook contract). Tests: `TransientLockRetryTest`; `JdbcOutcomeTransactionsIT` (the settings inside an application, a real 55P03 retried once and applied with one read and no failure counted); `PipelinePropertiesTest`.
- [X] T025 follow-up: the read claim checks the row in the claim's own statement (an `EXISTS` on the row's status, null-safe on the failure code) and takes no row lock; a share success not yet committed costs at most one read the recording then judges unneeded. With no claim taken, the event is judged again once only; anything but an applied change (NEEDS_READ, SKIPPED, LOST) is left settled for the claim's holder or the sweep: no further judgement, no lost write reported, nothing counted. This replaces the row-lock wording of the earlier follow-up. Tests: `OutcomeEventApplierTest` (a refused claim judged once more for each of the three results).
- [X] T025 follow-up: `SharedReadIT` shows a lost compare-and-set inside the recording's own transaction: a test-only pause point `BEFORE_RECORDING_COMPARE_AND_SET` (no-op in production) holds the recording after its row is read; the row is moved; the recording loses, rolls back with the claim held, and records again with the same answer — one read, the row SUCCESS at row_version + 2, the batch COMPLETED. The earlier test, which moves the row during the read, is renamed `…a_row_changed_during_the_read…`. Run 5 times, all green.
- [X] T025 follow-up: test 35 (`OutcomeConcurrencyIT`) moves rows in 006's real lock order through 004's `OutcomeRollup`: the give-up locks the batch, the slot, then the row and rolls the batch up; the UNCONFIRMED move locks the slot then the row and frees the slot with no roll-up; a lost compare-and-set rolls back. The two held-back rows stay for deterministic coverage; a seventh row's give-up races its share success with no hold-back and no assertion on which wins (it ends SUCCESS; the batch `COMPLETED:7:7:0`). Run 5 times, all green.
- [X] T025 follow-up (Sonar tidy-up): the failure count's SQL is a constant (`COUNT_FAILURE`), as the read claim's already is (`CLAIM_FOR_READ`), so no text block sits inside a transaction lambda; the private `record` methods are renamed `recordAnswer` (`OutcomeEventApplier`) and `recordDecision` (`JdbcOutcomeTransactions`). S4030 on `OutcomeEventsIT`'s collected attendances is a false positive (the list is read through its captured answers) and is left as it is.
- [X] T025 follow-up: PR review, bounded applier (21 Dec 2026): `EventIntake` applied each kept event inline on the one
  listener thread, so a STATE "207" read (up to 004's connect plus read timeout) held the pod's only
  hearing-events consumer with its broker transaction open, against plan.md (Constraints; Applying).
  A kept event with no receipt error is now handed, once its receipt has committed, to
  `ApplierWorkers`: `applier-parallelism` threads over a queue of the new `applier-queue-capacity`
  (`BULK_EVENTS_APPLIER_QUEUE_CAPACITY`, 1000, ≥ 1). A refused hand-off leaves the event RECEIVED for
  the sweep (WARN at most once a minute, the event name only); a task's exception is logged with the
  event name and class name only; an `Error` is not caught. The workers stop after the JMS listener
  registry and drain for connect + read + 10 s. plan.md As built and the data model's Configuration say
  so. Tests: `EventIntakeTest` (hand-off only for a kept event with no error, off the caller's
  thread; a refused hand-off left for the sweep with its WARN rate; a task's exception logged
  sanitised; an `Error` not caught); `ApplierWorkersTest` (worker threads, the bound, drain, interrupt
  past the drain, phase below the registry's); `OutcomeEventsConfigurationTest` (the capacity bound
  and refused at 0); `OutcomeConcurrencyIT` and `MigrationV4IT` deliver through `DirectIntake` (the
  same beans, applied on the caller's thread); `OutcomeResilienceIT` holds the applier at
  `DURING_APPLICATION` until the stop after the receipt, so the event is only RECEIVED at the stop and
  the redelivery is dropped as a duplicate and swept once, and the stop after the application's commit
  is proved by a duplicate delivery and a sweep; `OutcomeEventsIT`'s redelivery test waits for
  APPLIED (`bf21776`). `OutcomeEventsIT`'s refused-batch test no longer waits a fixed second: the
  other-day event and a marker go to the batch never changed, the refused-batch event to a second,
  REFUSED batch, and both dropped ids are asserted absent once the marker is APPLIED (`177bb21`).
  Full `./gradlew clean build jacocoTestReport -Dtest.noFailFast=true`: exit 0, 1543 tests, 0 failed,
  0 skipped; line 4193/4231; branch 1722/1821. `OutcomeResilienceIT`, `OutcomeEventsIT`,
  `OutcomeConcurrencyIT` and `SharedReadIT` run three times: 105 tests each run, 0 failed.

- [X] T025 follow-up: final PR review fixes (21 Dec 2026, dev team decision). (1) The sweep has its own scheduler
  (`5cebe68`): with virtual threads on, Boot's `SimpleAsyncTaskScheduler` runs every fixed-delay
  `@Scheduled` task on its one scheduler thread in turn (checked against Spring Framework 7.1.0 and Boot
  4.1.2), so a sweep in its STATE "207" reads held back 004's pipeline poller. `ScheduledSweep` now names
  `outcomeEventSweepScheduler`, a one-thread `ThreadPoolTaskScheduler` declared `defaultCandidate = false`,
  so Boot's `taskScheduler` stays and the poller is unchanged. Test: `SweepSchedulingIT` (a swept 207 read
  held open 6 s by WireMock; the poller polls at least three times meanwhile, on Boot's scheduler, the
  read still claimed). (2) A failure count commits whatever its log line reads, and the sweep goes on past
  a failing event (`1745e90`): the count returns the row's facts as stored and parses `read_targets` only
  for the line after the commit (an unreadable value leaves the targets out, WARN with the class name
  only); the count runs under `TransientLockRetry`; `EventSweep` catches a `RuntimeException` per event,
  logs the event name and class name only, applies the rest, and stops at an interrupt. Tests:
  `EventSweepTest`; `JdbcOutcomeTransactionsIT` (ERROR committed and logged with unreadable
  `read_targets`; a count past its lock timeout retried once and counted once). (3) The tokenless count is
  fenced by due state (`8899378`): `next_apply_at <= now()` replaces `read_claim_token IS NULL OR …`;
  the token branch is unchanged. Tests: `JdbcOutcomeTransactionsIT` (a wait written after a failure is
  left alone, `NOT_COUNTED`; a second, stale count does not count again). (4) The receipt's transaction is
  bounded (`628e37c`); not retried. Test: `JdbcOutcomeTransactionsIT` (a receipt blocked on an uncommitted
  receipt of the same key fails at a 300 ms lock timeout, a 55P03 thrown out of `EventIntake.accept` to the
  listener, nothing kept). (5) Test 35's seventh row really races (`b192e06`): the give-up and the share
  success (applied by the service's applier over its real transactions, its first judgement held after
  the row read) each wait for the other to read the same row version, then write; exactly one loses its
  compare-and-set (asserted: the success lost exactly when the give-up won), and the row ends SUCCESS,
  the batch `COMPLETED:7:7:0`, no slot held. No sleeps. Run 5 times, all green. (6) An interrupted 207 read
  is not recorded (`de27f69`): the applier checks the interrupt before the claim and straight after the
  read; interrupted, the event stays RECEIVED, the claim expires, nothing is counted. 004's
  `PipelineQueryHttp` still logs the interrupted read as a dependency failure (004's shared client, left
  as it is). Tests: `OutcomeEventApplierTest` (interrupt before the claim; interrupt during the read).
  (7) Shutdown drops the queued applications (`38e745b`): after `shutdown()`, the queue is drained, the
  count logged at INFO if non-zero, and only the applications under way are awaited. Tests:
  `ApplierWorkersTest` (three queued dropped and logged, the running one finished; nothing logged with
  none queued). (8) `spring.datasource.hikari.maximum-pool-size` is `${BULK_DB_MAX_POOL_SIZE:20}`
  (`609d23f`); `connection-timeout` stays Hikari's 30 s. data-model Configuration and the README say so.
  Test: `ServiceStartupIT`. (9) A count answering `SETTLED` (now `KeptEventStore.SETTLED`) is logged at INFO
  as `already settled`, not as counted (`8700300`). Test: `OutcomeEventApplierTest`. plan.md As built
  (Final review fixes, the bounded applier's drain and sweep scheduler) and the data model say so. Full
  `./gradlew clean build jacocoTestReport -Dtest.noFailFast=true`: exit 0, 1558 tests, 0 failed, 0
  skipped; line 4242/4278; branch 1739/1837.

- [X] T026 A SUCCESS records who shared the hearing and when (dev team decision, 22 Dec 2026; supersedes the 21 Dec 2026
  rule, recorded in T011, that a late success clears `shared_by` and `shared_at`). A share success,
  in time (`Settle(SUCCESS)`) or late (`LateSuccess`), writes `shared_by` = the batch's `created_by`
  and `shared_at` = the kept event's `received_at` (read by a subquery on the inbox row in the row's
  one compare-and-set; `_metadata.createdAt` is not stored, so using it would need a migration); a late
  success over SHARED_ELSEWHERE replaces that row's values. A SUCCESS from a STATE "207" read
  (`SharedReadOutcome`, `Decision.ReadShare` on the settle) or from 004's read step
  (`ReadDecision.Succeeded`, `HearingRows.finishSuccess` through `finalMove`) writes the sharer of the
  first of this batch's shared lines and the start of the latest shared date, Europe/London.
  `SharedDayRule.Shared` keeps `sharedBy` for SHARED_ELSEWHERE and adds this batch's first line's
  sharer and latest date; `successSharedBy()` and `successSharedOn()` hold the two choices still to be
  confirmed (no sharer given: none recorded; the latest date of every shared target line). Rejection
  settles leave both columns as they are; `shared_by` is never logged; no migration; existing rows are
  not backfilled. The T011 test is renamed
  `a_late_success_on_a_shared_elsewhere_row_should_replace_who_shared_it_and_when`.
  Red (`efe5ba6`, `./gradlew test --tests '*SharedDayRuleTest' --tests '*ReadStepTest' --tests
  '*PipelineWorkerTest' --tests '*OutcomeRulesTest' --tests '*ReadStepIT' --tests '*SharedReadIT' --tests
  '*JdbcOutcomeTransactionsIT' --tests '*OutcomeEventsIT' --tests '*OutcomePrivacyIT' --no-fail-fast`):
  419 tests, 17 failed, every one an assertion: `SharedDayRuleTest` (sharer `…992`, expected
  `…991`); `ReadStepTest` ×2 (`Settled[SUCCESS]`, expected `Succeeded[…]`); `OutcomeRulesTest` ×4
  (`readShare=null`, expected the read's sharer and day); `ReadStepIT`, `SharedReadIT` ×2,
  `OutcomeEventsIT`, `OutcomePrivacyIT` and `JdbcOutcomeTransactionsIT` ×5 (`shared_by` null,
  expected the submitter or the read's sharer). Green (`5529abc`, same selection): 419 tests, 0
  failed. Pins (`a0231d3`, `551dad6`; green on their first run): the own-line sharer apart from the
  first sharer, an own line naming no sharer; `FaultIT` (final-move fault and lost matrices) and
  `PipelineHooksIT` for `finishSuccess` (`StatusChange` with no sharer); `OutcomeEventsIT` (a second
  success keeps the first's values; a late success from NOT_SHARED); `OutcomePrivacyIT` (a 207 own-line
  SUCCESS stores its sharer, none logged); `PipelineWorkerTest` (logged as SUCCESS, no sharer): 532
  tests, 0 failed; Checkstyle and PMD clean. Full `./gradlew build`: exit 0, 1573 tests, 0 failed, 0
  skipped.
  Review fixes (22 Dec 2026). Pins (`b461b95`, green on their first run, the behaviour being built):
  a read-path SUCCESS on 1 July 2026 stores `2026-06-30 23:00 UTC` through `finishSuccess`
  (`PipelineHooksIT`) and the STATE "207" recording (`JdbcOutcomeTransactionsIT`); a read naming no
  sharer stores none; a lost in-time success, late success and 207 success recording (now built with a
  `ReadShare`, as production builds it), a rejection settle and a park leave a sharer and time
  already held; `SharedReadIT` gives this batch's lines a sharer other than the submitter and checks
  the columns on the conflict-pending park and both re-recorded answers: 97 tests, 0 failed. Guard:
  red (`ReadDecisionTest`, `PipelineHooksIT`): 14 tests, 2 failed, `Expecting code to raise a
  throwable` for `ReadDecision.Settled(SUCCESS)` and `finish(SUCCESS)`; green after both refuse SUCCESS
  with `IllegalArgumentException` (javadocs of `FinalOutcome`, `HearingRows.finish` and
  `ReadDecision.Settled` updated): 271 tests across the touched classes, 0 failed.
  Full `./gradlew build`: exit 0, 1581 tests, 0 failed, 0 skipped.
  Read-path SUCCESS settled (dev team decision, 22 Dec 2026; plan.md's entry). On both read
  paths `shared_by` is the batch's `created_by` (from the row's batch in the row's one compare-and-set,
  never a line's sharer, never empty) and `shared_at` the start (Europe/London) of the latest shared
  date of this batch's own shared target lines; SHARED_ELSEWHERE unchanged. The own-line sharer is
  removed from `SharedDayRule.Shared`, `ReadDecision.Succeeded`, `Decision.ReadShare` and
  `HearingRows.finishSuccess`; the null-sharer `JdbcOutcomeTransactionsIT` test is dropped (a read's
  sharer no longer reaches the write). Red (`e485670`, `SharedDayRuleTest`, `ReadStepTest`,
  `OutcomeRulesTest`, `ReadStepIT`, `SharedReadIT`, `PipelineHooksIT`, `JdbcOutcomeTransactionsIT`,
  `OutcomePrivacyIT`): 307 tests, 18 failed, every one an assertion (`shared_by` the line's sharer or
  null, expected the submitter; `shared_at` 2026-12-01, expected this batch's 2026-11-30 where another
  sharer's line is later). Green (`cd3fc82`, those plus `PipelineWorkerTest`, `FaultIT`,
  `OutcomeEventsIT`, `ReadDecisionTest`): 544 tests, 0 failed; Checkstyle and PMD clean. Full
  `./gradlew clean` then `./gradlew build`: exit 0, 1585 tests, 0 failed, 0 skipped.
- [X] T027 Pin (CRA-401 AC1): `{test}/integration/BulkJourneyIT.java`, a hearing of several cases and
  defendants (`8641da6`; PR #42 review `a41d861`). One hearing, two cases, three defendants and five
  offences: defendant A under both cases, defendants B and C (one under each case) sharing a master
  defendant; submitted with attendance `BY_VIDEO`. The suite waits for the shared durable subscription to
  be registered on the topic before publishing (as `OwnershipSearchJourneyIT`). Asserted: nothing sent
  before the poller runs; before each confirmation (the save, each attendance, the share) a further poll
  sends nothing and leaves the row on its waiting step (`DRAFT_SENT`, `ATTENDANCE_SENT` with that
  defendant pending, `SHARE_SENT`); `DRAFT_SAVED` once the save is confirmed; one attendance per distinct
  defendant id, in order, each body in full (`hearingId`, `defendantId`, `attendanceDay.day`,
  `attendanceType` `BY_VIDEO`); the save's lines keyed by, and carrying, the ids `ResultLineIds` builds for
  the batch, the hearing and each offence, and the share carrying the same ids; both target every offence of
  every defendant of every case with its master; every CP call as the submitter; the row SUCCESS with no
  slot, the batch `COMPLETED:1:1:0`. Green on its first run (a pin). Mutations: `DraftBuilder` reading
  only the first case, the test failed (three lines for five); `ReadTargets` without its dedupe, no
  failure, as expected: `StepPlanner` skips a defendant already confirmed, so the duplicate never reaches
  a command (equivalent mutant); both reverted. Full `./gradlew build` at `a41d861`: BUILD SUCCESSFUL, 2653 tests, 0 failed.

## Not in this feature's build

- SC-002 (three batches of 100 and the busy hour) is a performance test outside the build (plan.md).
- US2 sc 6 is asserted by 002's `OwnershipSearchJourneyIT` (002 T045), over the ownership reader
  002's T038 binds in production.

## Dependencies and execution order

- Phase 2 blocks everything. Phases 3, 4 and 5 each need Phase 2; their green tasks touch the same
  `OutcomeRules` and `JdbcOutcomeTransactions`, so they land in order. Phase 6 needs Phases 4 and 5
  (it settles and parks through their writes). Phase 7 needs 3 to 6. Phase 8 needs 3 to 6 (T017 also
  needs 004's poller and worker, on `main`). Phase 9 needs 3 to 6. Phase 10 last.
- `BULK_EVENTS_ENABLED` and 004's dispatch stay as they are in each environment; nothing here turns
  them on.

## Parallel examples

- T006 and T008 (different rule groups and fixtures) can be written together once Phase 2 is in.
- T019 and T020 (independent pins) alongside Phase 8's red tasks.

## Implementation strategy

One sole committer in the worktree, task by task in this order, each phase closed by
the repository's phase review (code review, QA and spec compliance) until every verdict passes.
MVP: Phases 2 and 3 (the save confirmation and the ownership record), which unblock the six STE-42
rows and 002's ownership reader.
