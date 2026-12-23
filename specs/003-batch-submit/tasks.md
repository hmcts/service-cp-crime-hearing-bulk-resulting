# Tasks: Submit a batch for bulk resulting (the unbuilt remainder)

**Input**: `specs/003-batch-submit/` — spec.md, plan.md, data-model.md, contracts/consumed-apis.md,
quickstart.md
**Branch**: `dev/003-submit-checks`, from `main` at `c56890a` (PR #32 merged; `./gradlew build` green).
Rebased on 22 Dec 2026 onto `main` at `40971dd` (004 and 005 merged; baseline `./gradlew build` green
before and after); T001 to T011's commits were applied unchanged; the SHAs below are the rebased ones,
committed on the local branch `dev/003-submit-checks-rebased` and pushed as `dev/003-submit-checks`
**Tests**: mandatory (constitution Principle II). Every behaviour task is a pair: a **red** test task
that lands its compile-safe seams (ports, records, exceptions, stub methods) so the recorded red run
is a failing assertion, never a compile error; then a **green** implementation task that quotes the
green run. A task that only pins code already built says so and records its first run as green.
Tick a task with its commit SHA once its test passes in a full `./gradlew build`.

**Paths**: `{main}` = `src/main/java/uk/gov/hmcts/cp/bulkresulting`,
`{test}` = `src/test/java/uk/gov/hmcts/cp/bulkresulting`.

**Starting point** (`c56890a`): built and not tasked here — `POST /batches` request checks
(FR-001, FR-002, FR-004, FR-005), the replay rule and fingerprint (FR-003), the submitter profile
read (FR-006), the hearing read for case ids and the telemetry reference (FR-033a), the take and its
store and bounds (FR-019 to FR-025) and V2 (FR-034), but not the uncertain commit's read back
(`JdbcBatchStore` answered every store failure 503), nor `BatchTakeConcurrencyIT` and `MigrationV2IT`
(plan rows US4 3 / SC-003, Take bounds, FR-034 and No RESERVING; SC-003 was shown only with 5
hearings in `BatchSubmitIT`): those are T051 to T053, added on 22 Dec 2026, the submit route
and its permission rule with the UI stub (FR-031, FR-031a, FR-036a), and `TemplateLinkCheck.intact`
(used by 004). Missing: FR-007 to FR-018, FR-026 to FR-028, and FR-029 to FR-037 for the new calls.

**Decisions taken for this task list** (recorded in plan.md by T036):
- Reference data, no new client class (dev team decision, 21 Dec 2026): the organisation unit read
  (consumed read 2) and the result definitions by ids read (read 1 of the template, consumed read 6)
  are new methods on the existing `cp/ReferenceDataClient`; the notepad read (consumed read 7) is the
  existing `cp/NotepadDefinitionsClient`'s parse, extended with 003's fields, sent through
  `CpHttpClient` (FR-029's retries and correlation id) by a submit-side method on that class. The
  pipeline's cached `definitions` path and its `read` stay as they are.
- Contract: built against the released api **0.4.0** (T058); `HEARING_DATE_OUT_OF_RANGE` is gone and
  the batch reads answer 503 `BATCH_DATA_CORRUPTED` for stored data the contract does not define.
- Parity fixtures (plan, NEEDS CLARIFICATION on their source): the default is taken — the hearing
  user interface's lines captured once in a development test environment (STE-42,
  `src/test/resources/draft/*.json`, already synthetic) are reused as the parity fixtures.

## Phase 1: Setup

- [x] T001 Record the baseline in this file's header (main `c56890a`, full build green) and create
  the empty packages `{main}/telemetry` and `{test}/telemetry` with `package-info.java` stating their
  responsibility (default adapters of 003's observer ports; may depend on `submit.port` and
  `template.port` only). The header already records the baseline; the tasked branch starts at
  `4cad851` (tasks.md only on top of `c56890a`). No behaviour, so no red run (`660791e`)

## Phase 2: Foundational — the Common Platform reads (blocks Phases 3 and 4)

Each read goes through `CpHttpClient` as the submitter (`CJSCPPUID` unchanged,
`CPPCLIENTCORRELATIONID` when sent), with its response checks (consumed-apis.md) and FR-030's
mapping: no answer after the retries → 503 `DEPENDENCY_UNAVAILABLE`; 401/403 → 403
`DEPENDENCY_ACCESS_DENIED`; any other error or a malformed body → 502 `DEPENDENCY_FAILED`.

- [x] T002 [P] Red: organisation unit by id (consumed read 2) in `{test}/cp/ReferenceDataClientSubmitTest.java`
  (WireMock): path `/referencedata-query-api/query/api/rest/referencedata/organisation-units/{id}`,
  Accept `application/vnd.referencedata.query.organisation-unit+json`, headers passed through; 404 or
  a 200 without `oucode` → absent; a blank or non-string `oucode` or a non-object body → 502; 401,
  403 → 403; 408, 429, 503, 504 and a reset after the retries → 503; 500 → 502. Seams:
  `{main}/submit/port/CourtCentres.java` (`Optional<String> ouCode(UUID courtCentreId, CallerContext)`),
  `ReferenceDataClient.ouCode` returning empty. Red (`./gradlew test --tests '*ReferenceDataClientSubmitTest'
  -Dtest.noFailFast=true`): 18 tests, 15 failed, each on an assertion (`Expecting Optional to
  contain: "B01ZZ00" but was empty.`; `Expecting code to raise a throwable.` for every malformed
  body and failure status); the 404 and the two answers without `oucode` passed against the seam
  (pins) (`2857cf2`)
- [x] T003 Green: `ReferenceDataClient.ouCode` with `getJsonOrAbsent`; quote the green run. Green
  (`./gradlew test --tests '*ReferenceDataClientSubmitTest' --tests '*ClientsTest'
  -Dtest.noFailFast=true`): 40 tests, 0 failed (18 + the search's 22 unchanged). A null `oucode` and
  a 2xx with no body are read as absent, as a missing one is (`c3bbb51`)
- [x] T004 [P] Red: hearing facts for the court checks (consumed read 3) in
  `{test}/cp/HearingClientTest.java`: `courtCentre.id` and every `hearingDays[].sittingDay`'s first
  ten characters read into `HearingFacts` (`courtCentreId`, `sittingDates`); `courtCentre.id` missing
  or not a UUID, `hearingDays` not an array, a `sittingDay` under ten characters or not starting with
  an ISO date → 502. Seams: the two new `HearingFacts` components, filled with null/empty. Red
  (`./gradlew test --tests '*HearingClientTest' --tests '*StoredBatchSubmissionServiceTest'
  --tests '*TelemetryReferenceTest' -Dtest.noFailFast=true`): 44 tests, 21 failed, each on an
  assertion in `HearingClientTest` (`expected: c0000000-0000-4000-8000-000000000001 but was: null`;
  `Expecting code to raise a throwable.` for each of the 20 malformed answers); an empty
  `hearingDays` and a 404 passed against the seam (pins); the submit's unit tests, given the new
  components, 21/21 unchanged (`81437c4`)
- [x] T005 Green: `HearingClient` reads and checks them; existing callers of `HearingFacts` updated.
  Green (`./gradlew test --tests '*HearingClientTest' --tests '*StoredBatchSubmissionServiceTest'
  --tests '*TelemetryReferenceTest' --tests '*BatchSubmitIT' -Dtest.noFailFast=true`, with
  Checkstyle and PMD): 67 tests, 0 failed (`BatchSubmitIT`'s 23 unchanged: its stubs already carry
  `courtCentre` and `hearingDays`). `hearingDays` absent or null is not an array (502), as the
  response checks require it (`9f51727`)
- [x] T006 [P] Red: listed hearing ids for the submit (consumed read 5) in
  `{test}/cp/ListingClientTest.java`: query `allocated=true`, `jurisdictionType=MAGISTRATES`,
  `ouCode`, `startDate` = `endDate`, `businessType`, `useMaxPageSize=true`, no courtroom or session;
  every `hearings[].id` counted with or without a hearing day; `pageCount` 2 under this service's cap
  → truncated; `results` 4,000 with `pageCount` 1 → not truncated; `results` above the entries
  returned with `pageCount` 1 → not truncated; missing or non-integer `results` or `pageCount` → 502;
  an entry without a UUID `id` → 502. Seams: `{main}/submit/port/BulkListings.java`
  (`ListedHearings listed(String ouCode, LocalDate date, String businessType, CallerContext)`),
  record `{main}/submit/ListedHearings.java` (`Set<UUID> hearingIds`, `boolean truncated`),
  `ListingClient.listed` returning an empty answer. Red (`./gradlew test --tests '*ListingClientTest'
  --tests '*ClientsTest' -Dtest.noFailFast=true`): 46 tests, 21 failed, each on an assertion in
  `ListingClientTest` (WireMock's `Expected at least one request matching` for the query; `Expected
  size: 2 but was: 0`; `Expecting value to be true but was false` for `pageCount` 2; `Expecting code
  to raise a throwable.` for the 16 malformed answers); the three answers with no hearings passed
  against the seam (pins); the search's `ClientsTest` 22/22 unchanged (`f62c18b`)
- [x] T007 Green: `ListingClient.listed` (the search's candidate mapping and its cap untouched).
  Green (`./gradlew test --tests '*ListingClientTest' --tests '*ClientsTest' --tests '*HearingSearchIT'
  -Dtest.noFailFast=true`, with Checkstyle and PMD): 100 tests, 0 failed (the search's suites
  unchanged). A 2xx with no body is 502, as for the search (`bc8a2bc`)
- [x] T008 [P] Red: result definitions by ids (template read 1, consumed read 6) in
  `ReferenceDataClientSubmitTest`: `result-definitions?on={date}&ids={a,b}` (distinct, comma kept),
  Accept `application/vnd.referencedata.query-result-definitions-by-ids+json`; entries read into
  `{main}/template/ResultDefinitionFacts.java` (`id`, `shortCode`, `label`, `level`, `category`,
  `financial`, groups split on commas and trimmed, `excludedFromResults`); an id missing from the
  answer is absent from the map; each response check of row 6 → 502; failure mapping as above.
  Seams: `{main}/template/port/ResultDefinitions.java`
  (`Map<UUID, ResultDefinitionFacts> on(LocalDate, Set<UUID>, CallerContext)`), the record, the
  method returning an empty map. Red (`./gradlew test --tests '*ReferenceDataClientSubmitTest'
  --tests '*ClientsTest' -Dtest.noFailFast=true`): 80 tests, 38 failed, each on an assertion in the
  new group (`Expected size: 1 but was: 0` for the request; `Expecting actual: {} to contain only
  following keys`; `Expecting actual not to be null` for each level; `Expecting code to raise a
  throwable.` for the 32 malformed answers and failure statuses); no ids asking nothing and an answer
  with no definition passed against the seam (pins); read 2's group and `ClientsTest` unchanged.
  `level` is read into `ResultLevel`, `financial` kept as sent for the guard to judge, empty group
  values dropped (`9e2fdc0`)
- [x] T009 Green: `ReferenceDataClient.resultDefinitions`. Built as the port's method, named
  `validOn` rather than `on` (PMD `ShortMethodName`; no suppression); the ids sent sorted, so the
  query is stable; no ids asks nothing. Green (`./gradlew test --tests '*ReferenceDataClientSubmitTest'
  --tests '*ClientsTest' -Dtest.noFailFast=true`, with Checkstyle and PMD): 80 tests, 0 failed (`f698be9`)
- [x] T010 [P] Red: the notepad read for the submit (consumed read 7) in
  `{test}/cp/NotepadDefinitionsClientTest.java`, new nested group `SubmitRead`: sent through
  `CpHttpClient` with the correlation id when present and retried as FR-029 allows;
  `originalText`, `orderedDate`, `hearingJurisdiction=MAGISTRATES`; read into
  `{main}/template/NotepadDefinition.java` (`resultDefinitionId` optional,
  `nonStandaloneAncillaryResult`, `autoPopulateBooleanResult` as an optional UUID,
  `conditionalMandatory`, `excludedFromResults`, prompt choices with `code`, `promptRef`, `label`,
  `type`, `hidden`, `required`, `multipleAllowed`, `fixedList`, `minLength`, `maxLength`,
  `minValue`, `maxValue`, `futureDate`, `durationSequence` when present, `children` (duration units
  and address parts, string or number bounds), child result definitions with `code`, `shortCode`,
  `ruleType`, `childResultCodes`, `excludedFromResults`); a CP-shaped answer whose prompt choices
  carry no `ruleType` is accepted; a child definition without a valid `ruleType` → 502; no
  `resultDefinitionId` → a definition that names none; failure mapping as above; the pipeline's
  existing tests unchanged. Seams: `{main}/template/port/NotepadDefinitions.java`
  (`NotepadDefinition definition(String shortCode, LocalDate, CallerContext)`), the record, a
  `NotepadDefinitionsClient` constructor overload taking `CpHttpClient` and a submit method returning
  an empty definition (the pipeline's instance refuses it, `IllegalStateException`). Red (`./gradlew
  test --tests '*NotepadDefinitionsClientTest' --tests '*DraftBuilderTest' -Dtest.noFailFast=true`):
  144 tests, 46 failed, all in `SubmitRead`, each on an assertion (WireMock's `Expected at least one
  request matching` for the query and headers; `expected: NotepadDefinition[resultDefinitionId=…`;
  `Expecting actual: [] to contain exactly`; `Expecting code to raise a throwable.` for the 39
  failing answers and statuses); the three answers with no `resultDefinitionId`, reference data's
  unresolved answer and the pipeline instance's refusal passed against the seam (pins); the
  pipeline's 59 notepad tests and `DraftBuilderTest`'s 34 unchanged (`a724a93`)
- [x] T011 Green: the submit-side notepad read, sharing the class's field helpers; the pipeline's
  `read` and cached `definitions` untouched (the query map and the `promptRef` literal moved to a
  shared helper and constant, no behaviour changed). Green (`./gradlew test --tests
  '*NotepadDefinitionsClientTest' --tests '*DraftBuilderTest' --tests '*TemplatePassTest' --tests
  '*ReadStepIT' --tests '*SaveAndShareIT' --tests '*FaultIT' --tests '*OutageIT'
  -Dtest.noFailFast=true`, with Checkstyle and PMD): 296 tests, 0 failed. A duration unit's blank
  bound is read as no bound; bounds are kept as sent (a number as its text) for `PromptValueCheck` (`7f6b3e7`)

**Checkpoint**: every read the submit needs exists behind a port, mapped as FR-030 says.
Full build after T011 (`./gradlew build -Dtest.noFailFast=true`): exit 0; 1,342 tests, 0 failed;
Checkstyle, PMD and the JaCoCo gate green.

## Phase 3: User Story 2 — only hearings of this court, this date and an enforcement session (P1)

**Goal**: FR-007 to FR-011. **Independent test**: stub hearing, listing and reference data so one
hearing fails each check in turn; check the code, the hearings named and that nothing is stored.

- [x] T012 [US2] Red: `{test}/submit/CourtConsistencyCheckTest.java` (check order: not found, not at
  court, not on date; the first check any hearing fails decides and names every hearing failing it;
  US2 sc 7); `{test}/submit/StoredBatchSubmissionServiceTest.java` (court read before the hearings;
  `COURT_NOT_FOUND`; the bulk types from `BulkBusinessTypes`, none → 502; one fresh listing call per
  type; unconfirmed → `HEARING_NOT_BULK_BUSINESS_TYPE` naming each, or 422 `TOO_MANY_RESULTS` when an
  answer was truncated; nothing taken on any refusal); `{test}/integration/BatchSubmitIT.java` nested
  `CourtConsistency`: each code through `POST /batches` with nothing stored (US2 sc 1 to 4, 7), a
  future date with no hearing day → `HEARING_NOT_ON_DATE` (sc 4), no placement stub and accepted
  (sc 5), a `BulkBusinessTypes` test bean whose set gains a type (sc 6), a hearing in a non-bulk
  session after the search primed its candidate cache → 400 (sc 3), listing truncation through the
  submit (422, 400, 400), and organisation unit, rota business types and listing each refusing (403),
  not answering (503) and failing (502). The existing accepted cases gain stubs for the new reads.
  Seams: `{main}/submit/CourtConsistencyCheck.java` returning no refusal, `COURT_NOT_FOUND` in
  `SubmitRequestRefusedException.Code`. Also seams: the service's reads grouped in
  `StoredBatchSubmissionService.Reads` (profile, court centres, hearings, 002's `BulkBusinessTypes`,
  listings), wired by `SubmitConfiguration.submitReads` (the court centre and listing reads on
  instances of their own, so no search port's bean matches their types) and not yet called;
  `BulkJourneyIT` gains the organisation unit stub. Red (`./gradlew test --tests
  '*CourtConsistencyCheckTest' --tests '*StoredBatchSubmissionServiceTest' --tests '*BatchSubmitIT'
  --tests '*BulkJourneyIT' -Dtest.noFailFast=true`, Checkstyle and PMD clean): 91 tests, 44 failed,
  each on an assertion: `CourtConsistencyCheckTest` 10 of 12 (`Expecting Optional to contain:
  Refusal[failure=HEARING_NOT_AT_COURT, …] but was empty.`; the two passing cases are pins);
  `StoredBatchSubmissionServiceTest` 12 of 32 (`Wanted but not invoked: courtCentres.ouCode(…)` in
  order; `Expecting actual throwable to be an instance of: …SubmitRequestRefusedException` for
  `COURT_NOT_FOUND`; `Expecting code to raise a throwable.` for no bulk type, the types or listing
  failing, unconfirmed and truncated; `Wanted but not invoked: bulkListings.listed(…"ENF_NEW"…)`);
  `BatchSubmitIT` 22 of 46: 21 in `CourtConsistency` (`expected: 400 but was: 202` for each code,
  `expected: 422`/`403`/`503`/`502 but was: 202` for truncation and the dependency matrix) and the
  reads-only accepted case (`No requests exactly matched` for the organisation unit read); the hearing
  not found before another at another court and the no-placement case passed against the seam (pins);
  every other existing case, and `BulkJourneyIT`, unchanged (`b5698b2`)
- [x] T013 [US2] Green: `CourtConsistencyCheck`; `StoredBatchSubmissionService` steps 6, 7 and 9
  (plan, Order of work), the hearings' reads still completing before any is judged;
  `SubmitConfiguration` wires `CourtCentres`, `BulkListings` and 002's `BulkBusinessTypes` bean
  (the submit then depends on `search.port.BulkBusinessTypes`, FR-010: `submit/package-info.java`
  names that dependency). Built: the checks run in `CourtConsistencyCheck.Failure`'s order, lazily,
  the first with any failing hearing naming them all in request order; the bulk types are listed in
  sorted order, one listing read each, a hearing confirmed by any answer; an empty set from the port
  is 502 `DEPENDENCY_FAILED` (`referencedata`) with no listing read; truncation refuses (422
  `TOO_MANY_RESULTS`, the search's `TooManyResultsException`) only when a hearing is unconfirmed.
  Green (`./gradlew test --tests '*CourtConsistencyCheckTest' --tests '*StoredBatchSubmissionServiceTest'
  --tests '*BatchSubmitIT' --tests '*BulkJourneyIT' --tests '*BatchSubmitDisabledIT' --tests
  '*HearingSearchIT' -Dtest.noFailFast=true`, with Checkstyle and PMD): 149 tests, 0 failed (T012's
  91, with `BatchSubmitDisabledIT`'s 4 and `HearingSearchIT`'s 54 unchanged) (`4e3e5a8`)

**Checkpoint**: no hearing is taken unless the CP APIs show it at the court, on the date, in a bulk
session (Principle VI, the court-consistency gate).
Full build after T013 on `4e3e5a8` (`./gradlew build -Dtest.noFailFast=true`): exit 0; 1,783 tests,
0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report regenerated on that commit
(`./gradlew jacocoTestReport`) gives line 0.9914, branch 0.9468.

## Phase 4: User Story 3 — only the bulk results, exactly as reference data defines them (P1)

**Goal**: FR-012 to FR-018. **Independent test**: stub reference data for the hearing date and
submit, in each mode, a template that breaks each check.

- [x] T014 [P] [US3] Red: `{test}/template/NextHearingCheckTest.java` (sent or reference data short
  code AECB, NEXH, NHMC, NHCCS, case ignored; only those lines named, `NEXT_HEARING_RESULT`) and
  `{test}/template/BulkGuardsTest.java` (`BulkResulting` among split, trimmed, case-ignored groups,
  never a substring; no definition on the date names the date; `financial` `Y`/`y`). Seams:
  `{main}/template/TemplateProblem.java`, `TemplateCheck.java` (enum, contract order),
  `NextHearingCheck.java`, `BulkGuards.java` returning no problem. Also a shared
  synthetic fixture helper, `{test}/template/TemplateFixtures.java`. Red (`./gradlew test --tests
  '*NextHearingCheckTest' --tests '*BulkGuardsTest' -Dtest.noFailFast=true`, Checkstyle and PMD
  clean): 36 tests, 24 failed, each on an assertion (`Expecting actual: [] to contain exactly (and in
  same order): [TemplateProblem[lineIndex=1, check=NEXT_HEARING_RESULT, field=shortCode, …]]`;
  `Expecting actual: [] to contain exactly … NOT_BULK_RESULT` and `… FINANCIAL_RESULT`); the cases
  with no problem passed against the seam (pins) (`618c148`)
- [x] T015 [US3] Green: `NextHearingCheck`, `BulkGuards`. Built as pure static functions over the
  lines and read 1's map: a next-hearing problem's `field` is `shortCode`, `sent` the line's short code
  and `expected` the definition's (null when none); each guard problem's `field` is
  `resultDefinitionId` with the sent id, a line out of the group and financial naming both in check
  order. Green (`./gradlew test --tests '*NextHearingCheckTest' --tests '*BulkGuardsTest'
  -Dtest.noFailFast=true`, with Checkstyle and PMD): 36 tests, 0 failed (`aad4e0e`)
- [x] T016 [P] [US3] Red: `{test}/template/LineFieldCheckTest.java` (each field; level C/D/O;
  `autoPopulateBooleanResult` absent/absent, same, different, one absent; `nonStandaloneAncillaryResult`
  absent equals false; notepad for another definition or with no `resultDefinitionId` → `LINE_FIELD`
  on `resultDefinitionId` and the line's prompt, value and structure checks skipped) and
  `{test}/template/PromptCheckTest.java` (code, `promptRef` and label; flattened address parts;
  unwrapped one-of child, exactly one; repeat without `multipleAllowed`; required missing; hidden
  accepted). Seams: `LineFieldCheck.java`, `PromptCheck.java` returning no problem. Also a seam:
  `LineFieldCheck.comparable(line, notepad)` (whether the notepad definition is the line's own, so
  its prompts, values and structure are judged), returning true; `PromptCheck.problems` takes
  whether the line is in an optional branch (exempt from the required-prompt rule). Red (`./gradlew
  test --tests '*LineFieldCheckTest' --tests '*PromptCheckTest' -Dtest.noFailFast=true`, Checkstyle
  and PMD clean): 49 tests, 29 failed, each on an assertion (`Expecting actual: [] to contain exactly
  (and in same order): [TemplateProblem[lineIndex=3, check=LINE_FIELD, field=shortCode, …]]`;
  `Expecting value to be false but was true` for `comparable`; `… check=PROMPT, field=prompts[3].id …`
  and `… field=prompts …` for each prompt fault); every matching case passed against the seam (pins) (`48cb31c`)
- [x] T017 [US3] Green: `LineFieldCheck`, `PromptCheck`. Built as pure static functions; the prompt
  resolution they and `PromptValueCheck` share is the package-private `PromptIndex` (a choice whose
  `type` is `NAMEADDRESS` or `ADDRESS` with parts arrives only as its parts, one whose `type` is
  `ONEOF` only as its chosen child, every other choice whole; codes compared case ignored). A
  `LINE_FIELD` difference's `level` is the contract's `CASE`/`DEFENDANT`/`OFFENCE`; a missing
  required prompt is named on `prompts` with the missing prompt's `promptRef` as `expected`; a
  hidden choice is never required. Green (`./gradlew test --tests '*LineFieldCheckTest' --tests
  '*PromptCheckTest' -Dtest.noFailFast=true`, with Checkstyle and PMD): 49 tests, 0 failed (`ee6da34`)
- [x] T018 [P] [US3] Red: `{test}/template/PromptValueCheckTest.java`: one valid and one invalid case
  per row of the plan's type table (`TXT`/`HCROOM` lengths, `INT`/`INTM`, `CURR` two places, `DATE`
  with `futureDate` after the hearing date, `TIME` `0:00`, `9:30`, `23:59` accepted and `24:00`,
  `9:5`, `09:60` refused, `BOOLEAN`/`YESBOX`, `DURATION` one pair, two pairs with and without
  `multipleAllowed`, unit bounds 1..12 and unbounded, `durationSequence` 2 at 999 and 1000, `FIXL`,
  `FIXLO` own text, `FIXLM` repeat refused, `FIXLOM`, `HIDDEN`, address parts; `welshValue` only
  where the prompt has one; an unknown type not value-checked). Seam: `PromptValueCheck.java`.
  Red (`./gradlew test --tests '*PromptValueCheckTest' -Dtest.noFailFast=true`, Checkstyle and PMD
  clean): 106 tests, 62 failed, each on an assertion (`Expecting actual: [] to contain exactly (and
  in same order): [TemplateProblem[lineIndex=4, check=PROMPT_VALUE, field=prompts[0].value, …]]` for
  every refused value, `… field=prompts[0].welshValue …` for the Welsh text); every accepted value,
  the hidden and unknown types and the prompt the definition does not hold passed against the seam
  (pins) (`8b2d528`)
- [x] T019 [US3] Green: `PromptValueCheck`, one validator per type. Built as a map from the type to
  its validator; a missing value is judged as an empty one; bounds are read as numbers, a bound that
  is not one not limiting; a duration unit is matched by its whole label (a label with a space
  included); a hidden choice, `HIDDEN` and a type not in the table are taken as sent; a one-of's
  child is judged by its own type and bounds, an address part as `TXT` with the part's lengths and
  the address's type named as `expected` (every value problem names the type in `expected`); a
  `welshValue` is judged only for `TXT`, `HCROOM` and address parts. The fixture's address part
  bound in the red test was corrected (its own accepted value was longer than it). Green (`./gradlew
  test --tests '*PromptValueCheckTest' --tests '*PromptCheckTest' -Dtest.noFailFast=true`, with
  Checkstyle and PMD): 129 tests, 0 failed (`95334a8`)
- [x] T020 [P] [US3] Red: `{test}/template/TemplateLinkCheckTest.java` new group `Problems`:
  `TemplateLinkCheck.problems(lines, hearingDate)` names the line index and field for a repeated id,
  a link to no line, a second parent and a cycle; `intact` stays true exactly when there is no
  problem (004's use unchanged). Seam: `problems` returning an empty list. Red (`./gradlew test
  --tests '*TemplateLinkCheckTest' --tests '*TemplatePassTest' -Dtest.noFailFast=true`, Checkstyle
  and PMD clean): 39 tests, 13 failed, each on an assertion in `Problems` (`Expecting actual: [] to
  contain exactly (and in same order): [TemplateProblem[lineIndex=2, check=TEMPLATE_LINK,
  field=lineId, …]]` for each fault; `expected: true but was: false` for `intact` against `problems`
  on the six broken templates); the intact template and the intact cases of the equivalence passed
  against the seam (pins); the existing `Intact` and `Broken` groups and 004's `TemplatePassTest`
  unchanged (`0d53197`)
- [x] T021 [US3] Green: `TemplateLinkCheck.problems`, `intact` defined through it. A repeated id is
  named on the repeat's `lineId`; a link to no line and a second parent on that link's
  `childLineIds[n]`; a cycle once, on the link from its first line in template order to the next
  line of the cycle; problems sorted by line index (stable). `intact` is `problems` being empty, so
  004's template pass judges as before. Green (`./gradlew test --tests '*TemplateLinkCheckTest'
  --tests '*TemplatePassTest' -Dtest.noFailFast=true`, with Checkstyle and PMD): 39 tests, 0 failed (`96cb27d`)
- [x] T022 [P] [US3] Red: `{test}/template/StructureCheckTest.java`: allowed child; `excludedFromResults`;
  `oneOf`, `atleastOneOf`, `mandatory`, `conditionalMandatory`; a requirement met by a line that is
  not a direct child; optional branch at one and two levels; a `conditionalMandatory` optional
  ancestor; a `oneOf` child breaking pristineness; the plan's two nested optional-branch boundary
  cases. Seam: `StructureCheck.java` returning no problem, with `inOptionalBranch(lines, notepads)`
  (the lines `PromptCheck` exempts from the required-prompt rule) returning none; each line's
  notepad definition is passed in line order, null for a line not judged. Red (`./gradlew test
  --tests '*StructureCheckTest' -Dtest.noFailFast=true`, Checkstyle and PMD clean): 26 tests, 17
  failed, each on an assertion (`Expecting actual: [] to contain exactly (and in same order):
  [TemplateProblem[lineIndex=0, check=STRUCTURE, field=childLineIds, expected=oneOf, …]]` and the
  like for each fault; `Expecting actual: [] to contain exactly … [1, 2]` for the optional branches);
  every accepted structure passed against the seam (pins) (`8e029cd`)
- [x] T023 [US3] Green: `StructureCheck`. Built over the template as a tree (each child link resolved
  to the first line with that id, a line's parent the first line linking to it); a line not judged
  (no notepad definition of its own) gives its children no rule type. Within a line: exclusion on
  `resultDefinitionId` (its own definition, or its parent's entry for it), then each child not
  allowed on its `childLineIds[n]`, then each unmet requirement on `childLineIds` (a mandatory
  child's short code, else its code, as `expected`; then `oneOf`, `atleastOneOf` as `expected`, a
  rule met when any listed child's own `code` is in the template, as the plan and the hearing UI's
  draft validation have it; the first green also accepted a code in a child's `childResultCodes`,
  removed in review round 1 below). `template/package-info.java` names the checks as built and not yet applied at submit.
  Green (`./gradlew test --tests '*StructureCheckTest' --tests '*PromptCheckTest'
  -Dtest.noFailFast=true`, with Checkstyle and PMD): 49 tests, 0 failed (`e891c06`)
- [x] T024 [US3] Red: `{test}/template/TemplateCheckerTest.java` (read 1 in every mode; AECB decided
  first and alone; read 2 only in `enforce` and `log-only`; a failed read refuses even when a guard
  would also refuse; guards in every mode, consistency problems only in `enforce`; problems in line
  order then check order; each `log-only` difference to the recorder once, without values, before
  the answer, accepted or refused); `{test}/telemetry/TemplateCheckMetricsTest.java` (mode logged
  once at start-up; per difference one WARN line with reference, `templateLineIndex`, `check`,
  `field`, `hearingDate` and no value; `bulk.template.check.failures{check}` incremented);
  `{test}/config/TemplateValidationModeBindingTest.java` (`Enforce`, `log_only` and empty stop the
  context; `modeInForce` called once); `{test}/integration/TemplateChecksIT.java` (US3 sc 1 to 7 and
  9 through `POST /batches`: each fault in `enforce` with every problem, ordered; `log-only` 202 with
  the mode stored, WARN lines and counter; `off` 202 with no notepad call; AECB in every mode,
  including the ordinary AECB template and one with a financial line; TEXT alone accepted; notepad
  down in `enforce` and `log-only` with another line failing a guard → 503, in `off` 202; nothing
  stored on any refusal). Seams: `TemplateChecker.java` returning no problem,
  `{main}/template/port/TemplateCheckRecorder.java`, `TemplateDifference.java`,
  `TemplateRefusedException.java` (codes `AECB_NOT_SUPPORTED`, `TEMPLATE_INVALID`),
  `{main}/telemetry/TemplateCheckMetrics.java` doing nothing.
  Carried into T024 from the review rounds on T014 to T023: (1) the order problems are listed in is
  decided here, and stated in the test: `TemplateCheck` follows the contract enum order
  (`NOT_BULK_RESULT` … `STRUCTURE`), while this entry and the plan say line order then check order;
  (2) whether read 1's `excludedFromResults` is also passed into `StructureCheck` (today exclusion
  is judged from read 2 and the parent's child entry only), which changes its signature.
  Decided here: (1) problems are listed in line order, then in the plan's check order (`NOT_BULK_RESULT`,
  `FINANCIAL_RESULT`, `LINE_FIELD`, `PROMPT`, `PROMPT_VALUE`, `TEMPLATE_LINK`, `STRUCTURE`), not the
  contract enum's (which puts `TEMPLATE_LINK` before `NEXT_HEARING_RESULT`); within a check, in the
  order the check names them; pinned in `TemplateCheckerTest` and `TemplateChecksIT`. (2) Left as it
  is, the least change: read 1's `excludedFromResults` is not passed into `StructureCheck`; open for
  T026. Settled by T055 (dev team decision, 22 Dec 2026): read 1's flag is used. Also landed: `{main}/config/SubmitDefaultsAutoConfiguration.java` (an auto-configuration, as
  004's defaults are, so `@ConditionalOnMissingBean` is decided after every service bean and 007's
  bean wins) wiring `TemplateCheckMetrics` as the default recorder; `SubmitConfiguration` gains the
  `TemplateChecker` bean and passes the recorder to the mode bean; `StoredBatchSubmissionService` takes
  the checker, not yet called (its field's PMD suppression says so, removed in T025);
  `ProblemDetailsHandler.templateRefused` answering 501. `BatchSubmitIT` (log-only) and `BulkJourneyIT`
  (enforce) gain read 1 (and `BatchSubmitIT` the notepad answer) matching their WDN line, so the
  template step passes there once applied. Red (`./gradlew test --tests '*TemplateCheckerTest'
  --tests '*TemplateCheckMetricsTest' --tests '*TemplateValidationModeBindingTest' --tests
  '*TemplateChecksIT' --tests '*StoredBatchSubmissionServiceTest' --tests '*ProblemDetailsHandlerTest'
  --tests '*BatchSubmitIT' --tests '*BulkJourneyIT' -Dtest.noFailFast=true`, Checkstyle and PMD
  clean): 169 tests, 65 failed, each on an assertion: `TemplateCheckerTest` 30 of 36 (`Wanted but not
  invoked: resultDefinitions.validOn(…)`; `Expecting code to raise a throwable.` for every refusal;
  `Wanted but not invoked: templateCheckRecorder.difference(…)`); `TemplateCheckMetricsTest` 3 of 3
  (`Expected size: 1 but was: 0`; `expected: 2.0 but was: 0.0`); `TemplateValidationModeBindingTest`
  3 of 9 (`Wanted but not invoked: templateCheckRecorder.modeInForce(ENFORCE)` and the like; the five
  misspelt modes and the default passed against the binding already built: pins);
  `TemplateChecksIT` 24 of 32 (`expected: 400 but was: 202`, `expected: 503 but was: 202`, `Expected
  size: 2 but was: 0` for the WARN lines; every accepted template passed: pins);
  `StoredBatchSubmissionServiceTest` 3 of 36 (`Wanted but not invoked: templateChecker.check(…)`;
  `Expecting code to raise a throwable.`; the hearing refusal reaching no template check is a pin);
  `ProblemDetailsHandlerTest` 2 of 6 (`expected: 400 but was: 501`); `BatchSubmitIT`'s 46 and
  `BulkJourneyIT`'s 1 unchanged (`79a42f3`)
- [x] T025 [US3] Green: `TemplateChecker`; `StoredBatchSubmissionService` step 10 after the
  telemetry reference; `ProblemDetailsHandler` answers `TemplateRefusalProblem`;
  `TemplateCheckMetrics`; `ServiceConfiguration` wires it `@ConditionalOnMissingBean`, with
  `modeInForce` at start-up (the configuration's own start-up log line moves there). Built:
  `TemplateChecker.check` reads read 1 for the template's distinct ids (no id asked for a line naming
  none), refuses `AECB_NOT_SUPPORTED` with the next-hearing problems alone, then (not in `off`) reads
  each distinct short code's notepad definition, as read 1's definition names it, through
  `BoundedParallel` at `bulkresulting.cp.parallelism`, and judges each line with a definition
  (`PromptCheck` and `PromptValueCheck` only for a line whose notepad definition is its own, with the
  optional-branch exemption from `StructureCheck`), then `TemplateLinkCheck` and `StructureCheck` over
  the whole template; guards refuse in every mode, consistency problems in `enforce`, and in `log-only`
  each goes to `TemplateCheckRecorder.difference` once, in the answer's order, before the answer.
  The submit checks the template after the business type, under the telemetry reference (`batch_ref`
  when withheld). The handler maps each problem to the generated `TemplateProblem` (nulls left out by
  the service's `non_null` inclusion). The default recorder is wired by
  `SubmitDefaultsAutoConfiguration` (not `ServiceConfiguration`: an auto-configuration, so 007's bean
  always wins, as 004's defaults are wired); `SubmitConfiguration`'s mode bean calls `modeInForce`
  once, and `TemplateCheckMetrics` writes the start-up INFO line. Also fixed, caught by
  `TemplateCheckerTest`: `NextHearingCheck` looked up a line with no result definition id in an
  immutable map (`NullPointerException`); such a line is now judged by its sent short code alone.
  `BatchSubmitIT`'s no-placement pin, which lists every path the submit may read, gains the two template
  reads' paths (nothing else). Green (`./gradlew checkstyleMain checkstyleTest pmdMain pmdTest test
  --tests '*TemplateCheckerTest' --tests '*TemplateCheckMetricsTest' --tests
  '*TemplateValidationModeBindingTest' --tests '*TemplateChecksIT' --tests
  '*StoredBatchSubmissionServiceTest' --tests '*ProblemDetailsHandlerTest' --tests '*BatchSubmitIT'
  --tests '*BulkJourneyIT' --tests '*BatchSubmitDisabledIT' --tests '*NextHearingCheckTest'
  -Dtest.noFailFast=true`): exit 0; 190 tests, 0 failed (T024's 169, with `BatchSubmitDisabledIT`'s 4
  and `NextHearingCheckTest`'s 17 unchanged) (`8b08719`)
- [x] T026 [US3] Parity gate (US3 sc 8, SC-005): `{test}/integration/TemplateParitySuiteIT.java` and
  `src/test/resources/parity/<shortCode>.json` built from the synthetic STE-42 captures in
  `src/test/resources/draft/` (template as sent, a synthetic read 1 answer consistent with the
  captured notepad answer, the captured notepad answer) for each bulk result other than AECB, plus
  `parity/boundaries.json` with the plan's boundary cases; every fixture 202 in `enforce` and its
  stored template equal to the fixture's; every boundary case its expected outcome. A fixture that
  contradicts a rule changes the rule and is recorded as a plan amendment. If it passes on its first
  run it is recorded as a pin of code built.
  Carried into T026 from the review rounds on T014 to T023: (1) the fixtures must show whether
  reference data sends a `FIXL`, `FIXLM` or `DURATION` one-of child; `PromptPart` carries no fixed
  list and no duration units, so such a child is always refused in `enforce` today, and if one is
  sent, `fixedList` and the units are added to `PromptPart` test-first; (2) whether reference data
  sends `ONEOF` or `HCROOM` only as a `componentType`, which the notepad parse does not read (it
  recognises them by the choice's `type`); if so the parse reads that field, test-first; (3) whether
  any `oneOf` or `atleastOneOf` rule relies on a child's `childResultCodes`, which no check reads
  today (kept in `NotepadDefinition.ChildDefinition` for this question only); (4) several separate
  one-of groups under one definition are judged together as one set per rule type. Settled by T055
  (dev team decision, 22 Dec 2026): (1) a one-of child is judged by its own type, fixed list, units,
  duration sequence and future date; (3) `childResultCodes` is no longer read; (4) stays as built
  Red (`./gradlew checkstyleTest pmdTest test --tests '*PromptCheckTest' --tests
  '*PromptValueCheckTest' --tests '*TemplateParitySuiteIT' -Dtest.noFailFast=true`, Checkstyle and
  PMD clean): 172 tests, 9 failed, each on an assertion. The first run of the suite on the STE-42
  captures (`ACNOTE`, `BWTD`, `BWTD` with `HCROOM`, `BWTU`, `NBWT`, `TEXT`, `WDN`) accepted `ACNOTE` and
  `WDN` and gave every boundary case its outcome (19 cases, as pins of code built), and refused the
  rest: (a) reference data gives every part of a name and address the address's own code, and the
  hearing user interface sends each part under that code with the part's own `promptRef` and label,
  while `PromptIndex` took the first part of the code, so every later part was a `PROMPT` difference
  and a repeat (`BWTD`, `BWTU`, `NBWT`); the plan's rule (a prompt's id is the code of a part, with
  that part's `promptRef` and label) is met by those lines, so the code is fixed, test-first: new
  group `PromptCheckTest.SharedCode` (5 failed: `Expecting empty but was: [TemplateProblem[…,
  field=prompts[1].promptRef, expected=refOrg, sent=refLine1, …]`) and `PromptValueCheckTest`'s
  shared-code bounds case (1 failed: `Expecting actual: [] to contain exactly …
  expected=NAMEADDRESS, sent=ZZ99 9ZZZZ …`), with the suite's `BWTD`, `BWTU` and `NBWT` (3 failed:
  `expected: 202 but was: 400`); (b) the `BWTU` and `NBWT` captures carry no `fixedList` for
  `enforcerCode` (`FIXL`), so their own values were refused; their parity fixtures take that list
  from the `BWTD` capture of the same prompt code, stated in each fixture's `source`; (c) not settled
  by the spec, plan or data model, so left out of the suite and open: `TEXT` (the line sends
  `nonStandaloneAncillaryResult: true`, the captured notepad answer says `false`: a `LINE_FIELD`
  difference) and `BWTD` with `HCROOM` (reference data sends the courtroom prompt as `type: INT` with
  `componentType: HCROOM`; the parse reads `type`, so `Courtroom 02` is a `PROMPT_VALUE` difference)
  (`93a2105`)
  Green (`./gradlew checkstyleMain checkstyleTest pmdMain pmdTest test --tests '*PromptCheckTest'
  --tests '*PromptValueCheckTest' --tests '*TemplateParitySuiteIT' --tests '*TemplateCheckerTest'
  --tests '*TemplateChecksIT' -Dtest.noFailFast=true`): exit 0; 240 tests, 0 failed. `PromptIndex`
  resolves a part by its code and the prompt's `promptRef` (the first of the code when none has
  it); `PromptCheck` counts a part present by that identity and a repeat by code and `promptRef`;
  `PromptValueCheck` judges the part so resolved by its own bounds. Recorded as an amendment to the
  plan's `PROMPT` rule. Left open, so this task stays unticked: `TEXT` and `BWTD` with `HCROOM`
  (above), which keep the parity gate (US3 sc 8, SC-005) short of every bulk result (`3f09c21`).
  Review round 1 on T024 to T026, each fix red then green (with Checkstyle and PMD):
  - `BWTD` with `HCROOM` settled by carried note (2): the submit's notepad parse takes a prompt
    choice's `componentType` as its type when sent, else `type` (as 004's draft does), recorded as a
    plan amendment to `PROMPT_VALUE`; `parity/BWTD-HCROOM.json` joins the accepted fixtures. Red
    (`--tests '*NotepadDefinitionsClientTest' --tests '*TemplateParitySuiteIT'`): 142 tests, 3
    failed, each on an assertion (`Expecting actual: ["INT"] to contain exactly … ["HCROOM"]`, the
    same for `ONEOF`; `BWTD-HCROOM` `expected: 202 but was: 400`, `PROMPT_VALUE prompts[1].value`)
    (`a9c8493`); green (with `--tests '*TemplateChecksIT' --tests
    'uk.gov.hmcts.cp.bulkresulting.template.*'`): 491 tests, 0 failed (`2690436`).
  - The `BWTU` and `NBWT` fixtures no longer borrow `BWTD`'s `enforcerCode` fixed list: their notepad
    answers are exactly as captured, and with `TEXT` they are open captures of the suite, each naming
    its open point and pinning today's 400 `TEMPLATE_INVALID` (`BWTU` `0 PROMPT_VALUE
    prompts[7].value`, `NBWT` `0 PROMPT_VALUE prompts[6].value`: a `FIXL` prompt with no list, which
    the plan's `FIXL` rule does not settle; `TEXT` `0 LINE_FIELD nonStandaloneAncillaryResult`), with
    nothing stored. Pins, passing on arrival (`433ec30`).
  - Pins, passing on arrival: the template reads' stubs in `TemplateChecksIT` and
    `TemplateParitySuiteIT` match the submitter's `CJSCPPUID` and the exact media types (`732d91a`);
    read 1 refused, down after the retries or unreadable at submit is 403, 503 or 502 with nothing
    stored and no notepad read, in every mode (`33171a9`); `NextHearingCheckTest` judges a line with no
    `resultDefinitionId` by its sent short code (`6ae682b`).
  - `PromptCheck` keys an address part's repeat by the part resolved, not the `promptRef` sent (plan
    amendment to `PROMPT` updated). Red (`--tests '*PromptCheckTest'`): 31 tests, 2 failed, each on an
    assertion (the repeat's `prompts[n].id` not found; the existing unknown-reference case now also
    expects its repeat) (`ce8f355`); green (`--tests 'uk.gov.hmcts.cp.bulkresulting.template.*'
    --tests '*TemplateParitySuiteIT' --tests '*TemplateChecksIT'`): 377 tests, 0 failed (`34d91d8`).
  Review round 2 on T024 to T026, red then green (with Checkstyle and PMD):
  - The submit's notepad parse applies the hearing UI's one-of patch: when a `ONEOF` choice's first
    two children share a `promptRef`, every child's reference gains its 1-based index (a hidden
    choice is not renamed), recorded as a plan amendment to `PROMPT`. No STE-42 capture has a one-of,
    so `parity/boundaries.json` gains two cases (the second child under `reason2` accepted; a child
    under the shared `reason` refused, `0 PROMPT prompts[0].promptRef`). Red (`--tests
    '*NotepadDefinitionsClientTest' --tests '*TemplateParitySuiteIT'`): 151 tests, 5 failed, each on an
    assertion (`Expecting actual: ["refA", "refA"] to contain exactly … ["refA1", "refA2"]` for three
    renaming cases; the boundary cases `expected: 202 but was: 400` and `expected: 400 but was: 202`)
    (`e3337ad`); green (with `--tests '*TemplateChecksIT' --tests
    'uk.gov.hmcts.cp.bulkresulting.template.*'`): 502 tests, 0 failed (`724d941`).
  Settled by the user on 22 Dec 2026, no rule changed: the open points were faults in the captures,
  not in the rules. Reference data's notepad answer on STE-42 gives `TEXT`
  `nonStandaloneAncillaryResult` `true`, as the line sends, and gives `BWTD`, `BWTU` and `NBWT` the
  same nine-value `enforcerCode` fixed list. Reference data's result-definitions data patch of
  16 Dec 2026 agrees: `TEXT` is `isNonStandaloneAncillaryResult` `true`, and fixed list
  `9977200c-…` has those nine distinct values. `LINE_FIELD` still compares the flag with the notepad
  answer, and `FIXL` stays strict: a `FIXL` prompt with no list is a reference data fault, pinned as
  refused in `PromptValueCheckTest`, with no plan rule added. Red (`--tests '*TemplateParitySuiteIT'
  --tests '*PromptValueCheckTest'`): 148 tests, 3 failed, each on an assertion (`BWTU`, `NBWT`:
  `expected: 202` with `PROMPT_VALUE prompts[n].value`; `TEXT`: `expected: 202` with `LINE_FIELD
  nonStandaloneAncillaryResult`) (`a0b01c8`); green, the captures corrected in `draft/` and
  `parity/`: the suite 28 tests, 0 failed (`cb59bde`). The trimmed captures (`ACNOTE`, `BWTU`,
  `NBWT`, `TEXT`, `WDN`) then had each prompt's `required`, `hidden` and bounds, and each address
  part's, filled from that data patch, as the full `BWTD` capture carries them, never overwriting a
  captured value; the suite, `TemplateChecksIT` and `DraftBuilderTest` stay green (`7145a69`). The
  parity suite accepts all seven captures (`ACNOTE`, `BWTD`, `BWTD` with `HCROOM`, `BWTU`, `NBWT`,
  `TEXT`, `WDN`) in `enforce` and gives the 21 boundary cases their outcomes.

**Checkpoint**: a template is applied only when reference data defines it for the date, in every
mode the bulk guards and AECB hold, and the hearing UI's own lines pass in `enforce`.
Full build after T023 on `e891c06` (`./gradlew build -Dtest.noFailFast=true`): exit 0; 2,020 tests,
0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report regenerated on that commit
(`./gradlew jacocoTestReport`) gives line 0.9920, branch 0.9428. T014 to T023 are pure units, not yet
applied at submit (T024/T025), so no submit answer changed.
Full build after T024 to T026 on `3f09c21` (`./gradlew build -Dtest.noFailFast=true`): exit 0;
2,155 tests, 0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report regenerated on
that commit (`./gradlew jacocoTestReport`) gives line 0.9921, branch 0.9505. The checkpoint is not yet
met: the parity suite holds `ACNOTE`, `BWTD`, `BWTU`, `NBWT` and `WDN` and the 19 boundary cases, and
`TEXT` and `BWTD` with `HCROOM` stay open (T026).
Full build after review round 1 on T024 to T026 on `34d91d8` (`./gradlew build -Dtest.noFailFast=true`):
exit 0; 2,172 tests, 0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report
regenerated on that commit (`./gradlew jacocoTestReport`) gives line 0.9921, branch 0.9510. The
checkpoint is not yet met: the parity suite accepts `ACNOTE`, `BWTD`, `BWTD` with `HCROOM` and `WDN`
and gives the 19 boundary cases their outcomes; `BWTU`, `NBWT` and `TEXT` are open captures pinned to
today's refusal (T026).
Full build after review round 2 on T024 to T026 on `724d941` (`./gradlew build -Dtest.noFailFast=true`):
exit 0; 2,181 tests, 0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report
regenerated on that commit (`./gradlew jacocoTestReport`) gives line 0.9922, branch 0.9507. The
checkpoint is not yet met: the parity suite accepts `ACNOTE`, `BWTD`, `BWTD` with `HCROOM` and `WDN`
and gives the 21 boundary cases their outcomes; `BWTU`, `NBWT` and `TEXT` are open captures pinned to
today's refusal (T026).
Full build after T026 on `cb59bde` (`./gradlew build -Dtest.noFailFast=true`): exit 0; 2,183 tests,
0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report regenerated on that commit
(`./gradlew jacocoTestReport`) gives line 0.9922, branch 0.9507. The checkpoint is met.
Review round 1 on T014 to T023, each fix red then green (`./gradlew test --tests <the class>
-Dtest.noFailFast=true`, with Checkstyle and PMD):
- A prompt choice, or a one-of child, with no `type` is resolved as a plain choice and not
  value-checked (the plan's "type not in the table"); it threw before. Red: 133 tests, 4 failed, each
  on the `NullPointerException` of the defect (`d5c53f6`); green: 133 tests, 0 failed (`515d2c4`).
- A line with no `resultDefinitionId` is `NOT_BULK_RESULT` with no sent value; the guard threw on an
  immutable map before. Red: 20 tests, 1 failed, on the `NullPointerException` (`15f7857`);
  green: 20 tests, 0 failed (`32d9552`).
- `oneOf` and `atleastOneOf` are met only by a listed child's own `code` (plan, `STRUCTURE`): the
  T022 case that pinned a `childResultCodes` match now expects the rule named, with an at-least-one
  twin. Red: 27 tests, 2 failed, each on an assertion (`Expecting actual: [] to contain exactly …
  expected=oneOf` and `… expected=atleastOneOf`) (`3bd6ba3`); green: 52 tests with `PromptCheckTest`, 0 failed
  (`a75c957`).
- Pins, passing on arrival (`3feb4fa`): the structure check on a link to no line, a cycle of
  optional lines, a cycle of mandatory lines and a self-linked line (each terminates; the exact
  problems); `DATE` days off the calendar and 2028-02-29; `DURATION` trailing spaces and units with
  a null or empty label. `LineFieldCheck`'s Javadoc states it is called only for a line with a
  definition (`8b786d3`).
Full build on `8b786d3` (`./gradlew build -Dtest.noFailFast=true`): exit 0; 2,039 tests, 0 failed;
Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report regenerated on that commit
(`./gradlew jacocoTestReport`) gives line 0.9920, branch 0.9490.

## Phase 5: User Story 1 — the end-to-end submit with every check in place (P1)

- [x] T027 [US1] Pins through `POST /batches` with every read stubbed, in `BatchSubmitIT`: US1 sc 1
  (stored columns and rows as data-model.md); sc 4 parameterised over yesterday, a year ago, today,
  tomorrow and a year ahead on a fixed Europe/London clock, each 202; sc 5 (the WireMock journal
  holds only `GET` queries, all seven reads with the submitter's `CJSCPPUID` and the correlation id,
  no command path); and `{test}/integration/SubmitTimingIT.java` (SC-001: 100 hearings, fixed
  delays; one listing call per type, one result definitions call, one notepad call per short code,
  at most 10 hearing and 10 notepad reads in flight). Red only if a gap is found; otherwise recorded
  as pins. No gap found: every case passed against the code built, so all are pins. Added to
  `BatchSubmitIT`'s `Accepted`: sc 1, the stored template equal to the request's `template` (in
  order, absent optional fields left out) and every row with `updated_at` set and no failure, lease
  or share; sc 4, five dates from a fixed Europe/London clock (`2026-12-01T10:00:00Z`), each with its
  own listing and hearing stubs, each 202 with the date stored and no `HEARING_DATE_OUT_OF_RANGE`;
  sc 5, every journal entry a `GET` as the submitter with no `command` path, and each of the seven
  reads (profile, organisation unit, rota business types, hearing, listing, result definitions,
  notepad) carrying the correlation id. `SubmitTimingIT`: 100 hearings and a twelve-line template in
  `enforce`, hearing and notepad reads delayed 100 ms and the rest 20 ms; one listing call per bulk
  type, one result definitions call, one notepad call per short code, one read per hearing; the
  reads under way are counted by a WireMock `ServeEventListener` from arrival to completed answer,
  and the peak is between 2 and 10 for hearing and for notepad reads (checked to catch a wider
  bound: with `bulkresulting.cp.parallelism=20` the hearing peak was 19 and the case failed). First
  run (`./gradlew checkstyleTest pmdTest test --tests '*BatchSubmitIT' --tests '*SubmitTimingIT'
  -Dtest.noFailFast=true`): 54 tests, 1 failed on the test's own path match (the profile path is a
  prefix of the permissions path), corrected to match the whole path; PMD's field-and-method name
  clash in the listener renamed. Run (same command): exit 0; 54 tests, 0 failed (`17064e6`)

## Phase 6: User Story 6 — support can see what a batch did (P3)

**Goal**: FR-026 to FR-028. **Independent test**: seed batches, call both reads, check content and
order, no CP call, no defendant data.

- [x] T028 [US6] Red: `{test}/integration/BatchReadsIT.java` (detail of a mixed and a wholly refused
  batch with the common row fields on both variants, `TakenBatchHearing` `step`/`failureCode` when
  set, `NotTakenBatchHearing` `takenByBulkId`, null attendance read as `NOT_PRESENT`,
  `resultShortCodes` in order, rows by hearing id; unknown → 404 `BATCH_NOT_FOUND`; a non-UUID
  `bulkId` → 400 `INVALID_REQUEST`; list over 40 days with `days` 7, default 30, 0 and 91 and a bad
  `court` → 400 `INVALID_FILTER`; newest first then `bulk_id`; no CP stub called; no clerk name or
  prompt value in either body; a stored status outside the contract enum → 503 and an ERROR line
  naming the reference and column only; US4 sc 4: a seeded NOT_TAKEN row neither hides the hearing
  from `GET /hearings`, nor counts in `inFlightCount`, nor labels it), with the permission granted
  by the usersgroups stub; `{test}/web/ProblemDetailsHandlerTest.java` (path variable vs query
  parameter). Seams: `{main}/submit/port/BatchRecords.java`, `BatchView.java`,
  `BatchSummaryView.java`, `BatchReads.java`, `BatchNotFoundException.java`, controller
  `getBatch`/`listBatches` returning 501 problem details.
  Landed: the seams named, with `JdbcBatchStore` implementing `BatchRecords` (reading nothing),
  `BatchModelMapper.toDetail`/`toList` (mapping nothing) and `ProblemDetailsHandler.batchNotFound`
  (501); the controller keeps the generated interface's 501 for both reads. No rule admits the reads
  until T030/T031, so `BatchReadsIT` runs with the authorisation filter off
  (`authz.http.enabled=false`, stated in its Javadoc; the caller identity check still runs) instead
  of granting the permission through the usersgroups stub; T030/T031 turn it on. Also: a non-UUID
  `CJSCPPUID` on both reads → 401 before the `bulkId` or filter is read; the list's summary carries
  only the contract's seven fields; a batch at another court is never listed; `days` boundary rows a
  minute inside and outside 7 × 24 h; `BatchReadsTest` (unit: not found, default 30, 1 to 90, outside
  → `INVALID_FILTER` with no read); `BatchModelMapperTest` (each variant, every contract status, an
  undefined batch status, attendance, mode, row status or step, or a NOT_TAKEN row naming no holder →
  `BatchStoreUnavailableException` naming the reference and the column and no other value);
  `JdbcBatchStoreTest` (both reads → store unavailable when no transaction can begin). Red
  (`./gradlew checkstyleMain checkstyleTest pmdMain pmdTest test --tests '*BatchReadsIT' --tests
  '*BatchReadsTest' --tests '*BatchModelMapperTest' --tests '*ProblemDetailsHandlerTest' --tests
  '*JdbcBatchStoreTest' -Dtest.noFailFast=true`, Checkstyle and PMD clean): 66 tests, 48 failed, each
  on an assertion: `BatchReadsIT` 10 of 21 (`expected: 200 but was: 501`, `expected: 404 but was:
  501`, `expected: 503 but was: 501`; `expected: "INVALID_REQUEST" but was: "INVALID_FILTER"` for the
  non-UUID `bulkId`; `expected: 401 but was: 400` for the non-UUID caller on `/batches/{bulkId}`); the
  ten bad filters passed against the contract's own parameter checks (pins), as did US4 sc 4 (a pin
  of 001's queries); `BatchReadsTest` 10 of 11 (`Expecting code to raise a throwable.`; `Wanted but
  not invoked: batchRecords.atCourt(…)`); `BatchModelMapperTest` 25 of 25 (`expected: IN_PROGRESS but
  was: null`; `Expecting code to raise a throwable.`); `ProblemDetailsHandlerTest` 2 of 8
  (`expected: 404 but was: 501`; `"code"="INVALID_FILTER"` for the path variable); `JdbcBatchStoreTest`
  1 of 1 (`Expecting code to raise a throwable.`) (`80070e4`)
- [x] T029 [US6] Green: `JdbcBatchStore` implements `BatchRecords` (database clock for `days`);
  `BatchReads`; `BatchesController.getBatch`/`listBatches`; `BatchModelMapper` with an explicit
  failure for an undefined stored value; `ProblemDetailsHandler` codes.
  Built: `JdbcBatchStore.batch` reads the batch and its rows (by hearing id) in one read-only
  `REPEATABLE READ` snapshot, the short codes taken from the stored template in SQL (no prompt value
  and no court clerk is read), a null `attendance_type` read as `NOT_PRESENT`, `takenCount` =
  `hearing_count - not_taken_count`, and the reference `COALESCE(batch_ref, bulk_id)`; `atCourt`
  lists `created_at >= now() - make_interval(hours => 24 * days)`, newest first, then `bulk_id`; any
  store failure is `BatchStoreUnavailableException` (503). `BatchReads` answers `BatchNotFoundException`
  for an unknown id and `InvalidFilterException` for a missing court or `days` outside 1 to 90 (default
  30) before any read. `BatchModelMapper.toDetail`/`toList` map each row to its variant and refuse a
  stored value the contract does not define (or a NOT_TAKEN row naming no holder) with a
  `BatchStoreUnavailableException` naming the reference and the column, so the handler's one ERROR
  line names those only. `ProblemDetailsHandler`: 404 `BATCH_NOT_FOUND`; a malformed path variable on
  a read → `INVALID_REQUEST`, a query parameter → `INVALID_FILTER`. `SubmitConfiguration` exposes the
  store bean as `JdbcBatchStore` (both ports) and adds the `BatchReads` bean (independent of
  `bulkresulting.submit.enabled`); `CallerIdentityInterceptor` also covers `/batches/*`.
  `BatchModelMapperTest` gains a null stored batch status (refused). Green (`./gradlew checkstyleMain
  checkstyleTest pmdMain pmdTest test --tests '*BatchReadsIT' --tests '*BatchReadsTest' --tests
  '*BatchModelMapperTest' --tests '*ProblemDetailsHandlerTest' --tests '*JdbcBatchStoreTest' --tests
  '*BatchSubmitIT' --tests '*BatchSubmitDisabledIT' --tests '*SearchLabelIT' --tests '*HearingSearchIT'
  -Dtest.noFailFast=true`): exit 0; 193 tests, 0 failed (T028's 67, with `BatchSubmitIT`'s 53,
  `BatchSubmitDisabledIT`'s 4, `SearchLabelIT`'s 15 and `HearingSearchIT`'s 54 unchanged) (`e81e47e`)

Full build after T027 to T029 on `e81e47e` (`./gradlew build -Dtest.noFailFast=true`): exit 0; 2,251
tests, 0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report regenerated on that
commit (`./gradlew jacocoTestReport`) gives line 0.9923, branch 0.9507. The two reads answer only
with the authorisation filter off until T030/T031 map and admit them.

## Phase 7: User Story 7 — the batch reads join the permission rule (P2)

- [x] T030 [US7] Red: `{test}/filters/ActionHeaderFilterTest.java` (GET and HEAD `/batches` →
  `bulkresulting.list-batches`; GET and HEAD `/batches/{one segment}` → `bulkresulting.get-batch`;
  `/batches/x/more`, `DELETE /batches` and `PUT /batches/x` unmapped);
  `{test}/filters/BulkResultingRulesTest.java` (the reads admitted by the permission or the
  "Second Line Support" group; that group admitted to nothing else);
  `{test}/integration/AuthorisationIT.java` (without the permission → 403 from every endpoint, both
  reads included, no stub called, nothing stored; a "Second Line Support" member → 200 from both
  reads, 403 from submit, search and config; the permissions read failing → the filter's 403 from
  every endpoint).
  Seams: `ActionHeaderFilter.LIST_BATCHES`/`GET_BATCH` and `PermissionRuleConstants.secondLineSupportGroup()`.
  `ActionHeaderFilterTest`: GET and HEAD `/batches` (with a path parameter too) and `/batches/{one
  segment}` (a UUID, a non-UUID and with a path parameter) mapped; PUT, DELETE and PATCH on both
  paths, GET and HEAD `/batches/x/more`, `GET /batches/` and a lower-case `get` unmapped (GET and
  HEAD `/batches`, unmapped until now, move to the mapped cases as FR-031 requires).
  `BulkResultingRulesTest`: both reads admitted with the permission and refused without it (each
  checked through `hasPermission`); a "Second Line Support" member without it admitted to both reads
  only, refused for search, config, submit and two unmapped names. `AuthorisationIT` (submit on, one
  batch seeded, usersgroups' permissions read the only stub): no permission (none, or the same object
  with another action) → 403 from GET and HEAD search, config, submit, GET and HEAD of both reads, only
  the permissions read made (as the caller), nothing stored; with the permission both reads 200; a
  "Second Line Support" member → 200 from GET and HEAD of both reads, 403 from submit, search and
  config, another method or a longer path on a batch path 403; the permissions read answering 401,
  403, 404, 500, 503 or a reset → 403 from every endpoint, nothing called or stored. `BatchReadsIT`
  runs with the filter on, the permission granted by a usersgroups WireMock server of its own (so
  "no Common Platform call" still means an empty journal), and checks the permissions read is made
  as the caller. Red (`./gradlew checkstyleMain checkstyleTest pmdMain pmdTest test --tests
  '*ActionHeaderFilterTest' --tests '*BulkResultingRulesTest' --tests '*AuthorisationIT' --tests
  '*BatchReadsIT' -Dtest.noFailFast=true`, Checkstyle and PMD clean): 132 tests, 35 failed, each on
  an assertion: `ActionHeaderFilterTest` 7 (`expected: "bulkresulting.list-batches" but was: null`,
  `expected: "bulkresulting.get-batch" but was: null`); `BulkResultingRulesTest` 6 (`Expecting value
  to be true but was false`; `Wanted but not invoked: userAndGroupProvider.hasPermission(…)`);
  `AuthorisationIT` 2 (`expected: 200 but was: 403` for both reads, with the permission and as a
  member); `BatchReadsIT` 20 of 21 (`expected: 200`, `404`, `400`, `401` or `503` `but was: 403`).
  `AuthorisationIT`'s "no permission", "permissions read failing" and "another method on a batch
  path" cases (9) passed on arrival: no rule admitted the reads, so they pin the refusal the green
  task must keep (`41907de`)
- [x] T031 [US7] Green: the two routes in `ActionHeaderFilter`; the reads added to the permission
  rule and a second rule for "Second Line Support" in `src/main/resources/acl/bulkresulting-rules.drl`.
  Built: GET (and HEAD) `/batches` → `bulkresulting.list-batches` and `/batches/[^/]+` →
  `bulkresulting.get-batch` in `ActionHeaderFilter`'s route list; in the rule file, both reads join
  "Allow - bulk resulting for enforcement", and "Allow - batch reads - second line support" admits
  them alone for `isMemberOfAnyOfTheSuppliedGroups(…, "Second Line Support")`. Green (`./gradlew
  checkstyleMain checkstyleTest pmdMain pmdTest test --tests '*ActionHeaderFilterTest' --tests
  '*BulkResultingRulesTest' --tests '*AuthorisationIT' --tests '*BatchReadsIT' --tests
  '*HearingSearchIT' --tests '*BatchSubmitIT' --tests '*ConfigIT' -Dtest.noFailFast=true`): exit 0;
  244 tests, 0 failed (T030's 132, with `HearingSearchIT`, `BatchSubmitIT` and `ConfigIT` unchanged) (`6d26ae0`)

Gate findings closed with Phase 7 (LOW, from the gate on T027 to T029):
- `BatchesController`'s parameter-naming suppressions now state their reason (the upper-case names
  are the generated 0.3.0 interface's header names), and its Javadoc says who the reads admit
  (`8d123db`).
- Pin, passing on arrival: `BatchReadsIT.StoreLost` — with the batch table gone (renamed for the
  test and restored after it), `GET /batches/{bulkId}` and `GET /batches` each answer 503
  `DEPENDENCY_UNAVAILABLE` with no table name or id in the body and no Common Platform call. Run
  (`./gradlew checkstyleTest pmdTest test --tests '*BatchReadsIT' -Dtest.noFailFast=true`): exit 0;
  22 tests, 0 failed.
- Not changed: the support reads run with no `statement_timeout`. The plan bounds only the take
  (`lock_timeout`, `statement_timeout`, `idle_in_transaction_session_timeout`, Taking the hearings)
  and names no bound for the reads, so none is added here; left open for the phase gate.

## Phase 8: Across the feature — FR-029 to FR-037 for the new calls

- [x] T032 Red: `{test}/telemetry/LoggingSubmitObserverTest.java` (one INFO line with outcome, court
  centre and date where checked, reference once decided, counts, calls per dependency, elapsed; no
  user id, clerk name, prompt value, body or defendant field); `StoredBatchSubmissionServiceTest`
  (`submitFinished` exactly once per submit from step 2 on, for every refusal and the accepted
  answer, never changing it); `{test}/integration/SubmitLogPrivacyIT.java` (marker values in every
  personal field and prompt value across the submit and template suites: none logged; a withheld
  `bulkId` never logged; no line carries the `bulkId` before the decision). Seams:
  `{main}/submit/port/SubmitObserver.java`, `SubmitSummary.java`, `LoggingSubmitObserver` doing nothing.
  Landed: `submit/port/SubmitObserver`; `submit/SubmitSummary` (outcome, court centre id and hearing
  date, `bulkId` or `batchRef`, requested, taken, not taken, calls by dependency, elapsed);
  `submit/SubmitCalls` (a thread-safe count of the reads asked of each dependency: `usersgroups`,
  `referencedata`, `hearing`, `listing`); `TemplateChecker.check(…, SubmitCalls)` counting nothing
  (the five-argument form delegates to it); `RecordedBatch.batchRef` (a three-argument constructor
  keeps it null; the store does not read it yet); the service takes the observer and does not call
  it; `LoggingSubmitObserver` doing nothing, wired `@ConditionalOnMissingBean` in
  `SubmitDefaultsAutoConfiguration` (where T026 put 003's other default, rather than
  `ServiceConfiguration`, so a replacement always wins). Tests: `LoggingSubmitObserverTest` (one INFO
  `submit completed` line with outcome, court, date, `bulkId`, counts, calls and `elapsedMs`; a withheld
  id as `batchRef` only; a refusal before the decision with no court, date or reference; the summary's
  components are identifiers and counts only); `StoredBatchSubmissionServiceTest.Observer` (once per
  submit with the answer unchanged — the same result or exception instance — for accepted, withheld,
  `NO_HEARINGS_TAKEN`, `INVALID_REQUEST`, `BATCH_SIZE_EXCEEDED`, a replay with the reference kept with
  the batch, `BULK_ID_REUSED`, `COURT_NOT_FOUND`, `HEARING_NOT_AT_COURT` (no court, date or
  reference), `HEARING_NOT_BULK_BUSINESS_TYPE` (court, date and reference), `TOO_MANY_RESULTS`,
  `AECB_NOT_SUPPORTED`, `DEPENDENCY_ACCESS_DENIED`, `DEPENDENCY_UNAVAILABLE`, `DEPENDENCY_FAILED`,
  `AUTHORISATION_UNAVAILABLE`, a store failure and an unexpected failure (`INTERNAL_ERROR`), with the
  calls made); the three template-step verifications name the six-argument `check` with the same
  five values; `TemplateCheckerTest.Calls` (one definitions read and one notepad read per short code,
  counted in `log-only`, `off` and when a read fails); `SubmitLogPrivacyIT` (every logger, with MDC
  and exception messages; markers in the clerk's names, a defendant's names, date of birth, URN and
  account number, also in a 500 body and an unreadable body, the prompt value and the submitter's id;
  accepted with a `log-only` difference, `TEMPLATE_INVALID`, 502s, two refusals before the decision; a
  `bulkId` equal to the submitter or to a defendant, submitted and replayed: never logged; one summary
  line per submit). Red (`./gradlew checkstyleMain checkstyleTest pmdMain pmdTest test --tests
  '*LoggingSubmitObserverTest' --tests '*StoredBatchSubmissionServiceTest' --tests '*TemplateCheckerTest'
  --tests '*SubmitLogPrivacyIT' -Dtest.noFailFast=true`, Checkstyle and PMD clean): 105 tests, 34
  failed, each on an assertion: `LoggingSubmitObserverTest` 3 of 4 (`Expected size: 1 but was: 0`);
  `StoredBatchSubmissionServiceTest` 22 of 55 (`Wanted but not invoked: submitObserver.submitFinished(…)`
  19; the three template-step verifications, `Argument(s) are different!`, `Verification in order
  failure` and `Expecting code to raise a throwable.`); `TemplateCheckerTest` 3 of 39 (`expected:
  {"referencedata"=3} but was: {}`); `SubmitLogPrivacyIT` 6 of 7 (`Expected size: 1 but was: 0`, `2 but
  was: 0`, on the summary lines). Every "no marker logged" assertion passed on arrival (pins)
  (`1fbf294`)
- [x] T033 Green: `StoredBatchSubmissionService` drops its own summary line and calls the observer;
  `LoggingSubmitObserver` wired `@ConditionalOnMissingBean` in `SubmitDefaultsAutoConfiguration`.
  Built: `StoredBatchSubmissionService.submit` decides the answer, then calls `submitFinished` once,
  with `accepted` or the refusal's code (`SubmitOutcome`: the problem handler's codes, `INTERNAL_ERROR`
  for an unexpected failure), and passes the same result or exception on; it catches only to report
  and rethrow (the one PMD suppression says so). The summary's court and date are set once the
  court consistency check passes, its `bulkId`/`batchRef` once the telemetry reference is decided (a
  replay or reuse takes the reference kept with the batch: `JdbcBatchStore.find` now reads
  `batch_ref`), and its calls are counted as each read is asked (usersgroups profile; reference data
  organisation unit, bulk business types, result definitions and one notepad read per short code;
  each hearing; one listing call per bulk business type). The service's own `Batch submitted` line is
  gone; `LoggingSubmitObserver` writes `submit completed: outcome=…, courtCentreId=…, hearingDate=…,
  bulkId=…|batchRef=…, requested=…, taken=…, notTaken=…, calls={…}, elapsedMs=…` at INFO, each
  optional field only once decided; the bean stays in `SubmitDefaultsAutoConfiguration`. Green
  (`./gradlew checkstyleMain checkstyleTest pmdMain pmdTest test --tests '*LoggingSubmitObserverTest'
  --tests '*StoredBatchSubmissionServiceTest' --tests '*TemplateCheckerTest' --tests
  '*SubmitLogPrivacyIT' --tests '*BatchSubmitIT' --tests '*TemplateChecksIT' --tests '*TemplatePassIT'
  --tests '*SubmitTimingIT' --tests '*BatchSubmitDisabledIT' -Dtest.noFailFast=true`): exit 0; 218
  tests, 0 failed (T032's 105, with `BatchSubmitIT`'s 53, `TemplateChecksIT`'s 41, `TemplatePassIT`'s 14,
  `SubmitTimingIT`'s 1 and `BatchSubmitDisabledIT`'s 4 unchanged) (`55a9899`)
- [x] T034 Pins: `BatchSubmitIT` dependency matrix — result definitions and notepad each refusing
  (403), not answering (503) and failing (502), nothing stored; `ProblemDetailsHandlerTest` checks
  every new refusal body against its 0.3.0 variant (SC-006).
  Pins, passing on arrival: `BatchSubmitIT.TemplateReadFailures` — the result definitions read and the
  notepad read each answering 401 or 403 (403 `DEPENDENCY_ACCESS_DENIED`), 408, 429, 503, 504 or a
  reset after the retries (503 `DEPENDENCY_UNAVAILABLE`), 400, 500 or an unreadable body (502
  `DEPENDENCY_FAILED`): the problem's `status` and `code` as mapped, no downstream text in it, no
  batch or row stored and only `GET`s in the journal; `ProblemDetailsHandlerTest.Variants` — each
  refusal 003 adds read as its 0.3.0 variant through the generated model (so a code outside the
  variant's enum fails): every `SubmitRequestProblem` code, the four `HearingCheckProblem` codes with
  their `hearingIds`, both `TemplateRefusalProblem` codes with their `templateProblems`,
  `NoHearingsTakenProblem`, `BulkIdReusedProblem`, and as `CodedProblem` the three dependency codes,
  `AUTHORISATION_UNAVAILABLE` and the profile's `DEPENDENCY_FAILED`, `TOO_MANY_RESULTS`, the store's
  `DEPENDENCY_UNAVAILABLE`, `BATCH_NOT_FOUND` and `UNAUTHENTICATED`, each with its status and type
  `about:blank`. Run (`./gradlew checkstyleMain checkstyleTest pmdMain pmdTest test --tests
  '*ProblemDetailsHandlerTest' --tests '*BatchSubmitIT' -Dtest.noFailFast=true`): exit 0; 98 tests, 0
  failed (`BatchSubmitIT` 73, `ProblemDetailsHandlerTest` 25) (`9162ce8`)

Full build after T030 to T034 on `9162ce8` (`./gradlew build -Dtest.noFailFast=true`): exit 0; 2,360
tests, 0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report regenerated on that
commit (`./gradlew jacocoTestReport`) gives line 0.9924, branch 0.9514. The batch reads now run with
the authorisation filter on in every suite.

Gate findings closed after Phase 8 (review round 1 on T030 to T034):
- MEDIUM, reused `bulkId` reported before the ownership check: on the replay read the reference is
  now recorded only when the batch found kept one, or when the `bulkId` differs from the submitter's
  id, so a `BULK_ID_REUSED` refusal never carries a `bulkId` equal to the submitter's id (FR-033a).
  MEDIUM, observer unguarded: `SubmitObserver`'s Javadoc forbids throwing; should one throw on a
  refusal, its failure is attached to the refusal as suppressed and the refusal is passed on; after
  an accepted take the failure is passed on, never swallowed (a resend replays the stored answer).
  Red (`./gradlew checkstyleTest pmdTest test --tests '*StoredBatchSubmissionServiceTest'
  -Dtest.noFailFast=true`): 58 tests, 2 failed, each on an assertion
  (`a_reused_bulk_id_equal_to_the_submitters_id_should_be_reported_with_no_reference`: `expected:
  null but was: 66666666-…`; `an_observer_failing_on_a_refusal_should_not_hide_the_refusal`:
  `Expecting actual throwable to be an instance of`); the case of a reused `bulkId` whose batch kept
  a reference passed on arrival (pin) (`2856f3c`). Green (`./gradlew checkstyleMain checkstyleTest
  pmdMain pmdTest test --tests '*StoredBatchSubmissionServiceTest' -Dtest.noFailFast=true`): exit 0;
  58 tests, 0 failed (`ce79110`). `SubmitSummary`'s Javadoc and the plan's Logging section say a
  replay carries no court or date.
- MEDIUM, defaults untested: `SubmitDefaultsAutoConfigurationTest` — with no replacement the beans
  are `LoggingSubmitObserver` and `TemplateCheckMetrics`; a supplied `SubmitObserver` or
  `TemplateCheckRecorder` replaces each. Pin, passing on arrival (3 tests); with
  `@ConditionalOnMissingBean` removed from the observer bean it fails on an assertion (checked
  locally, not committed) (`87d64b1`).
- LOW: `JdbcBatchesIT` reads back the `batch_ref` kept with a withheld batch, and none for a plain
  one, through `JdbcBatchStore.find` (pin, 20 tests, 0 failed) (`7da3f86`); `SubmitCallsTest` counts
  from 500 virtual threads and checks name order and that `counts()` is a copy (pin, 2 tests)
  (`1fd69bc`); the plan and T033's title name `SubmitDefaultsAutoConfiguration` as the home of both
  003 defaults.

Full build after review round 1 on `388d429` (`./gradlew build -Dtest.noFailFast=true`): exit 0; 2,369
tests, 0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report regenerated on that
commit (`./gradlew jacocoTestReport`) gives line 0.9925, branch 0.9519. Still open: the support
reads' `statement_timeout` (no bound in spec, plan or data model), for the phase gate.

Gate findings closed after Phase 8 (review round 2 on T030 to T034):
- MEDIUM, observer failing after an accepted take unpinned: `StoredBatchSubmissionServiceTest`
  (the take accepted, the observer throws: that failure escapes `submit` unchanged with nothing
  suppressed, the take ran once, the summary said `accepted`) and `BatchSubmitIT` (a breakable
  observer wrapping `LoggingSubmitObserver`: the submit answers 500, the batch and its 2 rows are
  stored, and a resend with the same `bulkId` replays the stored 202 with no usersgroups or hearing
  read). Pin, passing on arrival (`./gradlew test --tests '*StoredBatchSubmissionServiceTest*'
  --tests '*BatchSubmitIT*'`: exit 0); with the accepted path's observer call wrapped in a swallowing
  catch the unit pin fails on an assertion (checked locally, not committed) (`d59f2c3`).
- LOW, FR-033a on `BULK_ID_REUSED`: with no hearing read, a reused `bulkId` equal to a requested
  defendant's id could not be told apart, so a `BULK_ID_REUSED` refusal now carries only the
  `batch_ref` kept with the batch found, else no reference; a matching replay carries the reference
  its take decided. Red (`./gradlew test --tests '*StoredBatchSubmissionServiceTest*'
  -Dtest.noFailFast=true`): 60 tests, 2 failed, each on an assertion
  (`a_reused_bulk_id_should_be_reported_as_bulk_id_reused_with_no_bulk_id`: `expected: null but was:
  e9d18b51-…`; `a_reused_bulk_id_equal_to_a_requested_defendants_id_should_never_be_reported`:
  `expected: null but was: dddddddd-…`) (`a748c75`); the first is the earlier
  `a_reused_bulk_id_should_be_reported_as_bulk_id_reused`, whose expected `bulkId` became none.
  Green (`./gradlew test --tests '*StoredBatchSubmissionServiceTest*' --tests '*SubmitLogPrivacyIT*'
  --tests '*BatchSubmitIT*' -Dtest.noFailFast=true`): 141 tests, 0 failed (`9a9b330`). The plan's
  Logging section and `SubmitSummary`'s Javadoc say so (`f68ad5f`).

Full build after review round 2 on `f68ad5f` (`./gradlew build -Dtest.noFailFast=true`): exit 0; 2,372
tests, 0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report regenerated on that
commit (`./gradlew jacocoTestReport`) gives line 0.9925, branch 0.9518. Still open: the support
reads' `statement_timeout` (no bound in spec, plan or data model), for the phase gate.

Gate findings closed after Phase 8 (review round 3 on T030 to T034, all LOW), with Phase 9:
- `BatchSubmitIT`'s observer-after-take pin also asserts the 500 body carries no exception text
  (`synthetic observer failure`, `IllegalStateException`) and no stack trace (`trace`, `.java:`,
  `at uk.gov.`, `at java.`). Pin, passing on arrival.
- `SubmitLogPrivacyIT`: one user submits with a `bulkId` equal to a defendant's id (accepted, the id
  withheld), a second user resubmits it: 409 `BULK_ID_REUSED` with no id in the body; the id in no
  captured line of any logger; one summary line per submit, the reuse's with no `bulkId`, carrying
  only the `batch_ref` the first batch kept (as built in review round 2: a `BULK_ID_REUSED` found before
  any hearing read carries the reference kept with the batch found, if any). Pin, passing on arrival.
- `SubmitSummary`'s Javadoc and the plan's Logging section: a `BULK_ID_REUSED` found before any
  hearing read carries no `bulkId`; one found after a lost take carries the reference decided for
  this request (its `bulkId`, or its own `batch_ref` when withheld), never the found batch's, with its
  court and date, FR-033a-safe because this request's hearings were read.
  `StoredBatchSubmissionServiceTest.Observer` pins both cases (a plain `bulkId`: the summary's `bulkId`
  is it and no reference; a defendant's id: no `bulkId`, the `batch_ref` of the `NewBatch` this request
  tried to take). Pins, passing on arrival.
- `SubmitOutcome`'s Javadoc and the plan's Logging section: `INTERNAL_ERROR` is a telemetry-only
  outcome for an unhandled failure (an HTTP 500 with no problem code), not a code any response
  carries; no catch-all handler is added.
Run (`./gradlew checkstyleTest pmdTest test --tests '*StoredBatchSubmissionServiceTest' --tests
'*SubmitLogPrivacyIT' --tests '*BatchSubmitIT' -Dtest.noFailFast=true`): exit 0; 144 tests, 0 failed
(`3436b45`).

## Phase 9: Polish

- [x] T035 [P] Synthetic stubs under `docker/wiremock/mappings/` for the quickstart: organisation
  unit, `get.hearing` with court centre and hearing days, listing per bulk type, result definitions
  and the WDN notepad answer for 2026-12-01; run `quickstart.md` against `docker compose`.
  Landed: `{test}/integration/QuickstartIT.java` runs the quickstart against the committed stubs alone
  (no stub added by the test), submit on, mode `enforce`: the changed label (400 `TEMPLATE_INVALID`,
  `0 LINE_FIELD resultLabel`), `AECB` (400 `AECB_NOT_SUPPORTED`), 2027-01-15 (400
  `HEARING_NOT_ON_DATE`, both ids) and an id the stubs do not hold (400 `HEARING_NOT_FOUND`) storing
  nothing; then accepted (202, `takenCount` 2) and replayed (the same 202), the batch read
  (`IN_PROGRESS`, `IN_PERSON`, `enforce`, `["WDN"]`, two `PENDING` rows with case ids and no `step`, no
  name or prompt value), the list, the search hiding both hearings, `NO_HEARINGS_TAKEN` and its replay,
  the `REFUSED` batch with two `NOT_TAKEN` rows naming the first, and `BULK_ID_REUSED` leaving the
  first batch's read unchanged. Red (`./gradlew checkstyleTest pmdTest test --tests '*QuickstartIT'
  -Dtest.noFailFast=true`, Checkstyle and PMD clean): 2 tests, 2 failed, each on an assertion
  (`expected: 400` and `expected: 202`, each answer 502 `DEPENDENCY_FAILED` from usersgroups: no
  profile stub) (`48fc6a8`). Built: mappings and bodies for the submitter's profile (read 1, only for
  the quickstart's `CJSCPPUID`), the organisation unit of `11111111-…` (OU code `B99ZZ99`, read 2),
  `get.hearing` for hearings 1 and 2 (that court, 2026-12-01, their cases and defendants by id only,
  read 3), the WDN result definition by id on 2026-12-01 (read 6) and its notepad definition for that
  date (read 7); listing (read 5) and the bulk business types (read 4) are 002's stubs, unchanged. The
  compose `app` service sets `BULK_SUBMIT_ENABLED: "true"` (local only; the service's default stays
  false). Green (same command): exit 0; 2 tests, 0 failed. Every suite loading `docker/wiremock`
  (`./gradlew test --tests` `BatchSubmitIT`, `SubmitLogPrivacyIT`, `TemplateChecksIT`, `HearingSearchIT`,
  `SearchLabelIT`, `SearchDraftIT`, `BatchReadsIT`, `ConfigIT`, `AttendanceIT`, `OutcomeEventsIT`,
  `QuickstartIT`): exit 0; 311 tests, 0 failed. The quickstart script itself, run with `curl` against
  the service jar on those stubs in the WireMock image and a `postgres:15` container (the compose
  stack's images and settings, on other host ports because another stack held 5432), answered every
  line as documented (`0443d04`)
- [x] T036 Docs: `submit/package-info.java`, `template/package-info.java` and `BatchesController`
  javadoc say FR-007 to FR-018 and the reads are built, so `bulkresulting.submit.enabled`
  (`BULK_SUBMIT_ENABLED`) may be set true once this branch is on `main`; plan.md records the
  decisions above (reads on `ReferenceDataClient` and `NotepadDefinitionsClient`, 0.3.0, the parity
  fixtures' source); `CLAUDE.md` feature summary; README settings.
  Done: the three Javadocs say so (once on `main` and after T037's gate), the default untouched
  (`false` in `application.yaml`, whose comment now says the same); plan.md's Authorisation bullet
  likewise, and the three decisions recorded under "Spec NEEDS CLARIFICATION and assumptions, as
  built"; `CLAUDE.md` (Setup item 3, the "not built yet" paragraph and the Scope Rule); README (the
  `POST /batches` row, a row for the batch reads, `BULK_SUBMIT_ENABLED` and
  `BULK_TEMPLATE_VALIDATION_MODE`). Docs only, so no red run (`70f1560`)

Full build after T035 and T036 on `70f1560` (`./gradlew build -Dtest.noFailFast=true`): exit 0; 2,377
tests, 0 failed; Checkstyle, PMD and the JaCoCo gate green; the JaCoCo report regenerated on that
commit (`./gradlew jacocoTestReport`) gives line 0.9925, branch 0.9514. Still open: the support
reads' `statement_timeout` (no bound in spec, plan or data model), for the phase gate (T037).
- [x] T037 Final phase gate over T002 to T036 and a full `./gradlew build`
  Done: T001 to T036 are ticked and every commit each records is an ancestor of `f6b61f6` on this
  branch (base `40971dd`, `main`). Full build on `f6b61f6` (`./gradlew build -Dtest.noFailFast=true`):
  exit 0; 2,377 tests, 0 failed, 0 skipped; Checkstyle (main and test), PMD (main and test) and the
  JaCoCo gate green; the JaCoCo report regenerated on that commit (`./gradlew jacocoTestReport`)
  gives line 0.9925, branch 0.9514. No feature code changed. `BULK_SUBMIT_ENABLED` defaults to
  `false` in `application.yaml` (only the local compose `app` sets it true). The support reads keep
  no `statement_timeout`: spec, plan and data model name none, so none is added (superseded by
  T050: the batch reads are bounded)
  Review round 1 remediation (tests only, no production code changed): `eae6626` pins the notepad
  read's checks on `fixedList` and `childResultCodes` (an array of strings), on `durationSequence`
  (one to nine digits) and a JSON null bound read as none; `cd9433f` pins the mapper's
  INVALID_REQUEST for a submit with no `bulkId`, `courtCentreId` or `hearingDate`. Each pins
  behaviour already built, so each passed on its first run. Full build on `e070a92`
  (`./gradlew build -Dtest.noFailFast=true`): exit 0; 2,387 tests, 0 failed, 0 skipped; the JaCoCo
  report regenerated on that commit gives line 0.9932, branch 0.9551

## Phase 10: Review of PR #37 (22 Dec 2026)

The review of PR #37 (`fd56dd9`) found five bugs (A to E), three nits, four open decisions closed
without an owner and two gaps (FR-035 on api 0.3.0, SC-001 untimed). Each is settled below, test
first. Decisions are dev team decisions, 22 Dec 2026. The 22 Dec CRA-435 reference data patch is used for
fixtures only; nothing is changed on STE-42.

- [x] T038 [US3] Parity read 1 from the CRA-435 reference data patch of 22 Dec 2026. Red:
  `{test}/integration/TemplateParitySuiteIT.java` requires each capture's read 1 to be reference
  data's own definition (`each_captures_read_1_answer_should_be_reference_datas_own_definition`)
  (`4a7b8bc`); red (`./gradlew test --tests '*TemplateParitySuiteIT' -Dtest.noFailFast=true` on `4a7b8bc`): 35 tests, 7 failed, each capture (`ACNOTE`, `BWTD`, `BWTD-HCROOM`, `BWTU`, `NBWT`, `TEXT`, `WDN`) on its `source` still naming a synthetic read 1 answer. Green: every `parity/*.json` capture's `resultDefinitions` is the
  by-ids answer (consumed read 6) for the patch's definition of ACNOTE, BWTD, BWTU, NBWT, TEXT and
  WDN, its `source` saying so; `BWTD-HCROOM` takes BWTD's (HCROOM is not in the patch); the suite
  stays green (`7ea0800`).
  Cross-check against STE-42 (read-only; its by-ids answer for the seven definitions and the
  notepad answers for ACNOTE, AECB, BWTD, BWTU, NBWT, TEXT and WDN, captured 22 Dec 2026): every
  read 1 field the template checks read agrees. Differences, none of them read by a check: `rank`
  is higher in the patch for all seven; the patch names a prompt field `associateToReferenceData`
  where STE-42 sends `associatedWithReferenceData`; the courthouse email prompt's
  `regularExpression` is only in the patch (BWTD, BWTU, NBWT); STE-42 adds `version` and
  `startDate` 2026-12-18; and the patch's AECB notepad reshapes two prompts into one required
  one-of. The fixtures follow the patch; STE-42 is not changed
- [x] T039 [US2] Red: the review's findings on the hearing body and the listing counts.
  `{test}/cp/HearingClientTest.java`: a 200 whose body is not an object (`[]`, an array holding a
  hearing, a string, a number, a boolean) fails as a bad response
  (`answer_that_is_not_an_object_should_fail_not_be_read_as_no_hearing`), never 400
  `HEARING_NOT_FOUND`; `{test}/cp/ListingClientTest.java`: a negative `results` or `pageCount`
  fails (`listed_with_a_negative_results_or_page_count_should_fail`). Landed with them, red until
  T042, T044 and T045: the lost-take reference, request-step summary and observer-failure pins in
  `StoredBatchSubmissionServiceTest` and `BatchSubmitIT`, and the seam
  `BatchSubmissionService.requestRefused(int)` (a default doing nothing) (`78544ee`); red (`--tests` `HearingClientTest`, `ListingClientTest`, `StoredBatchSubmissionServiceTest`, `BatchSubmitIT` on `78544ee`, `-Dtest.noFailFast=true`): 211 tests, 13 failed, each on an assertion: `HearingClientTest` 5 (`Expecting code to raise a throwable.` for each body), `ListingClientTest` 3 (the same), and the five pins of bugs B and C and the observer nit (green with T042, T044, T045)
- [x] T040 [US2] Green (bug D and the listing nit): `HearingClient` reads a hearing answer that is
  not an object as 502 `DEPENDENCY_FAILED`, as consumed read 3 requires (`be3d506`);
  `ListingClient` refuses a negative `results` or `pageCount` in the submit's listing read
  (`e647a42`). Green: `HearingClientTest` and `ListingClientTest` pass; the full build of T059
- [x] T041 [US1] Red (bug B): a lost take's replay is reported under the stored batch's reference,
  and a summary carries one reference (`StoredBatchSubmissionServiceTest$Observer`:
  `a_withheld_bulk_id_replayed_after_a_lost_take_should_be_reported_as_the_stored_batch_ref` (T039),
  `a_bulk_id_replayed_after_a_lost_take_should_be_reported_as_the_stored_batch_ref_alone`). Red
  (`ed9afc5`): expected the stored `batch_ref`, got this request's own, never stored; expected no
  `bulkId`, got this request's `bulkId`
- [x] T042 [US1] Green (bug B): `StoredBatchSubmissionService` replays the found batch after a lost
  take, then, only once the replay succeeds, reports the found batch's `batch_ref`; `Progress`
  holds one decided reference, so deciding one replaces any earlier one (`1c9f95e`, refactored
  `8a46f81`). Green: `StoredBatchSubmissionServiceTest`, 67 tests, the two lost-take tests pass
- [x] T043 [US1] Red (bug C): a request-step refusal (unreadable body, undeclared property, Bean
  Validation, request mapping) reaches `SubmitObserver` exactly once as `INVALID_REQUEST` with no
  court, date or reference
  (`BatchSubmitIT$Refused.each_request_step_refusal_should_be_reported_once_as_an_invalid_request_with_no_reference`,
  a repeated hearing id included to show no double count;
  `StoredBatchSubmissionServiceTest$Observer.a_request_refused_before_the_submit_should_be_reported_once_as_an_invalid_request`;
  new `{test}/web/BatchesControllerTest.java`; `ProblemDetailsHandlerTest$RequestStepRefusals`).
  Seam: `ProblemDetailsHandler(BatchSubmissionService)`, and `unreadableBody` takes the request.
  Red (`ed9afc5`; `StoredBatchSubmissionServiceTest`, `BatchSubmitIT`, `ProblemDetailsHandlerTest`,
  `BatchesControllerTest`): 174 tests, 13 failed (the five red at `e647a42` and eight new), each on
  an assertion; two guards green from the start (another route's refusal is not reported; a refusal
  from the submit itself is not reported again by the controller)
- [x] T044 [US1] Green (bug C): `StoredBatchSubmissionService.requestRefused(int)` sends one summary
  (`INVALID_REQUEST`, the requested count, no calls, zero elapsed); `BatchesController` reports a
  mapper refusal and rethrows it; `ProblemDetailsHandler.unreadableBody` and `badParameter` report
  only for `POST /batches` (the hearing count of the bound body for
  `MethodArgumentNotValidException`, otherwise 0); a refusal of `checkRequest` is reported by the
  submit alone (`7fdb5a1`, `6466b6b`). Green (`StoredBatchSubmissionServiceTest`, `BatchSubmitIT`,
  `ProblemDetailsHandlerTest`, `BatchesControllerTest`, `SubmitLogPrivacyIT`,
  `BatchSubmitDisabledIT`): 186 tests, 0 failed
- [x] T045 [US1] Observer nit (dev team decision, 22 Dec 2026; the contract's resend guidance covers 503
  only): an observer failing after an accepted take, or on a request-step refusal, is caught and
  logged at WARN naming its exception class only, and the stored 202 (or the refusal) is answered
  unchanged (`BatchSubmitIT$Replay.an_observer_failing_after_the_take_should_answer_the_stored_202_and_a_resend_replay_it`,
  `StoredBatchSubmissionServiceTest$Observer.an_observer_failing_after_an_accepted_take_should_not_change_the_stored_answer`,
  `…_should_be_logged_as_a_warning_naming_only_its_class`,
  `an_observer_failing_on_a_request_refused_before_the_submit_should_be_logged_and_not_passed_on`).
  Red (`78544ee`, `ed9afc5`): 500, and the observer's exception reached the caller. Green
  (`7fdb5a1`): `StoredBatchSubmissionServiceTest` and `BatchSubmitIT`, 142 tests, 1 failed (bug C's
  IT, green with T044)
- [x] T046 [P] [US6] Red (bug A): server request observations never carry the raw `bulkId` of
  `GET /batches/{bulkId}`, and other routes keep method, status and route (new
  `{test}/web/RouteTemplateObservationConventionTest.java`; `BatchSubmitIT$TraceData`, which captures
  each stopped server request observation's key values in the running service). Seam:
  `{main}/web/RouteTemplateObservationConvention.java` with no override. Red (`bb91c65`): 80 tests,
  5 failed: `http.url` was `/bulkresulting/batches/<bulkId>` in the running service
- [x] T047 [US6] Green (bug A, FR-033a, SC-007): `RouteTemplateObservationConvention` records the route
  template (for example `/batches/{bulkId}`), or `UNKNOWN` when no route matched, as `http.url`;
  Spring Boot's `WebMvcObservationAutoConfiguration` takes this bean in place of its default
  (`6148b7e`). Green (`RouteTemplateObservationConventionTest`, `BatchSubmitIT`, `BatchReadsIT`):
  102 tests, 0 failed
- [x] T048 [US6] Red: `{test}/integration/BatchReadBoundsIT.java`: a stored template line with no
  `shortCode` (absent or null) is left out of `resultShortCodes`; `GET /batches/{bulkId}` and
  `GET /batches?court` held up by an ACCESS EXCLUSIVE lock past the read's `statement_timeout`
  answer 503 `DEPENDENCY_UNAVAILABLE` within the bound; a batch read left idle in its transaction past
  `idle_in_transaction_session_timeout` is ended and is a store failure, and a fresh connection then
  reads the batch. Seams: the store test hook `JdbcBatchStore.Hooks`, `JdbcBatchStore.ReadTimeouts`
  and the `bulkresulting.submit.reads.*` settings, bound and passed but not applied. Red
  (`68d05e4`): 4 of 4 failed (500 instead of 200; 200 instead of 503, twice; no failure raised)
- [x] T049 [US6] Green (bug E, dev team decision, 22 Dec 2026): a stored line with no short code is left
  out of `resultShortCodes` (the contract types its items as strings; the submit never stores such a
  line), never a 500 (`e4adb22`)
- [x] T050 [US6] Green (dev team decision, 22 Dec 2026): the batch reads (the batch with its rows, the
  batches at a court), the replay read and the uncertain commit's read back run under
  `statement_timeout` and `idle_in_transaction_session_timeout`, 5 s each, set as the take's
  `bound()` sets its own (`bulkresulting.submit.reads.statement-timeout` /
  `BULK_SUBMIT_READS_STATEMENT_TIMEOUT`, `bulkresulting.submit.reads.idle-timeout` /
  `BULK_SUBMIT_READS_IDLE_TIMEOUT`). No `lock_timeout`: `statement_timeout` already ends a read held
  up by a lock. This supersedes T037's "the support reads keep no `statement_timeout`" (`ac55312`).
  Green (`BatchReadBoundsIT`, `BatchReadsIT`, `JdbcBatchesIT`, `JdbcBatchStoreTest`): 47 tests,
  0 failed
- [x] T051 [US4] Red: `{test}/integration/BatchTakeConcurrencyIT.java` (plan rows US4 3 / SC-003 and
  Take bounds), through `StoredBatchSubmissionService` with the real `JdbcBatchStore` and the store
  test hook: three simultaneous submits of the same 100 hearings (repeated 3 times): each hearing
  taken once, taken + not taken = 100 per batch, every NOT_TAKEN row naming the batch that took it;
  simultaneous submits under one `bulkId`: one batch, its submitter's submits replay the 202, the
  other user's get `BULK_ID_REUSED`; a holder finishing between the insert and the holder read →
  taken, never NOT_TAKEN too; a holder still in flight → NOT_TAKEN naming it; a holder finishing
  while the take runs (repeated 10 times) → one row, taken or NOT_TAKEN, and the answer agrees; a
  take unsettled after 5 passes → 503, nothing written; a holder transaction kept open past
  `lock_timeout` → 503 within the bound, nothing written; uncertain commit: acknowledgement lost →
  the recorded 202; the same for a batch that took nothing → the recorded 409 `NO_HEARINGS_TAKEN`;
  connection lost at `COMMIT` with another user's batch found → 409 `BULK_ID_REUSED`;
  acknowledgement lost and the read back failing → 503, then a resend → the recorded 202; connection
  lost before `COMMIT` → 503, nothing written, a resend taken afresh; a failure inside the take →
  503, nothing written, no read back. The connection is failed before `COMMIT` for real
  (`pg_terminate_backend` on the take's backend) and a lost acknowledgement after `COMMIT` is
  simulated by the hook. Red (`68d05e4`): 3 of 24 failed (the three read-back answers came back
  503); the other 21 pin behaviour already built (no bug found in the take)
- [x] T052 [US4] Green: the uncertain commit's read back (plan, Uncertain commit): a store failure
  after the take's `COMMIT` is sent reads the batch by `bulkId` on a fresh connection; kept by this
  take (same `created_by`, `request_hash` and `batch_ref`) → its recorded answer; kept by another
  submit → the lost-take answer, which the service replays; not found, or the read failing too
  → 503 (the original failure as cause, the read's as suppressed). The `JdbcBatchStore` Javadoc no
  longer says "not built" (`2786921`, `44cdd20`). Green (`BatchTakeConcurrencyIT`, `MigrationV2IT`,
  `JdbcBatchStoreTest`, `JdbcBatchesIT`): 41 tests, 0 failed
- [x] T053 [P] `{test}/integration/MigrationV2IT.java` (plan rows FR-034 and No RESERVING): V2 over V1
  rows in each V1 batch status and each V1 row status: every V1 row and column kept, `hearing_date`
  filled and equal to `hearing_day` (a write that makes them differ, or nulls it, refused),
  `template_validation_mode` `enforce` and `batch_ref` null on old rows, REFUSED admitted, an
  unknown mode refused, no other check widened (only the batch status gains REFUSED; V2 adds only the
  date and mode checks), no RESERVING value, no `reserve_until` column, REFUSED and RESERVING refused
  as row statuses. A pin of V2 as built: 6 tests, green on the first run (`68d05e4`)
- [x] T054 [US3] Red (open decisions closed, dev team decisions, 22 Dec 2026):
  `{test}/template/StructureCheckTest.java` (a top-level line, a child, and a line whose notepad
  definition is not its own, each excluded from results by read 1 → one `STRUCTURE resultDefinitionId`
  problem); `{test}/template/TemplateCheckerTest.java` (read 1's excluded flag refuses
  `TEMPLATE_INVALID` in `enforce`; a sent AECB is `AECB_NOT_SUPPORTED` in every mode with no read 1,
  read 2 or recorder call; a sent next-hearing code with read 1 down is still `AECB_NOT_SUPPORTED` in
  every mode); `{test}/template/PromptValueCheckTest.java` group `OneOfChildren` (FIXL, FIXLM and
  DURATION children accepted with valid values and refused with invalid ones; duration sequence 2;
  several pairs only with `multipleAllowed`; a past date and the hearing date refused in a future-date
  child; a hidden one-of's child and a hidden address's part taken as sent);
  `{test}/cp/NotepadDefinitionsClientTest.java` (a one-of's children carry `componentType`,
  `fixedList`, `multipleAllowed`, `futureDate`, `durationSequence` and units; five malformed one-of
  child bodies are 502; `childResultCodes` is not read; an address part carries no one-of field).
  Seams: `StructureCheck.problems` takes the lines' read 1 definitions, unused;
  `NotepadDefinition.PromptPart` gains `fixedList`, `multipleAllowed`, `futureDate`,
  `durationSequence`, `children` (a ten-argument constructor kept for units and address parts) and
  `withPromptRef`. Red (`./gradlew checkstyleMain checkstyleTest pmdMain pmdTest test --tests
  '*StructureCheckTest' --tests '*TemplateCheckerTest' --tests '*PromptValueCheckTest' --tests
  '*NotepadDefinitionsClientTest' -Dtest.noFailFast=true`, Checkstyle and PMD clean): 359 tests,
  30 failed, each on an assertion: `StructureCheckTest` 3, `TemplateCheckerTest` 7,
  `PromptValueCheckTest` 12, `NotepadDefinitionsClientTest` 8 (`3ad6e25`, `3022bbd`)
- [x] T055 [US3] Green: `StructureCheck` refuses a line whose read 1 definition is
  `excludedFromResults` (closes T024's open point 2) (`ac6e35f`); `TemplateChecker` decides
  `AECB_NOT_SUPPORTED` from the sent short codes before read 1, then again with read 1's definitions
  (the nit; problems decided before read 1 carry no expected value) (`560c5f0`); the submit's notepad
  parse reads a one-of child's `componentType` (else `type`), `fixedList`, `multipleAllowed`,
  `futureDate`, `durationSequence` and units, and `PromptValueCheck` judges a one-of child with
  them, taking any prompt of a hidden choice as sent (closes T026 carried note 1) (`1df4b62`);
  `childResultCodes` is no longer parsed or kept, since no rule relies on it and the CRA-435 patch
  carries none (closes T026 carried note 3; a malformed `childResultCodes` is no longer a 502)
  (`67c9cb2`); consumed read 7 updated (`3d02cab`). Green (same lint tasks, `--tests` the four
  classes, `'uk.gov.hmcts.cp.bulkresulting.template.*'`, `'*TemplateParitySuiteIT'`,
  `'*TemplateChecksIT'`): exit 0; 560 tests, 0 failed. Carried note 4 (several one-of groups judged as
  one set) stays as built: reference data's child result definitions carry no group id, so separate
  groups cannot be told apart
- [x] T056 [US1] SC-001 elapsed-time check in `{test}/integration/SubmitTimingIT.java` (dev team decision,
  22 Dec 2026): only the `POST /batches` call is timed and must answer in under `MAX_SUBMIT_MILLIS`
  (5 s), calibrated to the GitHub ubuntu runner (PR #37 CI run 51110066170: 1.5 s); one log line
  `SubmitTimingIT elapsed_ms=<n>`. Delays unchanged (hearing and notepad reads 100 ms, others 20 ms,
  parallelism 10), so reading hearings one at a time takes 10 s or more. Red: a scratch run with
  `bulkresulting.cp.parallelism=1` (not committed), 1 of 1 failed,
  `a_100_hearing_submit_should_read_each_dependency_once_and_at_most_10_reads_of_a_kind_at_once`:
  elapsed 13855 ms, not under 5000. Green: 1 of 1 passed at parallelism 10; 1471 ms in a full build
  (2875 to 3161 ms in isolated runs on a loaded machine) (`3a201cf`). Follow-up: after the push,
  read `SubmitTimingIT elapsed_ms` from the PR #37 CI log and revisit `MAX_SUBMIT_MILLIS` if the
  runner's value has moved
- [ ] T057 [US1] SC-001 informational p95 run on STE-42, after #37 is deployed there: about 20
  `POST /batches` of the same 100 allocated ENF hearings at one court and date, as one user, timed at
  the client. The first takes the hearings (202); the rest are answered 409 `NO_HEARINGS_TAKEN` after
  the full read path (listing, result definitions, notepad, hearing reads and the template check), so
  they measure the reads and checks, not the take. Record each elapsed time, the p95, and the STE
  build and image used in this task. Informational only: STE-42 is shared and not sized for
  performance, so this neither passes nor fails SC-001. The real SC-001 test (95% of valid 100-hearing
  submits under 10 s) is done in the NFT environment
- [x] T058 FR-035, SC-006: bump `api-bulkresulting` in `gradle/libs.versions.toml` from 0.3.0 to the
  released 0.4.0 (prepared on the api repository's branch
  `feat/0.4.0-drop-hearing-date-out-of-range`), regenerate, validate every refusal
  body against its 0.4.0 variant (`HEARING_DATE_OUT_OF_RANGE` gone from `POST /batches`), and tick
  FR-035 and SC-006. Done (`892ac4a`): 0.4.0 was released on 22 Dec 2026 by the api repository's
  release workflow and resolves from the same Azure Artifacts feed (`hmcts-lib`) as 0.3.0;
  `validateApiSpecVersions` accepts it as a fixed release version. Its contract differs from 0.3.0 only
  in `HEARING_DATE_OUT_OF_RANGE` leaving `SubmitRequestProblem.code` and the `Problem.code` list,
  `BATCH_DATA_CORRUPTED` joining both batch reads' 503 (T076, T077) and descriptions; no compile
  fallout (nothing referenced the removed constant). Every refusal body is read as its 0.4.0 variant
  (`ProblemDetailsHandlerTest`, T075: 0 failed); FR-035 and SC-006 ticked (T078)
- [x] T059 Integration of T038 to T056 on `dev/003-submit-checks`: the area branches applied in order
  (submit, store, template, timing) with no conflict; full `./gradlew clean` then `./gradlew build --parallel -Dtest.noFailFast=true` on the integrated code (JDK 25), with five test forks set by a local Gradle init script kept outside the repository (no build file in the repository reads `testForks`, so the `-DtestForks=5` passed alongside takes effect only through that script): BUILD SUCCESSFUL; 2,524 tests, 0 failed, 0 skipped (the five tests red at `e647a42` included); Checkstyle (main and test), PMD (main and test) and the JaCoCo gate green; `SubmitTimingIT elapsed_ms=1438`

- [x] T060 [US4] Red (second review of PR #37): `{test}/integration/BatchTakeConcurrencyIT.java`, group
  Uncertain commit: a read back made before the unacknowledged `COMMIT` lands finds no batch and
  answers 503 saying the batch may still be recorded, and a resend once the commit lands replays the
  202; a resend while that `COMMIT` is still in flight waits on the `bulk_id` key, then replays. Red
  (`759e99c`, run at `5ad9993` with T062 to T070's tests): 2 of 8 in the group failed, each on its
  assertion: the 503's message read "no batch is kept under its bulkId", not "may still be recorded"
- [x] T061 [US4] Green: an uncertain commit whose read back finds no batch, or fails, answers 503 worded
  as the batch may still be recorded (a read finding nothing cannot prove the original `COMMIT` will
  not complete after it), and a resend with the same `bulkId` settles it as a replay; the
  `JdbcBatchStore` and `BatchStoreUnavailableException` Javadoc say the same. This corrects T052's
  "not found → 503, nothing was written" (`1cd0fe1`)
- [x] T062 [US3] Red: `{test}/template/TemplateCheckerTest.java`, group FR-014: read 1 is made first in
  every mode, also for a template sent with an AECB short code; with read 1 answering, every
  next-hearing line is listed, by its sent short code or by its definition, with its values; with
  read 1 failing, the sent short codes alone decide `AECB_NOT_SUPPORTED` (no expected value), and with
  no such line the read failure is passed on. Red (`cd8d5ff`): 6 of 13 in the group failed, each on
  its assertion: three modes with no `validOn` call (`WantedButNotInvoked`), and three modes listing
  only the sent AECB line with no expected value
- [x] T063 [US3] Green: `TemplateChecker` reads read 1 first; only when it fails is
  `AECB_NOT_SUPPORTED` decided from the sent short codes, else the failure is passed on; when read 1
  answers, the next-hearing check lists every line whose sent short code or definition on the date is
  a next-hearing result (FR-017). Supersedes T055's "decides `AECB_NOT_SUPPORTED` from the sent short
  codes before read 1" (`c0778fe`)
- [x] T064 [US3] Red: `{test}/cp/NotepadDefinitionsClientTest.java`: a one-of child's `minValue` and
  `maxValue` are read as sent (a string or a number), as a prompt choice's are. Red (`21e81db`): 1 of
  1 failed: the parse refused the body as a notepad definition the template checks cannot read
  (502), since the child's bounds were read as numeric duration bounds
- [x] T065 [US3] Green: the submit's notepad parse reads a one-of child's `minValue` and `maxValue` as
  sent, with a prompt choice's response check, not a duration unit's numeric one; consumed read 7
  updated (`b7c281b`)
- [x] T066 [US1] Red: `{test}/web/ProblemDetailsHandlerTest.java`: a `POST /batches` refused at the
  request step is reported once when its path matches only once normalised
  (`/bulkresulting/batches;v=1`, `/bulkresulting/%62atches`, `/bulkresulting//batches`). Red
  (`9636e0b`): 3 of 3 failed, each `WantedButNotInvoked` on `requestRefused`
- [x] T067 [US1] Green: `ProblemDetailsHandler` reads the path as `ActionHeaderFilter` does
  (`UrlPathHelper.getPathWithinApplication`: no context path, path parameters removed,
  percent-encoding decoded, repeated slashes merged), so every request that filter names as the submit
  is reported (`32b9942`)
- [x] T068 [US2] Red: `{test}/cp/HearingClientTest.java`: a 2xx hearing answer with no body, a blank
  body or a JSON `null` is a bad response (502 `DEPENDENCY_FAILED`), never "no hearing" (400
  `HEARING_NOT_FOUND`). Red (`97fa945`): 4 of 4 failed (`""`, `"   "`, `null`, `" null "`), each
  "Expecting code to raise a throwable"
- [x] T069 [US2] Green: `CpHttpClient.getJsonOrNotFound`, where only a 404 is absent, used by
  `HearingClient`; consumed read 3 updated (`73714e8`)
- [x] T070 [US1] Red (dev team decision, 22 Dec 2026: requested=unknown for parameter-level refusals):
  `{test}/telemetry/LoggingSubmitObserverTest.java`, `{test}/web/ProblemDetailsHandlerTest.java` and
  `{test}/submit/StoredBatchSubmissionServiceTest.java`: a `POST /batches` refused by `badParameter`
  (before any body is bound) is reported with its requested count unknown and logged
  `requested=unknown`. Seam: `BatchSubmissionService.requestRefused(Integer)` and
  `SubmitSummary.requested` as `Integer`. Red (`5ad9993`): 2 failed, each on its assertion:
  `LoggingSubmitObserverTest` (logged `requested=null`) and `ProblemDetailsHandlerTest`
  (`requestRefused(0)`, not `requestRefused(null)`); the `StoredBatchSubmissionServiceTest` pin
  passed on its first run, the seam carrying the null through
- [x] T071 [US1] Green: `badParameter` reports `requestRefused(null)` and `LoggingSubmitObserver`
  writes `requested=unknown` for it (`cd28348`)
- [x] T072 [US1] `{test}/integration/SubmitTimingIT.java`: the context is warmed by an untimed submit
  refused before the take, so the 5 s check (T056) does not time a cold start. Test only, green on
  its first run (`4c9aed9`)
- [x] T073 `submit/port/SubmitObserver` Javadoc states the current failure rule: a failure after an
  accepted take or on a request-step refusal is logged at WARN naming its exception class only, and
  the stored 202 (or the refusal) is answered (`004e322`)
- [x] T074 Docs for T060 to T073: spec.md (FR-014, FR-017, FR-019's uncertain commit), plan.md
  (Order of work step 10, Template checks, Uncertain commit, Logging, Decisions),
  contracts/consumed-apis.md (reads 3 and 7) and the repository's CLAUDE.md. Decisions recorded
  (dev team decisions, 22 Dec 2026): the stored 202 answered after an observer failure is kept;
  `requested=unknown` for parameter-level refusals is built (T070, T071); the 5 s statement limit
  also on the replay read is kept (T050). Green for T060 to T072 (the nine changed test classes,
  `-Dtest.noFailFast=true`, JDK 25): 360 tests, 0 failed (18 failed at `5ad9993`);
  `SubmitTimingIT elapsed_ms=1464`. Full `./gradlew clean` then `./gradlew build --parallel
  -Dtest.noFailFast=true` at `7db65b0` (JDK 25, four test forks: the machine's global Gradle init script overrode the local one, see T078):
  BUILD SUCCESSFUL; 2,536 tests, 0 failed, 0 skipped; Checkstyle (main and test), PMD (main and test)
  and the JaCoCo gate green; `SubmitTimingIT elapsed_ms=1404` (`7db65b0`)
- [x] T075 Red for T058: `{test}/web/ProblemDetailsHandlerTest.java`, group Variants: the
  `SubmitRequestProblem` codes are exactly the request refusals the service produces
  (`INVALID_REQUEST`, `BATCH_SIZE_EXCEEDED`, `COURT_NOT_FOUND`), with no `HEARING_DATE_OUT_OF_RANGE`;
  the variant comments read 0.4.0. Red (`39c82a5`, built against 0.3.0): 1 failed, on its assertion
  (the 0.3.0 enum also held `HEARING_DATE_OUT_OF_RANGE`). Green with T058 (`892ac4a`): 0 failed
- [x] T076 [US6] Red (dev team decision, 22 Dec 2026: `BATCH_DATA_CORRUPTED`):
  `{test}/web/BatchModelMapperTest.java`, `{test}/web/ProblemDetailsHandlerTest.java`,
  `{test}/integration/BatchReadBoundsIT.java` and `{test}/integration/BatchReadsIT.java` (group
  Corrupted, which lifts the status, mode and step checks for its seeds): stored data the contract
  does not define answers 503 `BATCH_DATA_CORRUPTED` on `GET /batches/{bulkId}` (unknown batch status,
  attendance or mode; unknown row status or step; a NOT_TAKEN row with no holder; a null case id; a
  negative not-taken count or a hearing count below it; a template line with no `shortCode` string,
  absent, null, a number or not an object; a template that is not an array) and on `GET /batches`
  (unknown status, negative counts), detail "The stored batch is corrupted and cannot be read:
  <reason>. Contact support with batch reference <reference>", with an ERROR line naming the reference
  and the column; the reference is the batch's `batch_ref`, or its `bulkId` when none was generated
  (FR-033a). The no-shortCode case flips from 200 (line left out) to 503. The timeout and lost-store
  cases stay `DEPENDENCY_UNAVAILABLE`. Seams: `submit/BatchDataCorruptedException`, a
  `ProblemDetailsHandler.batchDataCorrupted` answering as a store failure, and `BatchView` lists that
  keep null entries. Red (`25fe347`): 44 of 123 failed, each on its assertion: the mapper's
  `BatchStoreUnavailableException` (503 `DEPENDENCY_UNAVAILABLE`), a line with no short code left out
  (200), negative counts served (200), a null case id a 500, and a template that is not an array a
  store failure (503 `DEPENDENCY_UNAVAILABLE`)
- [x] T077 [US6] Green: `BatchModelMapper` throws `BatchDataCorruptedException` (reference, column,
  reason) for every value above; `JdbcBatchStore.batch` drops the `WHERE line ->> 'shortCode' IS NOT
  NULL` filter, gives a null entry for a line with no short code string and no list for a template
  that is not an array, and reads both arrays with their nulls kept, so nothing throws a
  NullPointerException; `ProblemDetailsHandler` answers 503 `BATCH_DATA_CORRUPTED` with the detail and
  logs `The stored batch <reference> is corrupted in <column>: <reason>` at ERROR. Green (`32db41b`):
  123 of 123; Checkstyle and PMD (main and test) green
- [x] T078 Docs for T058 and T075 to T077: spec.md (FR-028, FR-035 and SC-006 ticked), plan.md
  (Summary, Batch reads, Decisions, Contract 0.4.0 points, Refusal mapping, test rows for batch read
  bounds, US6 and FR-035). Full `./gradlew clean` then `./gradlew build --parallel
  -Dtest.noFailFast=true` on `32db41b` (JDK 25, 32 cores, 62 GB): BUILD SUCCESSFUL; 2,572 tests, 0
  failed, 0 skipped; Checkstyle, PMD and the JaCoCo gate green; `SubmitTimingIT elapsed_ms` 1393 to
  1436. Test forks: the machine's global Gradle init script sets four forks after any `-I` script, so
  `-DtestForks` through that script alone never took effect (a `-DtestForks=5` run ran four); applied after it, eight forks
  gave 2 m 58 s, five 3 m 19 s, four 3 m 6 s to 3 m 7 s (three runs), no test flaky at any count
- [x] T079 [US6] Red (final review): `{test}/web/BatchModelMapperTest.java`, `{test}/submit/BatchReadsTest.java`
  and `{test}/integration/BatchReadsIT.java` (group Corrupted, both reads): the batch reads judge the
  stored hearing and not-taken counts themselves and compute the taken count from them; a negative
  hearing count, a negative not-taken count and a not-taken count above the hearing count answer 503
  `BATCH_DATA_CORRUPTED` on `GET /batches/{bulkId}` and `GET /batches`, including
  `hearing_count = -2147483648, not_taken_count = 1` and `hearing_count = 2147483647, not_taken_count
  = -1`, which the SQL subtraction overflowed into 503 `DEPENDENCY_UNAVAILABLE`. Seam: `BatchView` and
  `BatchSummaryView` carry the stored hearing count in place of a taken count, the store still passing
  the SQL difference through it. Red (`9c2180a`, run at `c30f3a6` with T081, T083 and T085's tests): 18
  failed, each on its assertion: the mapper took the stored count as the taken count (5 for 3, 2 for
  0), a negative hearing count read as "less than not_taken_count", and the two overflow values
  answered `DEPENDENCY_UNAVAILABLE` on both reads
- [x] T080 [US6] Green: `JdbcBatchStore.batch` and `atCourt` select the raw `hearing_count` and
  `not_taken_count`, with no arithmetic in SQL; `BatchModelMapper` refuses a negative hearing count,
  a negative not-taken count or more not taken than hearings as `BATCH_DATA_CORRUPTED`, then computes
  the taken count (`b5e8faf`)
- [x] T081 [US6] Red: `{test}/integration/BatchReadsIT.java`, group Corrupted: a `case_ids` array that
  is not one-dimensional (`ARRAY[ARRAY[case_ids[1]]]`, which the `uuid[]` column admits) answers 503
  `BATCH_DATA_CORRUPTED` on `GET /batches/{bulkId}`, reason "bulk_resulting_hearing.case_ids is not
  a one-dimensional array of case ids". Red (`0d83cbf`, run at `c30f3a6`): 1 failed, on its
  assertion: an uncoded 500 (the store's `ClassCastException`)
- [x] T082 [US6] Green: `JdbcBatchStore.asStored` checks the array's shape and throws
  `BatchDataCorruptedException` naming the batch reference and the column when it is not a
  one-dimensional array of the expected type (`b983286`)
- [x] T083 [US1] Red: `{test}/cp/ReferenceDataClientSubmitTest.java` (parameterised: `""`, `"   "`,
  `null`, `" null "`) and `{test}/integration/BatchSubmitIT.java` (parameterised: `""`, `"   "`,
  `null`): a 2xx organisation unit answer (read 2) with no body, a blank body or a JSON `null` is a bad
  response, 502 `DEPENDENCY_FAILED` with nothing stored and no hearing read, never 400
  `COURT_NOT_FOUND`; a 404 stays `COURT_NOT_FOUND`. Red (`84c8ecf`, run at `c30f3a6`): 7 failed, each
  on its assertion: the client's four "Expecting code to raise a throwable" and the submit's three
  400 `COURT_NOT_FOUND` for 502
- [x] T084 [US1] Green: `ReferenceDataClient.ouCode` reads with `CpHttpClient.getJsonOrNotFound`, as
  `HearingClient` does (T069) (`eb556ef`)
- [x] T085 [US6] `{test}/integration/BatchReadsIT.java`, group Corrupted: `assertCorrupted` also
  asserts that neither the body nor any log line names the withheld `bulkId` when the reference is a
  `batch_ref`, as its Javadoc says. Test only, green on its first run (`c30f3a6`). Red run for T079 to
  T085 at `c30f3a6` (the five changed test classes, `-Dtest.noFailFast=true`, JDK 25): 26 of 251
  failed. Green at `eb556ef`: 251 of 251; Checkstyle and PMD (main and test) green
- [x] T086 Docs for T079 to T085: contracts/consumed-apis.md (reads 2 and 3 use `getJsonOrNotFound`),
  spec.md FR-028, plan.md (Batch reads, Project Structure) and the `BatchModelMapper.toDetail` Javadoc
  worded as built: an unknown status, step, attendance or mode, and a missing status or mode, are
  corrupted; a missing step means no step is recorded yet; a missing attendance reads as
  `NOT_PRESENT`; the counts are judged raw. The `StoredBatchSubmissionService.requestRefused`
  `@param requested` reads "null when the count is unknown" (T071). Decision recorded in plan.md,
  Batch reads (dev team decision, 22 Dec 2026): the corrupted-batch detail's reference is the
  `batch_ref`, or the `bulkId` when no `batch_ref` was generated, as the caller's own key
  (`e704f31`). Full `./gradlew clean` then `./gradlew build --parallel -Dtest.noFailFast=true` on
  `e704f31` (JDK 25, eight test forks applied after the global init script, see T078): BUILD
  SUCCESSFUL in 2 m 59 s; 2,598 tests, 0 failed, 0 skipped; Checkstyle (main and test), PMD (main
  and test) and the JaCoCo gate green; `SubmitTimingIT elapsed_ms=1423`
- [x] T087 [US1] Flake: `{test}/integration/SubmitTimingIT.java` failed on GitHub CI (main run
  51294713101): "hearing reads under way at once" expected between 2 and 10, was 12. The count over-read,
  not the service: the WireMock listener counted a read from its arrival until `afterComplete`, which runs
  after the answer is written, so on a slow runner the service could have the answer, free its place in
  `BoundedParallel` and start its next read before the count came down. Fix: the hearing and notepad
  stubs' 100 ms delay moves into a response transformer (`UnderWay`) that counts a read only while it
  delays it, before the answer is written, so the count never exceeds the reads the service holds; the
  stub runs on 50 threads so it never caps the count, and both peaks are logged with `elapsed_ms`. The
  bounds are unchanged (2 to 10). Evidence (JDK 25): 20 runs alone, 20 passed, both peaks 10; 20 runs
  pinned to four cores shared with eight CPU-bound stressors, 20 passed, both peaks 10 (`elapsed_ms` 1853
  to 2032); with a 20 ms pause injected after the write, the old count read 19 (3 of 3 failed, with
  `elapsed_ms` unchanged at about 1540, so only the count moved), and the new count read 10 with the same
  pause both before and after the write (3 of 3 passed); with `bulkresulting.cp.parallelism=20`, 3 of 3
  failed the upper bound (hearing peak 20, notepad peak 12)
- [x] T088 [US1] Pin (CRA-401 AC1): `{test}/integration/BatchSizeLimitIT.java` (`cc85b65`; PR #42 review
  `0d1c278`). `POST /batches` at the service's shipped limit, no override: `GET /config` answers
  `maxBatchSize` 100; 100 hearings are all taken (202, `takenCount` 100, none not taken; the stored hearing
  ids are exactly the request's, the batch `IN_PROGRESS`, every row `PENDING` with `next_attempt_at` set);
  101 are refused 400 `BATCH_SIZE_EXCEEDED` with no read of the submit's (the only request made is the
  authorisation filter's permissions check; the bulk business types' 5-minute hold is moved past before
  each test with `ControlledTicker`, so a rota business types read would be seen) and both batch tables
  empty. `BatchSubmitIT` pins the same refusal at a configured limit of 5. Green on its first run (a pin:
  the behaviour was built in T005 to T013). Mutation: the default limit raised to 101, both tests failed (the
  100 test on `GET /config` answering 101, the 101 test on 202 for 400); reverted. Full `./gradlew build` at `a41d861`: BUILD SUCCESSFUL, 2653 tests, 0 failed.

## Dependencies and execution order

- Phase 2 blocks Phases 3 and 4; within it the five red/green pairs are independent ([P]).
- Phase 3 before Phase 4 (the template step runs after the court and hearing checks, FR-019).
- Phase 4's unit pairs T014 to T023 are independent; T024/T025 need them all; T026 needs T025.
- Phase 5 needs Phases 3 and 4. Phase 6 needs only the store; Phase 7 needs Phase 6.
- Phase 8 needs Phases 3 and 4 (the summary carries their outcomes). Phase 9 last.
- `BULK_SUBMIT_ENABLED` stays false in every deployed environment until T037 is ticked on `main`.
- Phase 10 after Phase 9. T057 waits for #37's deploy to STE-42; T058 done once api 0.4.0 was released.
- T060 to T074 (second review of PR #37) after T059: each red task before its green one.

## Parallel examples

- T002, T004, T006, T008, T010 (different adapters and tests).
- T014, T016, T018, T020, T022 (one check class each).

## Implementation strategy

One sole committer, task by task in this order, each phase closed by a review gate (code review, QA
and spec validation) until every verdict passes. MVP: Phases 2 to 4 (the
Principle VI checks), which are what keep the submit switched off.