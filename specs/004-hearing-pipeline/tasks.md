# Tasks: Per-hearing pipeline: save draft, attendance, share, as the submitter

**Input**: `specs/004-hearing-pipeline/` — plan.md, spec.md, data-model.md, contracts/consumed-apis.md,
contracts/row-contract.md, quickstart.md
**Branch**: built in slices on `dev/CRA-477` (PR #32) and the branches after it
**Tests**: mandatory (constitution Principle II). Every behaviour task is a pair: a **red** test task
that lands its compile-safe seams (ports, records, constructors, stub methods) so the recorded red run
is a failing assertion, never a compile error; then a **green** implementation task that quotes the
green run. Record both in the task line when ticking it. Mechanical tasks (no behaviour change) keep
the suite green throughout.

**Paths**: `{main}` = `src/main/java/uk/gov/hmcts/cp/bulkresulting`,
`{test}` = `src/test/java/uk/gov/hmcts/cp/bulkresulting`.

**Starting point** (commit `b0b30b8`, PR #32): V3, the settings, the claim of rows at DRAFT_SAVED or
ATTENDANCE_SENT with an in-flight slot, the fenced compare-and-set writes, the final move with slot
release and roll-up, the not-sent rollback, back-off, the correlation id, the attendance command and
its classification, the expired-wait ports with 004's WAIT-only defaults, the dispatch gate and the
poller are built, with User Story 2's attendance step. Those tasks are ticked below against that
commit. Nothing reads a hearing yet, so no row reaches DRAFT_SAVED except by a test.

**Gates carried from the plan**:
- **FR-025 (draft spike)**: the draft builder and the save step (Phase 7) are not built until the draft
  spike has reported and the six golden fixtures from the hearing UI's own builder exist (plan.md,
  Spec NEEDS CLARIFICATION). Every other phase goes ahead.
- **Re-check before the first command** (FR-018): the read step (Phase 3) sends no command, so it
  lands before the re-check (Phase 4). No command step (save, share) may land before Phase 4.
- **Dispatch** stays `off` in every deployed environment until 005's outcome source and 006's
  expired-wait beans are in place (FR-008a).

**Phase map**: Phase 1 setup · Phase 2 foundational (mostly done in PR #32) · Phase 3 US3 read step ·
Phase 4 US3 re-check and permission sweep · Phase 5 US3 template pass · Phase 6 US1 share ·
Phase 7 US1 save (**gated**) · Phase 8 US2 remainder · Phase 9 US4 cap and fairness · Phase 10 US5
faults and outages · Phase 11 polish.

## Phase 1: Setup

- [x] T001 Flyway `src/main/resources/db/migration/V3__hearing_pipeline.sql` per data-model.md: the widened row status check (VALIDATION_FAILED), `bulk_draft_owner`, the new row and slot columns, constraints and indexes (`b0b30b8`)
- [x] T002 [P] Settings `bulkresulting.pipeline.*` and `bulkresulting.inflight.max-hearings` in `{main}/config/PipelineProperties.java`, `{main}/config/InflightProperties.java` and `src/main/resources/application.yaml`, refused at start-up naming the setting (`{test}/config/PipelinePropertiesTest.java`) (`b0b30b8`)

## Phase 2: Foundational

**Purpose**: the row store, the claim, the call classification and the seams every step uses.

- [x] T003 Row store `{main}/batch/JdbcHearingRows.java` behind `{main}/pipeline/port/HearingRows.java`: claim with `FOR UPDATE OF h SKIP LOCKED` / batch `FOR SHARE SKIP LOCKED` / free slot `SKIP LOCKED`; fenced CAS writes; `finish` locking batch then slot, CAS first, slot freed and batch rolled up by `{main}/batch/BatchRollup.java` (`b0b30b8`)
- [x] T004 [P] `{main}/pipeline/CorrelationId.java` (`save`, `att`, `share`) and `{main}/pipeline/Backoff.java` with `{test}/pipeline/CorrelationIdTest.java` and `{test}/pipeline/BackoffTest.java` (`b0b30b8`)
- [x] T005 [P] `{main}/pipeline/CallResult.java` and the command client `{main}/cp/HearingCommandClient.java` (HTTP/1.1, exact `Content-Length`, no retry, FR-034's command column) with `{test}/cp/HearingCommandClientTest.java` (`b0b30b8`)
- [x] T006 [P] Expired-wait ports `{main}/pipeline/port/ExpiredWaitRule.java`, `ExpiredWaitDecision.java`, `UnconfirmedMove.java` with defaults in `{main}/pipeline/defaults/`, `OutcomeSource` with `InactiveOutcomeSource`, wired by `{main}/config/PipelineDefaultsAutoConfiguration.java` (`b0b30b8`)
- [x] T007 [P] Dispatch gate `{main}/scheduling/ConfiguredDispatchGate.java` (`off`, `on`, `unguarded`) and poller `{main}/scheduling/PipelinePoller.java` with `{test}/scheduling/ConfiguredDispatchGateTest.java` and `PipelinePollerTest.java` (`b0b30b8`)
- [ ] T008 Write guard: `{main}/cp/GuardedCommandClient.java` (guarded body publisher, send window checked when the JDK client first asks for the body); red first in `{test}/cp/HearingCommandClientIT.java` with a slow-connect and a stalled-write stub proving the client asks for the body only after the connection is up (plan.md, Write guard). Must land before any save or share is sent
- [ ] T009 [P] Transaction bounds in full: per-statement `lock_timeout` / `statement_timeout` computed by the server from `claim_deadline_at` and `clock_timestamp()` (plan.md, Transaction bounds), replacing the fixed write-reserve allowance in `{main}/batch/JdbcHearingRows.java`; red first in `{test}/integration/FaultIT.java` (lock wait outlasting the deadline ends by `lock_timeout`)
- [ ] T010 [P] Hook ports with no-op defaults: `PollGate` (`ReadinessPollGate`, open on `ACCEPTING_TRAFFIC`), `PipelineObserver`, `CallObserver` in `{main}/pipeline/port/` and `{main}/pipeline/defaults/`, called at the sites plan.md lists; the poller checks `PollGate` before the dispatch gate

**Checkpoint**: T003–T007 are enough for Phase 3; T008 blocks Phases 6 and 7.

## Phase 3: User Story 3 — the read step (P1) ✅

**Goal**: a PENDING row is claimed (PENDING → IN_PROGRESS, attempt 1, slot taken), its hearing is read
as the submitter, and either the row is settled (SUCCESS, SHARED_ELSEWHERE, NOT_ELIGIBLE,
DRAFT_IN_PROGRESS, TECHNICAL_FAILURE) with nothing written to hearing, or READ is recorded with the
version read (L) and the ids read, due at once for the save. Not in this phase: the re-check
(Phase 4), the template pass (Phase 5). A row at READ is not claimed until the save is built.

**Independent Test**: stub hearing's three queries per case, run the poller, and check the status,
code, roll-up and stored ids, and that no command was sent (`ReadStepIT`).

- [x] T011 [US3] Mechanical: move the draft-answer classification out of `{main}/cp/HearingDraftClient.java` into `{main}/cp/hearing/DraftAnswerParser.java` (a static `classify(JsonNode)` returning `search.HearingDraft`, throwing the same `CpDependencyException` for an unusable body); `HearingDraftClient` calls it; `{test}/cp/HearingDraftClientTest.java` passes unchanged (plan.md, Draft rule). Green: `./gradlew test --tests '*HearingDraftClientTest'` → 30 tests in its three suites, 0 failed, unchanged
- [x] T012 [P] [US3] Red: `{test}/pipeline/ResultLineIdsTest.java` (type-3 UUID of `bulkresulting:{bulkId}:{hearingId}:{offenceId}:{templateLineIndex}`, stable, distinct per index and offence; `isThisBatchs` true only for an index below the template's line count) and `{test}/pipeline/SharedDayRuleTest.java` (SHARED with one of this batch's lines and a clerk's → SHARED, this batch's; SHARED with none → others', sharer = first shared line's user id, date = latest `sharedDate`; PARTLY_SHARED; NOT_SHARED for no shared line or an empty list; a line with no `sharedDate` ignored; a shared line for an offence not read counts for neither side; deleted and disabled lines count, as the row contract's default). Seams: `{main}/pipeline/ResultLineIds.java`, `{main}/pipeline/SharedDayRule.java`, `{main}/pipeline/ShareLine.java` returning fixed values. Red (`./gradlew test --tests '*ResultLineIdsTest' --tests '*SharedDayRuleTest' -Dtest.noFailFast=true`): `ResultLineIdsTest` 3/3 failed (the seam returned the nil UUID), `SharedDayRuleTest` 3 shared cases failed on `expected: Shared[...] but was: NotShared[]`; the not-shared cases passed against the seam
- [x] T013 [US3] Green: `{main}/pipeline/ResultLineIds.java` and `{main}/pipeline/SharedDayRule.java` (row-contract.md, Shared-day rule). Green: 11 tests, 0 failed. Gate round 1: `of` renamed `lineId` (PMD ShortMethodName); the rule's partly-shared branch reordered (PMD ConfusingTernary); still 11/11
- [x] T014 [US3] Red: `{test}/pipeline/ReadStepTest.java` (plain mocks): a day flagged shared → share result read and judged (SUCCESS; SHARED_ELSEWHERE with sharer and date; NOT_ELIGIBLE PARTLY_SHARED; flag set but no shared line → back off with `failure=shared-flag-without-lines`); otherwise the first failing check of MULTI_DAY, WRONG_DATE, WRONG_COURT, HAS_APPLICATION, NO_OFFENCES; otherwise the draft: no draft → READ at L = 0, bulk's own leftover at 3 (`bulk_draft_owner` names 3) → READ at L = 3, someone else's versioned draft or the compressed form → DRAFT_IN_PROGRESS; every query result of FR-034's query column (401/403 → NOT_PERMITTED, unavailable → back off, other status → REQUEST_REJECTED, unreadable → UNREADABLE_RESPONSE) for each of the three reads; no draft read when the day is shared or a check fails. Seams: ports `{main}/pipeline/port/HearingQueries.java` and `{main}/pipeline/port/DraftOwners.java`; records `{main}/pipeline/QueryResult.java`, `HearingRead.java`, `DraftAnswer.java`, `ReadDecision.java`; `{main}/pipeline/ReadStep.java` returning a fixed decision; `BatchFacts` gains `courtCentreId` and `templateLineCount`. Red (`./gradlew test --tests '*ReadStepTest' -Dtest.noFailFast=true`): 38 tests, 38 failed (37 `AssertionFailedError`, 1 `WantedButNotInvoked`). The pipeline reads `search.HearingDraft`, the shared parser's answer, so no `DraftAnswer` record was added
- [x] T015 [US3] Green: `{main}/pipeline/ReadStep.java` (FR-019 to FR-021, plan.md, Read step and Shared day). Green: 38 tests, 0 failed. Gate round 1 (code-reviewer, spec-validator, qa): the hearing-level flag counts only on a hearing whose one day is the batch's date (it had also counted on another date or no day, so a relisted shared hearing backed off to DEPENDENCY_UNAVAILABLE); SUCCESS and DRAFT_IN_PROGRESS carry no failure detail (FR-042); the sealed switch names every case; new cases for FR-019a precedence (a shared day settles before any check) and the batch's own day flagged on a multi-day hearing. Red: 9 of 99 failed across `ReadStepTest` and `ReadStepIT` (2 `NullPointerException` from a share result read when it must not be, 7 detail assertions); green: 135 tests in the affected suites, 0 failed
- [x] T016 [US3] Red: `{test}/pipeline/StepPlannerTest.java` (no step → `NextAction.Read`; READ → not built until the save) and `{test}/pipeline/PipelineWorkerTest.java` (Read: budget spent with `attempts` > 0 → TECHNICAL_FAILURE DEPENDENCY_UNAVAILABLE with no query; each `ReadDecision` applied through the rows port: `recordRead`, `backOff` with the next delay, `finish`, `finishShared`; a lost write logged and nothing else; no command ever sent from a read). Seams: `NextAction.Read`; `HearingRows.recordRead`, `backOff`, `finishShared` (in `JdbcHearingRows` throwing `UnsupportedOperationException`); the worker's constructor takes `ReadStep`. Red (`./gradlew test --tests '*PipelineWorkerTest' --tests '*StepPlannerTest' -Dtest.noFailFast=true`): 30 tests, 7 failed (6 `WantedButNotInvoked` in the worker's read tests, 1 planner assertion); the attendance tests stayed green. Seams also include `cp/HearingReadClient.java` and `batch/JdbcDraftOwners.java` stubs and their beans, so the context compiles
- [x] T017 [US3] Green: `{main}/pipeline/StepPlanner.java` and `{main}/pipeline/PipelineWorker.java`. Green: 30 tests, 0 failed
- [x] T018 [P] [US3] Red: `{test}/cp/HearingReadClientTest.java` (WireMock): `get.hearing`, `get-draft-result-v2` and `get-share-result-v2` paths and exact `Accept` types; `CJSCPPUID` = the submitter and no `CPPCLIENTCORRELATIONID`; one request per call, a 503 not retried; 2xx mapped (court centre, days and flags, applications, cases, defendants with master defendant, offences in hearing's order; share lines; draft answer through `DraftAnswerParser`); 401/403, 408/429/5xx/timeout/refused, 404 and other statuses, and unreadable bodies each mapped to their `QueryResult`. Seam: `{main}/cp/HearingReadClient.java` implementing `HearingQueries` and answering unavailable. Red (`./gradlew test --tests '*HearingReadClientTest' -Dtest.noFailFast=true`): 38 tests, 38 failed (31 assertion, 7 WireMock verification). Gate round 1: a `disabled` line mapped as shared (pin, passed on its first run). Not covered: a connect timeout (no reliable stub; classified as `failure=timeout` with the read timeout)
- [x] T019 [US3] Green: `{main}/cp/HearingReadClient.java` on its own JDK-backed `RestClient` with the pipeline's connect and read timeouts and no retry (consumed-apis.md, Hearing queries). Green: 38 tests, 0 failed
- [x] T020 [US3] Red: `{test}/integration/ReadStepIT.java` (Testcontainers + WireMock, dispatch `unguarded`): a PENDING row's first claim (IN_PROGRESS, `attempt` 1, a slot, `step_started_at` set) and READ recorded with `version_read` and `read_targets` (ids only, hearing's order), due now, slot kept, not claimed again; US3 scenario 1 (SUCCESS; SHARED_ELSEWHERE with `shared_by`, `shared_at`; PARTLY_SHARED), 2 (each code), 3 (DRAFT_IN_PROGRESS; legacy answer → L = 0; bulk's leftover at 3 → L = 3), 6 (403 → NOT_PERMITTED, the other row untouched), 8 (PARTIAL 3/1/1/1; FAILED); flag without lines backs off and at the budget's end is TECHNICAL_FAILURE DEPENDENCY_UNAVAILABLE; every final move frees its slot; no command in the WireMock journal; a due row holding a slot is claimed before one without. Seams: `{main}/batch/JdbcDraftOwners.java` answering none. Red (`./gradlew test --tests '*ReadStepIT' -Dtest.noFailFast=true`): 17 tests, 17 failed on assertions (no PENDING row was claimed). Gate round 1: slot release asserted for SUCCESS, PARTLY_SHARED and NOT_PERMITTED; an unreadable 2xx end to end (TECHNICAL_FAILURE UNREADABLE_RESPONSE, one request); a privacy case with a planted marker in a 403 body, an unreadable body and a hearing answer, and no sharer, submitter or defendant id in any log line (pins, passed on their first run)
- [x] T021 [US3] Green: `{main}/batch/JdbcHearingRows.java` (claim of PENDING and IN_PROGRESS rows with no step, first claim PENDING → IN_PROGRESS with `attempt` 1, `attempts` 0 and `step_started_at` now; slot holders first; the batch's court centre and template line count read; `recordRead`, `backOff`, `finishShared`), `{main}/batch/JdbcDraftOwners.java`, wiring in `{main}/config/PipelineConfiguration.java`, `package-info.java` of `pipeline`, `pipeline.port`, `batch` and `cp` kept true. Green: 17 tests, 0 failed; `AttendanceIT` unchanged and green. Also adds the poll order's `b.created_at` tie-break (T040's ordering part). Row contract "Read recorded" amended: `attempts` 0, `step_started_at` NULL and the failure detail cleared (gate round 1, code-reviewer and spec-validator). Full build: `./gradlew build jacocoTestReport -Dtest.noFailFast=true` → BUILD SUCCESSFUL (see the phase checkpoint)

**Checkpoint**: a handed-over batch is read and settled or left at READ; nothing is written to hearing. Phase gate: code-reviewer PASS, qa and spec-validator findings fixed in round 1 (see T013, T015, T018, T020, T021); `./gradlew build jacocoTestReport -Dtest.noFailFast=true` → BUILD SUCCESSFUL, 676 tests, 0 failed, line 2483/2546 (0.975), branch 967/1069 (0.905).

## Phase 4: User Story 3 — re-check and permission sweep (P1) ✅

- [x] T022 [US3] Red: `{test}/security/AccessRecheckTest.java` and `{test}/cp/UsersGroupsPermissionsClientIT.java` (logged-in-user permissions as the submitter; FR-034 query column). Seams: `{main}/pipeline/port/AccessRecheck.java`, `{main}/security/DroolsAccessRecheck.java`, `{main}/cp/UsersGroupsPermissionsClient.java`. Also red, for the read step's part of T023: `ReadStepTest` (re-check first, skipped once passed, each re-check result by the query column with `dependency=usersgroups`, withdrawn → `PermissionWithdrawn` with no hearing query, a back-off carries the pass), `PipelineWorkerTest` (the pass passed to `backOff`; `PermissionWithdrawn` → NOT_ELIGIBLE PERMISSION_WITHDRAWN for the row, the sweep following in T025) and `ReadStepIT` (a permissions stub for every case; `recheck_passed_at` recorded with READ and with a back-off and not re-checked on the retry; usersgroups 503 backs off unpassed, 403 is NOT_PERMITTED, the permission gone is PERMISSION_WITHDRAWN, none reading hearing). Further seams: `{main}/security/SubmitterPermissions.java`, `UserPermissions.java`, `package-info.java`; `ReadDecision.PermissionWithdrawn` and `BackOff.recheckPassed`; `PipelineRow.recheckPassed` (read at claim); `HearingRows.backOff` taking the pass; `FinalOutcome.PERMISSION_WITHDRAWN`; `ReadStep` taking `AccessRecheck`; the beans in `PipelineConfiguration` (the filter's `DroolsAuthzEngine`, or one over `classpath:/acl/**/*.drl` when the filter is off). Red (`./gradlew test --tests '*AccessRecheckTest' --tests '*UsersGroupsPermissionsClientIT' --tests '*ReadStepTest' --tests '*PipelineWorkerTest' --tests '*ReadStepIT' -Dtest.noFailFast=true`): 142 tests, 65 failed: `AccessRecheckTest` 14/14 (13 assertion, 1 `WantedButNotInvoked`), `UsersGroupsPermissionsClientIT` 28/28 (21 assertion, 7 WireMock verification), `ReadStepTest` 15 of 50 (8 assertion, 1 `WantedButNotInvoked`, 6 `NullPointerException` from the seam reading hearing when the re-check must stop it), `PipelineWorkerTest` 2 of 26 (`WantedButNotInvoked`, `PotentialStubbingProblem`), `ReadStepIT` 6 of 24 (assertions)
- [x] T023 [US3] Green: re-check over the service's Drools rules for `bulkresulting.submit-batch` (FR-018, FR-018a); pass recorded in `recheck_passed_at` by the read step. `{main}/security/DroolsAccessRecheck.java` (the filter's `DroolsAuthzEngine` with a lazy provider: usersgroups read once, as the submitter, when the rule first asks, answered by the filter's own `RequestUserAndGroupProvider`; a failed read decides before the rule), `{main}/cp/UsersGroupsPermissionsClient.java` on `{main}/cp/PipelineQueryHttp.java` (the query call and FR-034 classification moved out of `HearingReadClient`, unchanged), `ReadStep` (re-check first unless passed; failures by the query column with `dependency=usersgroups`; withdrawn → `PermissionWithdrawn`), `PipelineWorker` (the pass passed to `backOff`; `PermissionWithdrawn` finishes the row NOT_ELIGIBLE PERMISSION_WITHDRAWN until T025's sweep), `JdbcHearingRows` (`recordRead` and a back-off after the pass set `recheck_passed_at` if unset). Green (same command plus `--tests '*HearingReadClientTest'`): 180 tests, 0 failed (`HearingReadClientTest` 38/38 unchanged). Gate round 1 (qa): `UsersGroupsPermissionsClientIT` pins a group without a name dropped and a permission without its object or action held as no value; `AccessRecheckTest` pins such permissions WITHDRAWN and the provider's read-once memo (a rule asking three times, on a read answered and a read failed). Red against a provider reading on every question and a client keeping nameless groups (`./gradlew test --tests '*AccessRecheckTest' --tests '*UsersGroupsPermissionsClientIT' -Dtest.noFailFast=true`): 47 tests, 3 failed (2 `TooManyActualInvocations`, 1 `NullPointerException` from the null group name); green: 47 tests, 0 failed. Gate round 1 (qa, spec-validator): `{test}/integration/AccessRecheckFilterOffIT.java` runs the context with `authz.http.enabled=false`: no `DroolsAuthzEngine` bean, the `AccessRecheck` bean PASSED for a holder of the bulk permission (read as the submitter) and WITHDRAWN without it. Red against the fallback engine over a pattern with no rules: 3 tests, 1 failed (`expected: Ok[value=PASSED] but was: Ok[value=WITHDRAWN]`); green: 3 tests, 0 failed
- [x] T024 [US3] Red: `{test}/integration/PermissionSweepIT.java` (US3 scenarios 4 and 5; SC-008 first half; the races plan.md lists): the permission gone withdraws the initiating row, a PENDING row not due and a row backing off before its re-check (slot freed), while a row at READ, one backing off after its pass, a SUCCESS row and another batch's row carry on, the batch rolled up and nothing read from or written to hearing; the last open rows withdrawn settle the batch; usersgroups 503 backs off the row alone; races: a row claimed by another instance is swept and that worker's `backOff` and `recordRead` lose, a first claim of a PENDING row racing the sweep loses its write, a pass recorded before the sweep carries on, a claim while the batch is locked takes nothing, and the initiating claim replaced or expired while the sweep waits for the batch lock rolls the whole sweep back (no row or slot changed). `PipelineWorkerTest`: `PermissionWithdrawn` goes to the store's sweep, and a lost sweep changes nothing more. Seams: `{main}/pipeline/PermissionSweep.java` (moving the initiating row alone), `HearingRows.withdrawPermission` (in `JdbcHearingRows`, the single-row final move), the worker taking `PermissionSweep`. Red (`./gradlew test --tests '*PermissionSweepIT' --tests '*PipelineWorkerTest' -Dtest.noFailFast=true`): 36 tests, 7 failed: `PermissionSweepIT` 5 of 9 on assertions (the other rows not withdrawn); the back-off, the locked-batch claim and both roll-back cases passed against the seam (pins); `PipelineWorkerTest` 2 of 27 (`WantedButNotInvoked`)
- [x] T025 [US3] Green: `{main}/pipeline/PermissionSweep.java` and its store method (plan.md, Permission withdrawn; FR-018b): `JdbcHearingRows.withdrawPermission` (batch `FOR UPDATE`; the candidate rows' slots in slot order, then the rows, `FOR UPDATE`; the initiating claim, version, status, step and deadline validated under the locks, nothing written otherwise; the initiating row's fenced compare-and-set first, then each row re-filtered under the lock on its locked version with its claim cleared; slots freed and the batch rolled up per row), `PermissionSweep` logging the batch's log reference, the hearing id and the count. Green (same command plus `--tests '*ReadStepIT'`): 60 tests, 0 failed. Gate round 1 (qa): `PermissionSweepIT` gains the re-filter under the lock, a pass recorded (the real `recordRead`) and a row parked while the sweep waits on a candidate's slot after choosing its candidates, both left; red against a sweep without the re-filter: 2 of 11 failed (`expected: 2 but was: 3` swept); the two roll-back cases, pins at T024, red against a sweep that withdraws the other rows before validating the initiating claim: 2 of 11 failed (`[lost: nothing written] expected: 0 but was: 2`); green against this code: 11 tests, 0 failed. Gate round 1 (qa, low): the roll-back case also covers the initiating row's status or step changed under the same claim and version; red against a check of claim, version and deadline only: 13 tests, 2 failed (`[lost: nothing written] expected: 0 but was: 3`); green: 13 tests, 0 failed

**Checkpoint**: a row is re-checked as the submitter before its first command (FR-018, FR-018a) and the pass recorded in `recheck_passed_at`; the permission gone sweeps the batch's rows not yet past the re-check to NOT_ELIGIBLE (PERMISSION_WITHDRAWN) in one transaction (FR-018b); nothing is written to hearing. Full build: `./gradlew build -Dtest.noFailFast=true` → BUILD SUCCESSFUL, 743 tests, 0 failed, line 2628/2698 (0.974), branch 1037/1151 (0.901) (PMD fixes in T025: a `DETAIL` constant in `JdbcHearingRows`, `WITHDRAWN_DETAIL` in `PermissionSweepIT`). Phase gate round 1: qa and spec-validator findings fixed with tests (see T023, T025); `./gradlew build -Dtest.noFailFast=true` → BUILD SUCCESSFUL, 755 tests, 0 failed, line 2634/2698 (0.976), branch 1045/1151 (0.908). Phase gate round 2: no blocker, high or medium finding; LOW fixes only: data-model.md's `failure_detail` list gains `permission-withdrawn` (with `step=read;dependency=usersgroups`), and the sweep frees each withdrawn row's slot in its loop and rolls the batch up once after it (`BatchRollup.freeSlot` / `rollUp`; PermissionSweepIT 13/13 unchanged). `./gradlew build -Dtest.noFailFast=true` → BUILD SUCCESSFUL, 755 tests, 0 failed, line 2639/2703 (0.976), branch 1046/1151 (0.909). Phase gate round 3: code-reviewer PASS, qa PASS, spec-validator COMPLIANT, no finding; `./gradlew build jacocoTestReport -Dtest.noFailFast=true` → BUILD SUCCESSFUL, 755 tests, 0 failed, line 0.976, branch 0.909.

## Phase 5: User Story 3 — template pass (P1)

- [x] T026 [US3] Red: `{test}/integration/TemplatePassIT.java` (US3 scenario 7 with every slot held by another batch, modes `log-only` and `off`, four broken-link kinds: each due PENDING row TECHNICAL_FAILURE (TEMPLATE_LINK) with no claim, slot, step or call, `updated_at` set, the batch rolled up, a row not yet due, a NOT_TAKEN row and a sound batch's row untouched; the last open rows settle the batch FAILED; a row under a live claim left to the next pass; slots free: no slot taken, a row locked meanwhile left unclaimed and moved by a later pass, a sound batch's row claimed with a slot), `{test}/pipeline/TemplatePassTest.java` (admits a sound batch, moves a broken one's rows and does not admit it, judges each batch once for the instance's life), `{test}/template/TemplateLinkCheckTest.java` (003 FR-015's TEMPLATE_LINK: unique ids, every link names a line, one parent, no cycle; lines with no id and no link intact) and `PipelinePollerTest` (the pass first, the claim given the batches it admits). Seams: `{main}/template/TemplateLinkCheck.java` (003's check is not built yet, so it lands here for 003 to reuse) answering intact, `{main}/pipeline/TemplatePass.java` admitting none, `{main}/pipeline/DueBatch.java`, `HearingRows.claim` taking the admitted batches (ignored by the seam), `duePendingBatches`, `storedTemplate` and `failTemplateLink` (in `JdbcHearingRows` throwing `UnsupportedOperationException`), the poller taking the pass (not yet called). Red (`./gradlew test --tests '*TemplatePassIT' --tests '*TemplatePassTest' --tests '*TemplateLinkCheckTest' --tests '*PipelinePollerTest' -Dtest.noFailFast=true`): 26 tests, 18 failed: `TemplatePassIT` 8 of 9 on assertions (the rows left PENDING with every slot held, claimed and read with slots free; the sound batch's claim passed, a pin), `TemplatePassTest` 4/4 (3 assertion, 1 `UnnecessaryStubbingException`), `TemplateLinkCheckTest` 5 of 10 (each broken kind; the intact cases passed against the seam), `PipelinePollerTest` 1 of 3 (`PotentialStubbingProblem`: the claim given no admitted batch)
- [ ] T027 [US3] Green: the template pass first in each poll in `{main}/scheduling/PipelinePoller.java`, reusing 003's `TemplateLinkCheck` (FR-026a)

## Phase 6: User Story 1 — the share (P1); needs T008 and Phase 4

- [ ] T028 [US1] Red: `{test}/pipeline/ShareLineBuilderTest.java` (golden share files per result, delegated powers on; FR-023, FR-024, `orderedDate` and `sharedDate` Europe/London)
- [ ] T029 [US1] Green: `{main}/pipeline/ShareLineBuilder.java`
- [ ] T030 [US1] Red: share step in `PipelineWorkerTest` and `{test}/integration/SaveAndShareIT.java` (share half of US1 scenarios 2–6; `share_correlation_ids` appended at (b), dropped by a not-sent rollback)
- [ ] T031 [US1] Green: `HearingCommands.share`, the share (b) and rollback in `JdbcHearingRows`, the worker's share step

## Phase 7: User Story 1 — the save (P1) ⛔ gated on the draft spike (FR-025)

**Gate**: do not start until the draft spike has reported and the six golden fixtures (WDN, NBWT,
BWTD, BWTU, TEXT, ACNOTE; draft and share, delegated powers on) generated by the hearing UI's own
builder are in `src/test/resources`. Record the spike's outcome under plan.md's FR-025 marker first.

- [ ] T032 [US1] Red: `{test}/pipeline/DraftBuilderTest.java` (golden draft files; relations one per line)
- [ ] T033 [US1] Green: `{main}/pipeline/DraftBuilder.java`
- [ ] T034 [US1] Red: save step in `PipelineWorkerTest` and `SaveAndShareIT` (US1 scenarios 1, 3, 4, 6: saved at L + 1, never resent once possibly sent; claim of READ rows)
- [ ] T035 [US1] Green: `HearingCommands.save`, the save (b) in `JdbcHearingRows`, the worker's save step, READ added to the claim

## Phase 8: User Story 2 — remainder (P1)

- [x] T036 [US2] Attendance one defendant at a time, the batch's value replacing any recorded, one per distinct defendant, the repeat on REPEAT (`StepPlannerTest`, `PipelineWorkerTest`, `{test}/integration/AttendanceIT.java`) (`b0b30b8`, `02b8a45`)
- [ ] T037 [US2] Red: resumed attempt ownership (US2 scenario 5; plan.md, Resumed attempt ownership, default branch) in `AttendanceIT`
- [ ] T038 [US2] Green: `DraftOwners` check in the claim transaction of a resumed attempt's first command

## Phase 9: User Story 4 — cap and fairness (P1)

- [ ] T039 [US4] Red: `{test}/integration/SlotsIT.java` (three instances; US4 scenarios 1–4; SC-003; caps 15, 5 and mixed 10/5; `PipelineInvariants`)
- [ ] T040 [US4] Green: any claim changes `SlotsIT` needs (the `created_at` tie-break and slot holders first landed with T021)

## Phase 10: User Story 5 — crashes, slow calls and outages (P2)

- [ ] T041 [US5] Red: `{test}/integration/FaultIT.java` (US5 scenarios 1, 2, 4–8; SC-004)
- [ ] T042 [US5] Green: fixes `FaultIT` needs
- [ ] T043 [US5] Red-or-pin: `{test}/integration/OutageIT.java` (US5 scenario 3; SC-005, test clock)

## Phase 11: Polish and cross-cutting

- [ ] T044 [P] `{test}/integration/PrivacyIT.java` (SC-009: marker values; logs, failure details, rows)
- [ ] T045 [P] `{test}/integration/MigrationV3IT.java` (FR-045: V1 → V2 → V3 with rows present; 003's statements on V3)
- [ ] T046 [P] `docker/wiremock/` stubs for save, attendance, share (202) and the three reads, synthetic
- [ ] T047 `CLAUDE.md` feature summary and README settings table for the pipeline

## Dependencies and execution order

- Phase 2's done tasks are enough for Phase 3. T008 (write guard) blocks Phases 6 and 7; Phase 4
  (re-check) blocks Phases 6 and 7.
- Phase 3: T011 first; T012 and T018 in parallel with T014; T016 after T015; T020 last.
- Phase 7 waits for the FR-025 gate whatever else is done.
- Phases 9 and 10 can run once Phase 6 lands; 005 and 006 joint suites are theirs (plan.md, Testing).

## Parallel examples

- Phase 3: T012 (`ResultLineIdsTest`, `SharedDayRuleTest`) and T018 (`HearingReadClientTest`) touch
  different files from T014 (`ReadStepTest`).
- Phase 11: T044, T045, T046 are independent.

## Implementation strategy

Build Phase 3 now: it writes nothing to hearing and settles every hearing that cannot be bulk
resulted. Then Phase 4 and T008, then the share (Phase 6). The save (Phase 7) lands when the draft
spike reports; until then rows rest at READ, holding their slots, with dispatch `off` in every
deployed environment.

<!-- token-budget: compacted (level=medium) on 2026-12-18T11:11:01Z; original at tasks.full.md -->
