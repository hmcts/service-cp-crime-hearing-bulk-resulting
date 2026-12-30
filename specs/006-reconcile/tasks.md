# Tasks: Reconcile: waits, give-up and unconfirmed hearings

**Input**: `specs/006-reconcile/` — spec.md, plan.md, data-model.md, quickstart.md,
contracts/consumed-apis.md, contracts/slice-seams.md; 004's row contract
(`specs/004-hearing-pipeline/contracts/row-contract.md`); 005's data-model rules 9 and 10
**Branch**: `dev/006-reconcile`, from `main` at `deb6952` (PR #39, 002's ownership reader, and PR #40,
004's remainder, merged; 002 to 005 built on `main`)
**Tests**: mandatory (constitution Principle II). Every behaviour task is a pair: a **red** test task
that lands its compile-safe seams (ports, records, enums, constructors, stub methods returning a
neutral value) so the recorded red run is a failing assertion, never a compile error; then a
**green** task quoting the green run. A task that only pins code already built says so ("Pin") and
records its first run as green, with the mutation that shows it can fail. Tick a task with its
commit SHA once its test passes in a full `./gradlew build`. Mechanical tasks (no behaviour change)
keep the suite green throughout.

**Paths**: `{main}` = `src/main/java/uk/gov/hmcts/cp/bulkresulting`,
`{test}` = `src/test/java/uk/gov/hmcts/cp/bulkresulting`.

**Starting point** (on `main` at `deb6952`, named as built): 004's ports `pipeline.port.ExpiredWaitRule`,
`ExpiredWaitDecision`, `UnconfirmedMove`, `PollGate`, `DraftOwners`, `InflightSlots`,
`PipelineObserver`, `CallObserver`, with defaults `pipeline.defaults.WaitAgainExpiredWaitRule` and
`UnreachableUnconfirmedMove` bound by `config.PipelineDefaultsAutoConfiguration` (which refuses
dispatch `on` with either default or an `InactiveOutcomeSource`); `PipelineWorker.expiredWait` calling
both ports; `scheduling.PipelinePoller` (`@Scheduled`, `@EnableScheduling` on
`config.PipelineConfiguration`); `batch.JdbcHearingRows` (claim, slot taking, resumed-attempt check
through `DraftOwners.namesBatchAt`), `batch.BatchRollup` (package-private), `batch.OutcomeRollup`,
`batch.JdbcInflightSlots`, `batch.JdbcDraftOwners`; `pipeline.SharedDayRule`, `pipeline.ResultLineIds`,
`pipeline.ShareLine`, `pipeline.QueryResult`, `pipeline.StepPlanner`; `cp.HearingReadClient`
(implements `pipeline.port.HearingQueries` over the package-private `cp.PipelineQueryHttp`),
`cp.hearing.DraftAnswerParser`, `search.HearingDraft` (`None`, `Versioned`, `NotBulks`); 005's
parks (`events.RejectionMapping`, `events.SharedReadOutcome`, written by
`events.persistence.JdbcOutcomeTransactions.park`) with `first_unconfirmed_at` and
`last_unconfirmed_at`; Flyway V1 to V4; `{test}/integration/SchemaEnumsIT.java`,
`{test}/support/CapturedLogs.java`, `PipelineInvariants.java`, `PipelineRows.java`,
`{test}/integration/CapturedSpans.java`. Nothing of 006 exists. The plan and contracts name only
what is built (the analysis of 23 Dec 2026 replaced `PipelineHttpClient`, `CallResult` for reads
and `DraftRule` with `cp.PipelineQueryHttp`, `pipeline.QueryResult` and the `HearingDraft`
classification with `DraftOwners.namesBatchAt`); what stays open is under "Open points".

**Decisions carried into this list**:
- FR-026 starting values: dev team decision, 23 Dec 2026: event wait 60 s (004's
  `bulkresulting.pipeline.event-wait`, unchanged), reconcile interval 5 min, give-up budget 30 min,
  read timeout 10 s, 10 reads in flight, 10 give-up checks per run, verification period 24 h; to be
  confirmed by performance testing. The plan's other defaults (lock 4 min / 30 s, run margin 30 s,
  connect timeout 2 s, at most 50 checks per run) stand; the lease became 4 min 15 s (dev team decision, 24 Dec
  2026; T060). Recorded in spec FR-026 and plan.md by T001.
- Draft ownership (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026; plan.md FR-028): 005's
  correlated draft-saved is the only writer of `bulk_draft_owner`. 006 writes no ownership record
  anywhere: not at a resume, a save resend, a give-up or a give-up check.
- Resume at the step the row stopped, and a resent save for an unconfirmed save (TA decision,
  21 Dec 2026; PR #36): FR-017, FR-017a, FR-018, FR-018a. One resume per row, a save resend included.
- No REST contract change (`api-cp-crime-hearing-bulk-resulting` 0.4.0); no class in `pipeline` or
  `events` changes; 006 imports no 007 type (hook port with a no-op default, as 003 to 005 do).
- Privacy: no bulkId in a metric tag or span attribute; no user id (submitter's or sharer's), body,
  name or other personal data in any log line; failure details bounded.

**Phase map**: Phase 1 setup · Phase 2 foundational (V5, settings, hook port, lease, fence, reader,
store queries, runner, scheduler) · Phase 3 US1 expired waits · Phase 4 US2 settle · Phase 5 US3
give-up and checks · Phase 6 US4 resume and save resend · Phase 7 US5 orphaned slots · Phase 8 US6
one run at a time, logging · Phase 9 polish, joint suites and 005's open item.

## Phase 1: Setup

**Purpose**: record the decided values and lay out the packages and settings. Docs and mechanical
changes only.

- [x] T001 Docs (applied after the analysis of 23 Dec 2026, before any code; landed in `5694fb8`): `specs/006-reconcile/spec.md` FR-026 no longer carries a `[NEEDS CLARIFICATION …]` marker; it records "Starting values, dev team decision, 23 Dec 2026, to be confirmed by performance testing on STE-42: event wait 60 s (004's setting), interval 5 min, give-up budget 30 min, read timeout 10 s, 10 reads in flight, 10 give-up checks per run, verification period 24 h" and lists `connect-timeout` and the most give-up checks per run among the settings, as plan.md's Settings table names them; the Assumptions bullet on read settings says the same. `specs/006-reconcile/plan.md`: the "Assumed defaults and open questions" table (heading no longer "NEEDS CLARIFICATION") has one decided FR-026 row (dev team decision, 23 Dec 2026), and the Settings section states the decision. No person's name. Docs only, no red run.
- [x] T002 [P] Packages: `{main}/reconcile/package-info.java` (core: may depend on `pipeline` records and rules, `pipeline.port`, `search.HearingDraft`; never on JDBC, HTTP, Spring Web, `config`, a generated contract type or a 007 type); add 006's rows to `{main}/batch/package-info.java`, `{main}/cp/package-info.java` and `{main}/scheduling/package-info.java` as their classes land (this task adds the `reconcile` package only). Mechanical, suite green. As built: `{main}/reconcile/package-info.java` only; `./gradlew compileJava checkstyleMain pmdMain` green, no test changed.
- [x] T003 [P] Settings record: `{main}/config/ReconcileProperties.java`, its own `@ConfigurationProperties("bulkresulting.reconcile")` record, as 004's `PipelineProperties` and 005's `OutcomeEventsProperties` are (not a nested record of 003's `BulkResultingProperties`; plan.md, Settings): `interval`, `giveUpBudget`, `lockAtMostFor`, `lockAtLeastFor`, `runMargin`, `connectTimeout`, `readTimeout`, `readsInFlight`, `giveUpChecksPerRun`, `giveUpChecksMaxPerRun`, `verificationPeriod`, each `@NotNull` / `@Min(1)`, enabled where 004's and 005's records are; the `bulkresulting.reconcile` block in `src/main/resources/application.yaml` with the `BULK_RECONCILE_*` placeholders and the defaults of T001 and plan.md. Nothing reads it yet. Mechanical, suite green. Done when `./gradlew test --tests '*Properties*' --tests '*ConfigIT'` passes unchanged. Run: 19 tests, 0 failed (`PipelinePropertiesTest` and both `ConfigIT` contexts, which bind the new block with its defaults); `checkstyleMain` and `pmdMain` clean.

**Checkpoint**: decisions recorded; the settings bind with their defaults; no behaviour change.

## Phase 2: Foundational (blocks every story)

**Purpose**: the migration, start-up validation, the hook port, the lease and its fence on the
database clock, the reads as the submitter, the store's candidate queries, the runner's skeleton and
the scheduler. After this phase a run acquires the lease, reads, and changes nothing.

- [x] T004 Red: `{test}/integration/MigrationV5IT.java` (Testcontainers PostgreSQL 15, no Spring context, each case its own schema, migrated by Flyway from V1, never a hand-made schema) and a new case in `{test}/integration/SchemaEnumsIT.java`. MigrationV5IT: (1) V1 → V4 with rows present (a batch, an IN_PROGRESS row holding slot 1, an UNCONFIRMED row parked CONFLICT_PENDING with its UNCONFIRMED times, a SUCCESS row, a `bulk_draft_owner` record), then V5: every row, slot and record kept; the four new columns NULL; `bulk_job_lock` empty; the two partial indexes present; (2) at V5 the previous release's statements still succeed (004's claim and final move through `JdbcHearingRows`, 005's park through `JdbcOutcomeTransactions`, 003's take through `JdbcBatchStore`, the search snapshot through `BatchStateRepository`); (3) a write without `bulkresulting.run_cutoff` queues no trigger (commits after any time); a write with the setting in the past is refused at commit with SQLSTATE `BR001`, on `bulk_resulting_hearing` and on `bulk_inflight`. SchemaEnumsIT: `bulk_resulting_hearing_give_up_check_check` admits exactly `GiveUpCheck.values()`. Seams: `{main}/reconcile/GiveUpCheck.java` (`UNVERIFIED`, `VERIFIED`, `CORRECTED`, `EXPIRED`). Red: assertions fail on the missing columns, table, constraint and trigger. As built: case (2) seeds through the previous release's own adapters (003's `JdbcBatchStore.take`, 004's `JdbcHearingRows.claim` and `finish`, 005's `JdbcOutcomeTransactions.applyOnce` parking CONFLICT_PENDING, `BatchStateRepository.snapshot`); case (3) uses one JDBC session: a cutoff in the past refused on the hearing row and on the slot, a cutoff ahead committed, then no setting (the session's setting left empty) committed after a pause. Red (`./gradlew test --tests '*MigrationV5IT' --tests '*SchemaEnumsIT' -Dtest.noFailFast=true`): 8 tests, 4 failed, every one an `AssertionError`: the three MigrationV5IT cases (V5 not applied: `["1:true" … "4:true"]` to contain `"5:true"`, twice; the commit with a past cutoff "Expecting code to raise a throwable") and SchemaEnumsIT's new case ("Expected size: 1 but was: 0", no `bulk_resulting_hearing_give_up_check_check`) (`918a7d5`).
- [x] T005 Green: `src/main/resources/db/migration/V5__reconcile.sql` exactly as data-model.md "Flyway V5" (four nullable columns with the `give_up_check` CHECK, the two partial indexes, `bulk_job_lock`, `bulk_reconcile_cutoff_check()`, the two deferred constraint triggers). Additive only (constitution Principle VIII); no applied migration edited. Green: `./gradlew test --tests '*MigrationV5IT' --tests '*SchemaEnumsIT' --tests '*MigrationV4IT' --tests '*MigrationV3IT'`. As built: the SQL of data-model.md, Flyway V5, unchanged. V5 made two of 005's `MigrationV4IT` assertions name V4 alone, which now holds only up to V4: the upgrade case migrates to target `4` (was `latest`; its exact list of applied versions kept), and the from-empty case, whose Spring context migrates to the latest version, asserts exactly V1 to V5 applied successfully (`containsExactly`, was V1 to V4; at first loosened to `startsWith` of V1 to V4, then made exact again so that no assertion is weaker); no other assertion changed. Green (same command): 14 tests, 0 failed; `checkstyleMain`, `checkstyleTest`, `pmdMain` and `pmdTest` clean.
- [x] T006 [P] Red: `{test}/reconcile/ReconcileSettingsRulesTest.java` (US6 scenario 6; FR-026) and `{test}/config/ReconcileSettingsValidatorTest.java` (`ApplicationContextRunner`). Rules (plan.md, Settings): every duration positive and every count ≥ 1; `lockAtLeastFor < lockAtMostFor < interval`; `connectTimeout + readTimeout + runMargin < lockAtMostFor`; `giveUpBudget >` 004's event wait; `verificationPeriod ≥ interval + lockAtMostFor` (so R ≥ 1; a period equal to `interval` alone is refused); `giveUpChecksPerRun ≤ giveUpChecksMaxPerRun`; the worst-case run at the maximum (start + slot changes + ⌈(max + 100) ÷ `readsInFlight`⌉ rounds of (`readTimeout` + 1 s): one read per reserved check and per overdue row, which is past its budget and so gets no draft read; a resume or save-resend candidate's two reads, share then draft, come after them in deadline order and are carried forward, plan.md Settings) inside `lockAtMostFor − runMargin`. Each violation names the setting (`bulkresulting.reconcile.<name>`, or `bulkresulting.pipeline.event-wait`); the T001 defaults and the quickstart's short timings pass. Validator: the context refuses to start naming the setting; `GET /config` still returns `maxBatchSize` only (`{test}/integration/ConfigIT.java` gains the assertion that no reconcile setting is published). Seams: `{main}/reconcile/ReconcileSettings.java` (core record of the values, plus the event wait), `{main}/reconcile/ReconcileSettingsRules.java` (`List<String> violations(ReconcileSettings)` returning an empty list), `{main}/config/ReconcileSettingsValidator.java` (calls it; does nothing with the answer). Red: the violation cases fail on "expected a violation naming …". As built: the validator is a bean of a new `{main}/config/ReconcileConfiguration.java`, which T021 completes with the run's beans, so the service itself refuses to start (it runs as an `InitializingBean`); the worst-case run's start and slot changes are plan.md's 10 s and 20 s (One run, Reserved checks) and "inside" admits a window exactly as long. The quickstart's first short timings (interval 30 s, lease 20 s) could not pass: at the most give-up checks per run (50) the worst case is ⌈150 ÷ 10⌉ = 15 rounds of 6 s plus 30 s = 120 s against a 15 s window; it was decided (dev team decision, 23 Dec 2026) to keep the rule as plan.md states it and change the quickstart's exports instead (open point 5). Red (`./gradlew test --tests '*ReconcileSettingsRulesTest' --tests '*ReconcileSettingsValidatorTest' --tests '*ConfigIT' -Dtest.noFailFast=true`): 41 tests, 30 failed, every one an `AssertionError`: 27 rules cases "expected a violation naming …" (`Expecting actual: []`) and the 3 validator refusals "expected the context to refuse to start"; the starting values, the four boundary passes and `ConfigIT` (5, with its new no-reconcile-setting assertion, a pin) passed (`d787790`).
- [x] T007 Green: the rules in `ReconcileSettingsRules` (core, inside the coverage gate) and the refusal in `ReconcileSettingsValidator` (maps `ReconcileProperties` and `PipelineProperties.eventWait()` to `ReconcileSettings`; throws at start-up with the first violation). Green: the T006 tests and `./gradlew test --tests '*ConfigIT' --tests '*ServiceStartupIT'`. As built: the duration and count rules first, the comparisons only once they hold (so no division by a zero `reads-in-flight`); the validator throws `IllegalStateException` with the first violation from `afterPropertiesSet`. Green (`./gradlew test --tests '*ReconcileSettingsRulesTest' --tests '*ReconcileSettingsValidatorTest' --tests '*ConfigIT' --tests '*ServiceStartupIT' -Dtest.noFailFast=true`): 49 tests, 0 failed; Checkstyle and PMD (main and test) clean after renaming one test method PMD's `LinguisticNaming` flagged.
- [x] T008 [P] Red: `{test}/config/ReconcileDefaultsAutoConfigurationTest.java`: with no bean of its own the context holds `NoOpReconcileObserver`; a supplied `ReconcileObserver` replaces it (`@ConditionalOnMissingBean`, decided after every service bean, as 004's and 005's defaults are). Seams: port `{main}/reconcile/ReconcileObserver.java` with every method a default no-op: `hearingGivenUp(GiveUpEvent)`, `giveUpCorrected(CorrectionEvent)`, `giveUpExpired(ExpiryEvent)`, `runFinished(RunOutcome, RunCounts)`; records `GiveUpEvent` (bulk reference as 004's `BulkRef`, hearing id, last step, attempt, resulting status, failure code, park, verified, last command reference only when the step shows it sent), `CorrectionEvent`, `ExpiryEvent`, `RunCounts` (plan.md, Logging: settled by status, resumed, saves resent, given up verified and unverified, checks made, verified, corrected, expired, carried forward, slots freed, reads failed, reads refused), enum `RunOutcome` (`COMPLETED`, `CUT_OFF`, `FAILED`); `{main}/reconcile/NoOpReconcileObserver.java`; `{main}/config/ReconcileDefaultsAutoConfiguration.java` not yet listed in `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`. Red: "no bean of type ReconcileObserver". As built: the records carry what plan.md, Logging and the task name (`CorrectionEvent`: batch, hearing, previous and new status, last step, attempt, last command reference; `ExpiryEvent`: batch, hearing, last step, attempt, last command reference, failure code, park); a third case reads `AutoConfiguration.imports` (`ImportCandidates`) for 006's entry after 005's. Red (`./gradlew test --tests '*ReconcileDefaultsAutoConfigurationTest' -Dtest.noFailFast=true`): 3 tests, 2 failed, both `AssertionError`: "[no bean of type ReconcileObserver]" (the context started with none) and "[006's defaults registered]" (the imports list 004's, 005's and 003's only); the supplied observer case passed (`7f0d826`; PMD's `UseProperClassLoader` flagged the test's class loader, fixed in T009's commit with the thread's context class loader, no assertion changed).
- [x] T009 Green: `ReconcileDefaultsAutoConfiguration` binds `NoOpReconcileObserver` under `@ConditionalOnMissingBean` and is listed in the imports file after 005's. No 007 type imported anywhere in 006 (checked by `grep -r "observability\|telemetry" {main}/reconcile` returning nothing). Green: T008's test. As built: listed directly after 005's `OutcomeEventsDefaultsAutoConfiguration` (003's entry follows it); the port's Javadoc says "observation hook" so the grep returns nothing (exit 1). Green (`./gradlew test --tests '*ReconcileDefaultsAutoConfigurationTest' --tests '*ServiceStartupIT' -Dtest.noFailFast=true`): 11 tests, 0 failed; Checkstyle and PMD (main and test) clean. Range T002 to T009 closed with a full `./gradlew build -Dtest.noFailFast=true` on `2bbbaf0`: exit 0, 2693 tests, 0 failed, 0 skipped; Checkstyle, PMD and the coverage gate passed; `./gradlew jacocoTestReport jacocoTestCoverageVerification` on the same commit: report line 99.13%, branch 95.8%.
- [x] T010 Red: `{test}/integration/JdbcRunLockIT.java` (Testcontainers; FR-005, FR-010; US6 scenarios 1, 2): one statement acquires `bulk-reconcile` and returns its lease (`locked_at`, `lock_until = locked_at + lockAtMostFor`, `locked_by = <host>/<runId>`); three runners racing (latch) → exactly one lease; a second acquire before `lock_until` → none; after it lapses (test clock: `lock_until` moved into the past by SQL) → acquired; release sets `lock_until = GREATEST(locked_at + lockAtLeastFor, clock_timestamp())` only where all four columns match; a stale runner's release after a successor acquired changes nothing; the instance clock is never read (a `java.time.Clock` ten minutes ahead given to the runner changes no answer). Seams: port `{main}/reconcile/RunLock.java` (`Optional<RunLease> acquire()`, `void release(RunLease)`), record `{main}/reconcile/RunLease.java` (`lockedAt`, `lockUntil`, `lockedBy`, `cutoff()` = `lockUntil − runMargin`, `acquiredNanos` from the monotonic clock), `{main}/scheduling/JdbcRunLock.java` returning `Optional.empty()` and releasing nothing. Red: "expected exactly one lease, got 0". As built: `RunLease` also gives `cutoffNanos()` (the cutoff on the monotonic clock, from `acquiredNanos` and the database times), which the runner's read admission uses; `JdbcRunLock` takes no `java.time.Clock` at all, so the clock case seeds a lease live for one more minute on the database clock (lapsed on a clock ten minutes ahead) and shows it is not taken, then that the lease taken after it lapses has a `locked_at` from the database clock, not ten minutes ahead; a second release case (least hold 1 ms, released after 200 ms) pins the `clock_timestamp()` side of `GREATEST`. Red (`./gradlew test --tests '*JdbcRunLockIT' -Dtest.noFailFast=true`): 7 tests, 7 failed, every one an `AssertionError` ("[expected exactly one lease, got 0]", "expected a lease, got 0") (`708095d`).
- [x] T011 Green: `JdbcRunLock` per plan.md, Run, lock and fence (upsert `ON CONFLICT (name) DO UPDATE … WHERE bulk_job_lock.lock_until <= clock_timestamp() RETURNING`; release by lease identity). Green: `./gradlew test --tests '*JdbcRunLockIT'`. As built: the acquire is an `INSERT … SELECT` from one `clock_timestamp()` with `ON CONFLICT (name) DO UPDATE SET (locked_at, lock_until, locked_by) = (SELECT …)` over a second `clock_timestamp()` read inside the update (so a successor that waited on the row's lock takes its times after the wait) `WHERE bulk_job_lock.lock_until <= clock_timestamp() RETURNING …`; `locked_by` is `<host>/<random UUID>`, the host cut to 200 characters. Green (`./gradlew test --tests '*JdbcRunLockIT' -Dtest.noFailFast=true`): 7 tests, 0 failed; Checkstyle and PMD (main and test) clean. Added after review, 23 Dec 2026: `a_long_host_should_be_cut_to_two_hundred_characters` pins the cut (a 250-character host gives `locked_by` of its first 200 characters, `/` and the run id); green on first run, and failed with the cut removed (reverted). The lease row's name is now `RunLease.NAME`, shared by `JdbcRunLock.NAME` and `RunFence` (no behaviour change). Green commit: `77bf89f`.
- [x] T012 Red: `{test}/integration/RunFenceIT.java` (Testcontainers; FR-006, FR-009): a fenced change under a matching lease commits; with the lease taken over (`locked_by` changed by SQL) the change is cut off before any write; a change whose commit starts after the cutoff (the fence's test-only pause point after the last statement, past a 1 s cutoff) is refused with `BR001` and nothing lands; `lock_timeout`, `statement_timeout` and `idle_in_transaction_session_timeout` are the time left (read back with `current_setting` inside the change); a successor's acquire attempted while a change holds the lease row `FOR SHARE` waits and acquires only after that change ends, and the successor's `locked_at` is after the change's commit; a deadlock (40P01) or serialisation failure (40001) forced by two test connections is retried in a new fenced transaction up to 3 times while time is left, then stops; any other SQL failure is `FAILED`; a write by another writer in the same window (no setting) is never refused. Seams: `{main}/batch/RunFence.java` (`<T> Fenced<T> run(RunLease, Function<JdbcClient, T>)`; sealed `Fenced` = `Done(T)`, `CutOff`, `Failed`) returning `Done` after running the work in a plain transaction; enum `RunFence.PausePoint` and a protected no-op `pauseAt` (test-only, as 004's `JdbcHearingRows.pauseAt`). Red: the take-over and `BR001` cases fail on "expected CutOff". As built: `Fenced` is its own sealed type in `batch` (`Done(value)`, `CutOff(reason)` with `Fenced.Reason` `NO_TIME_LEFT`, `LEASE_LOST`, `COMMIT_REFUSED`, `TIMED_OUT`, and `Failed(sqlState)`), so each case names the refusal it expects; the fence takes the monotonic clock (`LongSupplier`), and the no-time-left case skews it past the cutoff inside a deadlocked first attempt; the deadlock is real (a test connection and the change lock the two rows in opposite orders, the change's own `deadlock_timeout` 200 ms), the serialisation failure is raised with SQLSTATE `40001` on every attempt; the successor case puts the cutoff after the lease's end (a negative margin, standing for a commit that stalls past `lock_until`), so the lease lapses while the change is still open. Each call goes through a helper that turns a throw into an assertion failure. Red (`./gradlew test --tests '*RunFenceIT' -Dtest.noFailFast=true`): 11 tests, 10 failed, every one an assertion failure: "[expected CutOff]" (take-over, no lease row, `BR001`, the other writer's window), "[the fence answers, it does not throw]" (the deadlock, the serialisation failure, the deadlock with no time left, the check violation), "[timeouts and cutoff set]" and "[the successor waits while the change holds the lease row]"; the matching-lease case passed (`d20ae9d`; three test constants renamed in T013's commit for PMD's `AvoidFieldNameMatchingMethodName` and one literal named, no assertion changed).
- [x] T013 Green: `RunFence` per plan.md, Change fence steps 1 to 4 (`set_config('bulkresulting.run_cutoff', …, true)` and the three timeouts, `SELECT … FROM bulk_job_lock … FOR SHARE` on all four lease columns with `clock_timestamp() < cutoff`, the work, commit; `BR001`, a timeout at the cutoff and no lease row map to `CutOff`; 40P01 / 40001 retried up to 3 times while time is left: 006's own bound, not 005's `TransientLockRetry`). Green: `./gradlew test --tests '*RunFenceIT' --tests '*MigrationV5IT'`. As built: the time left and the four settings come from one statement over `CAST(:cutoff AS timestamptz) − clock_timestamp()` in whole milliseconds (none left: nothing set, cut off before the lease row is read); the lease row is read `FOR SHARE` on its four columns and `clock_timestamp() < cutoff`; a failure's SQLSTATE is the first `SQLException`'s in the cause chain of Spring's `DataAccessException` or `TransactionException` (a commit refused at `BR001` arrives as the latter); `BR001` → `COMMIT_REFUSED`, `55P03` / `57014` / `25P03` → `TIMED_OUT`; a retry starts only while the monotonic clock is before `RunLease.cutoffNanos()`; INFO lines for a retry and a cut-off, WARN for a failure, each with the SQLSTATE or reason only. Green (`./gradlew test --tests '*RunFenceIT' --tests '*MigrationV5IT' -Dtest.noFailFast=true`): 14 tests, 0 failed; Checkstyle and PMD (main and test) clean. Added after review, 23 Dec 2026: four `RunFenceIT` cases added (`./gradlew test --tests '*RunFenceIT' -Dtest.noFailFast=true`, 15 tests). Three are pins that passed on first run: a lock wait reaching the cutoff (the change turns `statement_timeout` off, so only the fence's `lock_timeout` can end it: `55P03`) and a statement running past it (`pg_sleep`, `57014`), each `CutOff(TIMED_OUT)` with nothing landed; and no time left on the database clock while the monotonic clock shows some, `CutOff(NO_TIME_LEFT)` with the change never run. Emptying the timeout set and making `bound` answer true made all three fail (reverted). The fourth was red: a database failure with no `SQLException` in its causes threw a `NullPointerException` from `Set.contains(null)` instead of answering `Failed(null)` ("[the fence answers, it does not throw]", `fcc27d0`); the fence now checks a null SQLSTATE before either set. Green: 15 tests, 0 failed; Checkstyle and PMD clean. Green commit: `f78177c`.
- [x] T013a Red: `{test}/cp/HearingReadClientTest.java` (004's client; FR-012; dev team decision, 23 Dec 2026, F1): a share answer `{}` or `{"resultLines": null}` → `QueryResult.Unreadable`; `{"resultLines": []}` stays `Ok(List.of())`. This changes 004's existing case `share_result_with_no_lines_should_be_an_empty_list` as decided: its `{}` half moves to the unreadable case and its `[]` half is kept; no other assertion changes. Red: the two new unreadable cases fail (the parser returns an empty list). As built: 004's `share_result_with_no_lines_should_be_an_empty_list` keeps its `{"resultLines": []}` half only; its `{}` half moves to the new parameterised case `share_result_with_missing_or_null_lines_should_be_unreadable` (`{}` and `{"resultLines": null}`); no other assertion changed. Red (`./gradlew test --tests '*HearingReadClientTest' -Dtest.noFailFast=true`): 48 tests, 2 failed, both the new unreadable cases, each an `AssertionFailedError` "expected: Unreadable[] but was: Ok[value=[]]" (`5d98f5b`).
- [x] T013b Green: `{main}/cp/HearingReadClient.java` `shareLines` refuses a missing or null `resultLines` (an empty array stays allowed); 004's read step then ends such a row TECHNICAL_FAILURE (UNREADABLE_RESPONSE), as any unreadable 2xx, with no back-off, instead of judging the day not shared (corrected in place, T083). Docs: one line in `specs/004-hearing-pipeline/contracts/consumed-apis.md` (get-share-result-v2: "none" no longer means not shared). Green: `./gradlew test --tests '*HearingReadClientTest' --tests '*ReadStepIT'`. Merge gate (before dispatch `on` anywhere): confirm on STE-42 that an unshared day answers `"resultLines": []`. As built: `shareLines` refuses a body with no non-null `resultLines` (`UnreadableAnswerException`, so `PipelineQueryHttp` answers `QueryResult.Unreadable`); an empty array is still no lines. One line changed in `specs/004-hearing-pipeline/contracts/consumed-apis.md` (get-share-result-v2: an empty list means not shared; a missing or null `resultLines` is an unreadable answer). On such an answer 004's read step settles the row as it settles any unreadable 2xx, TECHNICAL_FAILURE (UNREADABLE_RESPONSE) by FR-034's query column (`ReadStep.use`), as the task now states (it first said "backs off"). That is 004's own rule, not a choice made here: 004's spec edge case "A 2xx answer that cannot be read or lacks what the step needs: TECHNICAL_FAILURE (UNREADABLE_RESPONSE), no retry" and FR-034's query column govern, and no `pipeline` class changed. Added after review, 23 Dec 2026: pins both slices' handling (`./gradlew test --tests '*ReadStepIT' --tests '*SharedReadIT' -Dtest.noFailFast=true`): `ReadStepIT` `a_share_answer_with_no_result_lines_should_be_technical_failure_unreadable` (`{}` and `{"resultLines": null}`: TECHNICAL_FAILURE, UNREADABLE_RESPONSE, `step=read;dependency=hearing;failure=unreadable`, slot freed, one share read, no command) and `SharedReadIT` `a_share_answer_with_no_result_lines_should_park_the_row_all_targets_shared_as_unreadable` (005's applier parks the row ALL_TARGETS_SHARED_PENDING with `;dependency=hearing;kind=unreadable`, as any unreadable 2xx). Pins: green on first run; with `shareLines` mutated back to reading a missing `resultLines` as no lines, all four cases failed (reverted). Green (`./gradlew test --tests '*HearingReadClientTest' --tests '*ReadStepIT' -Dtest.noFailFast=true`): 74 tests, 0 failed. Merge gate (before dispatch `on` anywhere): confirm on STE-42 that an unshared day answers `"resultLines": []`; open. Green commit: `d3e5145`.
- [x] T014 [P] Red: `{test}/cp/ReconcileHearingReaderTest.java` (WireMock `dynamicPort()`; US2 scenario 6; FR-011, FR-012; contracts/consumed-apis.md). Both reads as the batch's `created_by`: exact paths with the batch's `hearing_date`, exact `Accept` media types, `CJSCPPUID` = the stored submitter, no `CPPCLIENTCORRELATIONID`, one attempt, reconcile's own connect and read timeouts (a stub delayed past the 10 s read timeout, shortened in the test, is a failed read). The reader returns raw answers; it judges nothing (the core `ReconcileDecider` applies `SharedDayRule` and `ResultLineIds`, T029). Share read → `ShareLines` holding the lines as 004's `HearingReadClient.shareLines` reads them (`resultLineId`, `offenceId`, `sharedDate`, `delegatedPowers.userId`), an empty `resultLines` → no lines; blank, non-JSON, missing or non-array `resultLines`, a bad UUID or date, or a line with a missing or non-UUID `offenceId` (required on every share line) → failed read (the missing-`resultLines` case depends on open point F1). Draft read → `DraftAnswer` holding the `HearingDraft` from `DraftAnswerParser`: `Versioned(v)`; the UI's compressed draft → `NotBulks` (never failed); `targets` answer → `None(0)`; an empty draft → `None(v)`; unreadable → failed. 401/403 → `Refused`; timeout, connect failure, 408, 429, 5xx, any other status → `Failed`. Exactly one 006 WARN `hearing read failed` line per failed or refused read (bulkId, or `batchRef` where 003 FR-033a withholds it; hearing id; operation; HTTP status or failure kind; elapsed), never a body or user id; 004's `PipelineQueryHttp` WARN line is also written and is not asserted against. Seams: port `{main}/reconcile/HearingRecordReader.java` (`ReadOutcome readShare(UnconfirmedRow)`, `ReadOutcome readDraft(UnconfirmedRow)`), sealed `{main}/reconcile/ReadOutcome.java` (`ShareLines(List<ShareLine>)`, `DraftAnswer(HearingDraft)`, `Failed(kind)`, `Refused(status)`), candidate record `{main}/reconcile/UnconfirmedRow.java` with its fields fixed here (so T016 does not block this task): bulk id, hearing id, `row_version`, status, step, attempt, `version_read`, target offence ids from `read_targets`, `confirmed_defendant_ids`, whether `share_correlation_ids` is non-empty, `command_correlation_id`, park (`failure_code` CONFLICT_PENDING or ALL_TARGETS_SHARED_PENDING, else none), `failure_detail`, `resumed_at`, F, L, the batch's `created_by`, `hearing_date`, `batch_ref`, template line count, whether `bulk_draft_owner` names this batch at `version_read + 1`, and the flags `settleDelayPassed`, `budgetEnded`, `deadlinePassed`; `{main}/cp/ReconcileHearingReader.java` returning `Failed`, with a test-only hook point (an enum `ReconcileHearingReader.PausePoint` and a protected no-op `pauseAt`, as 004's `JdbcHearingRows.pauseAt`) after a read returns and before its outcome is handed back, which T031, T047 and T048 use to change a row or pass the cutoff between read and write. Red: the share, draft and refused cases fail on the expected outcome. As built: `Park` is a core enum (`NONE`, `CONFLICT_PENDING`, `ALL_TARGETS_SHARED_PENDING`); `UnconfirmedRow` carries the bulk id and the nullable `batch_ref` and gives `bulkRef()` (004's `BulkRef`, the `batchRef` as log reference where set, as 004's `COALESCE(batch_ref, bulk_id)`), `targetOffenceIds` as a set and `confirmedDefendantIds` as a list; `ReadOutcome.Failed` carries 004's bounded detail (`status=<n>`, `failure=timeout`, `failure=connection-refused`, `failure=reset`, `failure=unreadable`); the reader is built from `CP_BASE_URL`, reconcile's two timeouts and 004's `CallObserver`; 006's line is `hearing read failed` at WARN with MDC `bulkId` or `batchRef`, `hearingId`, `operation`, `failure` and `elapsedMs`. Red (`./gradlew test --tests '*ReconcileHearingReaderTest' -Dtest.noFailFast=true`): 41 tests, 40 failed, every one an assertion failure (`AssertionFailedError` on the expected outcome, WireMock's `VerificationException`, an `AssertionError` from AssertJ, on the share, draft, refused, failed, log-line and pause-point cases); the "a read that answers writes no 006 line" case passed (`04e775a`; the test's `reader(…)` helper renamed `readerAt(…)` in T015's commit for PMD, no assertion changed).
- [x] T015 Green: `ReconcileHearingReader` over its own `HearingReadClient` instance, built through its public constructor with reconcile's connect and read timeouts and 004's `CallObserver` (not exposed as a `HearingQueries` bean, so 004's injection by type is unchanged; `PipelineQueryHttp` is package-private and is reached only through `HearingReadClient`); maps `QueryResult` (`Ok`, `Refused`, `Unavailable`, `Rejected`, `Unreadable`) to `ReadOutcome`, returning the raw share lines and the `HearingDraft` classification; judges nothing (T029's decider does); writes 006's one failure line; 004's `PipelineQueryHttp` WARN line is kept (another slice's behaviour). No parser of its own (004's shared parser). No 004 class changed. Green: `./gradlew test --tests '*ReconcileHearingReaderTest' --tests '*HearingReadClientTest'`. As built: one `read` maps every `QueryResult` variant by an exhaustive switch (`Ok` → `ShareLines` or `DraftAnswer`, `Refused` → `Refused`, `Unavailable` → `Failed(detail)`, `Rejected` → `Failed("status=<n>")`, `Unreadable` → `Failed("failure=unreadable")`); 006's WARN line is written for `Refused` and `Failed` only, its fields put in the MDC for that line and restored after; `pauseAt(AFTER_READ)` is reached after the line and before the outcome is returned. No 004 class changed in this task. Green (`./gradlew test --tests '*ReconcileHearingReaderTest' --tests '*HearingReadClientTest' -Dtest.noFailFast=true`): 89 tests, 0 failed; Checkstyle and PMD (main and test) clean. Added after review, 23 Dec 2026: `{test}/reconcile/CandidateBulkRefTest.java` pins `UnconfirmedRow.bulkRef()` and `GiveUpCheckRow.bulkRef()` (4 tests: the bulkId as the log reference with no `batch_ref`, the `batch_ref` where set); the reader still builds its MDC fields from `batchRef()` itself, so its tests are unchanged. Green on first run; both batch-ref cases failed with `bulkRef()` mutated to the bulkId always (reverted). Green commit: `5aa66ab`.
- [x] T016 Red: `{test}/integration/JdbcReconcileStoreIT.java` (Testcontainers; candidate queries only; FR-007, FR-010; data-model.md Timing). `unconfirmed(runStart)`: every UNCONFIRMED row, ordered by `D = GREATEST(F + giveUpBudget, L + eventWait)` computed in SQL (F, L = `COALESCE(first_/last_unconfirmed_at, updated_at)`), then `bulk_id`, `hearing_id`; a row UNCONFIRMED again after a late answer ordered by its own `D`; each snapshot fills every `UnconfirmedRow` field T014 fixed, the template line count from `jsonb_array_length(b.template)` (V1's `bulk_resulting.template`, data-model.md Columns used) and the flags `settleDelayPassed`, `budgetEnded`, `deadlinePassed` computed against `clock_timestamp()` in the query. `giveUpChecks(runStart, limit)`: `give_up_check = 'UNVERIFIED'` and `give_up_checked_at < runStart`, least recently checked first. `unverifiedCount()`. `takenSlots()`. Seams: port `{main}/reconcile/ReconcileStore.java` with these four reads (writes added per story, each a stub returning false), records `{main}/reconcile/GiveUpCheckRow.java`, `{main}/reconcile/TakenSlot.java` (`UnconfirmedRow` is T014's); `{main}/batch/JdbcReconcileStore.java` returning empty lists and 0. Red: "expected 3 rows in deadline order, got 0". As built: `GiveUpCheckRow` carries the row's version, step, attempt, target offences, current command id, `failure_detail` (the park it had), `given_up_at`, `give_up_checked_at`, the batch's submitter, hearing date and template line count, and `periodEnded` (`clock_timestamp() >= given_up_at + verificationPeriod`); `TakenSlot` is the slot number, holder hearing and batch, `taken_at`, and `recorded` (a PENDING or IN_PROGRESS row has it as `inflight_slot`); `JdbcReconcileStore` takes the give-up budget, 004's event wait and the verification period. The check reads also require `status = 'NOT_SHARED'` (a row a late success made SUCCESS is never checked again, so it cannot hold a reserved check every run; pinned by a SUCCESS row left UNVERIFIED). Red (`./gradlew test --tests '*JdbcReconcileStoreIT' -Dtest.noFailFast=true`): 6 tests, 6 failed, every one an assertion failure: "[expected 8 rows in deadline order]" (empty), "[expected 1 row] Expected size: 1 but was: 0", "[expected 2 rows]", "[expected 2 checks, least recent first]", "[unverified give-ups] expected: 2" (was 0) and "[expected the 2 taken slots]" (`78dd1c3`; one test constant renamed in T017's commit for PMD, no assertion changed).
- [x] T017 Green: the four reads in `JdbcReconcileStore` (read-only, outside the fence; every decision is re-checked by the CAS of the write that acts on it). Green: `./gradlew test --tests '*JdbcReconcileStoreIT'`. As built: one query per read; `unconfirmed` computes F, L and `D` in a lateral sub-select over one `clock_timestamp()` and orders by `D`, `bulk_id`, `hearing_id` (`runStart` is not needed by it: the flags are the query's own clock), reads the target offences through 004's `ReadTargetsJson` (none when `read_targets` is null), the ownership flag by `EXISTS` on `bulk_draft_owner` (hearing, the batch's `hearing_date`, this `bulk_id`, `version_read + 1`) and the template line count by `jsonb_array_length`; `giveUpChecks` orders by `give_up_checked_at`, `bulk_id`, `hearing_id` with `LIMIT`. Green (`./gradlew test --tests '*JdbcReconcileStoreIT' -Dtest.noFailFast=true`): 6 tests, 0 failed; Checkstyle and PMD (main and test) clean. Added after review, 23 Dec 2026: `unconfirmed_should_read_null_columns_as_none` pins a null `step` (none) and a null `read_targets` (no targets) (7 tests); `confirmed_defendant_ids` is `NOT NULL DEFAULT '{}'` in V3, so its null branch cannot be reached and is left as a guard. Green on first run; failed with the null-step guard removed (reverted). Green commit: `d3b8b7d`.
- [x] T018 Red: `{test}/reconcile/ReconcileRunnerTest.java` (plain Mockito, no Spring; FR-007, FR-011, FR-027): one `run(RunLease)` makes the passes in order: free orphaned slots → reserved give-up checks → UNCONFIRMED rows in the store's order → further checks with time left; a read starts only if connect + read timeout fit before the cutoff on the monotonic clock (`RunLease.acquiredNanos`); at most `readsInFlight` reads at once (a counting fake reader); each row read at most once per run; work not reached is left unchanged and counted as carried forward; a fenced change answering `CutOff` stops the run as `CUT_OFF`, `Failed` as `FAILED`, otherwise `COMPLETED`; `ReconcileObserver.runFinished` called exactly once, also on `FAILED`, with the run id equal to the `<runId>` of the lease's `locked_by` (`<host>/<runId>`, T010), the outcome, start = the lease's `lockedAt` (the database clock) and end = start plus the run's monotonic elapsed time (the injected `LongSupplier`, moved during the run; asserted as values, not only as non-null; no instance clock is read, FR-010; dev team decision, 24 Dec 2026, T068) and the counts. Seams: `{main}/reconcile/ReconcileRunner.java` (constructor: store, reader, decider, observer, settings, a monotonic `LongSupplier`), returning `COMPLETED` and doing nothing; `{main}/reconcile/ReconcileDecider.java` returning sealed `{main}/reconcile/RowDecision.java` `Unchanged` for every row (the other variants, `Settle`, `Conflict`, `NotEligible`, `Resume`, `SaveResend`, `GiveUp`, `CheckOutcome`, declared now and decided per story). Red: pass order and `runFinished` assertions fail. As built: `RowDecision` declares its eight variants with the fields their stories name (`Settle(status, sharedBy, sharedAt)`, `NotEligible(failureCode)`, `Resume(step)`, `GiveUp(status, failureCode, check)`, `CheckOutcome(check, sharedBy, sharedAt)`; `Unchanged`, `Conflict`, `SaveResend` empty); `ReconcileDecider.decide(UnconfirmedRow, ReadOutcome)` is a plain class; a fenced change reports a cut-off or failure by throwing the core's `RunCutOffException` or `RunFailedException` (a write's `boolean` stays applied or lost, as the later stories' stubs state); so that pass 1 can show it, `ReconcileStore.freeOrphan(RunLease, TakenSlot)` is added here as a seam (`JdbcReconcileStore` answers `false`, freeing nothing until T046; T045 then adds no seam). Red (`./gradlew test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`): 11 tests, 11 failed, every one an assertion failure: Mockito's "Wanted but not invoked" (pass order, `runFinished`), "expected: FAILED / CUT_OFF but was: COMPLETED", "[each row read once]", "[every row read once]" and "[rows read before the time ran out]" (`750d35f`; one answer switch moved into a helper method in T019's commit for Checkstyle indentation, no assertion changed).
- [x] T019 Green: `ReconcileRunner` orchestration (a bounded executor of `readsInFlight` threads for reads, decisions and writes on the run's thread; no remote call open during a fenced change). Green: `./gradlew test --tests '*ReconcileRunnerTest'`. As built: reads run on a fixed executor of `readsInFlight` threads, made per run and shut down in `finally`. The run's thread keeps a window of at most that many reads in the store's order, and decides each row in order as its read returns, so no read is ever open during a change of the run's own. A read starts only while `cutoffNanos - now >= connectTimeout + readTimeout`. A read that returns at or after the cutoff is carried forward, not decided. Passes 2 and 4 read the checks and count them as carried forward, pass 4 only those not met in pass 2, until T036. A decision other than `Unchanged` is carried forward until its story's write lands. Green (`./gradlew test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`): 11 tests, 0 failed; Checkstyle and PMD (main and test) clean. Added after review, 23 Dec 2026: pass 2's first half, expiring the unverified give-ups past their verification period, is not built here (the clause moved to T035 and T036, T083); it lands with US3 (T035 and T036 in the runner, T038 in the store), and until then no `periodEnded` flag is read and nothing is expired (the runner's Javadoc says so). A run stopped by anything, a read that throws included, now carries its work not reached forward (passes 1 and 3 count it in a `finally`, not only on a cut-off or a failed change). Red (`./gradlew test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`): 15 tests, 4 failed, each an `AssertionFailedError` on the counts ("[both slots carried forward] expected … carriedForward=2 … but was … carriedForward=0"), for an orphan change throwing an `IllegalStateException`, a read throwing, a read throwing a checked failure (wrapped as "A reconcile read failed") and the run's thread interrupted while waiting (`f2c0215`). Green: 15 tests, 0 failed; Checkstyle and PMD (main and test) clean. Green commit: `fc8568c`.
- [x] T020 Red: `{test}/scheduling/ReconcileSchedulerTest.java` (FR-005; plan.md, Run, lock and fence): `fire()` runs only while 004's `PollGate` is open and the context is not closing; it never consults `DispatchGate` (a gate mock verified untouched; a run proceeds with dispatch `off`); a firing that cannot acquire is skipped with a DEBUG line; the lease is released in `finally`, also when the runner throws; the `@Scheduled` metadata is `fixedRateString` and `initialDelayString` = `${bulkresulting.reconcile.interval}`. Seams: `{main}/scheduling/ReconcileScheduler.java` with an empty `fire()`. Red: "runner not called". As built: `ReconcileScheduler(RunLock, ReconcileRunner, PollGate)` takes no dispatch gate. The test checks this two ways: a `DispatchGate` mock is verified untouched, and the class is checked by reflection for having no field of that type. It notes the context closing on Spring's `ContextClosedEvent`. Red (`./gradlew test --tests '*ReconcileSchedulerTest' -Dtest.noFailFast=true`): 7 tests, 6 failed, every one an assertion failure. Mockito reported "Wanted but not invoked" for `lock.acquire()`, `runner.run(...)` and `pollGate.open()`. AssertJ reported "[runner not called; one DEBUG line] Expected size: 1 but was: 0", "Expecting code to raise a throwable" and "[fire is scheduled] Expecting actual not to be null". The closing-context case passes on the empty seam, as it must. (`0126774`)
- [x] T021 Green: `ReconcileScheduler` and `{main}/config/ReconcileConfiguration.java` (beans: `ReconcileHearingReader`, `JdbcRunLock`, `RunFence`, `JdbcReconcileStore` as `ReconcileStore`, `ReconcileDecider`, `ReconcileRunner`, `ReconcileScheduler`, `ReconcileSettingsValidator`), on the scheduling set-up `PipelineConfiguration` already enables. Green: `./gradlew test --tests '*ReconcileSchedulerTest' --tests '*ServiceStartupIT' --tests '*PipelineConfigurationTest'`. As built: `fire()` takes the lease only when the context is not closing and `PollGate.open()`. It runs and releases in `finally`; a lease not taken gives the DEBUG line "Reconcile run skipped: the lease is held". The settings check stays in `ReconcileConfiguration`, in its nested `Settings` configuration (imported, registered once), so that `ReconcileSettingsValidatorTest` can still start it alone. That test's runner names `ReconcileConfiguration.Settings` in place of `ReconcileConfiguration`, and no assertion changed. `ReconcileSettingsValidator.settings()` is package-visible, so the runner gets the same mapped settings. The lease's host is `HOSTNAME`, or `bulkresulting` when it is unset. Test-only guard: `{test}/support/ReconcileTestSchedule`, an `EnvironmentPostProcessor` registered in `src/test/resources/META-INF/spring.factories`, sets `bulkresulting.reconcile.interval=1h` below test, system and environment properties and above `application.yaml`. No cached test context therefore fires a run, and no existing suite schedules reconcile. Green (`./gradlew test --tests '*ReconcileSchedulerTest' --tests '*ServiceStartupIT' --tests '*PipelineConfigurationTest' --tests '*ReconcileSettingsValidatorTest' -Dtest.noFailFast=true`): 39 tests, 0 failed (7 + 8 + 3 + 21). Checkstyle and PMD (main and test) clean. Added after review, 23 Dec 2026: `ServiceStartupIT` pins the wiring (two cases, 10 tests in the class): one bean each of `HearingRecordReader` (a `ReconcileHearingReader`), `RunLock` (a `JdbcRunLock`), `RunFence`, `ReconcileStore` (a `JdbcReconcileStore`), `ReconcileDecider`, `ReconcileRunner`, `ReconcileScheduler` and `ReconcileSettingsValidator`; exactly one `HearingQueries` bean, 004's, which is not the reconcile reader; the reader's read timeout reconcile's 10 s, not the pipeline's 15 s; and `ReconcileScheduler.fire` registered once with the scheduler. Pins: green on first run; passing the connect timeout as the reader's read timeout and removing `@Scheduled` from `fire` made both fail (reverted). The host fallback to `bulkresulting` when `HOSTNAME` is unset is not pinned (it reads the process environment). Green commit: `157ec46`.

**Checkpoint**: V5 in; start-up refuses inconsistent settings; one instance at a time acquires the
lease on the database clock and every change is fenced; the reads act as the submitter; a run reads
every UNCONFIRMED row and changes nothing (every decision `Unchanged`). Dispatch stays `off`.

## Phase 3: User Story 1 — a hearing whose outcome never arrives stops holding up the batch (P1) 🎯 MVP

**Goal**: 004's poller applies 006's expired-wait rule: one attendance repeat, else UNCONFIRMED with
the slot freed (FR-001 to FR-004). **Independent test**: `ExpiredWaitIT`.

- [x] T022 [P] [US1] Red: `{test}/reconcile/ReconcileExpiredWaitRuleTest.java` (US1 scenarios 1 to 3; FR-002): `decide(step, current, marker)` over 004's three arguments: ATTENDANCE_SENT with `marker` null or another id → `REPEAT`; ATTENDANCE_SENT with `marker == current` → `UNCONFIRM`; DRAFT_SENT and SHARE_SENT, any marker → `UNCONFIRM`; never `WAIT` for any `Step`. Seams: `{main}/reconcile/ReconcileExpiredWaitRule.java` implementing `pipeline.port.ExpiredWaitRule`, returning `WAIT`. Red: every case fails on "expected REPEAT/UNCONFIRM but was WAIT". As built: the test also asks of every `Step` (READ and DRAFT_SAVED included, which 004 never brings to the rule) that no marker gets `WAIT`. Red (`./gradlew test --tests '*ReconcileExpiredWaitRuleTest' -Dtest.noFailFast=true`): 14 tests, 14 failed, every one an assertion failure: "[expected REPEAT] expected: REPEAT but was: WAIT" (2), "[expected UNCONFIRM] expected: UNCONFIRM but was: WAIT" (7) and "[never WAIT for <step>] Expecting [WAIT, WAIT, WAIT] not to contain [WAIT]" (5) (`a5c4dce`).
- [x] T023 [US1] Green: the rule (pure, writes nothing). Green: T022's test. As built: ATTENDANCE_SENT whose marker is not equal to the current id → `REPEAT`, anything else → `UNCONFIRM`. Green (`./gradlew test --tests '*ReconcileExpiredWaitRuleTest' -Dtest.noFailFast=true`): 14 tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T024 [US1] Red: `{test}/integration/ExpiredWaitIT.java` (Testcontainers + WireMock, 004's `PipelinePoller` and `PipelineWorker` with dispatch `unguarded`, event wait 3 s; hearing accepts every command and no event is published; US1 scenarios 1 to 3; SC-001; FR-003; with T026 and T053, covers 004 plan.md's `ExpiredWaitWiringIT` cases, which have no class of that name). Cases: an expired save and an expired share → UNCONFIRMED, slot free and `inflight_slot` NULL together, claim and `next_attempt_at` cleared, `first_unconfirmed_at = last_unconfirmed_at = t`, `updated_at` changed, `row_version` + 1, no further command; an attendance accepted with no outcome → repeated once with the same correlation id and value, then UNCONFIRMED; a save, share and attendance timed out after sending (WireMock fixed delay past the read timeout) → the same, the attendance with its repeat first; an outcome published before the wait passes moves the row on as normal; a row already UNCONFIRMED keeps its `first_unconfirmed_at` on a second move; the move's slot then row locks taken before `t`: a move whose processing deadline passes while it waits on a test-held row lock, with its claim still live at `t`, is lost (nothing written, slot held, 004 ends its run with only its own claim released); 004's `PipelineObserver.movedToUnconfirmed` called once per committed move and no `ReconcileObserver` call; the move never sets `bulkresulting.run_cutoff` and never touches `bulk_job_lock`. Within 70 s of a save or share and 130 s of an attendance's first send at the starting values, scaled (SC-001). Seams: `JdbcReconcileStore implements pipeline.port.UnconfirmedMove`, `moveToUnconfirmed` returning `false`; the IT builds the worker with `ReconcileExpiredWaitRule` and `JdbcReconcileStore`. Red: "expected UNCONFIRMED but was IN_PROGRESS". As built: one instance per test (004's `JdbcHearingRows`, `PipelineWorker` and `PipelinePoller` with gates open, event wait 3 s, read timeout 1 s, polled by the test every 100 ms), the worker given `ReconcileExpiredWaitRule` and a `JdbcReconcileStore` wrapped to note each call's held version and the row's `updated_at` before it. The timed-out sends answer 202 after 1.5 s. SC-001 scaled by 20: 3.5 s from a save's or share's send and 6.5 s from an attendance's first send to `movedToUnconfirmed`. `bulkresulting.run_cutoff` is shown unset by a test-only trigger noting `current_setting` on every update of `bulk_resulting_hearing` and `bulk_inflight` (dropped after each test); `bulk_job_lock` holds one synthetic row, compared before and after. The lost move: the rule takes the row lock in a session of the test's own, with a 2 s processing deadline and a 2 min claim, held until `clock_timestamp()` passes the deadline (the claim checked still live then); 004's worker does not release its claim on a lost write (`PipelineWorker.lost` only logs and tells the hook), so the claim is asserted left to expire, not released. "No `ReconcileObserver` call" is shown structurally: no constructor parameter or field of the store has that type. Added: four direct cases of the compare-and-set (a stale version, another claim and an unknown row; a processing deadline already passed with the claim live; the slot freed under the row; a row with no slot moved with no slot touched). The store's constructor gains its `TransactionTemplate` here (seam), with `ReconcileConfiguration` and `JdbcReconcileStoreIT` passing one; `JdbcReconcileStoreIT` changes no assertion. Red (`./gradlew test --tests '*ExpiredWaitIT' -Dtest.noFailFast=true`): 14 tests, 8 failed, every one "[expected UNCONFIRMED] expected: "UNCONFIRMED" but was: "IN_PROGRESS"" (the saves, shares and attendances, timed out or not, the second move and the row with no slot); the lost-move, compare-and-set guard and no-observer cases pass on the seam, as a move that never commits must (`f511152`; T025's commit casts the row map's timestamps as `java.sql.Timestamp`, which the red run never reached, no assertion changed).
- [x] T025 [US1] Green: `JdbcReconcileStore.moveToUnconfirmed` per plan.md, Expired waits steps 1 to 4. 004 calls the port outside `JdbcHearingRows.underClaim` (`{main}/pipeline/PipelineWorker.java`, `expiredWait`) with no bounds, so the adapter opens and bounds its own transaction: `lock_timeout` and `statement_timeout` computed by the server from the row's `claim_deadline_at − clock_timestamp()`, as `underClaim` bounds 004's claimed work; no 004 class changes; the CAS on `claim_deadline_at > t` keeps it safe whatever the bounds. In it: read the row's `inflight_slot` unlocked; lock that slot (`token_id` and holder `hearing_id`, `bulk_id`); lock the row `FOR UPDATE`; re-check `inflight_slot` unchanged (changed: lost); then `t = clock_timestamp()`; CAS on `row_version`, `IN_PROGRESS`, one of the three sent steps, `claim_token`, `claim_deadline_at > t`; free the slot on `token_id`, `hearing_id`, `bulk_id` clearing all holder columns; write the row; `false` and roll back on a lost CAS. Green: `./gradlew test --tests '*ExpiredWaitIT' --tests '*FaultIT' --tests '*AttendanceIT'`. As built: one `TransactionTemplate` transaction; its first statement reads the row's `inflight_slot` unlocked where `claim_token` is the worker's and sets `lock_timeout` and `statement_timeout` to `GREATEST(1 ms, claim_deadline_at - clock_timestamp())` (no row: lost). Then the slot locked `FOR UPDATE` on `token_id`, `hearing_id` and `bulk_id` (none matched: lost), the row locked `FOR UPDATE` and its `inflight_slot` re-checked; then one CAS statement whose `t` is a materialised `clock_timestamp()`; then the slot freed on all three keys (other than one slot changed: `IllegalStateException`, rolled back). A row recording no slot locks and frees none. A lost CAS rolls back and answers `false`; a lock or statement timeout (`PessimisticLockingFailureException`, `QueryTimeoutException`) is the processing deadline running out: rolled back, one INFO line naming the hearing only, answered `false` as a lost move, so 004 ends its run through its lost-write path. Green (`./gradlew test --tests '*ExpiredWaitIT' --tests '*FaultIT' --tests '*AttendanceIT' --tests '*JdbcReconcileStoreIT' -Dtest.noFailFast=true`): 151 tests, 0 failed (14 + 102 + 28 + 7); Checkstyle and PMD (main and test) clean. Mutation: the CAS without `claim_deadline_at > t` fails "a processing deadline already passed with the claim live" (reverted).
- [x] T026 [US1] Red: `{test}/integration/ReconcileWiringIT.java` (`@SpringBootTest`, Testcontainers, embedded broker, events enabled, because dispatch `on` also needs 005's outcome source active: `PipelineDefaultsAutoConfiguration` refuses it with an `InactiveOutcomeSource`; covers 004 plan.md's `ExpiredWaitWiringIT` wiring cases): the context holds exactly one `ExpiredWaitRule` (`ReconcileExpiredWaitRule`) and one `UnconfirmedMove` (`JdbcReconcileStore`); neither of 004's defaults is a bean; with 005's outcome source active, dispatch `on` starts; with dispatch `off` the scheduler still acquires the lease and runs (US6 sc 4: no `POST` to any stub). Seams: none (the classes exist; they are not yet beans). Red: "expected ReconcileExpiredWaitRule but was WaitAgainExpiredWaitRule". As built: the suite's context runs dispatch `off` with 005's events enabled on a broker outside it (`support.EmbeddedBroker`, its subscription provisioned), since an embedded broker inside the context cannot be shared with the second context; dispatch `on` is a second context of `Application` started by `SpringApplicationBuilder` on the same database and broker, asserted to start (`assertThatCode`), to hold the same pair, and to open once 005's source is active; it is closed after the case. US6 scenario 4: `ReconcileScheduler.fire()` with the dispatch gate shown closed takes the lease (the `bulk_job_lock` row's `locked_at` within the last minute) and no `POST` reaches WireMock. Red (`./gradlew test --tests '*ReconcileWiringIT' -Dtest.noFailFast=true`): 3 tests, 2 failed, both assertion failures: "[expected ReconcileExpiredWaitRule] Expecting actual: ...WaitAgainExpiredWaitRule@... to be an instance of: ...ReconcileExpiredWaitRule but was instance of: ...WaitAgainExpiredWaitRule" and "[dispatch on starts with 006's pair and 005's source] Expecting code not to raise a throwable but caught ... UnsatisfiedDependencyException" (cause "dispatch=on needs 006's expired-wait pair and 005's outcome source; 004's defaults are in place"); the dispatch-off case passes, as T021 built it (`ad369b4`; T027's commit turns the second context's `finally` into try-with-resources and keeps the broker URL a lambda, for PMD, no assertion changed).
- [x] T027 [US1] Green: `ReconcileConfiguration` binds `ReconcileExpiredWaitRule` and the `JdbcReconcileStore` bean as `UnconfirmedMove` unconditionally (no setting turns them off), so 004's `@ConditionalOnMissingBean` defaults step aside together; no class in `pipeline` changed. Green: `./gradlew test --tests '*ReconcileWiringIT' --tests '*PipelineDefaultsAutoConfigurationTest' --tests '*ServiceStartupIT'` and the Spring ITs that run dispatch `unguarded` and now hold 006's beans: `--tests '*ReadStepIT' --tests '*TemplatePassIT' --tests '*PrivacyIT' --tests '*SaveAndShareIT' --tests '*PipelinePermissionReadsIT' --tests '*OutcomeEventsIT' --tests '*PipelineQuickstartIT' --tests '*SlotsIT' --tests '*OutageIT' --tests '*AttendanceIT' --tests '*BulkJourneyIT'`. `*PipelinePermissionReadsIT` came with PR #45 (merged 24 Dec 2026), which deleted `*PermissionSweepIT`. As built: a `ReconcileExpiredWaitRule` bean, and the store bean's declared type is `JdbcReconcileStore` (was `ReconcileStore`), so the one bean is both `ReconcileStore` and `UnconfirmedMove` as `@ConditionalOnMissingBean` reads bean definitions. Four of 004's cases pin what 004's own rule does ("under 004's rule": `AttendanceIT.an_expired_wait_with_004s_rule_should_wait_again_with_no_call`, `AttendanceIT.a_resumed_row_awaiting_a_defendant_should_not_be_checked_and_should_wait_as_usual`, `SaveAndShareIT`'s save and share "past its deadline should wait again with no call under 004's rule"); with 006's pair the context's poller now repeats or moves those rows, so each now polls through `{test}/support/DefaultRulePoller`, the service's poller wired from the context's beans and settings with 004's default pair; no assertion changed, and the rest of both classes runs on 006's beans. Green (`./gradlew test` with `--tests` for `ReconcileWiringIT`, `PipelineDefaultsAutoConfigurationTest`, `ServiceStartupIT`, `ReadStepIT`, `TemplatePassIT`, `PrivacyIT`, `SaveAndShareIT`, `PermissionSweepIT`, `OutcomeEventsIT`, `PipelineQuickstartIT`, `SlotsIT`, `OutageIT`, `AttendanceIT` and `BulkJourneyIT`, `-Dtest.noFailFast=true`; `*PrivacyIT` also matches `OutcomePrivacyIT` and `SubmitLogPrivacyIT`): 204 tests, 1 failed: `OutcomeEventsIT`'s "an answer for a defendant bulk never read" on its row's `due`, in a run in which the machine slept (Hikari "clock leap detected (housekeeper delta=4m49s)"); rerun alone, `OutcomeEventsIT` 57 tests, 0 failed, and it passed in the same list's run before the four 004 cases were pointed at `DefaultRulePoller`. Before that change the list gave 204 tests, 4 failed, the four cases above. Checkstyle and PMD (main and test) clean. `BulkJourneyIT` still runs dispatch `unguarded` (T054 switches it); dispatch `on` is now startable with 005's source active, as `ReconcileWiringIT` shows.
- [x] T028 [US1] Pin: `{test}/integration/ReconcileSearchIT.java` case "UNCONFIRMED stays hidden and cannot be taken" (US1 scenario 4; FR-004): a row moved by `moveToUnconfirmed` is not listed by `GET /hearings` for any user and a second `POST /batches` for it leaves it NOT_TAKEN. Expected green on first run (002 and 003 already treat UNCONFIRMED as in flight); record the mutation that fails it (UNCONFIRMED dropped from the in-flight statuses of `BatchStateRepository`, reverted). As built: `@SpringBootTest` (random port, submit enabled) over the local stack (`docker/wiremock`), with the submit's court, result-definition and notepad answers stubbed as `BulkJourneyIT` stubs them; the hearing is taken by `POST /batches`, brought to DRAFT_SENT past its wait, claimed through the context's `HearingRows` and moved by the context's `UnconfirmedMove` (006's store). Then `GET /hearings` as the submitter and as another user lists it for neither, and a second `POST /batches` for it and a second hearing answers 202 with it in `notTakenHearingIds`, its row NOT_TAKEN naming the first batch, which keeps it UNCONFIRMED (a batch of that hearing alone would be refused whole, 409 NO_HEARINGS_TAKEN, so no NOT_TAKEN row). Pin (`./gradlew test --tests '*ReconcileSearchIT' -Dtest.noFailFast=true`): 1 test, 0 failed on first run; Checkstyle and PMD (test) clean. Mutations, each reverted: UNCONFIRMED dropped from `LabelStatuses.IN_FLIGHT` (the in-flight statuses `BatchStateRepository` reads) fails "[hidden from the submitter]"; dropped from `JdbcBatchStore`'s `IN_FLIGHT` fails the second submit (503 DEPENDENCY_UNAVAILABLE in place of 202: the take then collides with the row's held slot and in-flight index).

**Checkpoint**: an expired wait no longer holds a slot; 004's dispatch `on` can start in a context
with 005's source. Do **not** switch dispatch on in any environment yet: until Phase 5 lands an
UNCONFIRMED row stays hidden with no way to settle or give up.

## Phase 4: User Story 2 — unconfirmed hearings are settled from hearing's own record (P1)

**Goal**: each run settles UNCONFIRMED rows from `get-share-result-v2`, as the submitter, with 004's
shared-day rule (FR-011 to FR-015). **Independent test**: `ReconcileSettleIT`.

- [x] T029 [P] [US2] Red: `{test}/reconcile/ReconcileDeciderTest.java` group `Settle` (data-model.md, Settling (a)–(c) and "–"; FR-012, FR-013). The decider judges the raw `ShareLines` itself with `SharedDayRule.judge` over the row's target offence ids and `ResultLineIds.isThisBatchs` (template line count from the row): SHARED (this batch's, others'), PARTLY_SHARED, NOT_SHARED, an empty line list (NOT_SHARED), a shared line for an offence outside the targets ignored. Then: SHARED with this batch's line → `Settle(SUCCESS, sharedBy = batch created_by, sharedAt = start of ownSharedOn, Europe/London)` before or after the settle delay; SHARED with none → `Settle(SHARED_ELSEWHERE, sharer, start of sharedOn)`, each null when absent; CONFLICT_PENDING with NOT_SHARED or PARTLY_SHARED → `Conflict` only once `settleDelayPassed`, else `Unchanged`; ALL_TARGETS_SHARED_PENDING with PARTLY_SHARED or NOT_SHARED → `Unchanged` (never CONFLICT, never resumed); PARTLY_SHARED on an unparked row → `Unchanged` before `D`; `Refused` → `NotEligible(NOT_PERMITTED)` except on ALL_TARGETS_SHARED_PENDING, where it is a failed read; `Failed` → `Unchanged` before `D`. Seams: none beyond T018's. Red: every case fails on "expected Settle … but was Unchanged". T077's no-line-count case (`Unchanged`) is also recorded failing under a decider that settles regardless of the count (a mutation, reverted; T091). As built: the group is `ReconcileDeciderTest.Settle` (16 cases) over two target offences and a one-line template, before the give-up deadline; it adds a SUCCESS dated in summer time (the start of 15 July 2026 in Europe/London, 23:00 UTC the day before), SUCCESS from either park, a line id of this batch's form for a template line beyond the count (not this batch's), and a draft answer handed in as the share read (refused with `IllegalArgumentException`). Red (`./gradlew test --tests '*ReconcileDeciderTest' -Dtest.noFailFast=true`): 17 tests, 11 failed, every one an assertion failure: "expected: Settle[status=SUCCESS, …] but was: Unchanged[]" (4), "expected: Settle[status=SHARED_ELSEWHERE, …] but was: Unchanged[]" (4), "expected: NotEligible[failureCode=NOT_PERMITTED] but was: Unchanged[]", "expected: Conflict[] but was: Unchanged[]" and "Expecting code to raise a throwable" (the draft answer); the six `Unchanged` cases pass, as every decision is `Unchanged` today (`63a57e9`).
- [x] T030 [US2] Green: `ReconcileDecider` settle rules (pure; the give-up, resume and check branches still answer `Unchanged`). Green: T029's group. As built: the share read is matched in an exhaustive switch over `ReadOutcome`; a `DraftAnswer` handed in as the share read throws `IllegalArgumentException`; `shared_at` is the start of the day in Europe/London, as 004 and 005 write it. Green (`./gradlew test --tests '*ReconcileDeciderTest' checkstyleMain pmdMain -Dtest.noFailFast=true`): 17 tests, 0 failed; Checkstyle and PMD (main) clean. T091's mutation (the null-count guard dropped and a null count read as 0, reverted): 17 tests, 1 failed, "[A row whose batch template gives no line count …] expected: Unchanged[] but was: Settle[status=SHARED_ELSEWHERE, …]".
- [x] T031 [US2] Red: `{test}/integration/ReconcileSettleIT.java` (Testcontainers + WireMock; the runner called directly with a lease from `JdbcRunLock`; US2 scenarios 1 to 6; FR-014, FR-015; quickstart table rows with `age=5`). Seeded UNCONFIRMED rows with two target offences, some parked CONFLICT_PENDING or ALL_TARGETS_SHARED_PENDING, share-result stubs shared on both, one or neither: statuses, `failure_code`, `shared_by` / `shared_at` as T029, `updated_at = now()` on every status change, `row_version` + 1, no slot held, the batch rolled up COMPLETED, PARTIAL or FAILED by 004's roll-up when its last row settles (US2 sc 5); a row changed by SQL between read and write (T014's `ReconcileHearingReader.pauseAt` hook point) is left as the other writer left it and judged again next run; every hearing call carries the batch's `created_by` (WireMock verify); no `POST` reached any stub; a final row is never changed (FR-015); a run with dispatch `off` settles (plan.md, `ReconcileWiringIT` case). Seams: `ReconcileStore.settle(RunLease, UnconfirmedRow, RowDecision)` stub returning `false`. Red: "expected SUCCESS but was UNCONFIRMED". As built: `ReconcileSettleIT` has no Spring context (one schema migrated by Flyway from V1, as `JdbcReconcileStoreIT`); its runner is the real one over `JdbcRunLock`, `RunFence`, `JdbcReconcileStore`, `ReconcileDecider` and a `ReconcileHearingReader` whose `pauseAt` runs the case's change once between a read and its write; each run asserts it completed and that no `POST` reached any stub. Eleven cases: US2 scenarios 1 to 5 (scenario 1 also before the settle delay; scenario 5 over four batches ending PARTIAL, FAILED, COMPLETED with an earlier SUCCESS row, and one still IN_PROGRESS); scenario 6 twice (503 and an unreadable `resultLines` unchanged and counted, 401 and 403 NOT_ELIGIBLE (NOT_PERMITTED), a CONFLICT_PENDING row included; and two batches with different submitters, each read as its own); a row changed between read and write (left as the other writer left it, carried forward, settled CONFLICT on the next run); the CONFLICT write's settle-delay re-check (a park made again since the read, `row_version` unchanged, wins); the NOT_ELIGIBLE write's park re-check (parked ALL_TARGETS_SHARED_PENDING since the read, `row_version` unchanged, left); and FR-015 (a NOT_SHARED row neither read nor changed; a row made SUCCESS between read and write kept). A CONFLICT keeps 005's `failure_detail`; NOT_ELIGIBLE's detail is not asserted. `ReconcileWiringIT` gains the dispatch `off` case: one `fire()` settles a seeded row SUCCESS and the batch COMPLETED. `ReconcileRunnerTest` gains five cases for pass 3's write (each settling decision written in the store's order and counted by status in `settledByStatus`; a lost write carried forward; no write for `Unchanged`; a write cut off or failed ends the run `CUT_OFF` or `FAILED` with that row and the rest carried forward); its case of a decision with no write yet now uses `Resume`, since `Conflict` is now written, and also asserts no settle call. Further seams: `JdbcReconcileStore` takes the `RunFence` and 004's `PipelineObserver` (for the roll-up) in its constructor, wired in `ReconcileConfiguration`; `ExpiredWaitIT` and `JdbcReconcileStoreIT` build it with a fence and `NoOpPipelineObserver`, no assertion changed (PMD reports the two new fields unused until T032). Red (`./gradlew test --tests '*ReconcileSettleIT' --tests '*ReconcileRunnerTest' --tests '*ReconcileWiringIT' -Dtest.noFailFast=true`): 47 tests, 13 failed, every one an assertion failure: "[status] expected: \"SUCCESS\" / \"SHARED_ELSEWHERE\" / \"CONFLICT\" / \"NOT_ELIGIBLE\" but was: \"UNCONFIRMED\"" (6), "[judged again] expected: \"CONFLICT\" but was: \"UNCONFIRMED\"", "Expecting map … [\"status\"=\"IN_PROGRESS\" (expected: \"PARTIAL\")]", "[settled while dispatch is off] expected: \"SUCCESS\" but was: \"UNCONFIRMED\"", "expected: CUT_OFF but was: COMPLETED", "expected: FAILED but was: COMPLETED" and Mockito's "Wanted but not invoked: store.settle(…)" (2); the three re-check and FR-015 cases pass, as nothing is written yet (`fe7956a`).
- [x] T032 [US2] Green: `JdbcReconcileStore.settle` inside `RunFence`: lock order lease row → batch → row CAS (`row_version`, `status = 'UNCONFIRMED'`, the settle-delay predicate on `t` for CONFLICT) → the final status → `BatchRollup.rollUp` in the same transaction (FR-014; NOT_ELIGIBLE, CONFLICT, SUCCESS, SHARED_ELSEWHERE); a lost CAS rolls back and is dropped. Runner pass 3 calls it. Green: `./gradlew test --tests '*ReconcileSettleIT' --tests '*ReconcileDeciderTest' --tests '*ReconcileRunnerTest'`. As built: `settle` runs one change inside `RunFence` and maps `Fenced.CutOff` to `RunCutOffException` (the reason's name) and `Fenced.Failed` to `RunFailedException` (the SQLSTATE). In the change: `BatchLocks.lockBatch`, `BatchLocks.lockSlot` (an UNCONFIRMED row records no slot), then one `UPDATE … FROM (SELECT clock_timestamp()) t` on `row_version` and `status = 'UNCONFIRMED'`; CONFLICT adds `failure_code = 'CONFLICT_PENDING'` and `t >= COALESCE(last_unconfirmed_at, updated_at) + eventWait`, NOT_ELIGIBLE adds `failure_code IS DISTINCT FROM 'ALL_TARGETS_SHARED_PENDING'`. SUCCESS and SHARED_ELSEWHERE write `failure_code` and `failure_detail` NULL and the decision's `shared_by` and `shared_at`; CONFLICT writes `failure_code` NULL and keeps `failure_detail`; NOT_ELIGIBLE writes NOT_PERMITTED and keeps `failure_detail`. Each sets `updated_at = now()` and `row_version + 1`; once applied, `BatchRollup.freeSlotAndRollUp` in the same transaction with 004's `PipelineObserver`. Pass 3 writes `Settle`, `Conflict` and `NotEligible` through `settle`, counted in `RunCounts.settledByStatus` by the status written (SUCCESS, SHARED_ELSEWHERE, CONFLICT, NOT_ELIGIBLE) or carried forward when lost. Added pin (green on first run): `ReconcileSettleIT`'s row made final by a status change that keeps its version is not changed. Green (`./gradlew test --tests '*ReconcileSettleIT' --tests '*ReconcileDeciderTest' --tests '*ReconcileRunnerTest' --tests '*ReconcileWiringIT' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 65 tests, 0 failed (12 + 17 + 32 + 4); Checkstyle and PMD (main and test) clean. Mutations (`./gradlew test --tests '*ReconcileSettleIT' -Dtest.noFailFast=true`, each reverted, each failing exactly one case): the settle delay re-check widened by a day fails the CONFLICT re-check; the park guard dropped fails the NOT_ELIGIBLE re-check; `status = 'UNCONFIRMED'` dropped fails the new pin ("[\"status\"=\"SHARED_ELSEWHERE\" (expected: \"NOT_SHARED\")]").

**Checkpoint**: UNCONFIRMED rows that hearing shows shared, refused or conflicting are settled;
the rest wait.

## Phase 5: User Story 3 — give up after the budget, and show the failure (P1)

**Goal**: NOT_SHARED (or SHARED_ELSEWHERE UNATTRIBUTED for an ALL_TARGETS_SHARED_PENDING park) at the
deadline, one warning line each, unverified give-ups re-checked and corrected (FR-019, FR-021,
FR-021a, FR-022). **Independent test**: `ReconcileGiveUpIT`.

- [x] T033 [P] [US3] Red: `ReconcileDeciderTest` groups `GiveUp` and `GiveUpCheck` (FR-019, FR-021a; data-model.md Give-up and Give-up check states). Give-up only when `deadlinePassed` (`D` includes the settle delay after the last UNCONFIRMED, FR-018a): not parked or CONFLICT_PENDING (failed read only) → `GiveUp(NOT_SHARED, OUTCOME_NOT_CONFIRMED, VERIFIED)` on NOT_SHARED, `UNVERIFIED` on PARTLY_SHARED or a failed read; ALL_TARGETS_SHARED_PENDING on NOT_SHARED, PARTLY_SHARED, failed or refused → `GiveUp(SHARED_ELSEWHERE, UNATTRIBUTED, no check)`; one second before `D` → `Unchanged`; budget 10 min → given up at 11 min (US3 sc 4). Checks: NOT_SHARED or SHARED with none of this batch's lines → `VERIFIED`; SHARED with this batch's lines → `CORRECTED` (SUCCESS, `created_by`, start of `ownSharedOn`); PARTLY_SHARED, failed or refused → only `give_up_checked_at`. Red: cases fail on "expected GiveUp … but was Unchanged". As built: the groups are `ReconcileDeciderTest.GiveUp` (9 cases) and `ReconcileDeciderTest.Checks` (displayed "GiveUpCheck (FR-021a)", 6 cases; a nested class named `GiveUpCheck` would hide the enum), over two target offences and a one-line template. The deadline is the store's `deadlinePassed` flag, computed on the database clock, so the decider's "one second before `D`" is the flag false; the timing cases themselves (one second before `D`, a 10-minute budget given up at 11 minutes) are `ReconcileGiveUpIT`'s (T037). Added: CONFLICT_PENDING read not or partly shared past `D` is still CONFLICT ((c) before (e)); a shared day past `D` is settled by (a) or (b), never given up; a refused read past `D` on a row not parked ALL_TARGETS_SHARED_PENDING is NOT_ELIGIBLE (FR-012 before (e)); a row with no template line count is never given up; a check of a give-up with no line count records only its check time (decided here as the option that changes least: without the count this batch's lines cannot be told apart, so the read decides nothing); a draft answer handed in as a check read is refused. Seam: `ReconcileDecider.check(GiveUpCheckRow, ReadOutcome)` answering `Unchanged`. Red (`./gradlew test --tests '*ReconcileDeciderTest' -Dtest.noFailFast=true`): 32 tests, 10 failed, every one an assertion failure: "expected: GiveUp[status=NOT_SHARED, failureCode=OUTCOME_NOT_CONFIRMED, check=VERIFIED] but was: Unchanged[]", the same with `check=UNVERIFIED` (2), "expected: GiveUp[status=SHARED_ELSEWHERE, failureCode=UNATTRIBUTED, check=null] but was: Unchanged[]", "expected: CheckOutcome[check=VERIFIED, …] but was: Unchanged[]" (2), "expected: CheckOutcome[check=CORRECTED, …] but was: Unchanged[]", "expected: CheckOutcome[check=null, …] but was: Unchanged[]" (2) and "Expecting code to raise a throwable" (the draft answer); the CONFLICT, shared, refused, before-`D` and no-count give-up cases pass, as the settle rules already decide them (`6358437`).
- [x] T034 [US3] Green: the give-up and check branches of `ReconcileDecider`. Green: T033's groups. As built: (e) is reached from the share read's switch: a NOT_SHARED or PARTLY_SHARED day that (a) to (c) leave, a failed read, and a refused read on an ALL_TARGETS_SHARED_PENDING park go to one rule, which answers `Unchanged` before `D`, `GiveUp(SHARED_ELSEWHERE, UNATTRIBUTED, null)` for that park, and otherwise `GiveUp(NOT_SHARED, OUTCOME_NOT_CONFIRMED, …)`, VERIFIED only for a day read NOT_SHARED. `check` always answers a `CheckOutcome`: CORRECTED with the submitter and the start of this batch's latest shared day (Europe/London), VERIFIED for NOT_SHARED or shared by others only, and no state (the check time only) for PARTLY_SHARED, a failed or refused read, or a batch template with no line count; a draft answer is refused with `IllegalArgumentException`. Settling and checking judge the lines through one helper over `SharedDayRule.judge` and `ResultLineIds.isThisBatchs`. Green (`./gradlew test --tests '*ReconcileDeciderTest' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 32 tests, 0 failed (1 + 16 + 9 + 6); Checkstyle and PMD (main and test) clean.
- [x] T035 [P] [US3] Red: `ReconcileRunnerTest` group `ReservedChecks` (FR-021a; US3 sc 11; plan.md, Reserved checks): R = ⌊verificationPeriod ÷ (interval + lockAtMostFor)⌋ (155 at the defaults; at least 1, T006's rule); reserved = min(max, max(perRun, ⌈N ÷ R⌉)); least recently checked first; pass 2 expires give-ups past their period before any read (no read, `giveUpExpired` called; moved here from T018, T083); pass 4 checks more with time left; a row checked in pass 2 or given up in pass 3 is not read again (FR-011). Red: "expected 50 reserved checks, got 10". As built: the group is `ReconcileRunnerTest.ReservedChecks` (9 cases). Sizing (read from the `giveUpChecks` limit of pass 2, with `unverifiedCount` stubbed): at the starting values (24 h, 5 min, 255 s: R = 155) N = 0 and 1,550 reserve 10, 1,551 reserves 11, 7,750 (the supported backlog) 50, 7,751 and 100,000 the maximum 50; a period of exactly one interval and lease gives R = 1 (N = 37 reserves 37), a shorter one (refused at start-up, but guarded here) is read as R = 1, two gives R = 2 (37 reserves 19). Checks are read in the store's order and each decided by `ReconcileDecider.check` and written: CORRECTED through `correct`, VERIFIED or no state through `recordCheck`, counted in `checksMade`, `verified` and `corrected`. Pass 2 first expires, with no read, every give-up the store's `expiredGiveUps` returns and any reserved check whose `periodEnded` is set, through `expire`, before any read, counted in `expired` (the observer's `giveUpExpired` is the store's call, inside the expiry's transaction, so T037 asserts it). Pass 4 reads only rows not met in the run (a row checked in pass 2, or given up in pass 3, is not read again), and makes no check without time for a read. Added beyond the task: pass 3 writes each `GiveUp` through `giveUp` in the store's order, counted in `givenUpVerified` (VERIFIED) or `givenUpUnverified` (UNVERIFIED, and an UNATTRIBUTED give-up, which has no verifying read: `RunCounts`' "give-ups with no such read"), a lost one carried forward; a check write lost to a late success is carried forward and a failed check read counted in `readsFailed`; an expiry cut off ends the run `CUT_OFF` with the expiries not made carried forward, and a check write failed ends it `FAILED` with that check carried forward. The existing pass-order case now expects the two checks read, each once, and none carried forward (until this pair the checks were read from the store and carried forward unread, as T019 recorded); no other existing case changed. Seams: `ReconcileStore.expiredGiveUps()` (every unverified give-up past its period, oldest given up first: so pass 2 expires every one, not only those within the reserved number), `giveUp`, `recordCheck`, `correct` and `expire` (landed here, not in T037, as this group's mocks need them), stubbed in `JdbcReconcileStore` (an empty list; `false`). Red (`./gradlew test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`): 41 tests, 9 failed, every one an assertion or verification failure: "[N = 1,551: 11 a run] expected: 11 but was: 10", "[R = 1] expected: 37 but was: 10", "expected: CUT_OFF but was: COMPLETED", Mockito's "Wanted but not invoked" for `store.giveUp`, `store.correct`, `store.expire`, `decider.check` and `reader.readShare` of a check (2), and the pass-order case's "Verification in order failure … Wanted but not invoked: reader.readShare(GiveUpCheckRow[…])"; the pass-4 time case passes, as pass 4 already waits for time left (`1fe78fc`). The formula is superseded by T099a.
- [x] T036 [US3] Green: the sizing and passes 2 and 4 in `ReconcileRunner`, pass 2 first expiring the unverified give-ups past their verification period (moved here from T018 and T019, T083). Green: T035's group. As built: the run counts N (`unverifiedCount`) after pass 1, expires every row `expiredGiveUps` returns, then loads `giveUpChecks(lockedAt, reserved)` with reserved = min(max, max(perRun, ⌈N ÷ R⌉)), R = max(1, ⌊verificationPeriod ÷ (interval + lockAtMostFor)⌋) in `long`. Passes 2, 3 and 4 share one read window (at most `readsInFlight` reads in the store's order, admission and cutoff as T019 built them, decisions and writes on the run's thread), so a check is read exactly as an UNCONFIRMED row is; a read failed or refused is counted, and one returned at or after the cutoff ends the run `CUT_OFF`, never acted on, in either pass. A check or UNCONFIRMED row met in the run is noted by (bulkId, hearing id) and not read again; a check whose `periodEnded` is set is expired, not read. A check's write is `correct` for CORRECTED and `recordCheck` otherwise; pass 3 writes `GiveUp` through `giveUp`; any lost write is carried forward. `RunCounts` now carries the give-up, check, verified, corrected and expired counts (resumed and saves resent stay 0 until User Story 4). Green (`./gradlew test --tests '*ReconcileRunnerTest' --tests '*ReconcileDeciderTest' --tests '*ReconcileSettleIT' checkstyleMain checkstyleTest pmdMain pmdTest --continue -Dtest.noFailFast=true`): 91 tests, 0 failed (41 + 32 + 18); Checkstyle and PMD (main and test) clean.
- [x] T037 [US3] Red: `{test}/integration/ReconcileGiveUpIT.java` (Testcontainers + WireMock + `CapturedLogs`; US3 scenarios 1, 3 to 7, 9 to 11; quickstart rows with `age=31`): seeded rows past `D` with the day not shared → NOT_SHARED, `OUTCOME_NOT_CONFIRMED`, `given_up_at = give_up_checked_at = t`, `give_up_check` VERIFIED, step kept, batch rolled up; partly shared → UNVERIFIED; reads failing one second before `D` → unchanged, at or after → UNVERIFIED (US3 sc 4); more overdue rows than a run can read → unread rows unchanged and first next run, none given up without a read on that run (sc 5); a give-up at DRAFT_SENT writes no `bulk_draft_owner` record (sc 6; FR-020); an unverified give-up later read shared with this batch's lines → SUCCESS, `give_up_check` CORRECTED, batch rolled up again; shared by others or not shared → VERIFIED; partly → still UNVERIFIED (sc 7); unreadable to the end of its period → EXPIRED, no longer read, one WARN `give-up unverified at period end` (sc 9); ALL_TARGETS_SHARED_PENDING past `D` → SHARED_ELSEWHERE, UNATTRIBUTED, `shared_by` / `shared_at` NULL, `give_up_check` NULL, done in the roll-up (sc 10); one WARN `hearing given up` per give-up with bulkId (or `batchRef`), hearing id, last step, attempt, resulting status, failure code, park, verified (sc 3; FR-021) and `ReconcileObserver.hearingGivenUp` with that status and code, and with `draftRead` true only when that run made the give-up's draft read and false otherwise: every past-`D` overdue row gets no draft read (data-model.md, Reads), so its give-up asserts `draftRead` false; a row waiting for its resent save (READ, DRAFT_SENT, or parked CONFLICT_PENDING by its own 101/102) is neither given up nor CONFLICT before the settle delay has passed again (FR-018a); the saturated run at the defaults' proportions with short settings, so R is small (for example a verification period of a few intervals and a small maximum per run; no 8,000-row build-time IT): R × maximum unverified give-ups and an overdue UNCONFIRMED backlog larger than a run can read, reads stubbed, run after run on a test clock that moves the rows' times by SQL: every give-up checked within its period and the UNCONFIRMED pass reaching rows each run; at the supported backlog plus a margin those not reached expire unverified with their warning line (sc 11). Seams: `ReconcileStore.giveUp`, `recordCheck`, `correct`, `expire` stubs returning `false`. Red: "expected NOT_SHARED but was UNCONFIRMED". As built: no Spring context, as `ReconcileSettleIT` (one schema migrated by Flyway from V1, the real runner, store, fence, decider and reader, a lease from `JdbcRunLock`); readsInFlight 1. The run's monotonic clock (runner, lock and fence alike) is the system's plus a skew the reader's `pauseAt` moves on after each read, so a run makes exactly as many reads as a case needs; the database clock is never moved, and the saturated cases move the rows' times back by SQL between runs. Eleven cases: sc 1 and 3 (not shared VERIFIED, partly UNVERIFIED, `given_up_at = give_up_checked_at`, step kept, version + 1, the batch FAILED; one WARN `hearing given up` each with MDC `bulkId`, `hearingId`, `step`, `attempt`, `toStatus`, `failureCode`, `verified` and no other field; `hearingGivenUp` with `draftRead` false and the last command's reference); sc 3 with a `batchRef` and a CONFLICT_PENDING park (the MDC names `batchRef` and `park`; the park is kept in `failure_detail`); sc 4 (reads failing three seconds before `D`: unchanged, three rather than one so a loaded machine's gap between seeding and the run's query cannot pass `D`; at `D`: UNVERIFIED; with a 10-minute budget, 11 minutes given up and 9 not); sc 5 (five overdue rows and one recent, 72 s of run clock a read: three read and given up, each read once, the rest unread and carried forward; the next run reads the two left first, in deadline order); sc 6 (a give-up at DRAFT_SENT writes no `bulk_draft_owner` record); sc 7 (three unverified give-ups made by a run whose reads failed, then checked: shared with this batch's lines CORRECTED, SUCCESS, the submitter, the start of the day, `given_up_at` kept, the batch PARTIAL; shared by others VERIFIED; partly still UNVERIFIED with its check time moved; one INFO `give-up corrected` with `fromStatus` and `toStatus`; `giveUpCorrected` once); sc 9 (a give-up 25 hours old EXPIRED, not read, one WARN `give-up unverified at period end` with `step` and `park`, `giveUpExpired` once, never read again); sc 10 (ALL_TARGETS_SHARED_PENDING read not shared, partly, failed and refused: SHARED_ELSEWHERE, UNATTRIBUTED, no sharer, no check or check time, the park in the detail, the batch COMPLETED; the WARN line with no `verified`); FR-018a (UNCONFIRMED rows 40 minutes past their first UNCONFIRMED but 30 s past their last, not parked or parked CONFLICT_PENDING, not shared or failing: unchanged; an IN_PROGRESS row at READ not read); and sc 11 twice under short settings at the starting values' proportions (R = 3, 1 to 4 checks a run, six reads a run, ten overdue rows read not shared): at the supported backlog (12) three runs check every give-up once within its period, each run also giving up two UNCONFIRMED rows; at 16, four are never reached, and the fourth run expires all sixteen at their period end, with a WARN line for each unreached one. Every run asserts it completed and that no `POST` reached any stub. Seams beyond the task's: each write the hook is told of takes the `ReconcileObserver` as an argument (`giveUp`, `recordCheck`, `correct`, `expire` gain it; the runner passes its own), so the store holds no hook: `ExpiredWaitIT`'s pin that the store is given no `ReconcileObserver` (004's move makes no hook call) stands unchanged; `ReconcileRunnerTest`'s T035 cases pass the observer in each stub and verification, no assertion loosened. Red (`./gradlew test --tests '*ReconcileGiveUpIT' -Dtest.noFailFast=true`): 11 tests, 10 failed, every one an assertion failure: "[status] expected: \"NOT_SHARED\" but was: \"UNCONFIRMED\"" (6), "[status] expected: \"SHARED_ELSEWHERE\" but was: \"UNCONFIRMED\"", "expected: \"EXPIRED\" but was: \"UNVERIFIED\"", "[run 1: UNCONFIRMED rows still reached] expected: 2 but was: 0" and "[four never reached] Expected size: 4 but was: 12" (the same four checks read every run, as no check is recorded); the FR-018a case passes, as nothing is written yet (`f631226`).
- [x] T038 [US3] Green: `JdbcReconcileStore` give-up, check, correction and expiry, each fenced (give-up and correction: lease row → batch → slot only when the row records one → row CAS → `BatchRollup.rollUp`; check and expiry: CAS on `row_version` and `status = 'NOT_SHARED'`, so a late success wins); no `bulk_draft_owner` write; the WARN and INFO lines of plan.md, Logging, with fields in the MDC as 005's `OutcomeLogLine` spells them, written only after the change commits (a `TransactionSynchronization.afterCommit`, or once `RunFence` returns `Done`), so a change refused at `BR001` or rolled back at the roll-up logs nothing; the observer calls may stay inside the change's transaction (007's bean buffers them to `afterCommit`, 007 plan.md Decisions items 10 and 13). The batch locks, slot release and roll-up through 004's package-private `BatchLocks` and `BatchRollup` (`JdbcReconcileStore` is in package `batch`). Green: `./gradlew test --tests '*ReconcileGiveUpIT' --tests '*ReconcileRunnerTest' --tests '*ReconcileDeciderTest'`. As built: each write is one change through `RunFence`, mapped as `settle` is (`CutOff` to `RunCutOffException`, `Failed` to `RunFailedException`). Give-up: `BatchLocks.lockBatch`, `lockSlot`, then one `UPDATE … FROM (SELECT clock_timestamp()) t` on `row_version` and `status = 'UNCONFIRMED'` that re-checks `t >= D` and the park the decision was made for (SHARED_ELSEWHERE only from ALL_TARGETS_SHARED_PENDING, NOT_SHARED never from it), writes the status and code, keeps a park in `failure_detail` (any other detail kept), clears `shared_by` and `shared_at`, sets `given_up_at = t` and, for NOT_SHARED only, `give_up_check` and `give_up_checked_at = t`, `updated_at = now()` and `row_version + 1`; then `BatchRollup.freeSlotAndRollUp` with 004's `PipelineObserver`, then `hearingGivenUp` (the last command's reference only while the step shows it sent; `draftRead` false, as a row past `D` has ended its budget and gets no draft read). Check: the compare-and-set on `row_version`, `status = 'NOT_SHARED'` and `give_up_check = 'UNVERIFIED'` writes `give_up_checked_at = t`, VERIFIED when verified, `row_version + 1`, no `updated_at`, no hook call and no line. Correction: batch and slot locks, the same compare-and-set, SUCCESS with the failure cleared, the sharer and shared time given, CORRECTED, `give_up_checked_at = t`, `updated_at = now()`, then the roll-up again and `giveUpCorrected`. Expiry: the same compare-and-set and `t >= given_up_at + verificationPeriod`, EXPIRED, then `giveUpExpired` with the park from `failure_detail`. `expiredGiveUps` shares `giveUpChecks`' select, ordered by `given_up_at`. The WARN `hearing given up`, INFO `give-up corrected` and WARN `give-up unverified at period end` lines are written once the change has returned `Done(true)`, their fields in the MDC for that line only, as 005's `OutcomeLogLine` writes them (`bulkId`, or `batchRef` where the bulkId is withheld, `hearingId`, `step`, `attempt`, `toStatus`, `fromStatus`, `failureCode`, `park`, `verified`; a null field left out); no user id, body or name. No `bulk_draft_owner` write. Added pins (green on first run): the give-up's compare-and-set loses before `D`, for NOT_SHARED on an ALL_TARGETS_SHARED_PENDING park and for UNATTRIBUTED on a row not parked, with no hook call; a check, correction and expiry each lose to a late success that made the give-up SUCCESS first. Mutations (`./gradlew test --tests '*ReconcileGiveUpIT' -Dtest.noFailFast=true`, each reverted, each failing exactly one case): the give-up's `t >= D` re-check dropped fails the first pin; the checks' `status = 'NOT_SHARED'` guard dropped fails the second. Green (`./gradlew test --tests '*ReconcileGiveUpIT' --tests '*ReconcileRunnerTest' --tests '*ReconcileDeciderTest' --tests '*ExpiredWaitIT' checkstyleMain checkstyleTest pmdMain pmdTest --continue -Dtest.noFailFast=true`): 107 tests, 0 failed (13 + 41 + 32 + 21); Checkstyle and PMD (main and test) clean; `ExpiredWaitIT`'s pin that the store is given no `ReconcileObserver` still passes.
- [x] T039 [US3] Red-or-pin: `{test}/integration/ReconcileLateSuccessIT.java` (with 005's listener on an embedded broker; US3 scenarios 8, 10, 12; FR-022): a share success with this batch's correlation id arriving after a NOT_SHARED give-up, after a resume and after an UNATTRIBUTED give-up → SUCCESS, `shared_by` the batch's `created_by`, `shared_at` the kept event's `received_at`, the batch rolled up again, and the next reconcile run never changes it back; a STATE "207" applied after a give-up leaves the row unchanged, and an unverified give-up is still corrected by its later check. Expected a pin of 005 FR-016 plus T038's CAS; if red, the fix stays in 006's store. As built: the service's context with 005's events on a broker started by `EmbeddedBroker` (dispatch off, so only reconcile's runs, fired through `ReconcileScheduler.fire()` with the lease row cleared first, and 005's applier touch the rows), events published to 005's listener as `OutcomeEventsIT` publishes them; `OutcomeEventsIT` and `BulkJourneyIT` unchanged. Five cases, each give-up made by a real run: a verified NOT_SHARED give-up, an unverified one, a resumed IN_PROGRESS row at READ and an UNATTRIBUTED give-up, each then sent attempt 1's share success: SUCCESS, the failure cleared, `shared_by` the batch's `created_by` and `shared_at` the kept event's `received_at`, the batch COMPLETED with `done_count` 1 and `failed_count` 0; a further run leaves the row and batch exactly as they were and reads nothing for the row; and a STATE 207 for the share after an unverified give-up leaves the row and batch unchanged, and the next run, reading this batch's lines, corrects it (SUCCESS, CORRECTED, the batch COMPLETED). Pin, green on first run (`./gradlew test --tests '*ReconcileLateSuccessIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 5 tests, 0 failed; Checkstyle and PMD clean. No fix was needed in 006 or 005. Mutation (reverted): the store's check select and check compare-and-set without `status = 'NOT_SHARED'` fail the unverified case, "[reconcile never changes it back]" (the succeeded row read and its check written again).
- [x] T040 [US3] Pin: `ReconcileSearchIT` cases for US3 scenario 2 (a NOT_SHARED hearing, still eligible, listed with "Failed to share" for any user and taken by a new `POST /batches`) and scenario 6 (given up at DRAFT_SENT with a draft at `version_read + 1` and no ownership record: hidden by 002 as a draft that is not bulk's; CONFLICT listed with the label, NOT_ELIGIBLE with none, SHARED_ELSEWHERE UNATTRIBUTED hidden with none: FR-014). As built: five cases beside US1's, each taking the hearing by a real `POST /batches` and then writing the outcome as the store writes it (the slot freed, `inflight_slot` NULL, not due; `given_up_at` and the check state for a give-up), each search made as the submitter and as another user: a NOT_SHARED give-up (VERIFIED) listed labelled for both and taken by a new `POST /batches` (202, nothing not taken, the new row not NOT_TAKEN); a NOT_SHARED give-up at DRAFT_SENT (UNVERIFIED) listed labelled, then, with a draft at version 4 (`version_read` 3 + 1) and no `bulk_draft_owner` record, hidden from both while the other hearing stays listed; CONFLICT listed labelled; NOT_ELIGIBLE (NOT_PERMITTED) listed with no label; SHARED_ELSEWHERE (UNATTRIBUTED) hidden. Pin, green on first run (`./gradlew test --tests '*ReconcileSearchIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 6 tests, 0 failed; Checkstyle and PMD clean. Mutations of `LabelStatuses` (each reverted): NOT_SHARED dropped from the label set fails the scenario 2 and 6 cases; CONFLICT dropped fails the CONFLICT case; SHARED_ELSEWHERE dropped from the shared-by-bulk set fails the UNATTRIBUTED case.

**Checkpoint (MVP)**: Phases 2 to 5 deliver every P1 story: no hearing stays hidden and unresolved;
"Failed to share" appears within the budget; a late success always wins.

## Phase 6: User Story 4 — resume once at the step where it stopped (P2)

**Goal**: one resume at the stopped step, or one save resend while hearing's draft is still at
`version_read` (FR-016 to FR-018a, FR-020). **Independent test**: `ReconcileResumeIT`.

- [x] T041 [P] [US4] Red: `ReconcileDeciderTest` groups `Resume` and `SaveResend` (FR-016, FR-017, FR-017a, FR-018; US4 scenarios 5, 7 to 9; data-model.md, "When each read is made" and Save resend). Draft read only for a candidate (not parked, `resumed_at` null, settle delay passed, budget not ended, and either past DRAFT_SENT with the ownership record naming this batch at `version_read + 1`, or at DRAFT_SENT) and only after NOT_SHARED (never PARTLY_SHARED). Past the save (the `DraftAnswer`'s `HearingDraft`): `Versioned(version_read + 1)` with the row's ownership flag set (T016's query; re-checked through `DraftOwners.namesBatchAt` in T044's transaction) → `Resume(step = ATTENDANCE_SENT if any defendant confirmed, else DRAFT_SAVED)`; `None`, another version, `NotBulks`, or no record → no resume. At DRAFT_SENT: `Versioned(version_read)` or `None(version_read)` (`None(0)` for `targets`) → `SaveResend`; `Versioned(version_read + 1)` → no resume (given up at `D`); other writer or version → no resume. Resumed once already, parked, or budget ended → never resumed. Red: "expected Resume but was Unchanged". As written: `ReconcileDeciderTest` gains the groups `Resume` (12 cases) and `SaveResend` (7 cases) over a `Candidate` fixture record whose every value changes by a copy; `RowDecisionTest` gains `Resume`, whose constructor accepts ATTENDANCE_SENT and DRAFT_SAVED only (decision records guard their values); and `ReconcileRunnerTest` gains the group `Resumes` (8 cases): a candidate's draft read once, after its share read, on its read worker, and decided from both; no draft read for a row that is no candidate; a resume and a save resend written and counted (`resumed`, `savesResent`), lost ones carried forward, cut off or failed ones ending the run; a refused or failed draft read counted before its decision; a draft read whose worker finds no time ends the run CUT_OFF and one returning after the cutoff is never acted on. Seams: `ReconcileDecider.needsDraft(UnconfirmedRow, ReadOutcome)` answering false and `decide(UnconfirmedRow, ReadOutcome share, ReadOutcome draft)` answering `Unchanged`; so that the runner can show its writes, T043's seams `ReconcileStore.resume(RunLease, UnconfirmedRow, RowDecision.Resume)` and `resendSave(RunLease, UnconfirmedRow)` land here (`JdbcReconcileStore` answers `false`), so T043 adds no seam. Red (`./gradlew test --tests '*ReconcileDeciderTest' --tests '*RowDecisionTest' --tests '*ReconcileRunnerTest' checkstyleMain checkstyleTest pmdMain pmdTest --continue -Dtest.noFailFast=true`): 125 tests, 19 failed, every one an assertion failure: "expected: Resume[step=ATTENDANCE_SENT] but was: Unchanged[]", "expected: SaveResend[] but was: Unchanged[]", "expected: NotEligible[failureCode=NOT_PERMITTED] but was: Unchanged[]", "Expecting value to be true but was false" (`needsDraft`), "Expecting code to raise a throwable." (`Resume`'s guard, the share answer given as a draft read), Mockito's "Wanted but not invoked: reader.readDraft(…)", "store.resume(…)", "store.resendSave(…)" and "expected: CUT_OFF but was: COMPLETED"; Checkstyle and PMD (main and test) clean.
- [x] T042 [US4] Green: the resume and save-resend branches of `ReconcileDecider`, and the runner's draft read for candidates only (FR-011: at most once per row per run). Green: T041's groups and `ReconcileRunnerTest`. Green (red `24b1c12`): `ReconcileDecider.needsDraft` is true only for a candidate (a template line count and a version read; not parked, `resumed_at` null, settle delay passed, budget not ended; at DRAFT_SENT, or at DRAFT_SAVED, ATTENDANCE_SENT or SHARE_SENT with the ownership flag) whose share read is `ShareLines` judged NOT_SHARED by `SharedDayRule`; `decide(row, share, draft)` decides a row that is no candidate from its share read alone, and a candidate from its draft: past the save, `Versioned(version_read + 1)` resumes it (ATTENDANCE_SENT when any defendant is confirmed, else DRAFT_SAVED), anything else leaves it unchanged; at DRAFT_SENT, the day's version (`Versioned` or `None`) equal to `version_read` is `SaveResend`, anything else unchanged; a refused draft read is NOT_ELIGIBLE (NOT_PERMITTED), a failed one unchanged. `RowDecision.Resume` refuses any step but ATTENDANCE_SENT and DRAFT_SAVED. `ReconcileRunner` makes the draft read on the same read worker right after the share read, only when `needsDraft` says so and after the same admission and stop checks (no time left: the read is not made and the run ends CUT_OFF, the row carried forward and undecided); counts the draft read's failure or refusal after the cutoff check, as a share read's; writes `Resume` through `store.resume` and `SaveResend` through `store.resendSave`, counted in `resumed` and `savesResent` or carried forward when lost. Two corrections to T041's own new tests, neither loosening an assertion: the `SaveResend` group's partly-shared case used an offence outside the row's targets (so the day read not shared and the case could not fail for the right reason); it now uses a target offence; and the runner's no-candidate case stubs `needsDraft` false for every row before its one candidate, as strict stubbing needs. `ReconcileSettleIT`'s refusal of a non-settling decision built `Resume(SHARE_SENT)`, which the new guard refuses: it now builds `Resume(ATTENDANCE_SENT)`, its assertion ("Not a settling decision: Resume") unchanged. Green (`./gradlew test --tests '*ReconcileDeciderTest' --tests '*RowDecisionTest' --tests '*ReconcileRunnerTest' checkstyleMain checkstyleTest pmdMain pmdTest --continue -Dtest.noFailFast=true`): 125 tests, 0 failed; Checkstyle and PMD (main and test) clean; then `./gradlew test --tests '*Reconcile*' --tests '*ExpiredWaitIT' --tests '*JdbcReconcileStore*' -Dtest.noFailFast=true`: 356 tests, 0 failed once `ReconcileSettleIT`'s fixture took the guard (24 tests, 0 failed). Mutations (not committed, reverted from a copy): the ownership flag dropped from the candidate rule: `ReconcileDeciderTest` 53 tests, 2 failed ("[no ownership record] expected: Unchanged[] but was: Resume[step=ATTENDANCE_SENT]", "[no ownership record] Expecting value to be false but was true"); `resumed_at IS NULL` dropped: 4 failed ("[resumed once] expected: Unchanged[] but was: Resume[…]", "[resumed] expected: Unchanged[] but was: SaveResend[]" and the two `needsDraft` cases); the runner reading the draft of every UNCONFIRMED row (the `needsDraft` check dropped): `ReconcileRunnerTest` 65 tests, 14 failed, the no-candidate case on Mockito's "Strict stubbing argument mismatch … readDraft".
- [x] T043 [US4] Red: `{test}/integration/ReconcileResumeIT.java` (Testcontainers + WireMock, 004's poller and worker with dispatch `unguarded` to observe the commands; US4 scenarios 1 to 10; FR-017a, FR-018a, FR-020; plan.md Testing row). On the decided evidence (005's record at `version_read + 1`): a row stopped at attendance for the second of two defendants, the first confirmed → IN_PROGRESS, ATTENDANCE_SENT, no defendant awaited, attempt 2, new correlation ids, due now, `resumed_at` set, `version_read`, `read_targets`, `confirmed_defendant_ids`, `share_correlation_ids` kept; 004 sends only the second defendant's attendance, then the share; stopped at attendance for the first → DRAFT_SAVED; stopped at its share → only the share again under a new id (a 207 answered settles through 005); save resend: DRAFT_SENT with hearing's draft at `version_read` (and with the `targets` answer, `version_read` 0) → READ in attempt 2, the save sent at `version_read + 1`, no ownership record written or checked; at `version_read + 1` with no record → not resumed, given up NOT_SHARED at `D`; a resent save answered VERSION "101" parks CONFLICT_PENDING and is not made CONFLICT before the settle delay has passed again; a competing clerk save at the same version → not resumed; a resumed row UNCONFIRMED again → never resumed again, its budget from its first UNCONFIRMED (sc 7); no free slot → stays due with none and takes one at a later claim, never runs without one (sc 6); the cap lowered from 10 to 5 with slots 1 to 5 held → no slot above 5 (sc 10; pins T044's re-implemented slot-taking rule against 004's); a clerk's attendance change after bulk's (edge case): for a confirmed defendant it is kept (no attendance sent for that defendant), for a defendant not yet confirmed the resume's attendance overwrites it; slot and `inflight_slot` set together or neither; a crash after (b) and before the send; no draft-match resume; a lost CAS rolls back the slot taking. `PipelineInvariants` checked after each case. Seams: `ReconcileStore.resume`, `resendSave` stubs returning `false`. Red: "expected IN_PROGRESS but was UNCONFIRMED". As written: `ReconcileResumeIT` (Spring context, Testcontainers PostgreSQL, WireMock, dispatch `unguarded`, the context's runner, lock and store, a test `ReconcileObserver` bean keeping the last run's counts), 27 cases in five groups: `PastTheSave` (sc 1 and 2 with every write clause pinned: status, step, attempt 2, `version_read`, `read_targets`, `confirmed_defendant_ids` and `share_correlation_ids` kept, `pending_defendant_id`, `command_correlation_id`, `repeat_used_correlation_id`, `attempts`, `step_started_at` and the claim cleared, `next_attempt_at = resumed_at`, the lowest free slot set on both sides with `taken_at = resumed_at`, F and L kept, `updated_at` set, `row_version` 4, no ownership record written; then 004 sends only D2's attendance under attempt 2's id and, once confirmed, the share; the clerk's attendance edge case; stopped at D1's attendance → DRAFT_SAVED; sc 3, only the share under a new id appended to the kept one; F and L persisted from `updated_at`; a worker stopped after its claim and before the send → sent once at the next claim); `SaveResend` (sc 4 at version 3 and with the targets answer at version 0, the save sent at `version_read + 1` under attempt 2's id, no ownership record; sc 5 not resumed and given up NOT_SHARED at D; a resent save parked CONFLICT_PENDING by 005 not CONFLICT before the settle delay has passed again, then CONFLICT); `NotResumed` (a competing clerk's compressed draft; past the save with no record: no draft read and no draft-match resume; a partly shared day: no draft read; sc 7, no second resume, no draft read, F kept; sc 9); `Slots` (sc 6, no free slot: resumed with none, never run, slot 3 taken at a later claim; sc 10, a store with cap 5 and slots 1 to 5 held takes none); `CompareAndSet` (each guard broken after the read with `row_version` kept: row version for both writes, park, `resumed_at`, a live claim, the settle delay, the budget, the status, the save resend's step, 005's record re-checked; each lost write leaves the row and every slot as they were; two resumes take slots 1 then 2). `PipelineInvariants.check` after every case. Seams: the store's `resume` and `resendSave` stubs landed with T041; here `JdbcReconcileStore` takes the cap (`InflightProperties.maxHearings()`, a new last constructor argument, passed by `ReconcileConfiguration` and by every suite that builds the store, with 10), read through a package-private `cap()` until T044 uses it. The 207 answer to a resumed share is not exercised here: it settles through 005's event path (005 FR-018), covered by 005's suites. Red (`./gradlew test --tests '*ReconcileResumeIT' --tests '*JdbcReconcileStoreMoveTest' --tests '*config.Reconcile*' checkstyleMain checkstyleTest pmdMain pmdTest --continue -Dtest.noFailFast=true`): 59 tests, 13 failed, all in `ReconcileResumeIT`, every one an assertion failure: "[counted as resumed] expected: 1 but was: 0", "[counted as a save resent] expected: 1 but was: 0", "Expecting map … to contain entries [\"status\"=\"IN_PROGRESS\" …]" (the row still UNCONFIRMED at attempt 1), "[the save sent again] Expected size: 1 but was: 0", WireMock's "No requests exactly matched", "[resumed, with no slot] Expecting value to be true but was false"; the 14 cases that pin what is not resumed pass already (their mutations are recorded with T044); Checkstyle and PMD (main and test) clean.
- [x] T044 [US4] Green: `JdbcReconcileStore.resume` and `resendSave` (in package `batch`), each one fenced transaction, lock order lease row → slot → row (→ `bulk_draft_owner FOR SHARE` through `DraftOwners.namesBatchAt` for a resume only): take the lowest free slot at or below `InflightProperties.maxHearings()` `FOR UPDATE SKIP LOCKED`, re-implementing in 006's store the rule of `JdbcHearingRows`' claim (private there; 004's `InflightSlots` port has only `ensure`; no 004 class changes; pinned by T043's cap-lowered case); set both sides; CAS and the column writes of data-model.md, Resume and Save resend (persisting F and L first); a lost CAS rolls back the slot taking (any release reuses `BatchRollup.freeSlot` / `BatchLocks.lockSlot`, package-private, reachable from `batch`); no `bulk_draft_owner` write. Green: `./gradlew test --tests '*ReconcileResumeIT' --tests '*SlotsIT' --tests '*AttendanceIT' --tests '*SaveAndShareIT'`. Green (red `cf50ef0`): `JdbcReconcileStore.resume` and `resendSave` are one fenced change each (`RunFence`, REQUIRES_NEW, classified by the first SQLSTATE), sharing one body: before each statement `lock_timeout` and `statement_timeout` are set again by the server to what is left before the run's cutoff (at least 1 ms; the fence has set `idle_in_transaction_session_timeout`); the lowest free slot at or below the cap (`InflightProperties.maxHearings()`) `FOR UPDATE SKIP LOCKED`, if any; the row `FOR UPDATE`; for a resume, 005's record re-checked `FOR SHARE` through `JdbcDraftOwners.namesBatchAt` at `version_read + 1`; then the compare-and-set, whose CTE reads `t` after every lock, on `row_version`, `status = 'UNCONFIRMED'`, not parked, `resumed_at IS NULL`, no live claim, the settle delay passed and the budget not ended at `t` (and `step = 'DRAFT_SENT'` for a save resend), writing the columns of data-model.md, Resume and Save resend, with `RETURNING t`; only once it wins is the slot's holder set (`taken_at = t`, exactly one row). Nothing is written before the compare-and-set, so a lost one or a record no longer naming the batch leaves the row and every slot as they were; no `bulk_draft_owner` write; no 004 class changed. Test corrections, no assertion loosened: `ReconcileResumeIT` expected `inflight_slot` as a `Short` (JDBC reads SMALLINT as `Integer`, the value 1 or 3 unchanged); the F and L case read `updated_at` through `query(Object.class)`, which maps no column, now `query().singleValue()`; the CONFLICT_PENDING case resets WireMock's request log after asserting the resent save, so the next run's "reconcile sends no command" check sees only its own requests; T043's record gave 29 cases, the class has 27 (corrected above). Green (`./gradlew test --tests '*ReconcileResumeIT' --tests '*SlotsIT' --tests '*AttendanceIT' --tests '*SaveAndShareIT' --tests '*Reconcile*' --tests '*JdbcReconcileStore*' --tests '*ExpiredWaitIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 437 tests, 0 failed; Checkstyle and PMD on the test sources clean (the main sources' Checkstyle and PMD ran in the full build on `adb634e` below, clean). Mutations (not committed, each reverted from a copy; `./gradlew test --tests '*ReconcileResumeIT' -Dtest.noFailFast=true`, 27 tests each): the cap ignored (10): 1 failed, sc 10; the row's `inflight_slot` not set: 10 failed ("[the lowest free slot, on the row] expected: 1 but was: null", "[both sides of every slot agree] expected: 0 but was: 1", 004's later slot take refused as a duplicate key); the slot's holder not set: 9 failed ("[and on the slot, held by this row] expected: 1 but was: null", "[both sides of every slot agree]"); the ownership re-check dropped: 1 failed, the record case "[lost] Expecting value to be false but was true"; each guard dropped, 1 failed each, its own case "[lost] Expecting value to be false but was true": the park, `resumed_at IS NULL`, the live claim, the settle delay, the budget, the save resend's step; F not persisted: 1 failed, the F and L case; `resumed_at = t` dropped: 8 failed (sc 1, 6, 7, 10 and the rest on `resumed`); attempt not advanced: 9 failed (`attempt` 1, WireMock "No requests exactly matched" for attempt 2's ids); the awaited defendant not cleared: 4 failed (sc 1, sc 6 and two more on `pending_defendant_id` or the attendance not sent); the highest free slot taken: 3 failed ("expected: 1 but was: 10"). Full build on `adb634e` (`./gradlew build -Dtest.noFailFast=true`): exit 0, 3041 tests, 0 failed; Checkstyle and PMD clean; JaCoCo from a report regenerated on that commit, line 99.44% (6179 of 6214), branch 96.00% (2762 of 2877). Two earlier runs of the same build on that commit failed on timing alone, each rerun alone green with no change: first `ExpiredWaitIT` twice (the database host's clock minutes behind the test's until it resynced), then `ExpiredWaitIT` (a 3.87 s move against its 3.5 s bound) and one `ReconcileGiveUpIT` case under heavy load.
- [x] T044a [US4] Pins for T044's per-statement allowance, its slot pick and the runner's last branch, each a case over behaviour T044 built, so its red run is a recorded mutation. `ReconcileResumeIT` gains `Bounds` (1 case): under a 10 s lease (cutoff 8 s on), a resume waits on its row, held in another session until 5 s before the cutoff, then on 005's record, held `FOR UPDATE` past it; it is cut off (`RunCutOffException`, TIMED_OUT) by the cutoff plus 1.5 s on the database clock, the row unchanged at attempt 1, no slot taken, the record as it was (without each statement's own allowance the record's wait would have the fence's first allowance again and end about 3 s past the cutoff); and `Slots` gains a case (data-model.md, the `FOR UPDATE SKIP LOCKED` slot pick): slot 1 locked by another open transaction, as 004's claim locks it, the resume answers at once (within 10 s, under a 30 s lease) with slot 2 on both sides and slot 1 left free. `ReconcileRunnerTest` `Resumes` gains a case: a decision that is no unconfirmed row's write (a `CheckOutcome`) is written through no store method and counted carried forward (the last branch of the runner's ladder, today's behaviour kept). Commits `d93a5c2` and `819eac8`. Green on the code as it stands (`./gradlew test --tests '*ReconcileResumeIT' --tests '*ReconcileRunnerTest' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 95 tests, 0 failed; Checkstyle and PMD on the test sources clean. Mutations (not committed, each reverted from a copy): every per-statement `lock_timeout`/`statement_timeout` reset in `resume`/`resendSave` removed (5 calls): `ReconcileResumeIT` 29 tests, 1 failed, the `Bounds` case ("[the record's wait ended by the cutoff, not 5 s before it plus the fence's first allowance] Expecting value to be true but was false"); `SKIP LOCKED` dropped from the slot pick, with the runner's last branch dropped in the same run: `ReconcileResumeIT` and `ReconcileRunnerTest` 95 tests, 2 failed, the new `Slots` case ("ExecutionException: RunCutOffException: Reconcile change cut off: TIMED_OUT", the resume waiting on slot 1 until its lease's cutoff) and the new runner case ("expected: RunCounts[… carriedForward=1 …] but was: RunCounts[… carriedForward=0 …]"). Full build on `819eac8` (`./gradlew build -Dtest.noFailFast=true`), run twice under a machine load average of 7 to 17 (3 h 7 min and 4 h 59 min): first exit 1, 3044 tests, 2 failed on timing (`ReconcileGiveUpIT` US3 sc 6, "[the run completes] expected: COMPLETED but was: CUT_OFF"; `RunFenceIT`'s forced deadlock, "[attempts] expected 2", the retry not reached), both classes then rerun alone green (37 tests, 0 failed); second exit 1, 3044 tests, 1 failed, `ExpiredWaitIT`'s expired share against its 3.5 s bound ("1H22M52S to be less than 3.5S" on the database clock); `ExpiredWaitIT` then rerun alone: 28 tests, 2 failed, again on wall-clock bounds (an Awaitility 20 s wait; "the claim was still live after the deadline"), the 28-case class taking 1 h 23 min. None of those classes is changed here. Checkstyle and PMD (main and test) clean on `819eac8`; JaCoCo from a report regenerated on the second build's data: line 99.45% (6180 of 6214), branch 96.04% (2763 of 2877). A green full build under normal load was still owed then; it is recorded under T044b.
- [x] T044b [US4] Two pins over behaviour T042 and T044 built, each with a recorded mutation, and the full build under normal load. `ReconcileDeciderTest` `Resume` gains a case: a row stopped at `READ`, before any save, with the ownership flag set, is no candidate, so it gets no draft read (`needsDraft` false) and is left unchanged (the step clause of `candidate()`). `ReconcileResumeIT` `CompareAndSet` gains a case: a resume of a row read with no version read is lost, nothing written and no slot taken (the store's version-read guard before 005's record is read). Commit `327a226`. Red, each from a reverted copy, not committed: the step clause reduced to the ownership flag (`|| row.ownedAtNextVersion()`): `ReconcileDeciderTest` fails the new case ("[no draft read] Expecting value to be false but was true"); a missing version read taken as owned (`row.versionRead() == null || …namesBatchAt`): `ReconcileResumeIT` 30 tests, 1 failed, the new case ("[lost] Expecting value to be false but was true"). Green (`./gradlew test --tests '*ReconcileDeciderTest' --tests '*ReconcileResumeIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 84 tests, 0 failed; Checkstyle and PMD on the test sources clean. Full build on `327a226` (`./gradlew build -Dtest.noFailFast=true`) under a load average of about 2: a first attempt hung for over 10 minutes with no test finishing, its test worker waiting in Flyway's connection handshake to the Testcontainers Postgres, and was stopped with its leftover test executor; the rerun exited 0 in 9 min 18 s, 3046 tests, 0 failed, 0 skipped, Checkstyle, PMD (main and test) and the coverage gate green. JaCoCo from a report regenerated on `327a226` (`./gradlew jacocoTestReport`, which ran the suite again: 3046 tests, 0 failed): line 99.45% (6180 of 6214), branch 96.14% (2766 of 2877).

**Checkpoint**: most lost outcomes end in success with no user action; a row is resumed at most once.

## Phase 7: User Story 5 — the in-flight cap never shrinks (P2)

**Goal**: orphaned slots freed, judged from the rows (FR-023). **Independent test**: `OrphanedSlotIT`.

- [x] T045 [US5] Red: `{test}/integration/OrphanedSlotIT.java` (Testcontainers; US5 scenarios 1, 2; SC-004): a slot whose holder row is final (set by SQL without freeing) is free by the end of the next run, holder columns and the row's `inflight_slot` cleared in one transaction; a slot held by a PENDING or IN_PROGRESS row, however old, is kept; an orphan re-taken by another row between the run's read and its change is kept; a slot above a lowered cap with no active holder is freed; `PipelineInvariants` passes after the run. Seams: `ReconcileStore.freeOrphan(RunLease, TakenSlot)` stub returning `false`. Red: "expected slot 3 free". As written: `OrphanedSlotIT` (no Spring context, one schema migrated by Flyway from V1, the real runner, store, fence, decider and reader, WireMock; `PipelineInvariants` and no `POST` checked after each case), 9 cases. A final row cannot record a slot (V3's slot check), so an orphan is seeded as a fault leaves one: the slot's holder columns set, the row final (or UNCONFIRMED) with no `inflight_slot`; the row's `inflight_slot` clause of the free therefore changes nothing in any reachable state (data-model.md says so) and is not pinned. Cases: a final holder (SUCCESS, NOT_SHARED) and an UNCONFIRMED holder freed and counted in `slotsFreed`; slots recorded by a PENDING row (7 days) and an IN_PROGRESS row (30 days) kept; an orphan freed and taken by an active row between the read and the change kept; an orphan whose `taken_at` changed since the read kept, then freed by the next run; a slot read as an orphan (a stale `recorded = false`) but recorded by an active row at the change kept (the rows checked again under the slot's lock); under a cap lowered to 5, slot 8 with a final holder freed and slot 9 with an active holder kept; one transaction: a free whose commit starts after the cutoff (`RunFence.pauseAt`, polling the database clock on the change's own connection) refused `COMMIT_REFUSED`, the slot still held, then freed by the next run; bounds: a free waiting on the slot's lock held in another session is cut off `TIMED_OUT` before the cutoff plus 1.5 s on the database clock, the slot unchanged. No seam added (T018 landed `freeOrphan`). Red (`./gradlew test --tests '*OrphanedSlotIT' -Dtest.noFailFast=true`): 9 tests, 6 failed, every one an assertion failure: "[expected slot 3 free] Expecting value to be true but was false" (and slot 2, slot 8), "[the next run reads it again and frees it] expected: 1 but was: 0", and "Expecting code to raise a throwable." for the commit-refused and bounds cases; the three keep cases passed on the stub, as they must (`78810e3`).
- [x] T046 [US5] Green: `JdbcReconcileStore.freeOrphan` fenced per data-model.md, Orphaned slots (slot `FOR UPDATE`, holder unchanged, no PENDING or IN_PROGRESS row records it, free on `token_id`, `hearing_id`, `bulk_id`, clear `inflight_slot` where it still names the slot); runner pass 1. Green: `./gradlew test --tests '*OrphanedSlotIT' --tests '*SlotsIT'`. Green (red `78810e3`): `JdbcReconcileStore.freeOrphan` is one fenced change (`RunFence`, REQUIRES_NEW, classified by the first SQLSTATE), lock order lease row → slot → row, `lock_timeout` and `statement_timeout` set again by the server before each statement to what is left before the cutoff (at least 1 ms; the fence has set `idle_in_transaction_session_timeout`): the slot `FOR UPDATE` matched on `token_id` and the `hearing_id`, `bulk_id` and `taken_at` read; under that lock, no PENDING or IN_PROGRESS row with `inflight_slot` = the slot; then the free matched on `token_id`, `hearing_id` and `bulk_id`, its three holder columns cleared together (exactly one row, or the change throws and rolls back), and the holder's `inflight_slot` cleared where it still names the slot; false, nothing written, when the slot is no longer the orphan read. The runner's pass 1 (T019) is unchanged: it frees each slot read with `recorded` false and counts it in `slotsFreed`. No line of its own (the run line counts it); no 004 class changed. Green (`./gradlew test --tests '*OrphanedSlotIT' --tests '*SlotsIT' checkstyleMain pmdMain --continue -Dtest.noFailFast=true`): 15 tests (9 + 6), 0 failed; Checkstyle and PMD on the main sources clean. Mutations (not committed, each reverted from a copy; `./gradlew test --tests '*OrphanedSlotIT' -Dtest.noFailFast=true`): the `taken_at` match dropped, the active-row check answering false and the per-statement allowance fixed at 60 s, in one run: 9 tests, 3 failed, one each ("[the change is lost]" for the changed taken time and for the stale `recorded` read, "[ended by the cutoff plus 1.5 s on the database clock]" for the bounds case); the free's `UPDATE` made to clear nothing: 9 tests, 6 failed (both sc 1 cases, the lowered cap, the next-run frees after the taken-time, commit-refused and bounds cases). The holder and batch match of the slot lock is guarded in depth by the `taken_at` match and the active-row check (a slot taken again carries a new `taken_at`), so no reachable case fails on it alone; the row's `inflight_slot` clause is unreachable under V3's slot check (T045). Green commit: `04daeaf`.

## Phase 8: User Story 6 — reconcile runs once at a time and never fights the pipeline (P2)

**Goal**: one instance at a time on a shared clock, no command sent, every change loses safely, one
run line per run (FR-005 to FR-010, FR-027). **Independent test**: `ReconcileLockIT`.

- [x] T047 [US6] Red-or-pin: `{test}/integration/ReconcileLockIT.java` (three `ReconcileRunner`s with their own `JdbcRunLock` and `RunFence` over one PostgreSQL, WireMock; US6 scenarios 1 to 5; SC-005; FR-006, FR-009, FR-010): schedules firing together (latch) → exactly one run; the running instance killed mid-run (its executor stopped and connections closed) → another runs after `lock_until` lapses, no change half-applied; a stale runner returning after another acquired lands no write and its release leaves the successor's lease; a change held across the cutoff by a test row lock → `CUT_OFF`, carried forward; a pause before commit past the cutoff (`RunFence.pauseAt`, T012) → `BR001`; a successor's acquisition while a change holds the lease row waits until it ends; a deadlock retry near the cutoff; a read delayed past the cutoff (T014's `ReconcileHearingReader.pauseAt` hook point) is never acted on; deadlines are judged on the database clock and on two readings of the monotonic clock, so an instance clock offset cancels out and nothing is settled, resumed or given up early (reworded by T101h); an outcome applied (005's applier) or a worker claim (004) while reconcile judges a row → reconcile's change loses and the row is judged again next run (US6 sc 3); runs start at most one interval apart, at most `interval + lockAtMostFor` when the runner dies (SC-005); no `POST` to any stub across the suite (US6 sc 4; FR-008). Green on first run where Phase 2 already holds; any red fixed in T048. As written (pin): `ReconcileLockIT`, three instances over one schema migrated by Flyway from V1 (no Spring context), each with its own connections (named by `ApplicationName`), `JdbcRunLock`, `RunFence`, `JdbcReconcileStore`, `ReconcileHearingReader`, `ReconcileRunner` and `ReconcileScheduler`; hearing's share result answered 403, so each run has one change (NOT_ELIGIBLE, the batch rolled up FAILED); ordering by latches and the fence's and reader's test-only pause points, a wait for the cutoff polling the database clock (on the change's own connection when inside it, so it never meets its idle limit); no `POST` to any stub and `PipelineInvariants` after every case. 10 cases: (1) three schedules fired together (latch), the one running held after its read until the other two firings returned: exactly one run, one read, the row and the batch changed once, one lease row; (2) the running instance killed inside its change (paused before commit, its connection ended by `pg_terminate_backend`, its lease never released): its run not completed, the row and the batch's roll-up as they were; a successor firing every 200 ms runs no sooner than the dead lease's `lock_until` (database clock) and within `lockAtMostFor` plus one firing interval of it (5 s slack for a loaded machine; SC-005), and makes the change whole; (3) a stale runner held after its read while its lease lapses (moved back on the database clock) and a successor acquires and changes the row: the stale run's change is cut off (CUT_OFF, nothing landed) and its release leaves the successor's lease (holder and times); (4) a change held across the cutoff by a test row lock: CUT_OFF before the cutoff plus 1.5 s on the database clock, carried forward, changed by the next run; (5) a pause after the last statement past the cutoff: commit refused (BR001), CUT_OFF, nothing landed or counted settled, carried forward; (6) a read held past the cutoff at the reader's pause point: CUT_OFF, never acted on nor counted (no refused read counted), carried forward; (7) deadlines judged on the database clock and on two readings of the monotonic clock, so an instance clock offset (ten minutes on every monotonic reading) cancels out: a row one minute before `D` not given up, a CONFLICT_PENDING park within its settle delay not made CONFLICT, the run's start the database's time (reworded by T101h: the offset cancels out, so the case shows decisions made on the database clock, not that a fast clock is otherwise harmless); (8) 005's applier (`JdbcOutcomeTransactions.applyOnce`) recording a late share success between reconcile's read and its write: reconcile's change lost (carried forward), SUCCESS stands, the next run does not read it; (9) 005 parking the row again between read and write: lost, then read again by the next run and changed; (10) 005 confirming an attendance (UNCONFIRMED to IN_PROGRESS) and 004's `JdbcHearingRows.claim` taking the row with slot 1 between read and write: lost, the claim and slot stand, the next run does not read the row. Not repeated here, already pinned at the fence and the lease: a successor's acquire waiting while a change holds the lease row and a deadlock retried near the cutoff (`RunFenceIT`), the lease judged on the database clock with a monotonic clock ten minutes ahead (`JdbcRunLockIT`). Green on first run (`./gradlew test --tests '*ReconcileLockIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 10 tests, 0 failed (after test-only corrections before the first green: a helper renamed where it hid `RunFence.run`, the lease row removed after a run where a case runs again, standing for the interval to the next firing past the least hold, and the stale runner's release made without removing the successor's row). Mutations (not committed, each reverted from a copy; `./gradlew test --tests '*ReconcileLockIT' -Dtest.noFailFast=true`): run 1, the acquire's `lock_until <= clock_timestamp()` replaced by `lock_until IS NOT NULL`, the fence's lease check answering true, the store's `deadline_passed` flag and the give-up's `D` re-check each made ten minutes ahead, and the settle's compare-and-set without `row_version`: 10 tests, 5 failed (case 1 "[exactly one run] expected: 1 but was: 3"; case 2 "[no sooner than the dead lease's lock_until]"; case 3 "[the stale run is cut off at its change] expected: CUT_OFF but was: COMPLETED"; case 7 "[not given up before D]" NOT_SHARED; case 9 "[reconcile's change lost] expected: 1 but was: 0"); run 2, the release matched on its name only, BR001 not mapped to a cut-off, `55P03` dropped from the timeouts, the runner's wait on a read no longer ending at the cutoff and its count no longer checking the cutoff (both layers: the wait alone guards case 6, so the count's check alone is not seen there), and the settle's compare-and-set without the status: 10 tests, 3 failed (case 3 "[its release left the successor's lease]" `same_times=false`; case 5 "expected: CUT_OFF but was: FAILED"; case 6 "[the refused read not counted: returned after the cutoff] expected: 0 but was: 1"); run 3, every timeout state dropped (the held lock ends at `statement_timeout`, 57014, as often as at `lock_timeout`) and the settle's compare-and-set without the version or the status: 10 tests, 4 failed (case 4 "expected: CUT_OFF but was: FAILED"; cases 8 and 10 "[reconcile's change lost] expected: 1 but was: 0" or FAILED, case 9 likewise); the status guard alone is covered by the version in cases 8 and 10 and is pinned on its own by `ReconcileSettleIT` (a row made final with its version kept); run 4, case 2 alone, the fence's transactions made `PROPAGATION_NOT_SUPPORTED` (each statement committed at once): "[its run did not complete] Expecting actual: COMPLETED". Commit: `8584910`.
- [x] T048 [US6] Green: fixes `ReconcileLockIT` needs (expected: none beyond the test-only pause points already landed in `RunFence` (T012) and `ReconcileHearingReader` (T014); production behaviour unchanged). Green: `./gradlew test --tests '*ReconcileLockIT' --tests '*RunFenceIT' --tests '*JdbcRunLockIT'`. As built: no change needed. T047 was green on first run against the code as it stood, so no production class changed and no pause point was added (the fence's `pauseAt` from T012 and the reader's from T014 sufficed). Green (`./gradlew test --tests '*ReconcileLockIT' --tests '*RunFenceIT' --tests '*JdbcRunLockIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 41 tests (10 + 21 + 10), 0 failed; Checkstyle and PMD on the test sources clean. Commit: `8584910`, with T047.
- [x] T049 [US6] Red: `{test}/integration/ReconcileLoggingIT.java` (`CapturedLogs`, `CapturedSpans`; US6 sc 6; SC-006; FR-021, FR-027; constitution VII): each run ends with exactly one `job run finished` line (`job` = reconcile, `runId`, start, end, `runResult` completed / cut_off / failed, every count of `RunCounts`), INFO, WARN when failed; the five lines of plan.md, Logging, with their fields; no line (message, arguments, MDC, throwable chain, at TRACE) holds the submitter's or a sharer's id, a body, a name or a marker value from the stubs; no metric tag or span attribute holds a bulkId or `batchRef`; a batch with a `batch_ref` logs it and never the bulkId. Seams: none. Red: "expected one 'job run finished' line, got 0". As written: `ReconcileLoggingIT`, the service's own context (dispatch off, Testcontainers PostgreSQL, WireMock, `CapturedSpans`, the context's `MeterRegistry`), the context's runner called directly under a lease from the context's lock, every event captured from the root logger with the service's loggers at TRACE (message, MDC fixed on the logging thread, arguments, key-value pairs and throwable chain), 3 cases. (1) A completed run over a give-up past `D` in a batch with a `batch_ref` (its read not shared), an unverified give-up read shared with this batch's line (corrected), one past its verification period (expired), a row whose read answers 500, a row in a batch whose template is a JSON object, and an orphaned slot: exactly one INFO `job run finished` with `job` = reconcile, `runId` = the lease's, `runResult` = completed, `start` = the lease's `locked_at`, `end` at or after it, and every count (`settled`, `resumed`, `savesResent`, `givenUpVerified`, `givenUpUnverified`, `checksMade`, `verified`, `corrected`, `expired`, `carriedForward`, `slotsFreed`, `readsFailed`, `readsRefused`) with the values this run made; the run's `job` and `runId` gone from the MDC once it ends; the five other lines once each with their fields (`hearing given up` WARN with `batchRef` and no `bulkId`; `give-up corrected` INFO; `give-up unverified at period end` WARN; `hearing read failed` WARN; the template ERROR line naming the batch and the column, not the hearing); no captured line holds the submitter's or the sharer's id, the clerk's, sharer's or defendant's invented name or the bodies' marker; the withheld bulkId in no line; no metric tag or span holds any bulkId or the `batchRef`, nor a user id or marker. (2) A run cut off (its lease taken over before its first change): one INFO run line, cut_off, the slot carried forward. (3) A run failed (its change refused by a trigger raising P0001): one WARN run line, failed. Seams: none. Red (`./gradlew test --tests '*ReconcileLoggingIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 3 tests, 3 failed, each "[expected one 'job run finished' line, got 0] Expected size: 1 but was: 0" (`6851d7f`; an empty lambda's spacing corrected for Checkstyle before it, no assertion changed).
- [x] T050 [US6] Green: the run line in `ReconcileRunner` (MDC `job`, `runId`, cleared in `finally`) and any field missing from T038's and T015's lines. Green: `./gradlew test --tests '*ReconcileLoggingIT' --tests '*ReconcileGiveUpIT'`. Green (red `6851d7f`): `ReconcileRunner` writes the run's one `job run finished` line in its `finally`, before `ReconcileObserver.runFinished` (called once, as before): INFO, WARN when the run failed, with `job` (reconcile), `runId`, `runResult` (completed, cut_off or failed), `start` (the lease's `locked_at`), `end` (start plus the run's monotonic elapsed time, the same values the hook gets) and every count of `RunCounts` (`settled` as the status-ordered map, then `resumed`, `savesResent`, `givenUpVerified`, `givenUpUnverified`, `checksMade`, `verified`, `corrected`, `expired`, `carriedForward`, `slotsFreed`, `readsFailed`, `readsRefused`) in the MDC for that line only, each removed in a `finally` once it is written. `job` and `runId` are put on the run line only, not on every line of the run's thread: the plan does not say the other lines carry them, and `ReconcileGiveUpIT` pins the exact MDC of the give-up, correction and expiry lines (`containsOnly`), which putting them on the whole run changed (4 of its cases failed on a first attempt, reverted); so the option that changes the least behaviour was taken (open point). No field was missing from T038's and T015's lines (the IT's field assertions passed). No 004, 005 or `cp` class changed; no 007 type imported. Green (`./gradlew test --tests '*ReconcileLoggingIT' --tests '*ReconcileGiveUpIT' --tests '*ReconcileRunnerTest' checkstyleMain pmdMain checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 65 tests (3 + 16 + 46), 0 failed; Checkstyle and PMD (main and test) clean. Mutations (not committed, each reverted from a copy; `./gradlew test --tests '*ReconcileLoggingIT' -Dtest.noFailFast=true`): the line at INFO whatever the outcome with `corrected` given the `verified` count: 3 tests, 2 failed ("expected: WARN but was: INFO"; the completed run's fields with `corrected=0`); `job` left in the MDC after the line: 3 tests, 3 failed ("[the run's MDC cleared once it ends] expected: null but was: \"reconcile\""); the store's line fields naming the bulkId always: 3 tests, 1 failed (the give-up line with `bulkId` of the withheld batch); the reader's failure line given the submitter's id: 3 tests, 1 failed ("[no user id, name, body or marker from the stubs]"). Green commit: `87b5a34`.
- [x] T050a [US6] Fix: `ReconcileLoggingIT`'s field assertions follow the merged main's line fields (007 telemetry.md, as plan.md, Logging, names them): the `hearing given up` line's `step` is the token of the last step (`share`, not `SHARE_SENT`) and its verification field `giveUpVerified` (not `verified`); the `give-up unverified at period end` line's `step` is `share`; and neither line, for a row not parked, carries `parkingReason` (a null field is left out). Test only: the code as merged already writes these names. Red (`./gradlew test --tests '*OrphanedSlotIT' --tests '*ReconcileLockIT' --tests '*ReconcileLoggingIT' -Dtest.noFailFast=true`, on `ea519fb`): 22 tests, 1 failed, "Expecting map ... to contain entries: ['step'='SHARE_SENT'] but ... ['step'='share' (expected: 'SHARE_SENT')]" (the completed run's give-up line). Green (`./gradlew test --tests '*ReconcileLoggingIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 3 tests, 0 failed; Checkstyle and PMD on the test sources clean. Mutation (not committed, reverted from a copy; `./gradlew test --tests '*ReconcileLoggingIT' -Dtest.noFailFast=true`): the store's park name written as `NONE` for a row not parked: 3 tests, 1 failed ("[not parked: no parking reason] Expecting actual: {... 'parkingReason'='NONE' ...} not to contain key: 'parkingReason'").
- [x] T050b [US6] Red then green: the run line follows the merged main's rule for a line's fields (the store's and `ReconcileHearingReader`'s lines): its fields are in the MDC for that line only, and what the MDC held under each of their names before the line is put back once it is written, rather than removed. `ReconcileLoggingIT` gains a case: with `runResult` and `slotsFreed` already in the MDC, a run over an orphaned slot writes its run line with the run's own values (completed, 1) and leaves the MDC holding the earlier values; the existing cases still see `job` and `runId` gone after a run that began with none. Red (`./gradlew test --tests '*ReconcileLoggingIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`, on `1304b3a`): 4 tests, 1 failed, "[what the MDC held put back] expected: 'outer-result' but was: null". Green: `ReconcileRunner.runLine` reads what the MDC held under each field's name before putting the fields, and in `finally` puts each back, or removes the name where it held none. Green (`./gradlew test --tests '*ReconcileLoggingIT' --tests '*ReconcileGiveUpIT' --tests '*ReconcileRunnerTest' checkstyleMain pmdMain checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 79 tests (4 + 29 + 46), 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T050c [US5] Pins for the guards of `JdbcReconcileStore.freeOrphan` that no case of T045 failed on alone, each a case over behaviour T046 built, so its red run is a recorded mutation. Checked against the merged main's store patterns first: the free is one fenced change (`RunFence`, classified by the first SQLSTATE), `allowUntilCutoff` before each statement, the `bulk_id`/`hearing_id` columns bound through the `_PARAM` names, and it reads no decision time `t`, so main's lock-the-row-before-`t` rule has nothing to order; no production change. `OrphanedSlotIT` gains 4 cases (13 in all): a slot read as an orphan but recorded by a PENDING row at the change is kept (T045's stale-read case used an IN_PROGRESS row only); an orphan whose holder hearing changed since the read with its taken time unchanged is kept, then freed by the next run; likewise an orphan whose holder batch changed (the same hearing in another batch); and an orphan taken again by its own hearing (a new taken time, its row made IN_PROGRESS recording the slot) in another session holding the slot's lock, committed once a session waits on a lock (`pg_locks`), is kept, the row still recording the slot. Green (`./gradlew test --tests '*OrphanedSlotIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 13 tests, 0 failed; Checkstyle and PMD on the test sources clean. Mutations (not committed, each reverted from a copy; `./gradlew test --tests '*OrphanedSlotIT' -Dtest.noFailFast=true`): `PENDING` dropped from the active-row check: 13 tests, 1 failed (the PENDING case, "[the change is lost] Expecting value to be false but was true"); the slot lock's `hearing_id` match dropped: 13 tests, 1 failed (the changed hearing, `IllegalStateException: The orphaned slot free changed 0 rows`); its `bulk_id` match dropped: 13 tests, 1 failed (the changed batch, the same); its `FOR UPDATE` dropped: 13 tests, 1 failed (the slot taken again while the free waits, "[the change is lost] Expecting value to be false but was true": the free read the old taken time, then waited at its `UPDATE` and freed the slot the hearing had taken again). Not pinnable, as T046 says: the free's `UPDATE` runs under the slot's lock on a slot matched on holder, batch and taken time, and `bulk_inflight_row_uidx` allows one slot per row, so its `token_id`, `hearing_id` and `bulk_id` clauses and its exactly-one check never meet another state; the holder's `inflight_slot` clear changes nothing under V3's slot check; and only the slot lock can wait (the active-row check takes no lock and the row clear matches no row), so the allowance set again before the later statements is never the one that ends a wait.
- [x] T050d [US6] Pin: every count of the run line by value. T049's completed run asserted `givenUpUnverified`, `verified` and `savesResent` by name only and `settled` only as the empty map, so a count given another's value passed. The completed run gains an UNCONFIRMED row that hearing shows shared by this batch (settled SUCCESS) and asserts all thirteen counts by value (`settled` = `{SUCCESS=1}`, `givenUpVerified` 1, `givenUpUnverified` 0, `checksMade` 1, `verified` 0, `corrected` 1, `expired` 1, `carriedForward` 1, `slotsFreed` 1, `readsFailed` 1, `readsRefused` 0, `resumed` 0, `savesResent` 0). Test only. Green (`./gradlew test --tests '*ReconcileLoggingIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 4 tests, 0 failed; Checkstyle and PMD on the test sources clean. Mutations (not committed, each reverted from a copy; `./gradlew test --tests '*ReconcileLoggingIT' -Dtest.noFailFast=true`): `givenUpUnverified` given the verified count, `verified` the corrected count and `savesResent` the slots freed, in one run: 4 tests, 1 failed, each named ("[...] had different values: ['verified'='1' (expected: '0'), 'savesResent'='1' (expected: '0'), 'givenUpUnverified'='1' (expected: '0')]"); `settled` written as an empty map: 4 tests, 1 failed ("['settled'='{}' (expected: '{SUCCESS=1}')]"). Full build after T045 to T050d, on `c1b18f3` (`./gradlew build -Dtest.noFailFast=true`): exit 0, 3155 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and test) clean; JaCoCo from a report regenerated on that commit (`./gradlew jacocoTestReport`, which ran the suite again: 3155 tests, 0 failed): line 99.51 % (6298 of 6329), branch 96.28 % (2846 of 2956), against the 0.88 / 0.85 gate.

**Checkpoint**: every story of 006 is built and proven.

## Phase 9: Polish, joint suites and 005's open item

- [x] T051 [P] Red-or-pin: `{test}/integration/ReconcileThresholdIT.java` (SC-002): the threshold workload (10 orphaned slots, 10 reserved checks, 100 overdue UNCONFIRMED rows, each up to two reads) with 0.5 s stubbed answers handled in one run inside `lockAtMostFor − runMargin`; the 5 s timing is left to non-functional testing. Pin: green on its first run. As built: the starting values (lease 255 s, margin 30 s, connect 2 s, read 10 s, 10 reads in flight, 10 to 50 checks a run, 24 h period, event wait 60 s); every slot (10) held by a row already SUCCESS; 10 unverified give-ups read before (so none is unread and the run reserves its least, 10); 100 UNCONFIRMED rows at SHARE_SENT 31 minutes past their first UNCONFIRMED, in 10 batches; hearing's share result `[]` after a 500 ms fixed delay, for the submitter only. Every overdue row is past its budget, so each takes its one share read and no draft read (FR-011); a resume candidate's second read is not part of this workload (plan.md, Reserved checks), so "up to two reads" is pinned as zero draft reads. Asserted: COMPLETED (runner and hook), the run's start to end (database start plus monotonic elapsed) under `lockAtMostFor − runMargin` and its end before the cutoff, `slotsFreed` 10, `checksMade` 10, `verified` 10, `givenUpVerified` 100, `givenUpUnverified`, `carriedForward`, `readsFailed`, `readsRefused` and `expired` 0, 110 share reads all as the submitter, no draft read and no POST, the reads open at once reaching `readsInFlight` and never more (a counting wrapper of the real reader), no slot held and `PipelineInvariants.checkAtRest`, the rows NOT_SHARED VERIFIED and each overdue batch `FAILED:10:0:10`. Green (`./gradlew test --tests '*ReconcileThresholdIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 1 test, 0 failed (the run about 7.5 s); Checkstyle and PMD on the test sources clean. Mutations (not committed, each reverted from a copy; `./gradlew test --tests '*ReconcileThresholdIT' -Dtest.noFailFast=true`): the window admitting one read at a time: 1 test, 1 failed ("[the reads ran readsInFlight at once, never more] expected: 10 but was: 1"); the read pool and the window five larger: 1 failed ("expected: 10 but was: 15"); admission asking 30 times the connect and read timeouts: 1 failed ("[every reserved check read] expected: 10 but was: 0"); the orphaned-slot free skipped: 1 failed ("[every orphaned slot freed] expected: 10 but was: 0"). The time bound itself is the run's own cutoff: a run slower than the lease less the margin ends CUT_OFF with work carried forward, which the outcome and `carriedForward` assertions refuse; the 5 s figure is left to non-functional testing.
- [x] T052 [P] Red-or-pin: `{test}/integration/ReconcileFaultIT.java` (SC-003; edge cases): killed instance, lost, late and replayed events, clerk sharing, slot re-taken, cap lowered, reconcile not running (rows stay UNCONFIRMED and hidden), the submitter's permission withdrawn (UNCONFIRMED rows NOT_ELIGIBLE; give-up checks fail until their period ends), a clerk's draft over bulk's while UNCONFIRMED (no resume; given up at `D`; hidden by 002); "a search racing a settlement may list a just-shared hearing once, with no label" is a stated tolerance (spec Edge Cases), not tested deterministically: no hearing shared twice, one final status each, batch counts equal rows, the ownership record never goes back a version, no slot above the cap (`PipelineInvariants`). Pin: green on its first run (9 tests). As built: the service's context (RANDOM_PORT; 005's events on, an embedded broker outside the context; dispatch `off`, so only reconcile and 005 change the rows; the cap 5, below the default 10), runs fired through `ReconcileScheduler.fire`, events published on the topic and awaited APPLIED, the search over the local stack's court. One case each: a runner killed mid-run (a runner of the test's own over the context's store and decider, one read at a time, a 6 s lease, killed at its second read: the first row's give-up whole, the second untouched, no run while the lease holds, then given up by the next run once the lease lapses on the database clock, the first never given up twice); a lost share success (SUCCESS from hearing's record, the submitter as sharer); a late success after an unverified give-up, then replayed twice (SUCCESS once, the replays and a further run change nothing, the batch COMPLETED); a clerk's share (SHARED_ELSEWHERE, the clerk as sharer); a slot re-taken (an orphaned slot freed and taken by a resumed row, not freed by the next run); the cap lowered with slots 1 to 5 held (an orphan at slot 8 freed, the resumed row waiting due with no slot); reconcile not running (UNCONFIRMED and hidden from the submitter and another user); the permission withdrawn (both UNCONFIRMED rows, within and past the budget, NOT_ELIGIBLE NOT_PERMITTED; a give-up check refused stays UNVERIFIED with its check time moved; one past its period EXPIRED and never read); a clerk's draft at version 5 over bulk's recorded 4 (not resumed, then given up NOT_SHARED at `D`, hidden from search, no ownership record written). Each case ends with the SC-003 checks: no POST (nothing shared twice) and at most one SUCCESS per hearing and day; each finished batch's rows final, the batch final and its counts equal to its rows; every ownership record present at the end at its version or a later one; `PipelineInvariants.checkAtRest` at the cap. The search tolerance is not tested, as the task says. Green (`./gradlew test --tests '*ReconcileFaultIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 9 tests, 0 failed; Checkstyle and PMD on the test sources clean. Mutations (not committed, each reverted from a copy; `./gradlew test --tests '*ReconcileFaultIT' -Dtest.noFailFast=true`): a refused read giving up or leaving the row instead of NOT_ELIGIBLE: 9 tests, 1 failed ("[refused: NOT_ELIGIBLE]"); the resume's free slot taken up to the cap plus 5: 1 failed (the lowered cap, "held_slot"=6); the active-row check of the orphaned-slot free admitting PENDING only: 2 failed (the lowered cap and the slot re-taken, "[its slot not freed by the next run]"); the lease acquired while another is held for up to an hour: 1 failed ("[no run while the killed runner's lease holds]"); a draft at any later version taken as bulk's: 1 failed ("[not resumed]"); the verification period's expiry query a hundred periods long: 1 failed ("[past its period: expired]"); 004's roll-up counting SUCCESS only as done: 1 failed (the clerk's share, "status"="FAILED" (expected: "COMPLETED")).
- [x] T053 Red-or-pin: `{test}/integration/MixedOutcomeRestartIT.java`, the joint journey 004's plan.md (Testing) and 006's slice-seams.md name: three hearings through the real `POST /batches`, 005's listener and 006's writers, 002's ownership reader bound; A's worker stopped after the share is sent and before its result is recorded, its success arriving after it went UNCONFIRMED (SUCCESS); B's share answered results-validation-failed (VALIDATION_FAILED, labelled); C's share answered STATE "207" with an empty share result (park, then UNATTRIBUTED at `D`, no label); batch PARTIAL, two done, one failed, every slot released, no row in flight, `PipelineInvariants` passes; repeated with C's day partly shared by another clerk and no 207 (NOT_SHARED, batch still PARTIAL). Also covers 004 plan.md's `ExpiredWaitWiringIT` cases not already in `ExpiredWaitIT` (a lost move leaving the row due again). Pin: green on its first full run (3 tests) once the test's own wrapper compared the hearing ids by value (its first run compared them by identity, so the instance never stopped and the stop assertion failed; a test fault, no production change). As built: the service's context with submit on, 005's events on an embedded broker, dispatch `on` and an event wait of 6 s (the send window is 5 s), polls and runs driven by the test; A, B and C are the local stack's hearings 1, 3 and 2 at court B99ZZ99, read by the submit as stubbed here (A two defendants, B one, C one defendant with two offences). A's instance stops after its share is sent and before its result is recorded: a test-only `BeanPostProcessor` wraps the `hearingCommands` bean and throws once A's share has been sent, so the poll fails with A still claimed at SHARE_SENT; its claim is then run out by SQL, as its claim length would, and the next poll's expired wait moves it UNCONFIRMED through 006's pair, slot freed; its late share success makes it SUCCESS. B: results-validation-failed, VALIDATION_FAILED, its ownership record naming the batch, listed with "Failed to share" for the submitter and another user with hearing's draft at the recorded version. C: STATE "207" with an empty share result, parked ALL_TARGETS_SHARED_PENDING by 005, left by a run before its deadline (read lag), then SHARED_ELSEWHERE (UNATTRIBUTED, no check) by the run after its budget is moved past, hidden with no label. The batch `PARTIAL:3:2:1`, each share sent once, no row in flight, no slot held, `PipelineInvariants.checkAtRest`, every CP call as the submitter (or the searching user). Repeated with no 207 and C's day showing a clerk's line on one of its two offences: C UNCONFIRMED at its wait, NOT_SHARED (OUTCOME_NOT_CONFIRMED, UNVERIFIED) at its deadline, listed with the label, the batch `PARTIAL:3:1:2`. 004 plan.md's `ExpiredWaitWiringIT` case not in `ExpiredWaitIT`: a row claimed past its wait whose version another writer moved on under the claim (an SQL bump standing in for an outcome applied meanwhile) loses the move (false, nothing written, claim and slot kept), and once its claim runs out the next poll moves it UNCONFIRMED, its share never sent again. 007's beans are not in the suite, so `hearing_not_shared` is not asserted (006 imports no 007 type). Green (`./gradlew test --tests '*MixedOutcomeRestartIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 3 tests, 0 failed; Checkstyle and PMD on the test sources clean. Mutations (not committed, each reverted from a copy; `./gradlew test --tests '*MixedOutcomeRestartIT' -Dtest.noFailFast=true`): 006's rule answering WAIT for every expiry: 3 tests, 3 failed (no row ever UNCONFIRMED, the await timing out); the ALL_TARGETS_SHARED_PENDING give-up branch never taken: 1 failed ("[C given up at its deadline]", C still UNCONFIRMED); the move's compare-and-set ignoring the row version: 1 failed ("[the move is lost] Expecting value to be false but was true").
- [x] T054 Switch 005's `{test}/integration/BulkJourneyIT.java` from `bulkresulting.pipeline.dispatch=unguarded` to `on` (005 plan.md "`BulkJourneyIT` runs with `bulkresulting.pipeline.dispatch=unguarded` until 006 supplies the expired-wait pair … Once 006 lands, switch it to `on`"; 005 tasks.md T021 follow-up; `CLAUDE.md` feature 5 "Open: `BulkJourneyIT` to dispatch `on` once 006 supplies its pair"). The suite's own wait for the outcome source stays. Red-or-pin: expected green on first run with 006's beans in the context; record the run, and the mutation (006's `UnconfirmedMove` bean removed) that makes `on` refuse start-up. Test-only change; record in 005's tasks.md T021 that the follow-up is done (one line, no other 005 text changed). Pin: green on its first run with 006's beans in the context; the suite's own wait for the outcome source (active, its subscription registered) stays before the first poll, and `on` opens on it. Test-only: the one property changed; 005's tasks.md T021 gains one line saying the follow-up is done. Green (`./gradlew test --tests '*BulkJourneyIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 2 tests, 0 failed; Checkstyle and PMD on the test sources clean. Mutation (not committed, reverted from a copy; `./gradlew test --tests '*BulkJourneyIT' -Dtest.noFailFast=true`): `ReconcileConfiguration.reconcileStore` declared as `ReconcileStore`, so no bean definition is an `UnconfirmedMove` and 004's default move is bound beside 006's rule: 2 tests, 2 failed, the context refusing to start in `PipelineDefaultsAutoConfiguration.dispatchGate` ("The expired-wait rule and the move to UNCONFIRMED must both be 004's defaults or both be replaced"), so `on` does not start without 006's move.
- [x] T055 [P] Quickstart as a test: `{test}/integration/ReconcileQuickstartIT.java` runs every row of quickstart.md's table and its Resume and Save resend cases against seeded rows and WireMock stubs built exactly as the quickstart's `seed` and `stub` define them (synthetic ids from quickstart.md), the runner driven by the test; corrects quickstart.md where the build differs. Pin. Pin: `ReconcileQuickstartIT` (18 tests; no Spring context, one schema migrated by Flyway, the real store, fence, lock, runner and reader at the starting values) green on its first run. Seeds are quickstart.md's `seed` statements with its `age` and `park` bound; stubs are built as its `stub` builds them (path, vendor media type, the stored submitter's `CJSCPPUID`, priority 1), with its ids, line ids (checked against 004's `ResultLineIds`) and share-result bodies. Every table row: SUCCESS (`shared_by` the batch's `created_by`, `shared_at` 1 December 2026 00:00 Europe/London, batch COMPLETED, one `job run finished` line); SHARED_ELSEWHERE by the clerk; NOT_SHARED VERIFIED (batch FAILED, one `hearing given up` WARN with the status and failure code); partly shared past the deadline NOT_SHARED UNVERIFIED and read again on the next run; partly shared inside the budget unchanged and not resumed (with the ownership record and draft at 4 present); CONFLICT; ALL_TARGETS_SHARED_PENDING inside the budget unchanged; past it SHARED_ELSEWHERE UNATTRIBUTED with no check for `[]`, `[$OURS1]` and `503` (batch COMPLETED); `503` NOT_SHARED UNVERIFIED and read again; `403` NOT_ELIGIBLE (NOT_PERMITTED). Resume: IN_PROGRESS at DRAFT_SAVED, attempt 2, resumed, due, slot 1 on both sides, `version_read` 3 and `read_targets` unchanged; with the defendant confirmed ATTENDANCE_SENT with none awaited; partly shared, or without the record, not resumed. Save resend: READ in attempt 2, `version_read` 3, due, no ownership record; with the draft at 4, unchanged, then NOT_SHARED at its deadline. Each run asserted to send no command. quickstart.md matched the build in every row; one wording fix: the joint suite is named as the one 004's plan names, not as 004's. Green (`./gradlew test --tests '*ReconcileQuickstartIT' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`): 18 tests, 0 failed; Checkstyle and PMD on the test sources clean. Mutations (not committed, each reverted from a copy; `./gradlew test --tests '*ReconcileQuickstartIT' -Dtest.noFailFast=true`): every give-up UNVERIFIED: 1 failed (the `[]` row); a resume with no confirmed defendant at ATTENDANCE_SENT: 1 failed; CONFLICT only before the settle delay: 1 failed; the shared day's start an hour late: 2 failed ("expected: 2026-12-01T00:00:00Z but was: 2026-12-01T01:00:00Z"). The decider's zone set to UTC survived, as it must: 1 December is GMT, so London's midnight is UTC's (an equivalent mutation, not a gap).
- [x] T056 [P] Docs: `CLAUDE.md` (006 status in Setup and the Scope Rule and "Not built yet" paragraphs; feature 5's open item closed; dispatch `on` now possible where 005's source is active); `README.md` "Pipeline and outcome event settings" renamed to include reconcile, with one row per `BULK_RECONCILE_*` setting (interval 5m, give-up budget 30m, lock at most 255s, lock at least 30s, run margin 30s, connect timeout 2s, read timeout 10s, reads in flight 10, give-up checks per run 10, maximum per run 50, verification period 24h), its meaning and the start-up rules; `.claude/rules/design_rules.md` and `.claude/agents/*.md` checked and changed only where they state 006 is unbuilt or describe reconcile; `{main}/batch`, `cp`, `scheduling`, `config` and `reconcile` `package-info.java` true to what landed. Docs only. As built: `CLAUDE.md`'s "Not built yet" paragraph, Scope Rule and Setup now say 006 is built (T001 to T057, on its stacked branches through PR #54 and `dev/006-polish`), with what it does in one sentence and where its settings and local run are; 005's open item (`BulkJourneyIT` on `on`) is closed by T054; dispatch stays `off` by default and `on` is possible where 005's source is active; the documents row counts 006 among the tasked features. `README.md`: the section was already "Pipeline, outcome event and reconcile settings" with one row per `BULK_RECONCILE_*` setting at its default and start-up rule (lease 255s); the dispatch row now says `on` needs 006's pair (always bound) and opens while 005's source is active, and one paragraph says reconcile runs on every instance whatever the dispatch setting, one run at a time under its lease, sending no command, with the quickstart as its local walk-through. `.claude/rules/design_rules.md` and `.claude/agents/*.md` checked: none states 006 unbuilt or describes reconcile beyond the triggers line, which is true; unchanged. `package-info.java`: `batch` (the store's every change, not only its candidate reads), `reconcile` (every type that landed, no "so far"), and `config`, which had none, now has one naming its settings records, wiring, default-hook auto-configurations and start-up refusals; `cp` and `scheduling` were already true. The "Built so far" openings of `ReconcileDecider`'s and `ReconcileRunner`'s Javadoc reworded to state what they do (no code changed). Docs only; `./gradlew checkstyleMain pmdMain javadoc` clean (Javadoc's warnings are the existing ones outside 006).
- [x] T057 Final full build: `./gradlew build -Dtest.noFailFast=true` then `./gradlew jacocoTestReport check` on the same commit: Checkstyle, PMD (main and test), the coverage gate (LINE ≥ 0.88, BRANCH ≥ 0.85) green; `./gradlew validateApiSpecVersions` unchanged at api 0.4.0; record test count and coverage here. As built, on `be78be4` (Phase 9's own changes, PR #54's fixes merged at `fdfbe06`, and T057a): `./gradlew build -Dtest.noFailFast=true` BUILD SUCCESSFUL (exit 0, 11 min 10 s): 3198 tests, 0 failed, 0 errors, 0 skipped; Checkstyle and PMD (main and test) clean; the coverage gate green. Then `./gradlew jacocoTestReport check validateApiSpecVersions` on the same commit BUILD SUCCESSFUL (exit 0): 3198 tests, 0 failed; the report's coverage LINE 99.45 % (6330 covered, 35 missed), BRANCH 96.27 % (2861 covered, 111 missed), above the gate's 0.88 and 0.85; api at 0.4.0, no draft version. No test needed a rerun.
- [x] T057a Re-check of T051 to T056 against PR #54's merged fixes (`fdfbe06`: the orphaned slot taken `FOR UPDATE SKIP LOCKED` and a busy one carried forward, a lost free counted in `carriedForward` not `slotsFreed`, `sqlState` on a failed run line, `runFinished` called whatever the run line did, the fence at READ COMMITTED). Tests: no count, wait or log assertion of T051 to T055 is affected: `ReconcileThresholdIT`'s 10 orphaned slots have no other session holding their locks, so `slotsFreed` 10 and `carriedForward` 0 stand; `ReconcileFaultIT`'s slot re-taken and cap lowered cases assert slot state, not counts; no suite of the range asserts a failed run line's fields or the run line's MDC as a whole; so no test changed and no red run applies. Docs (T056): `CLAUDE.md` (feature 6 in Setup), `batch` and `reconcile` `package-info.java` now state the merged behaviour where they describe the orphaned-slot free and the run: the slot taken `FOR UPDATE SKIP LOCKED`, a slot whose lock is held carried forward to the next run (FR-023 left as it is, dev team decision, 30 Dec 2026), and a failed run line's `sqlState` (the SQLSTATE, `unknown` or `none`); `README.md` does not describe either and is unchanged. Docs only; `./gradlew checkstyleMain pmdMain javadoc` clean.

## Phase 10: Review of PR #43 (24 Dec 2026)

Each red task lands before its green one. Wording follows the review: say what was decided and when,
never the process or tool that produced it.

- [x] T058 Docs: `tasks.md` names no tool or process: the tool and process names in the Starting point, T001, T006 and Open points (item 5 included) are replaced with what was decided and when ("the analysis of 23 Dec 2026", "dev team decision, 23 Dec 2026"), and the committer and review sentences of Dependencies and Implementation strategy are dropped. `plan.md`: line 3 names the branches `dev/006-reconcile` and the branches stacked on it; the source tree (Project structure) lists every class landed so far (`config.ReconcileConfiguration`, `config.ReconcileDefaultsAutoConfiguration`, `config.ReconcileSettingsValidator`, `reconcile.CorrectionEvent`, `ExpiryEvent`, `GiveUpCheck`, `GiveUpEvent`, `NoOpReconcileObserver`, `ReconcileObserver`, `ReconcileSettings`, `ReconcileSettingsRules`, `RunCounts`, `RunOutcome`; T062 and T063 add no type). `README.md`: the eleven `BULK_RECONCILE_*` settings with their defaults and one line each, under the heading renamed "Pipeline, outcome event and reconcile settings" (`CLAUDE.md`'s pointer to it follows); T056 then only checks them. Docs only, no red run.
- [x] T059 Red: `{test}/reconcile/ReconcileSettingsRulesTest.java`: (a) the worst-case run costs each round at `connectTimeout + readTimeout + 1 s` (a read can take its connect and its read time): a case at the old defaults with `lockAtMostFor` 4 min (worst case 30 s + 15 × 13 s = 225 s against 210 s) is refused naming `bulkresulting.reconcile.lock-at-most-for`; (b) the new default `lockAtMostFor` 4m15s passes with every other FR-026 value as decided (dev team decision, 23 Dec 2026: interval 5 min, read timeout 10 s, 10 reads in flight, 10 give-up checks per run) and `verificationPeriod ≥ interval + lockAtMostFor`; (c) `giveUpChecksMaxPerRun` = `Integer.MAX_VALUE` (and a duration near `Duration`'s limit) is a named violation, never a wrapped negative count or an unnamed exception; (d) the equality case (test line 178) keeps passing and its message reads "must be at least". The quickstart's short timings still pass (or are retuned in quickstart.md with the case updated to them, never loosened). As built: `DEFAULTS` holds the 255 s lease; the cases moved to the new numbers are each at the new boundary (least hold and interval at 255 s, verification period 555 s passing and 554 s refused, the equality case at 255 s and 254 s refused, read timeout 10 s passing and 11 s refused, in the validator 11 s); new cases: the old 4 min lease, a 3 s connect timeout, `give-up-checks-max-per-run` at `Integer.MAX_VALUE`, a read timeout and an interval of `Long.MAX_VALUE` seconds (each asserting no exception first, then the violation of the rule the sum is compared in), and every read at once with both counts at `Integer.MAX_VALUE` (two rounds, a pin). The quickstart's timings fail at 2 + 5 + 1 s a round (11 × 8 s + 30 s = 118 s against 105 s), so its read timeout is retuned to 3 s (still 96 s), in quickstart.md and both test classes, never loosened. `ReconcileSettingsValidatorTest` asserts the bound lease of 255 s; `4m15s` itself does not bind (Spring Boot's simple duration format takes one unit: "'4m15s' is not a valid duration"), so the default is written `255s`. Red (`./gradlew test --tests '*ReconcileSettingsRulesTest' --tests '*ReconcileSettingsValidatorTest' -Dtest.noFailFast=true`): 62 tests, 14 failed, every one an assertion (9 `AssertionFailedError`, 5 `AssertionError`): "expected a violation naming lock-at-most-for" with `[]` or with the old "must exceed" text (old lease, a second short, fewer reads in flight, most checks raised, connect and read timeout, the quickstart at 50 checks, `Integer.MAX_VALUE`), "no unnamed exception" for the two `Long.MAX_VALUE` cases (`ArithmeticException: long overflow` caught), and in the validator the bound lease ("expected: 4M15S but was: 4M"), the old message twice and "expected the context to refuse to start" for an 11 s read timeout (`f063a45`).
- [x] T060 Green: `ReconcileSettingsRules` computes the worst case in `long` with overflow reported as a violation naming the setting, costs a round at `connectTimeout + readTimeout + 1 s`, and words the equality rule "must be at least"; `lock-at-most-for` defaults to 4 min 15 s in `application.yaml` (`${BULK_RECONCILE_LOCK_AT_MOST_FOR:255s}`; `ReconcileProperties` has no defaults of its own); `plan.md` Settings (lines 334 to 336) states the round cost and the new default; `quickstart.md` and README agree. As built: the reads and rounds are `long`; sums are made by an overflow-checked `plus` (empty past the longest `Duration`, no exception), and the round count times the round cost is checked against `Long.MAX_VALUE` seconds before multiplying, so an overflow breaks the rule it is compared in (`lock-at-most-for` for the read sum and the worst case, `verification-period` for interval + lease). `ReconcileProperties` has no defaults of its own (every value comes from `application.yaml`), so the default is `${BULK_RECONCILE_LOCK_AT_MOST_FOR:255s}` there, as 4m15s does not bind. plan.md (Settings, Approach, Performance goals, Reserved checks: R = 155, backlog 7,750, runs at most 9 minutes 15 seconds apart), quickstart.md, README (255s) and T035 and T056 here state the same. Green (`./gradlew test --tests '*ReconcileSettingsRulesTest' --tests '*ReconcileSettingsValidatorTest' --tests '*ConfigIT' --tests '*ServiceStartupIT' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 75 tests, 0 failed; Checkstyle and PMD (main and test) clean after PMD's `OnlyOneReturn` was met with one return.
- [x] T061 Red-or-pin: `{test}/integration/MigrationV5IT.java`: a case that sets the cutoff 1 s ahead on the database clock, writes, sleeps 1.1 s and expects BR001 on commit (fails if the trigger used `now()`; show it by a temporary mutation, reverted); the `pg_sleep(1.1)` moves from the no-setting case into it; each successful write is distinguishable (its own value) and asserted right after its commit (lines 339 to 346); `bulk_job_lock`'s column names, types, nullability and primary key asserted, not only that it is empty. Green on its first run is recorded as a pin with the mutation evidence. As built: the new case writes the hearing row and slot 2 and asserts afterwards that neither landed; the slot write now sets `owner` (`synthetic-refused`, `-before`, `-unset`) instead of clearing `taken_at`, so every write carries its own value, and after each commit the hearing row's `failure_detail` and the slot's `owner` are asserted together; the upgrade case asserts `bulk_job_lock`'s four columns in order (`name character varying(64)`, `lock_until` and `locked_at timestamp with time zone`, `locked_by character varying(255)`, all `NOT NULL`) and its primary key (`name`). Pin: first run (`./gradlew test --tests '*MigrationV5IT' -Dtest.noFailFast=true`) 4 tests, 0 failed. Mutation: `bulk_reconcile_cutoff_check()` reading `now()` in place of `clock_timestamp()` in `V5__reconcile.sql` (not committed, reverted with `git checkout`): 4 tests, 1 failed, the new case, `AssertionError` "Expecting code to raise a throwable"; the three other cases passed.
- [x] T062 Red: the hook fields 007's `contracts/hook-calls.md` names (lines 113 and 116):
  `{test}/reconcile/RunCountsTest.java` and the observer tests: `runFinished` carries the run id, the
  outcome, start and end instants and the counts; `GiveUpEvent` carries `draftRead` (whether the
  give-up's draft read was made). Assert them through `NoOpReconcileObserver` with real values (replacing
  the anonymous observer with nulls at lines 34 to 43); `RunCounts` iterates in a stable key order (an
  unmodifiable `TreeMap`). Compile-safe seams only, so the red run is an assertion. As built: seams
  `GiveUpEvent.draftRead` (a `boolean`, last component) and a second, no-op `runFinished(UUID, RunOutcome,
  Instant, Instant, RunCounts)` beside the old one; `RunCountsTest` gains three cases (the settled counts
  in status order and unmodifiable, `runFinished` declared once with those five parameters, a give-up's
  draft read made and not made) and its no-op case now calls `NoOpReconcileObserver` with real events. No
  006 class constructs a `GiveUpEvent` or calls `runFinished` yet (T018 onwards). Red (`./gradlew test
  --tests '*RunCountsTest' -Dtest.noFailFast=true`): 6 tests, 2 failed, both `AssertionFailedError`:
  "[a stable key order]" (the copied map's hash order) and "[runFinished as 007's hook-calls.md names it,
  and no other]" (the old two-parameter method still declared) (`ef6bbf2`).
- [x] T063 Green: `ReconcileObserver.runFinished(RunId or UUID runId, RunOutcome, Instant start, Instant
  end, RunCounts)` (a `RunReport` record if that reads better), `GiveUpEvent.draftRead`, `RunCounts` over an
  unmodifiable `TreeMap`; Javadoc on each; 007's hook-calls.md and 006's slice-seams.md and plan.md name
  the same fields; open point on the hook fields closed in tasks.md. No 007 type imported. As built:
  the two-parameter `runFinished` is removed, so the hook has one, `runFinished(UUID runId, RunOutcome,
  Instant start, Instant end, RunCounts)` (a plain UUID, as the run's `locked_by` holds it; no new
  type); `RunCounts` copies into `Collections.unmodifiableMap(new TreeMap<>(...))`; 007's hook-calls.md
  already named run id, start, end and draft read (lines 113 and 116) and is unchanged; plan.md
  (Logging) and slice-seams.md name the same fields. Green (`./gradlew test --tests '*RunCountsTest'
  --tests '*Reconcile*Test' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 71
  tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T064 Pin: a `@SpringBootTest` context (an existing Spring IT that already starts the service, for
  example `{test}/integration/ServiceStartupIT.java`) asserts exactly one `ReconcileSettingsValidator` bean,
  so a later condition or package move cannot drop the start-up refusal unnoticed.
  As built: `ServiceStartupIT` gains
  `the_service_should_hold_exactly_one_reconcile_settings_validator` (`getBeansOfType`, size 1). Pin:
  first run (`./gradlew test --tests '*ServiceStartupIT' -Dtest.noFailFast=true`) 9 tests, 0 failed.
  Mutation: `@Bean` removed from `ReconcileConfiguration.reconcileSettingsValidator` (not committed,
  reverted with `git checkout`): 9 tests, 1 failed, the new case, `AssertionError` "Expected size: 1 but
  was: 0"; the other eight passed.
- [x] T065 Tidy tests named in the review: drop the index check in
  `ReconcileDefaultsAutoConfigurationTest` (lines 48 and 49; the imports file's line order does not decide
  auto-configuration order); drop `ConfigIT` lines 83 and 84 and `ReconcileSettingsRulesTest` lines 158 to
  161 only after confirming, in the task's record, the earlier assertion that already covers each. Nothing
  else is removed or loosened.
  As built (line numbers as reviewed, at `652d235`): `ReconcileDefaultsAutoConfigurationTest` lines 48 and
  49 dropped, the case renamed `the_auto_configuration_should_be_registered` (it still asserts the
  imports file lists 006's entry). `ConfigIT` lines 83 and 84 dropped with their `RECONCILE_SETTINGS`
  list: line 82, `body.propertyNames()` `containsExactly("maxBatchSize")`, already admits no other
  property, reconcile's included. `ReconcileSettingsRulesTest` lines 158 to 161 (since T059 the case
  `the_starting_values_should_fit_with_225_seconds_in_a_225_second_window`, `violations(DEFAULTS)` not
  containing the worst-case violation) dropped: `the_starting_values_should_break_no_rule` (line 47)
  asserts `violations(DEFAULTS)` is empty, and the equality case still pins the 225 s boundary. Nothing
  else removed or loosened. Run (`./gradlew test --tests '*ReconcileDefaultsAutoConfigurationTest'
  --tests '*ConfigIT' --tests '*ReconcileSettingsRulesTest' checkstyleTest pmdTest
  -Dtest.noFailFast=true`): 48 tests, 0 failed; Checkstyle and PMD (test) clean.
- [x] T066 Docs, PR #45's seam: `contracts/slice-seams.md` "Resumed row" row takes #45's wording (no
  permission check comes first, as there is no re-check to skip: the pipeline makes none of its own, 004
  FR-018, and a 401 or 403 makes the row NOT_ELIGIBLE (NOT_PERMITTED)); its `JdbcReconcileStore` row
  (line 11) stays as it is. T027's green command drops `*PermissionSweepIT` (which #45 deletes) and names
  `*PipelinePermissionReadsIT` (which #45 adds, run with dispatch `unguarded`), noting that it arrives with
  #45.
  As built: the Resumed row's "skips the permission re-check (004 FR-018)" is replaced by #45's sentence
  word for word; no other row, and no 004 class, changed; #45 was neither merged nor cherry-picked here, and came in with main
  once it merged there on 24 Dec 2026 (T027). Docs only, no red run.
- [x] T067 Full build: `./gradlew build -Dtest.noFailFast=true` green, recorded with the commit, the test
  count and the JaCoCo figures from a report regenerated on that commit.
  Green on `a8f3b68` (`./gradlew build -Dtest.noFailFast=true`): exit 0 in 6 min 30 s; 2,726 tests, 0
  failed, 0 skipped; Checkstyle, PMD (main and test) and the coverage gate passed. JaCoCo report
  regenerated on the same commit (`./gradlew jacocoTestReport`, which ran the suite again: 2,726 tests, 0
  failed): line 5,475 of 5,509 (99.38%), branch 2,445 of 2,553 (95.77%), report totals. Hikari logged
  "Connection refused" warnings from cached contexts whose Postgres container had already stopped; no
  test failed.

- [x] T067a Pin: `{test}/reconcile/ReconcileSettingsRulesTest.java` drives the guard that stops the round
  count times the round cost from overflowing on its refusing side (T059(c): a duration near
  `Duration`'s limit that fits as a round but overflows once multiplied), with a boundary pair on either
  side of it, and the misnamed every-read-at-once case is renamed to what it asserts.
  As built: `a_round_that_fits_but_overflows_once_multiplied_should_be_refused_naming_lock_at_most_for`
  (read timeout `Long.MAX_VALUE / 10` s: no exception, then the "must exceed" and worst-case
  violations); a boundary pair at the defaults' 15 rounds with the longest lease and interval and a 1 s
  margin, so the worst case alone decides, a round of `(Long.MAX_VALUE - 31) / 15 - 1` s costed and
  fitting (only the lease-under-interval and verification-period violations) and one of
  `(Long.MAX_VALUE - 31) / 15` s refused before multiplying (those two and the worst case);
  `every_read_at_once_with_the_most_checks_at_the_largest_int_should_count_two_rounds_and_pass`, its
  comment saying two rounds. Pin: first run (`./gradlew test --tests '*ReconcileSettingsRulesTest'
  -Dtest.noFailFast=true`) 43 tests, 0 failed. Mutations in `ReconcileSettingsRules.worstCaseRun` (not
  committed, reverted with `git checkout`): the guard's `<` as `<=`, 43 tests, 1 failed, the case at the
  bound, `AssertionFailedError`; the guard removed, 43 tests, 2 failed, the overflowing round ("no
  unnamed exception", `AssertionError`) and the case at the bound.

- [x] T067b Red: `{test}/reconcile/RunCountsTest.java`: a null settled count is refused with a
  `NullPointerException`, as `Map.copyOf` refused it before T063 moved `RunCounts` to an unmodifiable
  `TreeMap` (a null status still is). The give-up draft-read case is renamed
  `a_give_up_should_carry_its_draft_read_as_a_shape_pin`, its display name saying T037 asserts the value
  the runner sets (`79f80b4`). Red (`./gradlew test --tests '*RunCountsTest' -Dtest.noFailFast=true`): 7
  tests, 1 failed, `AssertionError` "Expecting code to raise a throwable" (`e605b12`).
- [x] T067c Green: `RunCounts`'s compact constructor checks every count with `Objects.requireNonNull` before
  the copy; its Javadoc says a null map, status or count is refused. Green (`./gradlew test --tests
  '*RunCountsTest' --tests '*Reconcile*Test' checkstyleMain checkstyleTest pmdMain pmdTest
  -Dtest.noFailFast=true`): 74 tests, 0 failed; Checkstyle and PMD (main and test) clean.

- [x] T067d Docs: the hook fields T062 and T063 added are pinned by value where they are set, not only by
  their shape: T018 asserts `runFinished`'s run id (the `<runId>` of the lease's `locked_by`) and its
  start and end from the runner's clock (start ≤ end), and gains a `java.time.Clock` in its constructor
  seams; T037 asserts `hearingGivenUp`'s `draftRead`, false for a past-`D` overdue row, which gets no
  draft read (dev team decision, 24 Dec 2026). Docs only, no red run.

- [x] T067e Full build after T067a to T067d: green on `d731195` (`./gradlew build -Dtest.noFailFast=true`):
  exit 0 in 6 min 40 s; 2,730 tests, 0 failed, 0 skipped; Checkstyle, PMD (main and test) and the
  coverage gate passed. JaCoCo report regenerated on the same commit (`./gradlew jacocoTestReport`,
  which ran the suite again: 2,730 tests, 0 failed): line 5,476 of 5,510 (99.38%), branch 2,446 of 2,553
  (95.81%), report totals; `ReconcileSettingsRules`' overflow guard (`lambda$worstCaseRun$1`) 2 of 2
  branches. Hikari again logged "Connection refused" warnings from cached contexts whose Postgres
  container had already stopped; no test failed.
- [x] T067f Docs: decisions are credited by role, as `CLAUDE.md` asks: every "user decision" and
  "decided in review" this feature adds (spec.md, plan.md, consumed-apis.md, tasks.md,
  `application.yaml`, `ReconcileSettingsRulesTest`, `ReconcileSettingsValidatorTest`) is now
  "dev team decision, <date>", as the starting values, timeouts, the lease and the read rules are
  detailed technical decisions. SC-005 (spec.md) says runs start at most 9 minutes 15 seconds apart
  if the runner dies (the interval plus the 4 min 15 s lease, as plan.md already said). T060's first
  sentence names `application.yaml` as the lease default's only home; T066 says #45 came in with main.
  Docs only, no red run.
- [x] T067g Pin: `{test}/integration/MigrationV5IT.java`'s commit-clock case asserts, after the writes
  and before `pg_sleep`, that `clock_timestamp()` is still before the cutoff in the same transaction,
  so a slow run cannot turn it into the past-cutoff case (`cb8b862`, read as PMD's `CheckResultSet`
  asks in `cc75f06`). Passes as written: the cutoff is 1 s ahead and the writes take milliseconds.
- [x] T067h Red: `{test}/reconcile/ReconcileSettingsRulesTest.java`
  `a_lease_too_short_for_one_read_should_report_the_worst_case_rule_first`: a lease of 30 s with an 18 s
  margin breaks both lease rules, and start-up reports only the first; the worst-case rule implies the
  read rule, so it must come first, else an operator who meets the read rule's figure is refused again.
  Red (`17aced2`; `./gradlew test --tests '*ReconcileSettingsRulesTest' --tests '*MigrationV5IT'
  -Dtest.noFailFast=true`): 48 tests, 1 failed, "[the worst-case rule reported before the read rule]
  … differences at index 0".
- [x] T067i Green (`7cdbff3`): `ReconcileSettingsRules` checks the read rule last, after the worst-case
  rule; every other rule keeps its place. The read rule stays, as plan.md (Settings) lists it. The two
  overflow cases that list both lease rules now expect the worst-case rule first, still exactly. Green
  (`./gradlew test --tests '*ReconcileSettingsRulesTest' --tests '*ReconcileSettingsValidatorTest'
  --tests '*ServiceStartupIT' --tests '*MigrationV5IT' checkstyleMain checkstyleTest pmdMain pmdTest
  -Dtest.noFailFast=true`): 78 tests, 0 failed; Checkstyle and PMD clean.
- [x] T067j Full builds: green on `1695b33`, the merge of main with #45 after `f2ae047`
  (`./gradlew build -Dtest.noFailFast=true`): 2,667 tests, 0 failed. Green on `1f32b75`, after T067f to T067i (`./gradlew build jacocoTestReport
  -Dtest.noFailFast=true`): exit 0 in 6 min 10 s; 2,668 tests, 0 failed, 0 skipped; Checkstyle, PMD
  (main and test) and the coverage gate passed; JaCoCo report regenerated in the same run: line 5,321
  of 5,354 (99.38%), branch 2,367 of 2,471 (95.79%).

## Phase 11: Review of PR #44 (24 Dec 2026)

Each red task lands before its green one; a refactor keeps every existing test green and changes no
assertion.

- [x] T068 Red-or-pin: `{test}/reconcile/ReconcileRunnerTest.java`: `runFinished` gets the run id that
  `RunLease.runId()` reads from the lease's `locked_by` (`<host>/<runId>`), `start` = the lease's
  `lockedAt` (the database clock) and `end` = `start` plus the run's monotonic elapsed time (the injected
  `LongSupplier`, moved during the run), asserted as values on COMPLETED, CUT_OFF and FAILED. No instance
  clock is read (FR-010), so T018's "runner's clock" wording becomes this rule (dev team decision, 24 Dec
  2026). The runner already does this since the merge of PR #43's fixes; a first-run pass is recorded as
  a pin with a mutation (end = start), reverted.
  As built: three cases, `a_completed_run_…`, `a_cut_off_run_…` and `a_failed_run_…should_finish_with_the_leases_run_id_and_its_database_start_and_monotonic_end`,
  each moving the monotonic clock inside the run (a read 7 s, an orphan change 3.25 s then cut off, one
  11 s then failed) and asserting `runFinished`'s run id, start and end as values
  (`0f0f0f0f-…-000000000001`, `LOCKED_AT`, `LOCKED_AT` plus that time); T018's text above now states the
  rule. Pin: first run (`./gradlew test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`) 18 tests,
  0 failed. Mutation: `ReconcileRunner.run` passing `lease.lockedAt()` as the end (not committed,
  reverted with `git checkout`): 18 tests, 3 failed, the three new cases, each `AssertionFailedError`
  "[run id, start and end] … to contain exactly".
- [x] T069 Red: `{test}/reconcile/ReconcileRunnerTest.java`: (a) a reader that never returns: the run
  ends CUT_OFF once the cutoff passes, waiting on no read past it (`Future.get` with the time left), the
  abandoned reads counted as carried forward, `runFinished` once; (b) reads that come back only after the
  cutoff: the run ends CUT_OFF, not COMPLETED; (c) a read admitted before the cutoff whose worker starts
  after it never calls the reader (admission re-checked inside the worker, just before the call).
  As built: (a) `a_reader_that_never_returns_should_end_the_run_cut_off_at_the_cutoff` (300 ms left,
  connect and read timeouts of 1 ms each so both reads are admitted, the run under 5 s, both reads
  carried forward, no decision, no further checks); (b) the existing case
  `a_read_returning_after_the_cutoff_should_never_be_acted_on` now expects CUT_OFF in place of COMPLETED
  (its counts unchanged), and `reads_coming_back_after_the_cutoff_should_end_the_run_cut_off` (the
  second of three reads returns after the cutoff: only the first decided, the third never read, two
  carried forward); (c) `a_read_whose_worker_starts_after_the_cutoff_should_never_call_the_reader` (the
  run's thread sees time left, a worker sees the cutoff passed). Red (`./gradlew test --tests
  '*ReconcileRunnerTest' -Dtest.noFailFast=true`): 21 tests, 4 failed, every one an assertion failure:
  "[the run's outcome] expected: CUT_OFF but was: COMPLETED" ((a), after waiting out the read, and (b)),
  Mockito's "Argument(s) are different! Wanted: observer.runFinished(<any>, CUT_OFF, …)" (the existing
  case) and "[rows read by a worker starting after the cutoff] Expecting empty but was: [… two hearing
  ids]" ((c)) (`9192f7c`).
- [x] T070 Green: `ReconcileRunner`: `await` takes the time left to the cutoff, stops the loop once the
  cutoff passes, counts abandoned reads as carried forward and ends CUT_OFF; the worker re-checks
  admission before calling the reader.
  As built: `await` waits `Future.get` for the time left to the cutoff on the monotonic clock; none
  left, or the wait timing out, throws `RunCutOffException` (`NO_TIME_LEFT`, a new constructor keeping
  the cause), and a read returned at or after the cutoff does the same instead of being counted and
  passed over, so the run ends CUT_OFF and pass 3's `finally` carries the open reads and the rows not
  read forward; the worker re-checks admission (`timeForRead`) just before the call and, with no time
  left, makes no read, its row carried forward and the run going on. Javadoc of the runner,
  `RunCutOffException` and `RunOutcome.CUT_OFF` say so. Green (`./gradlew test --tests
  '*ReconcileRunnerTest' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 21
  tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T071 Red: `{test}/integration/RunFenceIT.java`: a real idle-in-transaction kill (the session's
  `idle_in_transaction_session_timeout` passes inside a fenced change, then a statement runs) is reported
  `CutOff`, not `Failed` (the server's 25P03, which Spring's failed rollback on the dead connection hides
  behind 08003).
  As built: `an_idle_in_transaction_kill_should_be_cut_off_as_timed_out` (lease 3 s, margin 1 s: the
  change writes, idles 3 s past the ~2 s timeout, then writes again; `CutOff(TIMED_OUT)`, neither write
  landed). Red (`./gradlew test --tests '*RunFenceIT' -Dtest.noFailFast=true`): 16 tests, 1 failed, the
  new case, `AssertionFailedError` "[expected CutOff] expected: CutOff[reason=TIMED_OUT] but was:
  Failed[sqlState=08003]" (`e6b9d8e`).
- [x] T072 Green: `RunFence` classifies by the first failure's SQLSTATE (`TransactionSystemException
  .getApplicationException()` first, or the SQLSTATE recorded inside `attempt`).
  As built: `sqlState` reads a `TransactionSystemException`'s application exception (the failure its
  failed rollback overrode) first, and the first `SQLException` of the thrown failure's cause chain only
  when that gives none. Green (`./gradlew test --tests '*RunFenceIT' checkstyleMain pmdMain
  -Dtest.noFailFast=true`): 16 tests, 0 failed; Checkstyle and PMD (main) clean.
- [x] T073 Red: `{test}/integration/RunFenceIT.java`: a fenced change called inside an open outer
  transaction does not join it: `Done` means committed (a reader outside sees the write at once) and the
  cutoff is checked at its own commit.
  As built: seam `ReconcileConfiguration.fenceTransactions(PlatformTransactionManager)` (public, static:
  the template the fence bean is built with, so the suite runs the fence as the service builds it),
  returning a plain `TransactionTemplate`; two cases, each inside an outer transaction on the same
  manager that is rolled back: `a_change_inside_an_outer_transaction_should_commit_on_its_own` (`Done`,
  the write read at once on a connection of its own, and still there after the outer rollback) and
  `a_change_inside_an_outer_transaction_should_meet_the_cutoff_at_its_own_commit` (paused past the
  cutoff before commit: `CutOff(COMMIT_REFUSED)`, the outer transaction untouched, nothing landed). Red
  (`./gradlew test --tests '*RunFenceIT' -Dtest.noFailFast=true`): 18 tests, 2 failed, both assertion
  failures: "[the write, seen from outside while the outer transaction is open] expected: "fenced" but
  was: null" and "[expected CutOff] expected: CutOff[reason=COMMIT_REFUSED] but was: Done[value=1]"
  (`99b838f`; the second case's first red run threw the outer rollback's `TransactionSystemException`,
  so that commit catches it and asserts it after the result).
- [x] T074 Green: `ReconcileConfiguration` builds the fence's `TransactionTemplate` with
  `PROPAGATION_REQUIRES_NEW`.
  As built: `fenceTransactions` sets `PROPAGATION_REQUIRES_NEW`. The cutoff-at-commit case first came
  back `CutOff(TIMED_OUT)`: its pause past a 1 s cutoff outlasted the change's own idle timeout, so it
  now takes the scaled timings T079 gives the `BR001` case (lease 6 s, margin 2 s, `pg_sleep(2)` before
  the write, pause to the cutoff plus 800 ms); without `REQUIRES_NEW` it still fails as recorded above
  (checked by removing the line, reverted). Green (`./gradlew test --tests '*RunFenceIT' --tests
  '*ServiceStartupIT' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 29
  tests, 0 failed (18 + 11); Checkstyle and PMD (main and test) clean.
- [x] T075 Red: `{test}/scheduling/ReconcileSchedulerTest.java` and `{test}/integration/ReconcileShutdownIT.java`
  (or a case in an existing Spring IT): reconcile fires on its own one-thread scheduler (not the pipeline
  poller's), which stops with the context; closing the context mid-run stops the runner between rows
  (no new read or change starts), waits for it, and releases the lease before the pool closes; a
  `release` failure in `finally` is logged once and never hides the runner's own exception; only the
  scheduler's own context's closed event counts.
  As built: seams `ReconcileConfiguration.RECONCILE_SCHEDULER` and its nested `Scheduling` configuration
  (a plain `ThreadPoolTaskScheduler` named so, not a default candidate), a no-op `ReconcileRunner.stop()`
  and `ReconcileScheduler` made `ApplicationContextAware` (storing nothing). `ReconcileSchedulerTest`:
  `fire` names reconcile's scheduler; its own context closing stops the runner; another context's closing
  changes nothing (no stop, the firing still runs and releases); a release failing after the runner threw
  leaves the runner's failure thrown and logs the release once; a release failing after a run that ended
  is logged once at WARN and the firing ends normally. The existing closing case now gives the scheduler
  its context before the event (only that context's event counts). `ReconcileRunnerTest`: stopped during
  an orphan's change (no later change, CUT_OFF, the second slot carried forward) and during a read (no
  later read, no decision, CUT_OFF, all three rows carried forward). `ReconcileShutdownIT` (no database:
  reconcile's `Scheduling` configuration, the real scheduler and runner, a lease given once, a reader
  whose first read waits for the close, a lifecycle bean marking that the closed event has been handled,
  and a bean standing for the connection pool): closed mid-run, the run fired on a `reconcile-` thread,
  stopped after its first read with no decision, finished CUT_OFF, the close returned only after the
  lease was released, once, while the pool was still open. Red (`./gradlew test --tests
  '*ReconcileShutdownIT' --tests '*ReconcileSchedulerTest' --tests '*ReconcileRunnerTest'
  -Dtest.noFailFast=true`): 36 tests, 8 failed, every one an assertion failure: in the IT "[the thread
  the run fired on] Expecting actual: "reconcileTaskScheduler-1" to start with: "reconcile-""; in the
  scheduler test "[the scheduler fire names] expected: "reconcileTaskScheduler" but was: """, Mockito's
  "Wanted but not invoked: runner.stop()" and "Wanted but not invoked: runner.run(…)" (another context's
  event stopped the firing), "[the runner's own failure] Expecting message to be: "synthetic run" but
  was: "synthetic release"" and "[the firing ends normally] expected: null but was:
  IllegalStateException: synthetic release"; in the runner test "[the run's outcome] expected: CUT_OFF
  but was: COMPLETED" twice (`8790161`).
- [x] T076 Green: a reconcile scheduler bean of its own (one thread, shut down with the context, as 005's
  `outcomeEventSweepScheduler`), the runner checking a stop flag between rows, `ReconcileScheduler`
  comparing the event's context with its own and logging a failed release.
  As built: the `reconcileTaskScheduler` bean has one thread named `reconcile-` and is not a default
  candidate; its name is `ReconcileScheduler.TASK_SCHEDULER` (the configuration's constant refers to it,
  so `scheduling` does not depend on `config`), and `fire` names it. The scheduler's default shutdown is
  kept: on the context's closed event it stops taking tasks, and its lifecycle stop waits for the run
  under way before any bean is destroyed. `ReconcileRunner.stop()` sets a flag checked before each
  orphan's change, before each read is admitted and after each read returns, so a stop throws
  `RunCutOffException("STOPPED")` and the run ends CUT_OFF with its work carried forward.
  `ReconcileScheduler` compares the event's context with its own before stopping anything, and its
  `release` logs a failure once at WARN (`Reconcile lease release failed: failure=<type>`) and does not
  throw it (the lease lapses at its `lock_until`; `PMD.AvoidCatchingGenericException` suppressed with the
  reason in a comment). The existing closing case asserts the runner's one `stop()` and nothing else on
  it, in place of no interaction at all. plan.md (Run, lock and fence) states the scheduler as decided.
  Green (`./gradlew test --tests '*ReconcileShutdownIT' --tests '*ReconcileSchedulerTest' --tests
  '*ReconcileRunnerTest' --tests '*ServiceStartupIT' --tests '*PipelineConfigurationTest' --tests
  '*OutcomeEvent*' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 1 + 12 + 23
  + 11 + 3 tests and 005's outcome event suites (91), 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T077 Red: `{test}/integration/JdbcReconcileStoreIT.java`: a batch whose `template` is not a JSON
  array (003 FR-028 tolerates it) leaves `unconfirmed` working for every other row: that row's line count
  is null, never 0, and the run leaves it unchanged and counts it (a SHARED day is never settled as
  SHARED_ELSEWHERE for want of a count).
  As built: seams `UnconfirmedRow.templateLineCount` and `GiveUpCheckRow.templateLineCount` became
  `Integer` (null when the template is not an array). `JdbcReconcileStoreIT`:
  `unconfirmed_should_read_a_non_array_template_as_no_line_count` and
  `give_up_checks_should_read_a_non_array_template_as_no_line_count` (a batch whose template is the
  object `{"lines": []}` beside the usual ones: the read does not throw, that row's count is null and the
  others' are 1 and 2). `ReconcileRunnerTest`:
  `a_row_with_no_template_line_count_should_be_left_unchanged_and_counted` (read, not decided, carried
  forward). `ReconcileDeciderTest` (new): such a row with its targets shared is `Unchanged`; it passes on
  its first run and cannot fail until settling lands (T029), as every decision is `Unchanged` today. Red
  (`./gradlew test --tests '*JdbcReconcileStoreIT' --tests '*ReconcileRunnerTest' --tests
  '*ReconcileDeciderTest' --tests '*ReconcileHearingReaderTest' --tests '*CandidateBulkRefTest'
  -Dtest.noFailFast=true`): 79 tests, 3 failed, every one an assertion failure: "[unconfirmed still
  reads every row] expected: null but was: DataIntegrityViolationException …" and the same for
  `giveUpChecks` (PostgreSQL's "cannot get array length of a non-array"), and Mockito's "Never wanted
  here: decider.decide(UnconfirmedRow[… templateLineCount=null …])" (`cdf6f81`).
- [x] T078 Green: `JdbcReconcileStore` counts with `CASE WHEN jsonb_typeof(b.template) = 'array' THEN
  jsonb_array_length(b.template) END`; the decider leaves a null count unchanged and counted.
  As built: both reads count with that `CASE` and read the column as a nullable `Integer`; the runner
  hands a row with no count to no decision and counts it as carried forward (its read still made and
  counted); the decider's Javadoc states the rule, and its stub answers `Unchanged` for every row until
  T029. data-model.md (Columns used) says the same. Green (same command, with `checkstyleMain
  checkstyleTest pmdMain pmdTest`): 79 tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T079 Tests that cannot fail or can hang (red where the code is wrong, else pins with a mutation):
  `RunFenceIT` gains a `SingleConnectionDataSource` case showing the cutoff and the three timeouts end
  with the fenced transaction (fails if `set_config(..., false)`), `@Timeout` on the case at lines 376 to
  399, and scaled slack at lines 219 to 232 (lease 6 s, margin 2 s, `pg_sleep(2)`); `JdbcRunLockIT` lines
  210 to 229 renamed to what it shows (a skewed monotonic time) without the FR-010 claim, or pinned
  another way; `ReconcileSchedulerTest` passes its `DispatchGate` to the scheduler so "dispatch off"
  really turns dispatch off and its `never()` checks can fail; `RunFenceIT` and `JdbcRunLockIT` gain a
  same-owner, changed-`lock_until` case; `RunFenceIT` line 326 polls `pg_locks` instead of sleeping;
  `ReconcileRunnerTest` line 246 uses a latch, line 221's thread claim is asserted, and a case fails if
  `shutdownNow()` becomes `shutdown()`.
  As built, every one a pin (the code was right; none was red). `RunFenceIT`:
  `the_cutoff_and_timeouts_should_end_with_the_fenced_transaction` (a `SingleConnectionDataSource`: after a
  fenced change the same session reads `lock_timeout`, `statement_timeout` and
  `idle_in_transaction_session_timeout` `0` and the cutoff setting empty);
  `a_change_whose_lease_end_was_changed_should_be_cut_off_before_it_writes` (same owner and `locked_at`,
  `lock_until` moved a minute by SQL: `CutOff(LEASE_LOST)`, the change never run); `@Timeout(30)` on the
  lock-wait case; the `BR001` case at lease 6 s, margin 2 s, `pg_sleep(2)` and a pause to the cutoff plus
  800 ms (each slack four times what it was); the deadlock case waits by polling `pg_locks` for a lock not
  granted (every 20 ms, at most 30 s) in place of `sleep(300)`. `JdbcRunLockIT`: the instance-clock case is
  renamed `a_monotonic_time_ten_minutes_ahead_should_change_no_answer` ("A monotonic time ten minutes ahead
  changes no answer: the lease is judged on the database clock"), its acquisitions made by a lock whose
  monotonic clock reads ten minutes ahead, no FR-010 claim, every assertion kept;
  `a_release_whose_lease_end_was_changed_should_change_nothing` (same owner, `lock_until` moved: the release
  leaves it). `ReconcileSchedulerTest`: the two dispatch-gate cases build the scheduler in an
  `ApplicationContextRunner` holding the dispatch gate (answering off) beside the lease, runner and poll
  gate, so a scheduler taking the gate would get it, and `never()` / `verifyNoInteractions` can fail (the
  scheduler takes no dispatch gate, so none can be handed to it directly). `ReconcileRunnerTest`: the
  readsInFlight case's reads wait together on a latch for a fourth (300 ms, none coming), in place of a
  50 ms sleep; the read-outcomes case asserts every decision on the run's thread and no read on it;
  `a_run_ending_with_a_read_open_should_interrupt_it` (a run cut off with a read open: the read is
  interrupted within 5 s). Pins: first run (`./gradlew test --tests '*RunFenceIT' --tests '*JdbcRunLockIT'
  --tests '*ReconcileRunnerTest' --tests '*ReconcileSchedulerTest' -Dtest.noFailFast=true`) 66 tests, 0
  failed (20 + 9 + 25 + 12). Mutations (not committed, reverted with `git checkout`): `RunFence`'s four
  `set_config(…, true)` as `false`, `JdbcRunLock.release` without `lock_until` in its `WHERE`, the run's
  `shutdownNow()` as `shutdown()` and the read cap one higher (window and pool): 54 tests, 7 failed, among
  them the single-session case ("[the same session after the fenced transaction] … idle_timeout=209978ms"),
  the release case ("[lock_until after the release] expected … but was …"), the interrupt case ("[the open
  read interrupted as the run ended] Expecting value to be true but was false") and, run alone with the
  cap mutation, the readsInFlight case ("[the most reads at once] expected: 3 but was: 4"); `RunFence`'s
  lease read without `lock_until`, every read made on the run's thread (a completed future) and a scheduler
  given an `@Autowired` constructor taking the dispatch gate and consulting it: 57 tests, 10 failed, among
  them "[expected CutOff] expected: CutOff[reason=LEASE_LOST] but was: Done[value=1]", "[no read on the
  run's thread] Expecting no elements … Test worker", Mockito's "Never wanted here: dispatchGate.open()" and
  "Wanted but not invoked: runner.run(…)". The decided-on-the-run's-thread half was not mutated on its own.
  Green (`… checkstyleTest pmdTest`): 66 tests, 0 failed; Checkstyle and PMD (test) clean.
- [x] T080 Red: `{test}/cp/ReconcileHearingReaderTest.java`: a read interrupted at run end logs no
  `hearing read failed` line (as 005's `stopping()`), while a real failure still logs once.
  As built: `a_read_interrupted_at_run_end_should_write_no_line` in the `Logging` group: a share read made
  with the thread already interrupted (the stub delayed 2 s) answers `Failed`, keeps the interrupt and
  writes no 006 line; a 503 read afterwards writes exactly one. Red (`./gradlew test --tests
  '*ReconcileHearingReaderTest' -Dtest.noFailFast=true`): 42 tests, 1 failed, the new case,
  `AssertionError` "[no 006 line for a read interrupted at run end] Expecting empty but was: [[WARN] hearing
  read failed: operation=hearing.get-share-result-v2, failure=failure=reset, …]" (`28736f9`).
- [x] T081 Green: `ReconcileHearingReader` skips the failure line when the thread is interrupted.
  As built: the line is written only when the reading thread is not interrupted (the interrupt left set
  for the run to see); the class Javadoc says so. Green (`./gradlew test --tests
  '*ReconcileHearingReaderTest' checkstyleMain pmdMain -Dtest.noFailFast=true`): 42 tests, 0 failed;
  Checkstyle and PMD (main) clean.
- [x] T082 Refactor (no assertion changes; every existing test green): `HearingRecordReader` takes a small
  read key both `UnconfirmedRow` and `GiveUpCheckRow` provide (so T036 need not change the port);
  `RowDecision`'s status and failure code become enums; `UnconfirmedRow.status` is dropped;
  `JdbcReconcileStore.unconfirmed` loses its unused `runStart`; `JdbcRunLock` reads `nanoTime` before the
  acquire statement (the local cutoff errs early); the read pool gets a named `ThreadFactory`
  (`reconcile-read-`); `ReconcileRunner`'s Javadoc says no remote call runs inside a fenced change;
  `RunFence`'s Javadoc says the timeouts apply per statement and BR001 is checked on an UPDATE of the two
  tables only; `carriedForward` documented as "of the work loaded" (or the later passes' candidates
  loaded first, if simpler).
  As built: `reconcile.HearingReadKey` (bulkId, batchRef, hearingId, hearingDate, createdBy), implemented
  by `UnconfirmedRow` and `GiveUpCheckRow`, is what `HearingRecordReader.readShare` and `readDraft` take;
  `RowDecision.Settle` and `GiveUp` carry a `ReconcileStatus` (SUCCESS, SHARED_ELSEWHERE, NOT_SHARED) and
  `NotEligible` and `GiveUp` a `ReconcileFailureCode` (NOT_PERMITTED, OUTCOME_NOT_CONFIRMED, UNATTRIBUTED);
  `UnconfirmedRow.status` is gone (and the column from the query); `ReconcileStore.unconfirmed()` takes
  nothing; `JdbcRunLock.acquire` reads the monotonic clock before its statement; the read pool's threads
  are `reconcile-read-<n>`; the Javadocs of `ReconcileRunner`, `RunFence` and `RunCounts.carriedForward`
  say what the task names (`BR001` is queued by an UPDATE of `bulk_resulting_hearing` or `bulk_inflight`
  only, as V5's two triggers are `AFTER UPDATE`). plan.md's source tree names the three new types. Tests
  changed only where the signatures did (the constructors without the status, `unconfirmed()` without an
  argument, the fake readers taking the key); no assertion changed. Run (`./gradlew test --tests
  '*Reconcile*' --tests '*RunFenceIT' --tests '*JdbcRunLockIT' --tests '*CandidateBulkRefTest' --tests
  '*RunCountsTest' --tests '*ServiceStartupIT' --tests '*MigrationV5IT' checkstyleMain checkstyleTest
  pmdMain pmdTest -Dtest.noFailFast=true`): 212 tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T083 Docs: `tasks.md` names no process (the earlier review label in T010 to T021's records and the
  open points becomes "added after review, 23 Dec 2026"); T018/T019's "expire unverified give-ups past their period"
  clause moves to T035/T036 (not built here); T013b corrected in place (a missing or null `resultLines`
  makes 004's read step end TECHNICAL_FAILURE (UNREADABLE_RESPONSE), no back-off), with 004's
  `contracts/consumed-apis.md` line 15 and 006's `plan.md` line 377 ("No 004 class changes") naming this
  one exception; the green SHAs recorded (T011 `77bf89f`, T013 `f78177c`, T013b `d3e5145`, T015 `5aa66ab`,
  T017 `d3b8b7d`, T019 `fc8568c`, T021 `157ec46`) and T020's red `0126774`.
  As built: the review label in T011, T013, T013b, T015, T017, T019 and T021's records and in the open
  points reads "added after review, 23 Dec 2026" (this task's own text names it without the label); T018's
  pass list drops the expiry clause, T019's record points to T035 and T036, which now carry it; T013b's
  task text and record say TECHNICAL_FAILURE (UNREADABLE_RESPONSE) with no back-off, and the open point
  says T013b is corrected; the green commits of T011, T013, T013b, T015, T017, T019 and T021 and T020's
  red commit are recorded on those tasks. 004's `contracts/consumed-apis.md` (its opening paragraph) and
  006's plan.md ("No 004 class changes", Logging) name the one 004 change 006 makes, T013b's. Docs only,
  no red run.
- [x] T084 Full build: `./gradlew build -Dtest.noFailFast=true` green, recorded with the commit, the test
  count and the JaCoCo figures from a report regenerated on that commit.
  As built: on `c7a91a7`, `./gradlew build -Dtest.noFailFast=true` exit 0 (BUILD SUCCESSFUL in 7m 23s):
  2861 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and test) clean; the coverage check passed.
  JaCoCo report regenerated on `c7a91a7` (`./gradlew jacocoTestReport`): line 99.14% (5854 of 5905),
  branch 95.75% (2570 of 2684). No flaky retry was needed.

- [x] T085 Red: `{test}/reconcile/ReconcileRunnerTest.java`: a row whose batch template is not a JSON array
  (no line count, T077) is never settled, given up or marked NOT_ELIGIBLE, so it would stay UNCONFIRMED
  unseen: each run that reads it writes one ERROR line naming its batch reference (bulkId, or `batchRef`
  where 003 FR-033a withholds it) and the column, as 003 FR-028 names a corrupted batch, and no stored
  value (dev team decision, 24 Dec 2026, as the option that changes no decision: T077's rule stands).
  As built: `a_row_with_no_template_line_count_should_write_one_error_line_naming_its_batch` (two rows,
  the second with a `batchRef` and no count: exactly one ERROR line, "Reconcile row left unchanged: the
  stored batch template is not a JSON array: batch=<batchRef>, column=bulk_resulting.template"). Red
  (`./gradlew test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`): 26 tests, 1 failed, the new
  case, `AssertionError` "[one ERROR line for the row with no line count] Expected size: 1 but was: 0"
  (`00565c8`).
- [x] T086 Green: `ReconcileRunner` writes that line where it holds the row back (its Javadoc says so);
  plan.md (Logging) gains the line and the reason, data-model.md (Columns used) points to it. Green
  (`./gradlew test --tests '*ReconcileRunnerTest' checkstyleMain checkstyleTest pmdMain pmdTest
  -Dtest.noFailFast=true`): 26 tests, 0 failed; Checkstyle and PMD (main and test) clean (`e8ca2cf`).
- [x] T087 Red: `{test}/scheduling/ReconcileSchedulerTest.java`: a failed lease release is never
  swallowed (constitution Principle IV), replacing T076's logged-and-not-thrown release (decided in
  review, 24 Dec 2026): after a run that ended it is thrown, with no line of the scheduler's own (the
  task scheduler records what a firing throws, and the lease lapses at its `lock_until`); after a run
  that threw it is logged once at WARN and added to the run's failure as suppressed, the run's failure
  thrown on. As built: the case for a run that ended is renamed
  `a_failed_release_after_a_run_that_ended_should_be_thrown` (it expects the release's failure thrown and
  no release line, in place of a normal end and one WARN line); the case for a run that threw also
  asserts the release's failure as the one suppressed. Red (`./gradlew test --tests
  '*ReconcileSchedulerTest' -Dtest.noFailFast=true`): 12 tests, 2 failed, both assertion failures:
  "[the release's failure, thrown] Expecting actual not to be null" and "[the release's failure, added
  to the runner's] Expected size: 1 but was: 0" (`7c40b1b`).
- [x] T088 Green: `ReconcileScheduler.fire` runs under the lease and releases it after: a run that ended
  releases plainly (a failure thrown); a run that threw (any `Throwable`) is still released, a failed
  release logged once (`Reconcile lease release failed: failure=<type>`) and added to the run's failure
  with `addSuppressed`, which is thrown on (`PMD.AvoidCatchingGenericException` suppressed on both
  methods, each with its reason in a comment). plan.md (Run, lock and fence) states the rule. Green
  (`./gradlew test --tests '*ReconcileSchedulerTest' --tests '*ReconcileShutdownIT' checkstyleMain
  checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 12 + 1 tests, 0 failed; Checkstyle and PMD
  (main and test) clean (`d8144c2`).
- [x] T089 Pin: `{test}/integration/JdbcRunLockIT.java`: the lease's `acquiredNanos` is the monotonic time
  read before the acquiring statement (T082 moved the read there, so the local cutoff errs early).
  As built: `the_monotonic_time_should_be_read_before_the_acquiring_statement` (a monotonic clock
  answering 1,000 while no live lease row exists and 2,000,000,000 once the statement has committed one:
  the lease carries 1,000). Pin: first run (`./gradlew test --tests '*JdbcRunLockIT' checkstyleTest
  pmdTest -Dtest.noFailFast=true`) 10 tests, 0 failed. Mutation: the read moved into the row mapper,
  after the statement (not committed, reverted with `git checkout`): 10 tests, 1 failed, the new case,
  `AssertionFailedError` "[the monotonic time read before the statement] expected: 1000L but was:
  2000000000L" (`5d77d4c`).
- [x] T090 Pins: `ReconcileRunnerTest`'s read-outcomes case asserts every read on a `reconcile-read-`
  thread; `the_cutoff_passing_before_the_wait_for_a_read_should_end_the_run_cut_off` (the run's thread
  sees time left when it admits the read and the cutoff passed when it comes to wait: CUT_OFF, no
  decision, the read carried forward); `RunFenceIT`
  `the_first_sql_state_in_the_cause_chain_should_classify_the_failure` (`23505` above a `40P01`:
  `Failed(23505)`, one attempt, nothing landed); `SchemaEnumsIT`
  `the_hearing_status_check_should_admit_every_status_reconcile_writes` (`ReconcileStatus`' values inside
  `bulk_resulting_hearing_status_check`; `failure_code` has no CHECK, so `ReconcileFailureCode` is pinned
  by the decider cases of T029, T033 and T041). Pins: first runs (`./gradlew test --tests
  '*ReconcileRunnerTest' checkstyleTest pmdTest -Dtest.noFailFast=true`: 27 tests, 0 failed; `./gradlew
  test --tests '*RunFenceIT' --tests '*SchemaEnumsIT' checkstyleTest pmdTest -Dtest.noFailFast=true`: 21
  + 6 tests, 0 failed). Mutations (not committed, reverted with `git checkout`): the read pool named
  `reconcile-pool-` and, together, the wait's no-time-left guard removed: 27 tests, 1 failed, the
  read-outcomes case ("[every read on the run's named read pool] … to start with: "reconcile-read-"");
  the guard's removal alone fails nothing, as `Future.get` with no time left times out and a read already
  returned meets `act`'s own cutoff check, so the new case pins the outcome, not the guard; the cause-chain
  loop without `sqlState == null` and a fourth `ReconcileStatus` value: 27 tests, 2 failed, "expected:
  Failed[sqlState=23505] but was: Failed[sqlState=40P01]" and "… could not find the following
  element(s): ["NOT_A_STATUS"]" (`b234dad`, `cc86981`).
- [x] T091 Docs: T029's red run also records T077's decider case (a row with no line count and its
  targets shared is `Unchanged`) failing under a decider that settles regardless of the count (a mutation,
  reverted), since it could not fail before settling landed. Docs only, no red run.
- [x] T092 Full build after T085 to T091: on `5cf5bc8`, `./gradlew build -Dtest.noFailFast=true` exit 0
  (BUILD SUCCESSFUL in 7m 53s): 2866 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and test) clean;
  the coverage check passed. No flaky retry was needed.
- [x] T093 Full build of User Story 1 (T022 to T028) after PR #43's and #44's review fixes were merged
  in at `e891df1`. Each task's record was checked against the code as merged: the reader's read key, the
  decision enums, `unconfirmed()` without a run start, reconcile's own task scheduler and the fence's
  `PROPAGATION_REQUIRES_NEW` leave the expired-wait rule, `moveToUnconfirmed` (its own transaction, outside
  the fence, never setting `bulkresulting.run_cutoff`), the two beans behind 004's ports and the three
  ITs as recorded; nothing was stale, so no code changed. On `e891df1`, `./gradlew build
  -Dtest.noFailFast=true` exit 0 (BUILD SUCCESSFUL in 8m 19s): 2898 tests, 0 failed, 0 skipped;
  Checkstyle and PMD (main and test) clean; the coverage check passed. The JaCoCo report regenerated on
  the same commit (`./gradlew jacocoTestReport`, which reran the suite: 2898 tests, 0 failed): line
  99.23 % (5919 of 5965), branch 95.80 % (2598 of 2712). No flaky retry was needed. `BulkJourneyIT` still
  runs dispatch `unguarded` (T054 switches it); dispatch `on` is startable with 005's source active, as
  `ReconcileWiringIT` shows.
- [x] T094 [US1] Pins on T025's move, dev team decision, 24 Dec 2026 (`{test}/integration/ExpiredWaitIT.java`,
  `CompareAndSet`; expected green, as each pins built behaviour; each mutation below reverted). T024's
  case of a stale version, another claim and an unknown row is split into one case each (`3f5eb59`). Added
  (`c820015`), the move started on its own thread while a session of the test's holds a lock: the row
  repointed to another slot while the move waits on its slot lock is lost on the row's re-check, nothing
  written and the slot first read still held; a claim taken over in the same wait is lost on the
  compare-and-set's `claim_token`; a move that waits on the row lock while the test's session, holding the
  row, then asks for the slot is ended by the database as the deadlock's victim and answers `false`,
  nothing written. Also: a slot release that changes no slot (a test trigger skipping the release) throws
  `IllegalStateException` "A slot release changed 0 rows" with the row's write rolled back and the slot
  held; a statement running past a 2 s processing deadline (a test trigger sleeping on the move's update)
  is answered `false`, nothing written. Pins (`./gradlew test --tests '*ExpiredWaitIT$CompareAndSet'
  -Dtest.noFailFast=true`): 11 tests, 0 failed. Mutations (same command), each failing exactly one case
  unless stated: the row re-check always true fails the repointed row ("[lost on the row's re-check]
  Expecting value to be false but was true"); `row_version` dropped from the compare-and-set fails the
  stale version; `claim_token` dropped from it fails the claim taken over (the case of another claim still
  passes, as the first read also matches the claim); the slot lock always true fails the slot cleared
  under the row ("A slot release changed 0 rows") and both cases that wait on the slot lock (no wait to
  see); the release check never failing fails the release that changes no slot. The catch narrowed to
  `PessimisticLockingFailureException` fails the statement past its deadline and the lost move waiting on
  the row lock (`PipelineRunException`): both end as `QueryTimeoutException`, as `statement_timeout`,
  counted from the statement's start, is met before the equal `lock_timeout`; narrowed to
  `QueryTimeoutException` it fails the deadlock victim (`PessimisticLockingFailureException`, "deadlock
  detected"). The wider catch is kept, as a deadlock's victim has written nothing and 004 ends its run as
  on any lost write; its log line now names a lock or statement bound, not only the deadline
  (`01edeef`). plan.md, Expired waits, now says a lost move leaves 004's claim to expire, as 004's
  `PipelineWorker` does and T024 pins (`50e357e`). One branch of the re-check stays unreached: the row
  gone between the first read and its lock, which no write path allows while the row holds its slot.
  Full build on `50e357e`: `./gradlew build -Dtest.noFailFast=true` exit 0 (BUILD SUCCESSFUL in 8m 11s):
  2905 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and test) clean; the coverage check passed.
  The JaCoCo report regenerated on the same commit (`./gradlew jacocoTestReport -Dtest.noFailFast=true`,
  which reran the suite: 2905 tests, 0 failed): line 99.25 % (5920 of 5965), branch 95.91 % (2601 of
  2712). No flaky retry was needed.
- [x] T095 Full build of User Story 2 (T029 to T032). On `877dd5b`, `./gradlew build -Dtest.noFailFast=true`
  exit 0 (BUILD SUCCESSFUL in 7m 35s): 2876 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and test)
  clean; the coverage check passed. The count is below T094's 2905 because PR #45, merged in at `37cbd42`,
  removed 004's access re-check and its suites (`PermissionSweepIT`, `AccessRecheckTest` and cases in
  others); User Story 2 adds 34. The JaCoCo report regenerated on the same commit (`./gradlew
  jacocoTestReport -Dtest.noFailFast=true`, which reran the suite: 2876 tests, 0 failed): line 99.30 %
  (5851 of 5892), branch 95.81 % (2559 of 2671). No flaky retry was needed. 005's `BulkJourneyIT` is
  unchanged (T054 switches its dispatch).
- [x] T096 [US2] Pins on T032's settle, dev team decision, 24 Dec 2026 (`{test}/integration/ReconcileSettleIT.java`;
  expected green, as each pins built behaviour; each mutation below reverted). The store's `settle` is called
  directly under a lease from `JdbcRunLock`: the lease taken over before the change (`locked_by` changed) is
  `RunCutOffException` "Reconcile change cut off: LEASE_LOST"; a change the database refuses (a test trigger
  raising `P0001` on the row's update) is `RunFailedException` "Reconcile change failed: sqlState=P0001";
  in both the row and the batch are unchanged. Also: SHARED_ELSEWHERE from shared lines naming no sharer
  (a run) writes `shared_by` NULL and `shared_at` the day; a `Settle` with no sharer or shared time writes
  both NULL (the store's null guard on the shared time is defensive, as the decider always gives a shared
  day, and says so); `Unchanged` and `Resume` are refused with `IllegalArgumentException` before any
  change, nothing written; each applied settle tells 004's `PipelineObserver.batchRolledUp` once with the
  roll-ups before and after (a batch's last row COMPLETED; a batch with a row still waiting stays
  IN_PROGRESS, its done count 0 to 1, so it is told too, as 004 tells the hook of any roll-up change), and a
  lost settle tells it nothing (`fb0ef7b`). Pins (`./gradlew test --tests '*ReconcileSettleIT'
  checkstyleTest pmdTest -Dtest.noFailFast=true`): 18 tests, 0 failed; Checkstyle and PMD (test) clean.
  Mutations (`./gradlew test --tests '*ReconcileSettleIT' -Dtest.noFailFast=true`, each failing exactly
  one case): `Fenced.CutOff` mapped to `false` fails the lost lease ("Expecting code to raise a
  throwable"); `Fenced.Failed` mapped to `false` fails the refused change (the same message); the null
  guard on the shared time dropped fails the settle with none (`NullPointerException: instant`); the roll-up
  told `NoOpPipelineObserver` in place of the store's hook fails the hook case ("Expecting actual: [] to
  contain exactly …").
- [x] T097 [US3] Pins on T038's give-up, check, correction and expiry ended by the fence, dev team decision,
  24 Dec 2026 (`{test}/integration/ReconcileGiveUpIT.java`; expected green, as each pins built behaviour; each
  mutation below reverted). Each write is called directly under a lease from `JdbcRunLock`: with the lease
  taken over before the change (`locked_by` changed), the give-up, check, correction and expiry each throw
  `RunCutOffException` "Reconcile change cut off: LEASE_LOST"; with the database refusing the batch's
  roll-up (a test trigger raising `P0001` on `bulk_resulting`'s update), the give-up and correction each
  throw `RunFailedException` "Reconcile change failed: sqlState=P0001", and with it refusing the row's
  update, the check and expiry do too. In both cases the UNCONFIRMED row and the give-up are unchanged,
  the batch is not rolled up, no hook call is made and no `hearing given up`, `give-up corrected` or
  `give-up unverified at period end` line is written. The two lost compare-and-set pins of T038 now also
  check that a lost give-up, check, correction or expiry writes none of those lines. `RunCounts`' Javadoc
  now says a check made counts its read, so a check whose write is lost or ended by the fence is counted
  there and as carried forward; and the expiry's constant OUTCOME_NOT_CONFIRMED is explained where it is
  sent (only a NOT_SHARED give-up writes the check state, and its one code is OUTCOME_NOT_CONFIRMED); no
  behaviour changed. Pins (`./gradlew test --tests '*ReconcileGiveUpIT' checkstyleTest pmdTest --continue
  -Dtest.noFailFast=true`): 15 tests, 0 failed; Checkstyle and PMD (test) clean (`7650b25`, `1fad6c5`).
  Mutations (`./gradlew test --tests '*ReconcileGiveUpIT' -Dtest.noFailFast=true`): `Fenced.CutOff` mapped
  to `false` fails the lease case only ("Expecting code to raise a throwable"); `Fenced.Failed` mapped to
  `false` fails the refused case only (the same message); the give-up's hook call moved before its roll-up
  fails the refused case only ("[no give-up hook call] Expecting empty"); the give-up and expiry lines
  written whether or not the change was made fail the two lost compare-and-set pins only ("[no give-up,
  correction or expiry line]"). Full build on `33e0d0c` (`./gradlew build -Dtest.noFailFast=true`): exit 0
  (BUILD SUCCESSFUL in 8m 53s), 2931 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and test) clean;
  the coverage check passed. The JaCoCo report regenerated from that build's `test.exec` (`./gradlew
  jacocoTestReport`): line 99.37 % (6012 of 6050), branch 95.91 % (2650 of 2763); in `JdbcReconcileStore`
  every line of `giveUp`, `recordCheck`, `correct`, `expire`, `giveUpChecks` and `expiredGiveUps` is
  covered. No flaky retry was needed.
- [x] T098 [US3] Pins on T036's runner and T038's lines, dev team decision, 24 Dec 2026 (expected green, as each
  pins built behaviour; each mutation below reverted). `ReconcileRunnerTest.ReservedChecks`: an expiry whose
  compare-and-set is lost to a late success is counted carried forward, not expired (two expired give-ups, one
  expiry made and one lost: expired 1, carried forward 1, no read); and a check the decider answers with
  anything but a check outcome throws `IllegalStateException` "A give-up check decided no check outcome", the
  run ends FAILED once with the check made and its row carried forward, and nothing is written.
  `ReconcileGiveUpIT`: a give-up, check, correction and expiry, each under its own short lease (6 s, margin
  2 s) over a store whose fence holds the commit until 800 ms past the cutoff after the change's last
  statement (most of the wait spent in `pg_sleep` so the idle wait stays inside the idle-in-transaction
  timeout), each throw `RunCutOffException` "Reconcile change cut off: COMMIT_REFUSED" (`BR001`); the
  UNCONFIRMED row, the give-up and the batch are unchanged and no `hearing given up`, `give-up corrected` or
  `give-up unverified at period end` line is written. Hook calls are not asserted there: the hooks are told
  inside the transaction whose commit is refused, and the hook bean defers what it is told until the commit
  (007). Pins (`./gradlew test --tests '*ReconcileRunnerTest' --tests '*ReconcileGiveUpIT' checkstyleTest
  pmdTest --continue -Dtest.noFailFast=true`): `ReconcileRunnerTest` 43 tests and `ReconcileGiveUpIT` 16 tests,
  0 failed; Checkstyle and PMD (test) clean (`e39c907`, `e36980d`). Mutations: in the runner, a lost expiry
  counted expired fails the lost-expiry case only ("expected: RunCounts[… expired=1, carriedForward=1 …] but
  was: RunCounts[… expired=2, carriedForward=0 …]"), and the guard returning in place of throwing fails the
  no-check-outcome case only ("Expecting code to raise a throwable") (`./gradlew test --tests
  '*ReconcileRunnerTest' -Dtest.noFailFast=true`: 43 tests, 2 failed with both mutations in); in the store
  (`./gradlew test --tests '*ReconcileGiveUpIT' -Dtest.noFailFast=true`), the `hearing given up`,
  `give-up corrected` or `give-up unverified at period end` line moved, one at a time, inside its fenced
  change after its last statement fails the commit-refused case each time ("[no give-up, correction or
  expiry line]"), and also the case that checks that line's fields, as the moved line carried the batch and
  hearing fields only. Full build on `e36980d` (`./gradlew build -Dtest.noFailFast=true`): exit 0 (BUILD
  SUCCESSFUL in 8m 44s), 2934 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and test) clean; the
  coverage check passed. The JaCoCo report (`./gradlew jacocoTestReport`, which ran the suite again on
  `e36980d`, green): line 99.40 % (6014 of 6050), branch 96.02 % (2653 of 2763); in `ReconcileRunner` the
  lost-expiry branch and the no-check-outcome guard are covered. No flaky retry was needed.
- [x] T098a [US3] Merge of User Story 2's branch (`dde2b99`, carrying PR #44's second-review fixes and the
  reviews of PRs #46 and #48) at `deea565`. Conflicts in `JdbcReconcileStore` and `ReconcileRunner` were
  resolved by keeping User Story 3's passes and shared read window and adding the merged rules to them:
  each pass looks for a stop first; a store query that returns at or after the cutoff ends the run CUT_OFF
  with what it loaded carried forward; a read whose worker found no time ends the run CUT_OFF; the window
  waits in slices and checks the cutoff before it counts a read; FR-012's refused-as-failed count applies to
  an UNCONFIRMED row parked ALL_TARGETS_SHARED_PENDING, not to a give-up check. In `JdbcReconcileStore`,
  `BULK_ID` and `HEARING_ID` are the column names and User Story 3's parameter and log-field uses take
  `BULK_ID_PARAM` and `HEARING_ID_PARAM` (git merged those lines without a conflict, with the wrong
  meaning); `ReconcileGiveUpIT` passes the move's idle limit. Red on the merge before its fix (`./gradlew test
  --tests '*Reconcile*' --tests '*ExpiredWaitIT' --tests '*JdbcReconcileStore*' --tests '*PipelineQueryHttp*'
  -Dtest.noFailFast=true`): 336 tests, 2 failed, "The reserved checks' query returning after the cutoff" and
  "The further checks' query returning after the cutoff", each expecting the loaded checks carried forward
  but "carriedForward=0": the checks pass cut off on its empty expiry list before counting them. Fixed in the
  merge: the checks pass carries forward every check it loaded when the query returned at or after the
  cutoff. Green (`--tests '*ReconcileRunnerTest' --tests '*ReconcileGiveUpIT'`): 73 tests, 0 failed. Full
  build on `deea565`: `./gradlew build -Dtest.noFailFast=true` exit 0: 2985 tests, 0 failed, 0 skipped;
  Checkstyle and PMD (main and test) clean; the coverage check passed. JaCoCo report regenerated on
  `deea565` from that build's data (`./gradlew jacocoTestReport -x test`): line 99.43% (6079 of 6114), branch
  96.02% (2680 of 2791). No flaky retry was needed.

## Phase 12: Second review of PR #44 (24 Dec 2026)

**Goal**: a run that is stopped, interrupted or out of time ends CUT_OFF promptly, releases its lease
while the pool is open, and records no false hearing failure; plan.md 134 to 137 holds at any setting.

- [x] T092a Red: `{test}/reconcile/ReconcileRunnerTest.java` and `{test}/integration/ReconcileShutdownIT.java`:
  `stop()` called while a read is still unanswered (the read released only after the run has ended, never
  from `stop()` itself) ends the run promptly CUT_OFF (reason STOPPED), well before the read timeout or the
  cutoff; the lease is released before the scheduler's pool closes. `stopping` is checked at the start of
  each pass and in the read worker before it calls the reader.
  As built: `ReconcileRunnerTest` gains five cases: stopped from another thread while the first of two reads
  is unanswered (the read answers only when interrupted or after 10 s): CUT_OFF in under 5 s, no decision,
  the open read and the unread row carried forward; a runner stopped before its run starts no pass (the store
  never asked); stopped during pass 2's query, pass 3's rows are never loaded and pass 4 never starts;
  stopped during the last row's decision, pass 4 never starts; stopped inside the worker's own admission
  check, the reader is never called. `ReconcileShutdownIT` no longer has a lifecycle bean that answers the
  read: the read waits until `runFinished` is called (or its worker is interrupted), and the close must
  return in under 5 s, the lease released while the pool is open. Red (`./gradlew test --tests
  '*ReconcileRunnerTest' --tests '*ReconcileShutdownIT' -Dtest.noFailFast=true`): 33 tests, 6 failed, every
  one an assertion failure: "[the run ended soon after the stop, not when the read came back] Expecting
  actual: 10.008S to be less than: 5S"; "[the close, well before the read timeout and the cutoff] Expecting
  actual: 10.04S to be less than: 5S" (the run interrupted at the phase timeout and thrown as "The
  reconcile run was interrupted"); three "[the run's outcome] expected: CUT_OFF but was: COMPLETED" (stopped
  before the run, during pass 2, during the last decision); "[rows read after the stop] Expecting empty but
  was: [a0000000-…-000000000001]" (`e5f836d`).
- [x] T092b Green: `stop()` wakes a run waiting on a read (cancel its open futures, or `reads.shutdownNow()`,
  or wait in short slices checking `stopping`); `ReconcileConfiguration`'s Javadoc and plan.md 134 to 137
  ("the scheduler's stop waits for that run…") hold.
  As built: the run waits on a read in slices of at most 100 ms, looking for a stop before each; the time
  left shrinks by each slice waited and never stays above what the monotonic clock shows, and the
  `left <= 0` guard at the top of each slice is the wait's only way out at the cutoff. Each pass starts by
  looking for a stop, and a read's worker makes no read once the run is stopped (its row carried forward).
  `stop()` itself only sets the flag: no read is cancelled or interrupted from it, and the read pool is still
  closed with `shutdownNow()` as the run ends (T079). A checked read failure is wrapped in a helper, as PMD
  forbids building it inside the wait's loop. The Javadocs of `ReconcileRunner`, `ReconcileScheduler` and
  `ReconcileConfiguration.Scheduling` and plan.md (Run, lock and fence) say the stop wakes the wait. Green
  (`./gradlew test --tests '*ReconcileRunnerTest' --tests '*ReconcileShutdownIT' --tests
  '*ReconcileSchedulerTest' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 32 + 1 +
  12 tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T092c Red then green: an interrupt while waiting on a read ends the run CUT_OFF with the interrupt flag
  kept, not FAILED (`ReconcileRunner` 258 to 260); `ReconcileRunnerTest` 628 to 645, which pins FAILED, is
  changed to expect CUT_OFF, as this review asks.
  As built: the case is renamed `an_interrupted_wait_should_end_the_run_cut_off_and_keep_the_interrupt` and
  expects nothing thrown, the interrupt kept and `runFinished(CUT_OFF)` with both open reads carried forward,
  in place of the `IllegalStateException` and FAILED; the review of PR #44 asks for this change (the only
  interrupter is the task scheduler's `shutdownNow()` at close), so it is not a loosening. Red (`./gradlew
  test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`): 32 tests, 1 failed, this case,
  `AssertionFailedError` "[nothing thrown: the run was stopped, not failed] expected: null but was:
  java.lang.IllegalStateException: The reconcile run was interrupted" (`4e2bf65`). Green: an
  `InterruptedException` in the wait re-sets the interrupt and throws `RunCutOffException(STOPPED)`; the
  Javadocs of `ReconcileRunner`, `RunOutcome.CUT_OFF` and `RunCutOffException` say so (`./gradlew test --tests
  '*ReconcileRunnerTest' --tests '*ReconcileShutdownIT' --tests '*ReconcileSchedulerTest' checkstyleMain
  checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 32 + 1 + 12 tests, 0 failed; Checkstyle and PMD
  (main and test) clean.
- [x] T092d Red then green: a read that throws after the cutoff, or after `stop()`, is checked against the
  cutoff and `stopping` before the `ExecutionException` branch, and ends CUT_OFF, not FAILED.
  As built: two `ReconcileRunnerTest` cases, a read that throws an `IllegalStateException` once the run's
  thread is waiting on it, having first moved the clock past the cutoff, or having first stopped the
  runner: nothing thrown, no decision, `runFinished(CUT_OFF)` with the row carried forward. Red (`./gradlew
  test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`): 34 tests, 2 failed, both
  `AssertionFailedError` "[nothing thrown: the read ended after the cutoff] expected: null but was:
  java.lang.IllegalStateException: synthetic" and the same after the stop (`e9869b9`). Green: the wait's
  `ExecutionException` branch looks first for the cutoff passed and for a stop, each ending the run CUT_OFF,
  and only then throws the read's failure on (`./gradlew test --tests '*ReconcileRunnerTest' checkstyleMain
  checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 34 tests, 0 failed; Checkstyle and PMD (main and
  test) clean.
- [x] T092e Red then green: `act()` checks the cutoff before counting `readsFailed` or `readsRefused`, so a late
  read is counted only as carried forward.
  As built: two `ReconcileRunnerTest` cases, a read answering `Failed("status=503")` or `Refused(403)` while
  the run's thread waits on it, having first moved the clock past the cutoff: CUT_OFF, no decision, counts
  with the row carried forward and no failed or refused read. Red (`./gradlew test --tests
  '*ReconcileRunnerTest' -Dtest.noFailFast=true`): 36 tests, 2 failed, both `AssertionFailedError` "[the
  late read counted only as carried forward] expected: RunCounts[… carriedForward=1, … readsFailed=0,
  readsRefused=0] but was: RunCounts[… carriedForward=1, … readsFailed=1, readsRefused=0]" (and
  `readsRefused=1` for the refused read) (`e6f71ac`). Green: `act()` looks for the cutoff passed first, then
  counts the failed or refused read (`./gradlew test --tests '*ReconcileRunnerTest' checkstyleMain
  checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 36 tests, 0 failed; Checkstyle and PMD (main and
  test) clean.
- [x] T092f Red then green, or Docs: a run whose worker found no time, or whose store query returned after the
  cutoff, ends CUT_OFF; or, if that changes an outcome another task pins, `RunOutcome.COMPLETED`'s Javadoc
  says so instead.
  As built (built, not documented instead: no other task pins COMPLETED for either case; the pinned
  COMPLETED cases, a run whose own admission finds too little time for one more read before the cutoff,
  T018's, stand): `a_read_whose_worker_starts_after_the_cutoff_should_never_call_the_reader` now expects
  `runFinished(CUT_OFF)` and pass 4 never started, in place of any outcome (an exact expectation); four new
  cases, each store query (the taken slots, the reserved checks, the UNCONFIRMED rows, the further checks)
  answering after moving the clock past the cutoff: CUT_OFF, no change, read or later query, the work it
  returned carried forward. Red (`./gradlew test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`): 40
  tests, 5 failed, every one an assertion failure: Mockito's `NeverWantedButInvoked` "store.giveUpChecks(…,
  50)" for the worker case and "[the run's outcome] expected: CUT_OFF but was: COMPLETED" for each query
  (`0d977b2`). Correction: at `0d977b2` the further checks' case failed on Mockito's strict stubbing (pass 2's
  query had no stub of its own), not on its assertion; the green commit stubs pass 2's query with no checks,
  and the same red command, run on that test source against `0d977b2`'s production code, gives 40 tests, 5
  failed, the four query cases each "[the run's outcome] expected: CUT_OFF but was: COMPLETED" and the
  worker case `NeverWantedButInvoked`. Green: each pass looks for the cutoff passed once its store query has
  returned (pass 1 and 3 inside the `try` whose `finally` counts what was loaded, pass 2 and 4 after counting
  their checks); a read whose worker made no read ends the run CUT_OFF (NO_TIME_LEFT) in place of carrying
  that row and going on; `RunOutcome.COMPLETED`'s Javadoc says a run whose own admission finds too little
  time for one more read before the cutoff completes, and `CUT_OFF`'s and `ReconcileRunner`'s say the rest.
  The fake clock of `the_cutoff_passing_before_the_wait_for_a_read_should_end_the_run_cut_off` (T090) counted
  the run thread's readings and showed the cutoff passed from the second; pass 1 now reads the clock first,
  so it shows the cutoff passed once the read's worker has started (same outcome, no decision and the counts
  asserted, no assertion changed). Green (`./gradlew test --tests '*ReconcileRunnerTest' --tests
  '*ReconcileShutdownIT' --tests '*ReconcileSchedulerTest' checkstyleMain checkstyleTest pmdMain pmdTest
  -Dtest.noFailFast=true`): 40 + 1 + 12 tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T092g A cut-off or stopped read records no false hearing failure: no "Dependency hearing query failed …
  reset" line and no unavailable `attemptEnded` from 004's `PipelineQueryHttp` (133 to 143) for a read 006
  abandoned. No 004 class changes: if this needs one, or needs T079's `shutdownNow()` pin changed, it is an
  open point, not built.
  As built (dev team decision, 25 Dec 2026: option (a); a 004 class change approved for this task): the
  false lines came from the interrupt the read pool's `shutdownNow()` gives an abandoned read as the run
  ends (T079's pin, unchanged): the JDK client failed the call and 004's `PipelineQueryHttp.get` logged its
  WARN line and called `attemptEnded` as unavailable before 006 saw anything. `PipelineQueryHttp.get` now
  writes no line and calls no `attemptEnded` for a failed call whose thread is interrupted (the rule
  `ReconcileHearingReader` already applies to its own line, T081); it returns the same `QueryResult` as
  before and leaves the interrupt flag set. An uninterrupted failure still logs once and records its
  attempt; a used answer still records its attempt. New `{test}/cp/PipelineQueryHttpTest.java`: a call
  interrupted while its answer is delayed and a call on a thread already interrupted (each
  `Unavailable`, the flag kept, no line, no call to the hook), and pins of an uninterrupted 503 and reset
  (one WARN line, one attempt each) and a used answer (one attempt, no line). `ReconcileHearingReaderTest`
  gains `a_read_abandoned_at_run_end_should_record_no_attempt_and_write_no_004_line` (the read on a
  one-thread pool closed with `shutdownNow()` while hearing has not answered: a failed read, no 004 or 006
  line, no call to the hook; then a real 503: one line of each and one attempt). Docs: 004 plan.md (source
  tree, `PipelineQueryHttp`; Hooks, `attemptEnded`), 006 plan.md (Logging, Technical context) and
  contracts/consumed-apis.md, 007 contracts/hook-calls.md (`attemptEnded` row) name the rule; 004's
  spec.md says nothing of the transport's line (FR-043 limits only its fields).
  Red (`./gradlew test --tests '*PipelineQueryHttpTest' --tests '*ReconcileHearingReaderTest'
  checkstyleTest pmdTest -Dtest.noFailFast=true`): 48 tests, 3 failed, every one an assertion failure: "[no
  failure line for a call interrupted as its caller stops] Expecting empty but was: [[WARN] Dependency
  synthetic query failed: Unavailable[detail=failure=reset] after 212 ms]", the same for a call on a thread
  already interrupted ("… after 0 ms"), and "[no 004 or 006 line for a read abandoned as the run ends]
  Expecting empty but was: [[WARN] Dependency hearing query failed: Unavailable[detail=failure=reset] after
  107 ms]"; Checkstyle and PMD (test) clean (`cb891d4`). Green (`./gradlew test --tests
  '*PipelineQueryHttpTest' --tests '*ReconcileHearingReaderTest' --tests '*HearingReadClientTest'
  checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 5 + 43 + 48 tests, 0 failed;
  Checkstyle and PMD (main and test) clean.
  Pins of the guard's two halves (`13ef696`, no production change): a used answer whose read function
  interrupts its thread still records one SUCCESS attempt (status 200) and writes no line, the flag kept;
  an unreadable 2xx whose read function interrupts its thread writes no line and records no attempt, the
  same rule as a call with no answer (option (a) applies to every failed result, answered or not, as
  `ReconcileHearingReader`'s own line does; the Javadoc and 004 plan.md say so). As written (`./gradlew test
  --tests '*PipelineQueryHttpTest' checkstyleTest pmdTest -Dtest.noFailFast=true`): 7 tests, 0 failed;
  Checkstyle and PMD (test) clean. Mutations (not committed, reverted with `git checkout`): the guard
  without its `!failed ||` half: 7 tests, 1 failed, the used answer's case, "Wanted but not invoked:
  callObserver.attemptEnded(…) Actually, there were zero interactions with this mock."; the guard narrowed
  to a call with no answer (`!failed || !(answered.isEmpty() && …isInterrupted())`): 7 tests, 1 failed, the
  answered failure's case, "Expecting empty but was: [[WARN] Dependency synthetic query failed:
  Unreadable[] after 16 ms]".
- [x] T092h Tests: `ReconcileShutdownIT` no longer releases the read from `ClosingSignal.stop()`, so it fails
  if `stop()` cannot wake the wait; `ReconcileRunnerTest` 405 to 420 fails without the `left <= 0` guard
  (each shown by a reverted mutation where it passes as written).
  As built: `ReconcileShutdownIT`'s read waits for `runFinished` since T092a (no lifecycle bean answers it).
  `the_cutoff_passing_before_the_wait_for_a_read_should_end_the_run_cut_off`'s read now answers only when
  interrupted or after 10 s, and the run must end in under 5 s (its display name says CUT_OFF at once);
  with a read that answered at once the wait's later checks reached the same outcome, so the guard was not
  shown. As written (`./gradlew test --tests '*ReconcileRunnerTest' --tests '*ReconcileShutdownIT'
  checkstyleTest pmdTest -Dtest.noFailFast=true`): 40 + 1 tests, 0 failed; Checkstyle and PMD (test) clean.
  Mutations (not committed, reverted with `git checkout`): the wait's `left <= 0` guard removed: 40 tests, 3
  failed, this case "[no wait on the read once the cutoff has passed] Expecting actual: 10.004S to be less
  than: 5S", and T069's never-returning reader and T079's interrupted read, each "[the run's outcome]
  expected: CUT_OFF but was: COMPLETED"; the wait's look for a stop removed: 41 tests, 2 failed, "[the run
  ended soon after the stop, not when the read came back] Expecting actual: 10.008S to be less than: 5S" and
  `ReconcileShutdownIT`'s "[the close, well before the read timeout and the cutoff] Expecting actual: 10.02S
  to be less than: 5S".
- [x] T092i Docs: `RunLease`'s `@param acquiredNanos` says the monotonic time read before the acquire
  statement; `ReconcileRunner` 36 to 37 no longer says no read is open during a change. Sonar's code smells
  on this PR that need no decision: the repeated `bulk_id` and `hearing_id` literals in
  `JdbcReconcileStore` as constants, and its single-line text block as a plain string.
  As built: `RunLease`'s `@param acquiredNanos` says the monotonic time read just before the acquiring
  statement, so the local cutoff errs early; `ReconcileRunner`'s Javadoc says reads of later rows may be open
  on the read pool while the run's thread makes a change, with no remote call inside a fenced change, and that
  a read whose worker finds no time ends the run CUT_OFF; `JdbcReconcileStore` names `bulk_id` and
  `hearing_id` once each as constants and `NOT_SHARED_UNVERIFIED` is a plain string of the same value. No
  behaviour changed, no red run (`./gradlew test --tests '*JdbcReconcileStoreIT' --tests
  '*ReconcileRunnerTest' --tests '*JdbcRunLockIT' checkstyleMain checkstyleTest pmdMain pmdTest
  -Dtest.noFailFast=true`): 9 + 40 + 10 tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T092j Full build: `./gradlew build -Dtest.noFailFast=true` green, recorded with the commit, the test
  count and the JaCoCo figures from a report regenerated on that commit.
  As built: on `b7ad35f`, `./gradlew build -Dtest.noFailFast=true` exit 0 three times (7m 53s, 7m 3s, 7m):
  2817 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and test) clean; the coverage check passed.
  JaCoCo report regenerated on `b7ad35f` from the third build's data (`./gradlew jacocoTestReport -x test`):
  line 99.22% (5733 of 5778), branch 95.85% (2496 of 2604). Two separate `jacocoTestReport` runs, which ran
  the suite again, met the machine's load and changed nothing: the first hung with Hikari "Connection
  refused" to its Testcontainers Postgres and no test finishing for 17 minutes (stopped, its test executor
  killed); the second failed `BulkJourneyIT`'s context load on a Postgres "Read timed out" (2 tests), which
  then passed alone (`./gradlew test --tests '*BulkJourneyIT' -Dtest.noFailFast=true`: 2 tests, 0 failed)
  and in the third build. No test was changed for either.
  After T092g (red `cb891d4`, green `6f75865`): on `6f75865`, `./gradlew build -Dtest.noFailFast=true`
  exit 0 (BUILD SUCCESSFUL in 7m 9s): 2823 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and test)
  clean; the coverage check passed. JaCoCo report regenerated on `6f75865` from that build's data
  (`./gradlew jacocoTestReport -x test`): line 99.22% (5735 of 5780), branch 95.86% (2502 of 2610). No
  flaky retry was needed.
  After the guard's pins (`13ef696`, docs `9381ca1`): on `9381ca1`, `./gradlew build
  -Dtest.noFailFast=true` exit 0 (BUILD SUCCESSFUL in 7m 39s): 2825 tests, 0 failed, 0 skipped; Checkstyle
  and PMD (main and test) clean; the coverage check passed. JaCoCo report regenerated on `9381ca1` from that
  build's data (`./gradlew jacocoTestReport -x test`): line 99.22% (5735 of 5780), branch 95.86% (2502 of
  2610). No flaky retry was needed.

## Phase 13: Review of PR #46 (24 Dec 2026)

User Story 1's move to UNCONFIRMED, as reviewed. Line numbers are as of the review; find the code by content.

- [x] T094a [US1] Red: `{test}/integration/ExpiredWaitIT.java`: the move meets 004's transaction bounds (004
  plan.md, which names 006's `UnconfirmedMove` among them): `idle_in_transaction_session_timeout` is set,
  and `lock_timeout` and `statement_timeout` are set again from the processing deadline before each
  statement, so a move that waited most of its allowance on the slot lock gets only what is left for its
  later statements, not a fresh allowance. Cases: a move that waits on the slot lock then meets a later
  statement held past the deadline ends `false` within the deadline, not deadline plus a fresh allowance;
  the move's session has the idle limit set. Compile-safe seams only, so the red run is a failing assertion.
  As written: three cases in `ExpiredWaitIT`'s compare-and-set group. The idle limit and the bound: a
  trigger notes, at the move's compare-and-set, `idle_in_transaction_session_timeout`, `lock_timeout` and
  what is left of D, with the move paused 600 ms (under a 2 s idle limit) once it holds the slot and the
  row; the idle limit must be 004's and `lock_timeout` within 150 ms of what is left. The slot wait: a 6 s
  deadline, the slot and the row each held by a session of the test, the slot released 2 s before D; the
  move must end lost by D + 1.5 s on the database clock, not near D + 4 s. The idle pause (25P03): the move
  paused 1.5 s under a 500 ms idle limit must be lost with nothing written and the slot held. Seams: the
  store's `idleLimit` constructor argument (004's `pipeline.idle-limit`, wired by `ReconcileConfiguration`,
  not yet used) and a test-only `pauseAt(PausePoint.AFTER_ROW_LOCK)`, as `RunFence.pauseAt`; `SessionLock`'s
  close does nothing the second time. Red (`./gradlew test --tests '*ExpiredWaitIT' -Dtest.noFailFast=true`):
  24 tests, 3 failed: "[004's idle limit, set in the move's transaction] expected: "2s" but was: "0"",
  "[the row lock's wait ended by D, not 2 s before D plus a fresh allowance of the whole 6 s] Expecting
  value to be true but was false" and "[lost: the server ended the idle session (25P03)] Expecting value to
  be false but was true".
- [x] T094b [US1] Green: `JdbcReconcileStore`'s move sets the idle limit and recomputes the allowance
  before each statement, as 004's transactions do. A 25P03 (idle limit met) is a lost move, answered as
  `RunFence` classifies it; say so in plan.md, Expired waits, and pin it if it can be reached in a test.
  As built (red `4adde81`): the move's first read also reads `claim_deadline_at` and sets
  `idle_in_transaction_session_timeout` to 004's idle limit; before the slot lock, the row lock, the
  compare-and-set and the slot release, one `set_config` sets `lock_timeout` and `statement_timeout` to
  `GREATEST(1 ms, claim_deadline_at − clock_timestamp())`, as before but each time afresh (to D throughout,
  with no write reserve: the move has always run to D, and 006 is not given 004's reserve; superseded for the
  slot release by T097a). A failure whose
  first SQLSTATE (`RunFence.sqlState`, now package-private) is `25P03` is a lost move, as are the lock and
  statement bounds and a deadlock caught before; any other failure still propagates. Reached in a test: the
  server ends the session and the rollback then meets a closed connection, so the failure is a
  `TransactionSystemException` whose application exception carries `25P03`, read first as `RunFence` reads
  it. plan.md, Expired waits, says so. Green (`./gradlew test --tests '*ExpiredWaitIT' checkstyleMain
  checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`): 24 tests, 0 failed; Checkstyle and PMD (main and
  test) clean; and with `--tests '*JdbcReconcileStoreIT' --tests '*RunFenceIT' --tests '*ReconcileWiringIT'
  --tests '*ReconcileSearchIT'`, 58 tests, 0 failed.
- [x] T094c [US1] Tests: the deadline guard can fail. In `ExpiredWaitIT`, follow the existing case that holds
  the slot lock and moves the deadline: a long deadline, hold the slot lock, move `claim_deadline_at` to a
  moment after the move's transaction start but before release, then release; the move must lose on
  `claim_deadline_at > clock_timestamp()`. Record that `now()` in place of `clock_timestamp()`, and dropping
  `claim_deadline_at > t.t`, each fail the new case (mutations, reverted). The row-lock case and the
  already-past case stay.
  As written: `a_processing_deadline_passed_while_the_move_waits_on_its_slot_should_be_lost`, with the
  60 s deadline: the test's session holds the slot, the move waits on it, the session sets
  `claim_deadline_at = clock_timestamp()` (after the move's transaction began) and commits, releasing the
  slot; the move must be lost with nothing written, 004's claim and the slot kept. As written
  (`./gradlew test --tests '*ExpiredWaitIT' checkstyleTest pmdTest -Dtest.noFailFast=true`): 25 tests, 0
  failed; Checkstyle and PMD (test) clean. Mutations (not committed, reverted from a copy): `now()` in
  place of `clock_timestamp()` in the compare-and-set's `t`: 25 tests, 1 failed, the new case, "[lost: D,
  set after the move's transaction began and before it got the slot, had passed at t = clock_timestamp()]
  Expecting value to be false but was true"; `AND h.claim_deadline_at > t.t` dropped: 25 tests, 2 failed,
  the new case (the same message) and the already-past case ("Expecting value to be false but was true").
- [x] T094d [US1] Red then green: the move's `TransactionTemplate` (`ReconcileConfiguration`) is
  `PROPAGATION_REQUIRES_NEW` with `ISOLATION_READ_COMMITTED`, as the fence's is, so `true` always means
  committed and a lost move cannot mark a caller's transaction rollback-only. A case run inside an outer
  transaction shows it.
  Red: two cases in `ExpiredWaitIT` on the context's store, each inside a caller's
  `TransactionTemplate`: a committed move stays committed when the caller rolls back, and a lost move
  (a stale version) leaves the caller free to commit. Seam: `ReconcileConfiguration.moveTransactions`, the
  template the store's bean is given, still a plain one. Red (`./gradlew test --tests '*ExpiredWaitIT'
  -Dtest.noFailFast=true`): 27 tests, 2 failed: "[true means committed, in a transaction of its own]
  expected: "UNCONFIRMED" but was: "IN_PROGRESS"" and "[the caller's transaction commits] Expecting code not
  to raise a throwable but caught "org.springframework.transaction.UnexpectedRollbackException: Transaction
  rolled back because it has been marked as rollback-only"".
  Green (red `0c4c9dc`): `moveTransactions` sets `PROPAGATION_REQUIRES_NEW` and `ISOLATION_READ_COMMITTED`;
  004 calls the move outside any transaction (`PipelineWorker.expiredWait`), so nothing of 004 changes;
  `ExpiredWaitIT`'s own stores take the same template. `./gradlew test --tests '*ExpiredWaitIT' --tests
  '*ReconcileWiringIT' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`: 30 tests, 0
  failed; Checkstyle and PMD (main and test) clean.
- [x] T094e [US1] Red then green: the move's catch classifies by SQLSTATE, as `RunFence` does (55P03 lock
  not available, 57014 statement timeout, 40P01 deadlock, 25P03 idle limit), not by Spring exception type:
  spring-jdbc 7.1 maps 55P03 to `UncategorizedSQLException`, which the present catch misses. A unit or IT
  case per SQLSTATE; any other SQLSTATE still propagates.
  Red: `JdbcReconcileStoreMoveTest` (unit, the move's template mocked to throw), each failure as
  `JdbcTemplate` gives it in spring-jdbc 7.1 with no `sql-error-codes.xml` (`SQLExceptionSubclassTranslator`,
  else `UncategorizedSQLException`): 55P03 (`UncategorizedSQLException`), 57014 (`QueryTimeoutException`),
  40P01 (`PessimisticLockingFailureException`) and 25P03 (the application exception of a failed rollback's
  `TransactionSystemException`) each lost with no failure escaping; 23505 and 40001 (a
  `CannotAcquireLockException`) propagate. Red (`./gradlew test --tests '*JdbcReconcileStoreMoveTest'
  -Dtest.noFailFast=true`): 5 tests, 2 failed: the 55P03 case, "[no failure escapes the move] expected: null
  but was: org.springframework.jdbc.UncategorizedSQLException …", and the propagation case, "[40001 (in a
  lock failure's type) is not one of the four] Expecting actual: null and: … to refer to the same object";
  25P03 already passes since T094b. Checkstyle and PMD (test) clean.
  Green (red `e5b7e58`): one catch of `DataAccessException | TransactionException`; its first SQLSTATE
  (`RunFence.sqlState`) in {55P03, 57014, 40P01, 25P03} is a lost move, logged once with the SQLSTATE and
  the hearing id; anything else, a failure with no SQLSTATE included, propagates. plan.md, Expired waits,
  names the four. `./gradlew test --tests '*JdbcReconcileStoreMoveTest' --tests '*ExpiredWaitIT'
  checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`: 32 tests, 0 failed; Checkstyle and
  PMD (main and test) clean.
- [x] T094f [US1] Tests: in the deadlock case, the test's holding session sets a long `deadlock_timeout`, so
  the move is always the victim.
  As written: `SessionLock.deferItsDeadlockCheck()` runs `SET LOCAL deadlock_timeout = '60s'` in the
  holder's transaction before the move starts (the suite's database user may set it; `LOCAL`, so the pooled
  session keeps nothing after the rollback), well past the move's 1 s, so the move's check finds the cycle
  first. As written (`./gradlew test --tests '*ExpiredWaitIT' checkstyleTest pmdTest -Dtest.noFailFast=true`):
  27 tests, 0 failed; Checkstyle and PMD (test) clean. Mutation (not committed, reverted from a copy):
  `40P01` dropped from the move's lost SQLSTATEs: the deadlock case failed, "java.util.concurrent.
  ExecutionException: org.springframework.dao.PessimisticLockingFailureException: … FOR UPDATE]; ERROR:
  deadlock detected", the move's own statement the victim.
- [x] T094g [US1] Tests: `ExpiredWaitIT`'s SC-001 bounds no longer rely on about 0.5 s of wall-clock slack:
  assert on database timestamps on both sides of `next_attempt_at`, or widen the bounds with the reason
  stated. No bound is loosened beyond what SC-001 allows.
  As written: on the database clock alone, no bound widened. For a save or a share, t
  (`last_unconfirmed_at`) is at or after the send's `next_attempt_at` (read by the suite's watched move just
  before it), and t less (`next_attempt_at` − event wait), the send's record time, which is written before
  the send, is under the scaled 70 s (3.5 s); for an attendance, t is at or after the repeat's
  `next_attempt_at`, and t less `step_started_at` (the first send's record time, before the send) is under
  the scaled 130 s (6.5 s). The WireMock and instance clocks are no longer read for SC-001. As written
  (`./gradlew test --tests '*ExpiredWaitIT' checkstyleTest pmdTest -Dtest.noFailFast=true`): 27 tests, 0
  failed; Checkstyle and PMD (test) clean. Mutations (not committed, reverted from a copy): the move's t
  600 ms late (`clock_timestamp() + interval '600 milliseconds'`): 27 tests, 3 failed, the save and the share
  "[within SC-001's 70 s of the send, scaled, on the database clock] Expecting actual: 3.686973S to be less
  than: 3.5S" (3.643397S for the share), the attendance "… Expecting actual: 6.706723S …"; t 4 s early: 27
  tests, 5 failed, the save, the share and the attendance on "moved only once the wait ran out" (or "the
  repeat's wait"), and the two deadline-guard cases.
- [x] T094h [US1] Red then green: a move that finds its slot not locked (`slotLocked` false) writes one log
  line (no bulkId, no personal data), so a corrupt row that loops is seen.
  Red: `a_row_whose_slot_is_not_held_by_it_should_write_one_line_with_no_batch_id` in `ExpiredWaitIT`: the
  row's slot freed under it, the move must write exactly one line naming the slot as not held, with the
  hearing id and never the batch id (`CapturedLogs`). Red (`./gradlew test --tests
  '*ExpiredWaitIT*not_held*' -Dtest.noFailFast=true`): 1 test, 1 failed: "[one line for a row whose slot is
  not held by it] Expected size: 1 but was: 0 in: []". Checkstyle and PMD (test) clean.
  Green (red `1b35bf4`): the slot lock that finds nothing writes one WARN line, "Move to UNCONFIRMED not
  made: hearing=…, slot=…, the slot the row records is not held by it; nothing written" (no batch id, no
  personal data); the move is still lost as before. `./gradlew test --tests '*ExpiredWaitIT' --tests
  '*JdbcReconcileStoreMoveTest' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`: 33
  tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T094i [US1] Tests: `ExpiredWaitIT.seed` and `ReconcileSearchIT` no longer set `recheck_passed_at` with a
  "re-check passed" comment (removed elsewhere by PR #45), unless a case needs it, with the reason stated;
  `ReconcileSearchIT`'s case that hides another hearing also asserts `OTHER_HEARING` is still listed.
  As written: `ExpiredWaitIT.seed` seeds only the step and the case's own columns (its Javadoc no longer
  says the re-check passed), and `ReconcileSearchIT`'s seeding no longer sets `recheck_passed_at`; no case
  needs it, as 004 never reads it (FR-045). `ReconcileSearchIT` also asserts, once the hearing is hidden,
  that `OTHER_HEARING` is still listed for the submitter. As written (`./gradlew test --tests
  '*ExpiredWaitIT' --tests '*ReconcileSearchIT' checkstyleTest pmdTest -Dtest.noFailFast=true`): 29 tests,
  0 failed; Checkstyle and PMD (test) clean. Mutation (not committed, reverted from a copy):
  `BatchStateRepository.inFlight` hiding every searched hearing once any is in flight: `ReconcileSearchIT`
  1 test, 1 failed, "[the other hearing still listed] Expecting ListN: [] to contain: …".
- [x] T094j Docs: `slice-seams.md` no longer says 004 "releases only its own claim"; it says a lost move
  leaves 004's claim to expire, as plan.md does.
  As built: the move's row in `slice-seams.md` says that on `false` 004 ends its run as on any lost write,
  without releasing its claim, which expires, and the row is judged afresh on its next claim (plan.md,
  Expired waits); the same row now names the move's transaction (a new one, read committed) and its bounds
  and lost SQLSTATEs as T094b, T094d and T094e built them. Docs only, no run.
- [x] T094k Full build: `./gradlew build -Dtest.noFailFast=true` green after the merge of PR #44's second
  review fixes and the tasks above, recorded with the commit, the test count and the JaCoCo figures from a
  report regenerated on that commit.
  As built: on `d559810` (after the merge `453222c`, its compile fix T094l, T094a to T094j),
  `./gradlew build -Dtest.noFailFast=true` exit 0 (BUILD SUCCESSFUL in 8m 27s): 2876 tests, 0 failed, 0
  skipped; Checkstyle and PMD (main and test) clean; the coverage check passed. JaCoCo report regenerated on
  `d559810` from that build's data (`./gradlew jacocoTestReport -x test`): line 99.25% (5817 of 5861), branch
  95.92% (2536 of 2644). No flaky retry was needed.
- [x] T094l Fix: the merge of PR #44's branch (`453222c`) left `JdbcReconcileStore` with two `BULK_ID` and two
  `HEARING_ID` constants (the move's parameter names and the run core's column names), so `compileJava`
  failed at `f07856a` ("variable BULK_ID is already defined in class JdbcReconcileStore"). Done first, as no
  other task can run before it compiles. As built: the move's two are `BULK_ID_PARAM` and `HEARING_ID_PARAM`;
  no behaviour changed, no red run (`./gradlew test --tests '*ExpiredWaitIT' --tests '*JdbcReconcileStoreIT'
  --tests '*ReconcileSearchIT' --tests '*ReconcileWiringIT' checkstyleMain pmdMain -Dtest.noFailFast=true`):
  34 tests, 0 failed; Checkstyle and PMD (main) clean.
- [x] T094m Tests: `JdbcReconcileStoreMoveTest` follows the suite's conventions: methods named
  `{action}_{scenario}_should_{expectation}`, the lost and the propagating cases grouped in `@Nested` classes
  with a `@DisplayName` each, and the two propagating SQLSTATEs (23505, 40001) in separate methods. No case
  dropped or loosened; no behaviour changed, no red run. As written (`./gradlew test --tests
  '*JdbcReconcileStoreMoveTest' checkstyleTest pmdTest -Dtest.noFailFast=true`): 6 tests, 0 failed;
  Checkstyle and PMD (test) clean.
- [x] T094n Tests: a move failure with no SQLSTATE propagates, as T094e built it (the `sqlState == null`
  arm), so a change that answered such a failure as a lost move fails the suite. As written: two cases in
  `JdbcReconcileStoreMoveTest`'s propagating group, a `CannotGetJdbcConnectionException` and a
  `TransactionSystemException` with no `SQLException` in the cause chain, each asserted to come back as the
  same failure. Mutation (not committed, reverted from a copy): a null SQLSTATE answered as lost (`sqlState
  != null && !LOST_TO_A_BOUND.contains(sqlState)` as the rethrow condition): `./gradlew test --tests
  '*JdbcReconcileStoreMoveTest' -Dtest.noFailFast=true`, 8 tests, 2 failed, both new cases, "[no SQLSTATE:
  not a lost move] Expecting actual: null and: org.springframework.jdbc.CannotGetJdbcConnectionException:
  synthetic …" (and "… org.springframework.transaction.TransactionSystemException: synthetic …"). As
  written (`./gradlew test --tests '*JdbcReconcileStoreMoveTest' --tests '*ExpiredWaitIT' checkstyleTest
  pmdTest -Dtest.noFailFast=true`): 36 tests, 0 failed; Checkstyle and PMD (test) clean.
- [x] T094o Docs: the move's bounds are stated as built, not as parity with 004. plan.md (Expired waits),
  `slice-seams.md` and the move's Javadoc say it is bounded at each boundary as 004's Transaction bounds
  items (1) and (2) say, with one deliberate difference: the allowance runs to `claim_deadline_at`
  throughout, before and after the CAS, with none of 004's write reserve (as T094b built it), so a CAS won
  close to the deadline leaves the slot release only what is left of it (at least 1 ms), and a release ended
  there rolls the CAS back as a lost move, the claim left to expire. No behaviour changed; docs and Javadoc
  only, no red run (`./gradlew checkstyleMain pmdMain`: clean). Superseded for the slot release by T097a.
- [x] T094p Full build after T094m to T094o: on `886f71d`, `./gradlew build -Dtest.noFailFast=true` exit 0
  (BUILD SUCCESSFUL in 8m 13s): 2879 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and test) clean;
  the coverage check passed. JaCoCo report regenerated on `886f71d` from that build's data (`./gradlew
  jacocoTestReport -x test`): line 99.25% (5817 of 5861), branch 95.92% (2536 of 2644); the move's catch
  (`sqlState == null || …`) now has no missed branch. No flaky retry was needed.

## Phase 14: Review of PR #48 (24 Dec 2026)

User Story 2's settling, as reviewed. Line numbers are as of the review; find the code by content.

- [x] T096a [US2] Red then green: a refused read (401 or 403) of a row parked ALL_TARGETS_SHARED_PENDING is
  counted in `readsFailed`, not `readsRefused`, as FR-012 and consumed-apis.md say ("a failed read" for this
  park). `ReconcileSettleIT`'s pin of `readsRefused == 1` for that case becomes `readsFailed == 1` and
  `readsRefused == 0`: the spec asks for it, so this makes the expectation match FR-012 and loosens nothing.
  A refusal on any other park is still counted in `readsRefused`.
  Red: `ReconcileRunnerTest.a_refused_read_on_all_targets_shared_pending_should_be_counted_as_failed` (three
  rows refused 403, parked ALL_TARGETS_SHARED_PENDING, CONFLICT_PENDING and not parked: one failed, two
  refused), and `ReconcileSettleIT`'s sc 4 pin now `readsFailed == 1`, `readsRefused == 0`. Red (`./gradlew
  test --tests '*ReconcileRunnerTest*refused_read_on_all_targets*' --tests
  '*ReconcileSettleIT*all_targets_shared_pending_should_wait*' -Dtest.noFailFast=true`): 2 tests, 2 failed:
  the unit case "expected: RunCounts[… readsFailed=1, readsRefused=2] but was: RunCounts[… readsFailed=0,
  readsRefused=3]", the IT "[FR-012: a refused read on this park is a failed read] expected: 1 but was: 0".
  Green (red `f32eb51`): `ReconcileRunner.act` counts a `Refused` read of a row parked
  ALL_TARGETS_SHARED_PENDING in `readsFailed`, any other `Refused` in `readsRefused`; the cutoff check still
  comes first, before any counting. `./gradlew test --tests '*ReconcileRunnerTest' --tests
  '*ReconcileSettleIT' checkstyleMain checkstyleTest pmdMain pmdTest -Dtest.noFailFast=true`: 64 tests, 0
  failed; Checkstyle and PMD (main and test) clean.
- [x] T096b [US2] Tests: the template line count reaches the decider. `ReconcileDeciderTest`: a batch with a
  three-line template whose own shared line is index 2 settles SUCCESS; a SUCCESS case where another
  sharer's line comes first; `ReconcileSettleIT`: a two-line template (not `'[{}]'`). Record that passing a
  constant `1`, or `row.attempt()`, to `isThisBatchs` fails the new cases (mutations, reverted).
  As written: `ReconcileDeciderTest` gains `a_line_for_the_last_template_line_should_be_this_batchs` (a
  three-line template, this batch's line for O1 at template line index 2, another sharer's for O2: SUCCESS)
  and `success_should_be_decided_when_another_sharers_line_comes_first` (another sharer's line for O1, on a
  later day, before this batch's for O2: SUCCESS, this batch's own day); `ReconcileSettleIT` gains
  `a_line_for_the_second_template_line_should_settle_success` (a batch whose template is `[{}, {}]`, this
  batch's line for O2 at template line index 1, run end to end: SUCCESS). As written (`./gradlew test
  --tests '*ReconcileDeciderTest' --tests '*ReconcileSettleIT' checkstyleTest pmdTest
  -Dtest.noFailFast=true`): 38 tests, 0 failed; Checkstyle and PMD (test) clean. Mutations (not committed,
  reverted from a copy), same command: a constant `1` passed to `isThisBatchs`: 38 tests, 2 failed, the
  three-line decider case "expected: Settle[status=SUCCESS, …] but was: Settle[status=SHARED_ELSEWHERE, …]"
  and the two-line IT case "[status] expected: \"SUCCESS\" but was: \"SHARED_ELSEWHERE\""; `row.attempt()`
  (1 in every fixture) passed instead: 38 tests, the same 2 failed with the same messages. The case where
  another sharer's line comes first passes under both (its own line is at index 0); it pins that the
  decision does not depend on which line is first.
- [x] T096c [US2] Tests: the write clauses can fail. `ReconcileSettleIT`: a settled hearing that holds a
  `bulk_inflight` row has its slot freed (dropping the free, `heldSlot=false`, fails it); a parked row settled
  SUCCESS has `failure_detail` cleared; a `failure_code` changed away from CONFLICT_PENDING between the read
  and the write leaves the row as it is (dropping that guard fails it). Mutations recorded, reverted.
  As written: three cases in `ReconcileSettleIT`. `a_settled_row_holding_a_slot_should_have_it_freed`: a row
  not parked whose `bulk_inflight` slot 1 is seeded as held by it, shared on both offences: SUCCESS, no slot
  taken, the batch COMPLETED. `a_parked_row_settled_success_should_have_its_detail_cleared`: a CONFLICT_PENDING
  and an ALL_TARGETS_SHARED_PENDING row, each with 005's detail, shared on both offences: SUCCESS, code and
  `failure_detail` NULL. `a_conflict_write_should_recheck_the_park`: a CONFLICT_PENDING row read not shared,
  its `failure_code` set NULL between the read and the write with `row_version` kept: left UNCONFIRMED,
  unparked, version 3, its detail as it was, carried forward. As written (`./gradlew test --tests
  '*ReconcileSettleIT' checkstyleTest pmdTest -Dtest.noFailFast=true`): 22 tests, 0 failed; Checkstyle and PMD
  (test) clean. Mutations (not committed, reverted from a copy; `./gradlew test --tests '*ReconcileSettleIT'
  -Dtest.noFailFast=true`, each 22 tests, 1 failed): `heldSlot` passed as `false`: the slot case, "java.lang.
  IllegalStateException: A slot release changed 1 rows"; the free dropped (`BatchRollup.rollUp` only): the
  slot case, "[its slot freed] expected: 0 but was: 1"; `failure_detail = NULL` dropped from SUCCESS and
  SHARED_ELSEWHERE's SET: the parked-row case, "[005's detail cleared] expected: null but was: \"synthetic
  park detail\""; CONFLICT's `AND h.failure_code = 'CONFLICT_PENDING'` guard dropped: the park re-check
  case, "[still UNCONFIRMED] expected: \"UNCONFIRMED\" but was: \"CONFLICT\"".
- [x] T096d [US2] Red then green: `settled()` locks the row before it reads `t` in the UPDATE, as
  data-model.md, Timing, says and `moveToUnconfirmed` does; or, if the order cannot change without a cost,
  a comment and plan.md say why US2's lower-bound check is safe and that User Stories 3 and 4 lock first.
  Red: `ReconcileSettleIT.a_settling_write_should_read_its_time_after_the_row_lock`: another writer holds the
  CONFLICT_PENDING row for 4 s, having parked it again (its `last_unconfirmed_at` set so the settle delay ends
  2 s after it took the lock, `row_version` kept); a CONFLICT settle called directly meanwhile waits on the
  row, and must decide on the time it got the lock (after the delay) and write CONFLICT. Red (`./gradlew test
  --tests '*ReconcileSettleIT*read_its_time_after_the_row_lock*' -Dtest.noFailFast=true`): 1 test, 1 failed:
  "[decided once the row lock was got, after the settle delay] Expecting value to be true but was false" (t
  read by the UPDATE's CTE before its wait on the row). Checkstyle and PMD (test) clean.
  Green (red `d4fc9ec`): the order changes at the cost of one statement, so no comment or plan.md note is
  needed. `JdbcReconcileStore.settled` takes the batch, then any slot, then the row `FOR UPDATE`, and only
  then runs the compare-and-set whose CTE reads `t`, so `t` is read after any wait on the row, as
  data-model.md, Timing, says and `moveToUnconfirmed` does; User Stories 3 and 4 reuse the same change.
  `./gradlew test --tests '*ReconcileSettleIT' --tests '*JdbcReconcileStore*' --tests '*ExpiredWaitIT'
  checkstyleMain pmdMain -Dtest.noFailFast=true`: 68 tests, 0 failed; Checkstyle and PMD (main) clean.
- [x] T096e [US2] Red then green: `RowDecision.Settle` refuses NOT_SHARED and any status it may not settle
  to, and `NotEligible` refuses a failure code other than those it may carry (an
  `IllegalArgumentException` from the record's constructor).
  Red: `RowDecisionTest` (new, plain unit): `Settle` accepts SUCCESS and SHARED_ELSEWHERE and refuses
  NOT_SHARED and a null status; `NotEligible` accepts NOT_PERMITTED and refuses OUTCOME_NOT_CONFIRMED,
  UNATTRIBUTED and null, each refusal an `IllegalArgumentException` naming the value. Red (`./gradlew
  checkstyleTest pmdTest test --tests '*RowDecisionTest' -Dtest.noFailFast=true`): 5 tests, 3 failed, each
  "Expecting code to raise a throwable."; Checkstyle and PMD (test) clean.
  Green (red `dba66d1`): `RowDecision.Settle`'s compact constructor refuses any status but SUCCESS and
  SHARED_ELSEWHERE, and `NotEligible`'s any code but NOT_PERMITTED, each with an `IllegalArgumentException`
  naming the value (no personal data). `./gradlew test --tests '*RowDecisionTest' --tests
  '*ReconcileDeciderTest' --tests '*ReconcileRunnerTest' --tests '*ReconcileSettleIT' checkstyleMain pmdMain
  -Dtest.noFailFast=true`: 93 tests, 0 failed; Checkstyle and PMD (main) clean.
- [x] T096f [US2] Red then green: a row settled NOT_ELIGIBLE from a CONFLICT_PENDING park: decide whether 005's
  `failure_detail` is kept or cleared, by what the spec and data-model say (if neither says, keep today's
  behaviour, record it as an open point for the team), and pin it.
  As decided: neither spec.md (FR-012) nor data-model.md (Statuses and codes written: "NOT_ELIGIBLE |
  NOT_PERMITTED") says whether the detail is kept, and plan.md's row for a refused read on a CONFLICT_PENDING
  row names only the status and code, so today's behaviour is kept: 005's `failure_detail` stays, and the
  open point is recorded below for the team. Pinned in `ReconcileSettleIT`'s sc 6 case: the CONFLICT_PENDING
  row refused 401 keeps "synthetic park detail", the unparked row refused 403 has none; the store's `settle`
  Javadoc says so. No behaviour changed, so no red run: a pin. As written (`./gradlew test --tests
  '*ReconcileSettleIT' checkstyleTest pmdTest -Dtest.noFailFast=true`): 23 tests, 0 failed; Checkstyle and
  PMD (test) clean. Mutation (not committed, reverted from a copy): `failure_detail = NULL` added to
  NOT_ELIGIBLE's SET: 23 tests, 1 failed, sc 6, "[005's detail kept from the CONFLICT_PENDING park] expected:
  \"synthetic park detail\" but was: null".
- [x] T096g [US2] Tests: `ReconcileSettleIT` has a summer hearing date (British Summer Time, where London is
  not UTC) for the store round trip of the shared day.
  As written: `a_summer_day_should_be_stored_as_the_start_of_the_london_day`: a batch on 2026-07-15, its row
  read on that day (the share stub answers only that path) with this batch's lines shared that day on both
  offences: SUCCESS, `shared_at` read back as 2026-07-14T23:00:00Z. The seeding helpers take a day, every
  other case still on 1 December. As written (`./gradlew test --tests '*ReconcileSettleIT' checkstyleTest
  pmdTest -Dtest.noFailFast=true`): 24 tests, 0 failed; Checkstyle and PMD (test) clean. Mutation (not
  committed, reverted from a copy): the decider's day start in UTC, not Europe/London: 24 tests, 1 failed,
  the summer case, "[midnight in London in summer] expected: 2026-07-14T23:00:00Z but was:
  2026-07-15T00:00:00Z" (every 1 December case still passed).
- [x] T096h Open point, not built here: `HearingReadClient.date` parses the first 10 characters, so
  `2026-12-01garbage` reads as a date; consumed-apis.md asks for a failed read. It predates this PR (run
  core, PR #44). Recorded for a follow-up; no change on this branch.
  As recorded: confirmed in `cp/HearingReadClient.date` (`LocalDate.parse(text.substring(0, DATE_LENGTH))`
  for `sharedDate` and the sitting day); `cp` is not changed on this branch. Listed under Open points below for
  a follow-up. Docs only, no run.
- [x] T096i Full build: `./gradlew build -Dtest.noFailFast=true` green after the merge of User Story 1's
  review fixes and the tasks above, recorded with the commit, the test count and the JaCoCo figures from a
  report regenerated on that commit.
  As built: first, the merge `a16eaf2`'s tests were run on `6118360` before any task (`./gradlew test --tests
  '*Reconcile*' --tests '*ExpiredWaitIT' --tests '*JdbcReconcileStore*' -Dtest.noFailFast=true`): 268 tests,
  0 failed, so the merge broke nothing and no merge-fix task was needed. Then on `07bc56a` (after T096a to
  T096h), `./gradlew build -Dtest.noFailFast=true`: the first build failed only in `SearchLabelIT` (17 of 2933,
  each "Failed to load ApplicationContext", Flyway "The connection attempt failed" reaching its Testcontainers
  Postgres on the loaded machine); that class alone then passed (17 tests, 0 failed), and the full build run
  once more exit 0 (BUILD SUCCESSFUL in 8m 21s): 2933 tests, 0 failed, 0 skipped; Checkstyle and PMD (main and
  test) clean; the coverage check passed. JaCoCo report regenerated on `07bc56a` from that build's data
  (`./gradlew jacocoTestReport -x test`): line 99.40% (5917 of 5953), branch 96.07% (2589 of 2695). No test
  was changed for the retry.

## Phase 15: Second review of PR #46 (29 Dec 2026)

- [x] T097a [US1] The move's slot release has 004's write reserve (dev team decision, 29 Dec 2026; 004 plan.md,
  Transaction bounds, names `UnconfirmedMove`): once the compare-and-set is won, `lock_timeout` and
  `statement_timeout` run to `claim_deadline_at` plus `pipeline.write-reserve`; everything up to and including
  the compare-and-set still runs to the deadline, and its `claim_deadline_at > t` guard is unchanged. plan.md,
  data-model.md and `slice-seams.md` say so. Red: "lock_timeout at the slot release … Expecting actual: 59995L
  to be between: [60991L, 61492L]"; the same with the allowance before the release removed. The service's own
  bean is pinned to the configured reserve.
- [x] T097b [US1] Pins: a claimed row no longer IN_PROGRESS, and one at an unsent step, version and token kept,
  lose the move with nothing written. Each fails ("[lost] Expecting value to be false but was true") with its
  own guard removed.
- [x] T097c [US2] `a_settled_row_holding_a_slot_should_have_it_freed` calls the store directly, so the
  orphaned-slot pass (T046) cannot free the slot first. Told the row held no slot, the settle fails.
  Green for T097a to T097c (`./gradlew test --tests '*ExpiredWaitIT' --tests '*JdbcReconcileStore*' --tests
  '*ReconcileSettleIT' --tests '*ReconcileWiringIT' checkstyleMain checkstyleTest pmdMain pmdTest
  -Dtest.noFailFast=true`): 77 tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T097d Full build: on `efadb1e`, `./gradlew build -Dtest.noFailFast=true` (BUILD SUCCESSFUL): 2937 tests,
  0 failed, 0 skipped; Checkstyle, PMD (main and test) and the coverage check passed. 004 plan.md, Transaction
  bounds, then names the move's one exception (docs only).

## Phase 16: Review of PR #49 (29 Dec 2026)

- [x] T099a [US3] The reserved checks are sized from what the queue needs, not ⌈N ÷ R⌉ (dev team decision, 29 Dec
  2026; plan.md, Reserved checks): `ReconcileStore.checksNeeded` replaces `unverifiedCount`, worked out after the
  run's expiries. Red: at the supported backlog with every check verifying, 3 of 12 give-ups never read; the size
  limit "expected 11, was 10"; the store's mixed, all-read and staggered cases. Simulated at the starting values,
  7,750 give-ups made together: none unread, whether the checks verify or fail (2,793 unread with the old rule when
  they verify); none in staggered arrivals of at most 7,750 unverified at once.
- [x] T099b [US3] The hook gets 004's checked reference, never the correlation id: `pipeline.CommandRef`, moved out of
  005's `OutcomeLogLine`, which now calls it. An id that cannot be parsed gives none. Red: the raw ids, a defendant
  id and a withheld bulkId among them, reached the events.
- [x] T099c [US3] The lines use 007's field names: `parkingReason`, `giveUpVerified`, and `step` as `read`, `save`,
  `att` or `share`. Red: "expected save, was DRAFT_SAVED".
- [x] T099d [US3] An expiry that stops the run in `checks()` leaves the live checks loaded with it carried forward,
  each once. Red: "expected 4, was 1".
- [x] T099e [US3] The give-up, check, correction and expiry lock the row before they read `t` (data-model.md, Timing),
  through `BatchLocks.lockRow`, which `settle` also uses. Red: each time earlier than the lock's release.
- [x] T099f [US3] `GiveUp` and `CheckOutcome` refuse combinations the decider never makes. Red: nothing thrown.
- [x] T099g [US3] Pins, each failing with its own guard removed: the verification period in the expiry, the settle
  delay in the give-up's deadline, UNVERIFIED in the check's compare-and-set, and the slot freed on a give-up and
  on a correction.
  Green for T099a to T099g: 654 tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T099h [US3] After a second look at T099a to T099g: the checks load only give-ups whose period has not ended, so
  one that has never takes a reserved place; a row with no step is given up, corrected or expired with no command
  reference; `CommandRef` gives none for a save or share whose `batchRef` is the bulkId itself; T099g's two slot
  pins call the store directly, so the orphaned-slot pass (T046) cannot free the slot first; plan.md, Reserved
  checks, says when R runs are guaranteed. Red: the ended rows took the limit; `NullPointerException` from
  `Set.contains`; the correlation id came back. Green: 658 tests, 0 failed; Checkstyle and PMD clean.
- [x] T099i Full build: on `acb401e`, with PR #46's fixes merged in, `./gradlew build -Dtest.noFailFast=true` (BUILD
  SUCCESSFUL): 3015 tests, 0 failed, 0 skipped; Checkstyle, PMD (main and test) and the coverage check passed.
  T036's formula and T038's `park` and `verified` fields are superseded by T099a and T099c.

## Phase 17: Review of PR #52 (29 Dec 2026)

- [x] T100a [US4] Pins on the resume, each failing with its own code removed: ALL_TARGETS_SHARED_PENDING in the park
  guard; the four claim columns cleared; a row under an expired claim resumed; no draft read once the run is
  stopped; the wired store's cap from `InflightProperties`.
- [x] T100b [US4] `resendSave` loses a row read with no `version_read`, as `resume` does. Red: "[lost] Expecting value
  to be false but was true".
- [x] T100c [US4] `ReconcileLateSuccessIT` joins the real writes to 005's real events: a resumed row and attempt 1's
  late share success (SUCCESS, slot freed, batch COMPLETED), and a save resend and attempt 1's late draft-saved
  (DRAFT_SAVED in attempt 2, ownership recorded). They passed on first run; dropping the share ids, raising
  `version_read` or keeping `attempt` in the resume's write makes them fail.
- [x] T100d [US4] The resent save parked again is now past the give-up budget too, so the case also covers FR-018a's
  "not given up" half.
- [x] T100e Closes T096h: a share line's `sharedDate` is read strictly as `yyyy-MM-dd` (dev team decision, 29 Dec
  2026), so a malformed one is an unreadable answer: a failed read here, 004's UNREADABLE_RESPONSE and 005's park.
  hearing's schema and view hold a date with no time. `sittingDay` keeps its first 10 characters. Red: 10 cases,
  among them a row settled SUCCESS from `2026-12-01garbage`.
  Green for T100a to T100e, before User Story 3's review fixes were merged in: 617 tests, 0 failed; Checkstyle and
  PMD (main and test) clean.
- [x] T100f Full build: on `56347c3`, with the fixes of PRs #46 and #49 merged in, `./gradlew build
  -Dtest.noFailFast=true` (BUILD SUCCESSFUL): 3105 tests, 0 failed, 0 skipped; Checkstyle, PMD (main and test) and
  the coverage check passed.

## Phase 18: Review of PR #54 (30 Dec 2026)

Each red task lands before its green one; a pin's red run is a recorded mutation, reverted.

- [x] T101a [US6] Red then green: `observer.runFinished` is called even when writing the run line throws, and an
  exception already leaving `run` stays the primary one (the line's own failure added as suppressed). `runFinished`
  goes in its own `finally`. `ReconcileRunnerTest` gains two cases, each with a Logback turbo filter throwing from
  the `job run finished` line (as a failing filter on the logging path would): a run that completes still calls
  `runFinished(COMPLETED)` once and throws the line's failure on; a run failing on its own (`unconfirmed()`
  throwing) throws its own failure, the line's added as suppressed, and calls `runFinished(FAILED)` once. Red
  (`./gradlew test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`, on `0f2e062`): 70 tests, 2 failed,
  "Wanted but not invoked: observer.runFinished(...)" and "Expecting message to be: \"synthetic\" but was:
  \"synthetic line failure\"". Green: `run` holds any other failure leaving it (an `Error` included) and throws it
  on; its `finally` calls `finish`, which writes the line and calls `runFinished` in its own `finally`, adding a
  line failure to the run's own as suppressed or, with none, throwing it on. Green
  (`./gradlew test --tests '*ReconcileRunnerTest' checkstyleMain checkstyleTest pmdMain pmdTest --continue
  -Dtest.noFailFast=true`): 70 tests, 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T101b [US6] Red then green: a FAILED run line carries the cause: the SQLSTATE `RunFence` classified, carried
  on `RunFailedException`, as one bounded field (no message text). plan.md (Logging) and 007's telemetry.md name
  the field on the run line. The field is `sqlState`, as `RunFence`'s own `Reconcile change failed: sqlState=...`
  line names it (007's telemetry.md named none for it); on a failed run only, its value is the SQLSTATE (five
  digits or upper-case letters), `unknown` when the failed change carried none or one not shaped as a SQLSTATE, and
  `none` when the run failed on anything other than a fenced change (that failure is thrown on); a run that did not
  fail has no such field (dev team decision, 30 Dec 2026). Seam: `RunFailedException.sqlState()`.
  `ReconcileRunnerTest` gains one case of five runs (a change failed with `23514`, with none, with free text, an
  unexpected failure, then a completed run); `ReconcileLoggingIT`'s failed run (P0001) asserts `sqlState` = `P0001`
  and its completed run asserts no `sqlState`. Red (`./gradlew test --tests '*ReconcileRunnerTest' --tests
  '*ReconcileLoggingIT' -Dtest.noFailFast=true`, on `49488c6` with the seam): 75 tests, 2 failed, "[the cause of
  each failed run, bounded] Expecting actual: [null, null, null, null, null] to contain exactly (and in same
  order): [\"23514\", \"unknown\", \"unknown\", \"none\", null]" and "could not find the following map entries:
  [\"sqlState\"=\"P0001\"]". Green: the runner keeps the cause with the outcome and `runLine` writes `sqlState` on a
  failed run only, bounded by the SQLSTATE pattern; plan.md's run line row and 007's telemetry.md `job run
  finished` row name the field (an addition only; no other 007 change). Green (`./gradlew test --tests
  '*ReconcileRunnerTest' --tests '*ReconcileLoggingIT' --tests '*ReconcileGiveUpIT' checkstyleMain checkstyleTest
  pmdMain pmdTest --continue -Dtest.noFailFast=true`): 82 tests (49 + 4 + 29), 0 failed; Checkstyle and PMD (main
  and test) clean.
- [x] T101c [US6] `ReconcileLockIT`'s wait for the successor's lease is bounded by `PATIENCE`, as
  `OrphanedSlotIT.awaitALockWait` is, so a regression fails the case instead of hanging the build. Test only: the
  killed-instance case's loop firing the successor every 200 ms asserts, before each firing, that the monotonic clock
  is still within `PATIENCE` (30 s) of the loop's start ("[the successor ran within the patience]"); the lease lapses
  at most `lockAtMostFor` (6 s) after it was taken, so the bound is never met by a working build. Red (a recorded
  mutation, not committed, reverted from a copy: `JdbcRunLock.acquire`'s takeover made never to match, `AND false`
  added to `lock_until <= clock_timestamp()`; `./gradlew test --tests '*ReconcileLockIT.an_instance_killed_mid_change*'
  -Dtest.noFailFast=true`): 1 test, 1 failed after 30 s, "[the successor ran within the patience] Expecting actual:
  360348818098375L to be less than: 360348815059708L" (before this task, the same mutation left the loop firing for
  ever). Green (`./gradlew test --tests '*ReconcileLockIT' checkstyleTest pmdTest --continue
  -Dtest.noFailFast=true`): 10 tests, 0 failed; Checkstyle and PMD on the test sources clean.
- [x] T101d [US5] Red then green: `freeOrphan` locks the slot `FOR UPDATE SKIP LOCKED`; a slot whose lock is held
  is carried forward to the next run and the run goes on to its checks (FR-007: work not reached does not stop
  give-ups being checked). plan.md (Orphaned slots) says so. Dev team decision, 30 Dec 2026: the free skips a busy
  slot rather than waiting on it to the cutoff, which plan.md allowed before (a timeout at the cutoff ends the run
  `cut_off`). `OrphanedSlotIT` (14 cases): one new case, a held slot lock no longer cuts the run off: slot 6's lock
  held by a second connection (no sleep), slot 7 an orphan after it, the runner under a 4 s lease completes, slot 6
  left as it was, slot 7 freed and counted alone in `slotsFreed`, and the next run frees slot 6 once its lock is let
  go; T045's bounds case, which pinned the wait to the cutoff that this task retires, now pins the skip: the store's
  free meeting the slot's lock held in another session answers false at once, not cut off, a second or more before
  the cutoff on the database clock, nothing landed, freed by the next run; T050c's case of an orphan taken again by
  its own hearing in a transaction still open keeps its assertions (the change is lost, the slot held, the row still
  records it) but waits until the free has returned or a session waits on a lock (`awaitDoneOrALockWait`, bounded by
  `PATIENCE`), since the free no longer waits. The run's count of the skipped slot as carried forward lands with
  T101f. Red (`./gradlew test --tests '*OrphanedSlotIT' -Dtest.noFailFast=true`, on `c86b189`): 14 tests, 2 failed,
  "[the run goes on past the busy slot to its checks] expected: COMPLETED but was: CUT_OFF" and "[not cut off: the
  slot whose lock is held is skipped] expected: null but was: RunCutOffException: Reconcile change cut off:
  TIMED_OUT"; T050c's case passed, as it must. Green: `JdbcReconcileStore.freeOrphan` locks the slot
  `FOR UPDATE SKIP LOCKED`, false and nothing written when the lock is held; its Javadoc and the port's say so;
  plan.md (One run, pass 1, and the fence's cut-off rule) and data-model.md (Orphaned slots) say so. Green
  (`./gradlew test --tests '*OrphanedSlotIT' --tests '*ReconcileLoggingIT' --tests '*ReconcileRunnerTest'
  checkstyleMain checkstyleTest pmdMain pmdTest --continue -Dtest.noFailFast=true`): 67 tests (14 + 4 + 49), 0
  failed; Checkstyle and PMD (main and test) clean. Mutation (not committed, reverted from a copy;
  `./gradlew test --tests '*OrphanedSlotIT' -Dtest.noFailFast=true`): the slot's lock clause dropped: 14 tests, 3
  failed (T050c's "[the change is lost] Expecting value to be false but was true", and the two new cases, cut off
  waiting at the `UPDATE`).
- [x] T101e [US6] Pins: the run line is written when an unexpected exception escapes `run` (FAILED); the runner
  with `freeOrphan` answering `false` does not count it in `slotsFreed`. Test only, over behaviour T050 and T046
  built. `ReconcileRunnerTest` gains two cases: `unconfirmed()` throwing an unexpected failure writes one WARN run
  line with `runResult` = `failed` and throws the failure on; two orphaned slots, the first's free answering false
  and the second's true, count one slot freed. Mutations (not committed, reverted from a copy, in one run;
  `./gradlew test --tests '*ReconcileRunnerTest' -Dtest.noFailFast=true`): the run line written only when no failure
  is leaving the run, and every free attempted counted in `slotsFreed`: 73 tests, 4 failed, "[one run line] Expected
  size: 1 but was: 0", "[only the slot freed counted] expected: 1 but was: 2", and two earlier cases that read the
  line (T101b's, `NoSuchElementException` finding no run line; T101a's, "[the line's failure added as suppressed]").
  Green (`./gradlew test --tests '*ReconcileRunnerTest' checkstyleTest pmdTest --continue -Dtest.noFailFast=true`):
  73 tests, 0 failed; Checkstyle and PMD on the test sources clean.
- [x] T101f [US5] Red then green: a slot whose free is lost to another writer is counted as carried forward, as a
  lost write is in every other pass; `RunCounts` Javadoc says what `slotsFreed` and `carriedForward` count. Since
  T101d, a slot skipped because its lock is held answers false too, and is counted the same way.
  `ReconcileRunnerTest` gains a case: two orphaned slots, the first's free answering false, count one freed and one
  carried forward; `OrphanedSlotIT`'s busy-slot case (T101d) asserts the busy slot carried forward. Red
  (`./gradlew test --tests '*ReconcileRunnerTest' --tests '*OrphanedSlotIT' -Dtest.noFailFast=true`, on
  `8a80e4c`): 88 tests, 2 failed, "[one slot freed, the lost one carried forward] expected: RunCounts[...,
  carriedForward=1, slotsFreed=1, ...] but was: RunCounts[..., carriedForward=0, slotsFreed=1, ...]" and "[the busy
  slot carried forward] expected: 1 but was: 0". Green: the runner's pass 1 counts a free answering false as carried
  forward; `RunCounts` says `slotsFreed` counts only frees that took effect and `carriedForward` also each write
  lost to another writer (a slot's free lost or skipped, a lost compare-and-set, a row left undecided). Green
  (`./gradlew test --tests '*ReconcileRunnerTest' --tests '*OrphanedSlotIT' --tests '*ReconcileLoggingIT' --tests
  '*ReconcileLockIT' checkstyleMain checkstyleTest pmdMain pmdTest --continue -Dtest.noFailFast=true`): 102 tests
  (74 + 14 + 4 + 10), 0 failed; Checkstyle and PMD (main and test) clean.
- [x] T101g Red-or-pin then green: `ReconcileConfiguration.fenceTransactions` sets `READ COMMITTED`, as
  `moveTransactions`' Javadoc says the fence's is. Red: `{test}/config/ReconcileConfigurationTest.java` (plain unit,
  no Spring context), two cases: the fence's template and the move's are each `PROPAGATION_REQUIRES_NEW` at
  `ISOLATION_READ_COMMITTED` (the move's case passes, as it must). Red (`./gradlew test --tests
  '*ReconcileConfigurationTest' -Dtest.noFailFast=true`, on `5e77726`): 2 tests, 1 failed, "[READ COMMITTED, as the
  move's Javadoc says the fence's is] expected: 2 but was: -1" (`ISOLATION_DEFAULT`). Green:
  `fenceTransactions` sets `ISOLATION_READ_COMMITTED`, so the re-checks under a row's lock read what committed before
  them whatever the data source's default; its Javadoc says so. Green (`./gradlew test --tests
  '*ReconcileConfigurationTest' --tests '*RunFenceIT' --tests '*OrphanedSlotIT' --tests '*ReconcileLockIT'
  checkstyleMain checkstyleTest pmdMain pmdTest --continue -Dtest.noFailFast=true`): 47 tests (2 + 21 + 14 + 10), 0
  failed; Checkstyle and PMD (main and test) clean.
- [x] T101h [US6] `ReconcileLockIT`'s fast-instance-clock case and T047 are reworded to what the case shows:
  deadlines are judged on the database clock and two readings of the monotonic clock, so an instance clock offset
  cancels out (FR-010). Wording only, every assertion kept: the case is renamed
  `an_instance_clock_offset_should_cancel_out_and_decide_nothing_early`, its display name, its comment and the
  `TEN_MINUTES` Javadoc say the offset cancels out, the class Javadoc no longer claims a clock ten minutes ahead for
  the lease case, and T047's text (the case list and case 7) is reworded in place. No red run: no behaviour
  changed. Green (`./gradlew test --tests '*ReconcileLockIT' checkstyleTest pmdTest --continue
  -Dtest.noFailFast=true`): 10 tests, 0 failed; Checkstyle and PMD on the test sources clean.
- [x] T101i [US6] The run line's `settled` counts: follow 007's telemetry.md for their shape; if it names one field
  holding the map, keep it and record why here. Kept as it is: one field, `settled`, holding status to count
  (`{SUCCESS=1}`), as T050d pins it. 007's telemetry.md gives the `job run finished` line "`job`, `runId`,
  `runResult`, start, end, 006's counts" and names no field per status, and wherever it writes counts keyed by a
  value it writes one field holding the map: `calls` (dependency to count) on the search and submit lines, and
  `settings` (setting name to value) on the start-up line. 007 owns the field shapes, so one field per status would
  add names 007 has not given; how the map is rendered for queries is its encoder's (dev team decision, 30 Dec
  2026). plan.md's run line row says so. No code or test changed.
- [x] T101j Full build and coverage, recorded here with the commit. Full build after T101a to T101i, on `4033655`
  (`./gradlew build -Dtest.noFailFast=true`): the first run exited 1, 3164 tests, 1 failed, 004's
  `HearingReadClientTest$CallHook.a_refused_connection_should_be_told_as_no_answer_connect_failure` (on the loaded
  machine a refused connection was reported as a 5 s connect timeout; no class this phase changed takes part); that
  class alone then passed (62 tests, 0 failed), and the full build once more: exit 0, 3164 tests, 0 failed, 0
  skipped; Checkstyle and PMD (main and test) clean. JaCoCo from a report regenerated on that commit
  (`./gradlew jacocoTestReport`, which ran the suite again: 3164 tests, 0 failed): line 99.51 % (6319 of 6350),
  branch 96.36 % (2856 of 2964), against the 0.88 / 0.85 gate.

- [x] T101k [US6] Red then green: `finish` keeps the run's own failure whatever the run line or `runFinished` throws,
  an Error included: a failure already leaving the run stays the one thrown, the line's and the observer's added to it
  as suppressed; with none, the line's is thrown and the observer's added to it. Red `91525aa`
  (`./gradlew test --tests '*ReconcileRunnerTest'`): 77 tests, 3 failed, each "[the run's own failure]" or
  "[the line's failure]" getting the line's Error or the observer's failure instead. Green: `ReconcileRunnerTest` and
  `ReconcileLoggingIT`, 81 tests, 0 failed. `OrphanedSlotIT`'s case for a slot taken again is renamed to what it now
  shows (the free skips a locked slot).

## Phase 19: Reconcile scenarios as unit tests (30 Dec 2026)

- [x] T102 Pin (corrected by T102a): `{test}/reconcile/ReconcileScenariosTest.java`, the six journeys of a hearing whose outcome never
  arrives, one nested group each, with the real `ReconcileDecider` inside a real `ReconcileRunner`, the store,
  hearing's record and the observer mocked, and the real `ReconcileExpiredWaitRule` called directly (no Spring
  context, no database): (1) no
  outcome arrives: each expired save wait moved to UNCONFIRMED, and a run within the settle delay writing nothing;
  (2) give up: left within the budget, given up past the deadline as NOT_SHARED with OUTCOME_NOT_CONFIRMED,
  VERIFIED when its day read not shared and UNVERIFIED when the read failed; (3) shared by a clerk: SHARED_ELSEWHERE with the clerk and the hearing day, before and past the
  deadline; (4) shared but the event lost: SUCCESS with the submitter as `shared_by`, never given up or sent again;
  (5) resume after a confirmed save: resumed once at DRAFT_SAVED, or at ATTENDANCE_SENT with a defendant
  confirmed, never again once `resumed_at` is set, and not at all without the ownership record; (6) save never
  reached hearing: resent once with the draft or none at the version read, never with a draft a version on, never
  again once `resumed_at` is set. What the store's writes do to the database (slots freed, batch status and counts,
  search hiding a row) is outside a mock and stays with the integration suites (`ExpiredWaitIT`,
  `ReconcileGiveUpIT`, `ReconcileSettleIT`, `ReconcileResumeIT`, `ReconcileQuickstartIT`, `MixedOutcomeRestartIT`).
  Green on its first run: 18 tests, 0 failed; Checkstyle and PMD clean. The mutations each group bites under are
  listed in T102a, as corrected by T102b.
- [x] T102a Review of PR #56 (30 Dec 2026): the cases use only rows the store can hold (UNCONFIRMED at DRAFT_SENT,
  ATTENDANCE_SENT or SHARE_SENT; a resumed row at attempt 2). The case adding up the test's own starting values is
  removed: it could not fail, and SC-002 gives 39 minutes (43 if the previous runner has gone down). The resumes
  start from ATTENDANCE_SENT with nobody confirmed (resumed at DRAFT_SAVED) and SHARE_SENT with the defendant
  confirmed (resumed at ATTENDANCE_SENT), so the expected step is never the row's own; the "already resumed" and
  "not recorded as bulk's" cases stop at ATTENDANCE_SENT. The "within its budget" case is a SHARE_SENT row with no
  ownership record, never resumed, whose draft is never read. New case: the budget ended with the deadline not yet
  passed, not given up. This batch's lines carry no sharer, so SUCCESS must take the submitter from the batch. 18
  tests, 0 failed; Checkstyle and PMD clean. Each group bites under a mutation, reverted: a resume at the row's own
  step (2 failed); a give-up on the budget ended instead of the deadline (1); the settle delay ignored (1, group 1);
  the expired-wait rule repeating a save (1, group 1); a clerk's share recorded as the submitter's (2, group 3);
  SUCCESS taking the line's sharer (2, group 4); the `resumed_at` guard removed (2); this batch's lines read as
  another sharer's (2); every give-up UNVERIFIED (2); a resend on a draft a version on (1).
- [x] T102b Second review of PR #56, and the follow-ups from PR #55's review moved here (30 Dec 2026):
  - The budget-ended case is a row the store can return: resumed (attempt 2, `resumed_at` set) and back in
    UNCONFIRMED, its budget ended but within its new settle delay, so its deadline (the later of the two) not yet
    passed (`Phase.BUDGET_ENDED(false, true, false)`). A give-up on `budgetEnded()` still fails it (1 failed).
  - The scenarios' settings are the starting values as `application.yaml` gives them (a 255 s lease, not 4 min),
    and a new case shows `ReconcileSettingsRules` accepts them.
  - Red `e46f475`, then green: `ReconcileRunner` keeps the run's own failure when the classifier fails (the run
    line carries `unknown`, the classifier's failure added to the run's as suppressed), and `joined` compares by
    identity, so a different failure equal to the one held is still added. `PMD.CompareObjectsWithEquals` is
    suppressed on `joined`, as identity is what `addSuppressed` refuses and a failure may override `equals`. Red
    run: 123 tests, 2 failed, both on their assertions.
  - Pin: the runner bean is given `failureSqlState()`, shown through `ReconcileConfiguration.reconcileRunner` with a
    store query failing on SQLSTATE 08006; with the bean built without the classifier, it fails (1 failed).
  - `ReconcileQuickstartIT.reset()` no longer clears the slots, so the suite fails if `seed` stops doing so (18
    tests, 0 failed without them).
  - Wording: `lockAtLeastFor` in `ReconcileSettings` and `ReconcileProperties` is counted from when the lease was
    taken; `Ended`'s and the run line's `none` and `unknown`; `ReconcileFaultIT.assertSc003` says reconcile sends no
    command, not that nothing is shared twice; `CLAUDE.md` says PRs #40 and #55 are merged and, for feature 4,
    that `on` needs 005's outcome source too.

## Phase 20: Follow-ups from the approval of PR #54 (30 Dec 2026)

- [x] T103a [US6] Red then green: a failure is never suppressed into itself. `finish` holds the same failure once
  when the run line, or `runFinished`, throws the very failure already held (`Throwable.addSuppressed` refuses
  self-suppression with `IllegalArgumentException`, which would have skipped `runFinished` and hidden the run's own
  failure). Red `f635650`: "[the run's own failure]" and "[the line's failure]" each getting `IllegalArgumentException:
  Self-suppression not permitted`.
- [x] T103b [US6] Red then green: a failure escaping the run outside a fenced change (a store query failing, with the
  database down for example) carries its SQLSTATE on the failed run line, not `none`: the runner takes a classifier,
  and the configuration gives it `RunFence.sqlState`, so the core imports no JDBC type; `unknown` when the value is not
  shaped as a SQLSTATE, `none` when the failure carries none. The failure is still thrown on, as before. plan.md
  (Logging), 007's telemetry.md run line row and the package docs say so. Red `f635650`: "[the query's SQLSTATE,
  bounded]" got `["none", "none", "none"]`, and the configuration's classifier answered null for a
  `DataAccessResourceFailureException` caused by SQLSTATE `08006`. Green: `ReconcileRunnerTest`,
  `ReconcileConfigurationTest`, `ReconcileLoggingIT` and the fence suites, 108 tests, 0 failed; Checkstyle and PMD
  clean.

## Phase 21: Review of PR #55 (30 Dec 2026)

- [x] T104a Docs: dispatch `on` needs both 006's expired-wait pair and 005's outcome source
  (`BULK_EVENTS_ENABLED=true`), or start-up refuses it (`PipelineDefaultsAutoConfiguration.dispatchGate`
  passes `defaultRule || source instanceof InactiveOutcomeSource`), and then opens only while that source is
  active: README's `BULK_PIPELINE_DISPATCH` row, `CLAUDE.md` (feature 4, in both places) and the config package
  docs, which now name 005's half too.
- [x] T104b quickstart.md's `seed` frees every slot before it deletes the rows (a slot the Resume case left on the
  hearing broke `bulk_inflight_row_fk`), and `ReconcileQuickstartIT`'s `seed` does the same. Shown by taking the
  slot clearing out of the suite's `reset()` (reverted): with the old `seed` 18 tests, 13 failed on the foreign
  key; with the new one 18 tests, 0 failed.
- [x] T104c `ReconcileFaultIT` claims only what it shows: the SC-003 check says reconcile sends no command (dispatch
  is off), and the suite's Javadoc names where the rest is shown (the pipeline never sharing twice,
  `MixedOutcomeRestartIT`; no change half applied, `ReconcileLockIT`; the free and take race, `OrphanedSlotIT`;
  one event id's de-duplication, 005). The killed-runner case is a runner killed between two changes; the replayed
  case is late and repeated successes, each with a new event id; the slot re-taken case asserts `held_slot` = 1.
- [x] T104d `ReconcileFaultIT`'s killed-runner case takes a two-minute lease, so a stall of a busy machine cannot
  cut the run off, and lapses it by moving `lock_until` into the past on the database clock, as `ReconcileLockIT`
  does, instead of waiting out a 6 s lease. `ReconcileFaultIT` and `ReconcileQuickstartIT`: 27 tests, 0 failed.
- [x] T104e README's `BULK_RECONCILE_LOCK_AT_LEAST_FOR`: the least a lease is held counts from when it was taken
  (`JdbcRunLock.release` sets `lock_until` to `locked_at` plus the setting), not from when its run ends.
- [x] T104f `CLAUDE.md`: 006 is on `main` through PRs #43, #44, #46, #49, #52 and #54, with Phase 9 on
  `dev/006-polish` (PR #55).

## Dependencies and execution order

- Phase 1 first (T001 before any code). T002 and T003 in parallel.
- Phase 2 blocks every story. Inside it: T004→T005 first (every IT migrates through V5); T006/T007,
  T008/T009, T010/T011 and T014/T015 are independent of each other; T012 needs T011; T013a→T013b before T014 (its missing-`resultLines` case); T016 needs T005 and T014's `UnconfirmedRow` seam;
  T018 needs T008, T014 and T016's seams; T020/T021 last.
- Phase 3 (US1) needs only T005 and T021; it touches `JdbcReconcileStore` (T025) before Phase 4.
- Phases 4, 5, 6 change the same `ReconcileDecider`, `ReconcileRunner` and `JdbcReconcileStore`: land in
  order 4 → 5 → 6. Phase 5's FR-018a case needs Phase 6's save resend only to be exercised end to end;
  it is seeded by SQL in T037.
- Phase 7 (US5) needs Phase 2 only; it lands after Phase 6.
- Phase 8 needs Phases 4 to 7 (it runs whole runs). Phase 9 last; T054 needs T027.
- Dispatch stays `off` in every deployed environment until Phase 5 at least has landed.

## Parallel examples

- Phase 2: T006 (`ReconcileSettingsRulesTest`), T008 (`ReconcileDefaultsAutoConfigurationTest`), T010
  (`JdbcRunLockIT`) and T014 (`ReconcileHearingReaderTest`) touch different files.
- US1: T022 (`ReconcileExpiredWaitRuleTest`) beside T024 (`ExpiredWaitIT`).
- US2: T029 (decider unit) beside T031 (`ReconcileSettleIT`).
- US3: T033 (decider) beside T035 (runner sizing) beside T037 (`ReconcileGiveUpIT`).
- US4: T041 (decider) beside T043 (`ReconcileResumeIT`).
- Phase 9: T051, T052, T055 and T056 are independent.

## Implementation strategy

MVP: Phases 1 to 5 (every P1 story): expired waits free their slots, UNCONFIRMED rows settle or are
given up within the budget, and "Failed to share" appears. Phase 3 alone is not releasable with
dispatch on. Then US4 (resume), US5 and US6, then the joint suites and 005's `BulkJourneyIT` switch,
which unblocks end to end on STE-42.

## Suggested PR boundaries (each against `main`, full build green)

1. Phase 1 and T004–T009: decisions, V5, settings validation, the hook port.
2. T010–T021: lease, fence, reader, store queries, runner, scheduler (a run that changes nothing).
3. Phase 3 (US1): expired-wait rule and move, wiring.
4. Phase 4 (US2): settling.
5. Phase 5 (US3): give-up, checks, late success, search labels.
6. Phase 6 (US4): resume and save resend.
7. Phases 7 and 8 (US5, US6): orphaned slots, lock suite, logging.
8. Phase 9: threshold, fault and joint suites, `BulkJourneyIT` on `on`, quickstart test, docs, final build.

## Open points

Resolved in the docs after the analysis of 23 Dec 2026, no code changed: FR-026's
starting values (dev team decision, 23 Dec 2026; T001) and its full settings list; the names the plan used
that are not on `main` (`cp.PipelineQueryHttp` under `cp.HearingReadClient`, `pipeline.QueryResult`
for reads, the `HearingDraft` classification with `DraftOwners.namesBatchAt` in place of a
`DraftRule`); `offenceId` required on every share line; `UnconfirmedMove` opening and bounding its
own transaction (T025); the cp reader returning raw lines and the core deciding (T014, T015, T029);
the reader's test hook point (T014); `verification-period ≥ interval + lock-at-most-for`; the
worst-case read count; `ReconcileProperties`; the template line count; slot taking re-implemented
(T044); 006's own lines after commit (T038); the constitution version (1.2.0); the joint suite names
(T024, T026, T053); 005's `now()` beside 006's `clock_timestamp()` (data-model.md, Timing); the
scheduler (Boot's, not 005's sweep scheduler; since T076, reconcile's own, dev team decision, 24 Dec
2026).

Decided after the analysis (dev team decisions, 23 Dec 2026):

1. **F1**: 004's `HearingReadClient.shareLines` treats a missing or null `resultLines` as a failed
   read; an empty array stays "not shared" (T013a, T013b; T014's missing-`resultLines` case relies on
   it). Merge gate: confirm on STE-42 that an unshared day answers `"resultLines": []`.
2. **Call-hook step tag**: reconcile's reads keep 004's step `read`; no 004 change.
3. **A non-2xx read other than 401 or 403** (400, 404, 409 …) is a failed read, never
   TECHNICAL_FAILURE: row unchanged, or an unverified give-up re-checked until its period ends.
4. **Double failure line**: 004's `PipelineQueryHttp` WARN line is kept beside 006's own line, as 005
   accepts (no 004 change).

5. **Quickstart timings** (dev team decision, 23 Dec 2026, as the option that changes no behaviour): the rule stays as
   plan.md states it, and quickstart.md's short timings become interval 2 min, lease 110 s, least
   hold 5 s, margin 5 s, read timeout 5 s and at most 10 give-up checks a run (worst case 96 s
   inside 105 s); since T060 a round also costs its 2 s connect time, so the read timeout is 3 s
   (worst case still 96 s). `ReconcileSettingsRulesTest` pins them passing and refused at the default 50;
   `ReconcileSettingsValidatorTest` pins them starting when bound, and gains one case for each
   setting bound through properties (each zero duration refused under its own name; reads in flight,
   least and most checks a run, read timeout and give-up budget each breaking one rule) and two
   bind-validation cases (`reads-in-flight=0`, a blank `interval`). These are pins: they passed on
   first run against the T007 code, and swapping `connectTimeout` with `runMargin` and
   `readsInFlight` with `giveUpChecksPerRun` in the validator made 5 of them fail (reverted).

6. **Hook fields** (dev team decision, 24 Dec 2026): `runFinished` carries the run id, start and end
   beside the outcome and counts, and `GiveUpEvent` carries `draftRead`, as 007's hook-calls.md names
   them (lines 113 and 116); closed by T062 and T063.

Settled after review, 23 Dec 2026 (by 004's spec, not a new decision): a share answer with a missing or null
`resultLines`, unreadable since F1, is settled by 004's read step as any unreadable 2xx, TECHNICAL_FAILURE
(UNREADABLE_RESPONSE) by 004's edge cases and FR-034, and parked ALL_TARGETS_SHARED_PENDING by 005's
applier; T013b is corrected in place to say so (T083; pinned by `ReadStepIT` and `SharedReadIT`).

Open after Phase 14 (for the team): a row parked CONFLICT_PENDING and settled NOT_ELIGIBLE (NOT_PERMITTED) on
a refused read keeps 005's `failure_detail`, as built before the review; neither spec.md nor data-model.md says
whether it should be kept or cleared (T096f pins today's behaviour). The share date's
strict parse (T096h) is closed by T100e.

Open after Phase 12: none. T092g closed by option (a) (dev team decision, 25 Dec 2026), a 004 class change
to `PipelineQueryHttp` approved for that task; T079's `shutdownNow()` pin stands.

Open after User Story 4 (follow-up outside this branch): `ExpiredWaitIT` measures a moved row against a
fixed 3.5 s bound and waits on wall-clock time (an Awaitility 20 s wait, "the claim was still live after the
deadline"), so under heavy machine load or a database clock drifting from the test clock it fails with no
code change (full builds on `adb634e` and `819eac8`; green on `327a226`, T044b). The follow-up measures its
bounds on the database clock alone, derived from the lease, and drops or widens the fixed bound, without
loosening what each case asserts. `ReconcileResumeIT`'s `Bounds` case, which reads the database clock one
round trip after the cutoff, belongs in the same follow-up.
