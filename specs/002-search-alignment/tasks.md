# Tasks: Hearing search alignment for bulk resulting

**Input**: `specs/002-search-alignment/` — plan.md, spec.md, data-model.md, contracts/consumed-apis.md, quickstart.md
**Branch**: `002-search-alignment`
**Tests**: mandatory (constitution Principle II). Every behaviour task is a pair: a **red** test task
that lands its compile-safe seams (empty classes, ports, constructors, exceptions) so the recorded red
run is a failing assertion, never a compile error; then a **green** implementation task that quotes
the green run. Record both in the task line when ticking it (as `specs/001-hearing-search/tasks.md`
does). Mechanical tasks (no behaviour change) keep the suite green throughout.

**Paths**: `{main}` = `src/main/java/uk/gov/hmcts/cp/bulkresulting`,
`{test}` = `src/test/java/uk/gov/hmcts/cp/bulkresulting`.

**Starting point on `main`** (commit `d577579`, merged in #14): the service already builds against the
released contract 0.2.0; the generated `BusinessType` enum is replaced by the service-owned
`{main}/search/BusinessType.java`; `GET /config` returns `maxBatchSize` only; an empty `businessType`
is 400 `INVALID_FILTER`. Plan order-of-work step 2 is therefore done, and step 1 (port extraction)
runs on 0.2.0 instead of 0.1.0. Still to do: everything below.

**Phase map** (plan "Phases for tasks"): Phase 1 setup · Phase 2 order-of-work step 1 · Phase 3
US1 + US6 (and the fixed bulk-type check FR-006 needs) · Phase 4 US4 and the label · Phase 5 US3 ·
Phase 6 US2 on `NoBulkDraftVersions` · Phase 7 US5 · Phase 8 (7a) after 004's V3 · Phase 9 (7b) after
the ownership-evidence decision · Phase 10 polish.

## Phase 1: Setup

**Purpose**: clear the gates and the stale documents the plan names before any code changes.

- [ ] T001 Confirm in a test environment, with a past-dated synthetic fixture, that listing's range search and hearing's `get.hearings` (with `roomId`) return ended, unshared hearings for a past date as they do for today (plan.md, Hearing date NEEDS CLARIFICATION); record the outcome under that marker in `specs/002-search-alignment/plan.md`. **Gate**: if they do not, Phase 3's US1 tasks (T007, T008, T010–T015) wait for the listing and hearing owners; every other phase goes ahead
  - *Decision (Phase 3)*: not yet run. The feature owner chose to build User Story 1 (T007, T008, T010–T015) on the plan's default, that past dates behave as today, ahead of T001. T001 stays unticked and is a **merge gate**: `002-search-alignment` does not merge until T001's outcome is recorded under the plan.md marker. If the outcome is that past dates do not behave as today, US1's date rule is revisited with the listing and hearing owners before merge
- [x] T002 [P] Rewrite "How the search works" in `README.md` so it no longer describes the usersgroups court-placement check (step 1 and its 403); the OU code is resolved through reference data only (constitution Principle VI)
- [x] T003 [P] In `.claude/workflows/phase-gate.js` (the code-reviewer prompt near line 180 and the Codex prompt near line 203) replace "court-boundary checks" with "a check of the user's court placements (must not exist; court consistency at submit is 003's)" and "not mapped to 502/503" with "not mapped to 403/502/503 as `design_rules.md` states"
- [x] T004 Build against the released contract `api-cp-crime-hearing-bulk-resulting` 0.2.0 with the service-owned `BusinessType` and `GET /config` returning `maxBatchSize` only (commit `d577579`; `./gradlew validateApiSpecVersions` passes)

## Phase 2: Foundational — ports and plain values (plan order-of-work step 1)

**Purpose**: no behaviour change; the suite stays green. Every later phase builds on these ports.

**⚠️ CRITICAL**: no user story work starts until T005 and T006 are merged.

- [x] T005 Extract the core's reads behind ports in a new package `{main}/search/port/` (with `package-info.java` stating it depends on nothing outside `search`): `Courts` (`Optional<Court> court(String ouCode, CallerContext caller)`), `CandidateSource` (`ListingResult rangeSearch(ListingQuery, CallerContext)`), `ShareStates` (`Map<UUID, HearingShareState> shareStates(LocalDate, UUID courtCentreId, UUID courtRoomId, CallerContext)`), `AccountNumbers` (`Optional<String> accountNumber(UUID caseId, CallerContext)`), `BatchState` (today's `inFlight`, `failedToShare`, `inFlightCountFor`). Move `CallerContext`, `Court`, `ListingQuery`, `ListingResult`, `HearingShareState` and `CpDependencyException` from `{main}/cp/` to `{main}/search/port/`; make `ReferenceDataClient`, `ListingClient`, `HearingQueryClient`, `ProgressionClient` (`{main}/cp/`) and `BatchStateRepository` (`{main}/batch/`) implement them; change `HearingSearchService` (`{main}/search/HearingSearchService.java`) and its `Clients` record to take the ports; rebind in `{main}/config/ServiceConfiguration.java`; update `package-info.java` of `cp`, `batch` and `search`. Only imports change in `{test}`. Done when `./gradlew build` is green. Mechanical, no behaviour change: no red run. Green: `./gradlew build -Dtest.noFailFast=true` → `BUILD SUCCESSFUL`, 66 tests, 0 failed. Gate round 1: the reference data dependency name is held once as `Courts.DEPENDENCY` and asserted in `HearingSearchServiceTest`; green on `./gradlew build jacocoTestReport -Dtest.noFailFast=true` → `BUILD SUCCESSFUL`, 67 tests, 0 failed; regenerated `build/reports/jacoco/test/jacocoTestReport.xml` line 649/654 (0.99) / branch 210/227 (0.93)
- [x] T006 Make `SearchFilter` (`{main}/search/SearchFilter.java`) plain values: `Optional<String> session` (`AM`/`PM`/`AD`; empty for any) and `Optional<String> businessType` (the code). `HearingsController` (`{main}/web/HearingsController.java`) maps the generated `CourtSession` (`ANY` → empty) and passes the code through; `SearchFilterFactory.create` takes the plain values and still parses the code with `BusinessType.fromValue` (behaviour kept); `HearingSearchService` stops importing `openapi.model.CourtSession`. Done when `./gradlew build` is green and `grep -rn "openapi" {main}/search` finds nothing. Mechanical, no behaviour change: no red run. Green: `./gradlew build -Dtest.noFailFast=true` → `BUILD SUCCESSFUL`, 66 tests, 0 failed; the grep finds nothing. Gate round 1: `HearingSearchIT.search_should_send_listing_no_session_when_the_session_is_any_or_omitted` pins `session=ANY` and an omitted session to no `courtSession` on listing (a pin, passing on its first run); green on `./gradlew build jacocoTestReport -Dtest.noFailFast=true` → `BUILD SUCCESSFUL`, 67 tests, 0 failed; regenerated report line 649/654 (0.99) / branch 210/227 (0.93), `HearingsController` branches 4/4

**Checkpoint**: ports in place; the core imports no generated, HTTP or JDBC type.

## Phase 3: User Story 1 — today or any earlier date (P1) 🎯 MVP, with User Story 6 and the bulk-type check

**Goal**: a hearing date of today or earlier is searched with no look-back limit; tomorrow is refused
before any CP call; checks follow FR-006's order; `GET /config` is pinned to `maxBatchSize` only.

**Independent Test**: `GET /hearings` with a fixed clock for today, D − 1, D − 365 and D + 1;
`GET /config` with two configured values.

### Date rule and setting removal

- [x] T007 [US1] Red: rewrite `{test}/search/SearchFilterFactoryTest.java` — today, D − 1 and D − 365 accepted; D + 1 → `HearingDateOutOfRangeException` whose message does not contain the date; fixed clocks at 23:30 UTC 30 June (1 July accepted, 2 July refused) and 00:30 GMT 1 January; missing date → `InvalidFilterException`. Seam: a one-argument `SearchFilterFactory(Clock)` constructor delegating to the current rule. Expected red: the D − 1 assertion. Red (`./gradlew test --tests '*SearchFilterFactoryTest'`): 11 tests, 6 failed; `create_with_yesterday_should_accept_it` threw `HearingDateOutOfRangeException: hearingDate must not be in the past` (likewise D − 365, the winter clock and a past date in the cache-key case), and D + 1 and 2 July did not raise; page 0 with tomorrow is refused as `INVALID_FILTER` before the date
- [x] T008 [US1] Green: `{main}/search/SearchFilterFactory.java` accepts `hearingDate` ≤ `LocalDate.now(clock)` with no lower limit and drops the two-argument constructor; remove `searchWindowDays` from `{main}/config/BulkResultingProperties.java`, `search-window-days` from `src/main/resources/application.yaml`, and `BULK_SEARCH_WINDOW_DAYS` from `README.md`'s settings table, `docker-compose.yml` and `doc/runbooks/manual-ste-deploy.md` wherever present; update the bean in `{main}/config/ServiceConfiguration.java`. Note for the infrastructure repo: remove `BULK_SEARCH_WINDOW_DAYS` from the Helm values there. Done: no such variable in `doc/runbooks/manual-ste-deploy.md`; `docker-compose.yml` and `README.md` curls now say "today or an earlier date"; `HearingSearchIT`'s fixed clock moves to 2 December 2026 (the stub day is D − 1), its window tests become tomorrow refused and a year ago accepted. Green: `./gradlew build -Dtest.noFailFast=true` → `BUILD SUCCESSFUL`, 74 tests, 0 failed
- [x] T009 [P] [US6] Red-or-pin: new `{test}/integration/ConfigIT.java` — `GET /config` body is exactly `{"maxBatchSize": n}` for two configured values (100 and 50, two contexts via `@DynamicPropertySource` or `@SpringBootTest(properties=…)`); no `CJSCPPUID` → 401 `UNAUTHENTICATED`; a non-UUID `CJSCPPUID` → 200. If every assertion passes on the first run, record "already met by `d577579`" in this line; no implementation task follows. Pin: already met by `d577579`; `./gradlew test --tests '*ConfigIT*'` → 5 tests, 0 failed on the first run (contexts at 100 and 50 through `@Nested` classes with their own `@SpringBootTest`; the 401 is asserted by status only, as the contract says the authorisation filter's answer may carry no code)

### Paging, listing totals and the end-to-end date rule

- [x] T010 [US1] Red: in `{test}/integration/HearingSearchIT.java` — tomorrow → 400 `HEARING_DATE_OUT_OF_RANGE` with zero requests to the referencedata, listing, hearing and progression stubs (WireMock `verify(0, …)`); D − 1 search lists a hearing seeded as failed on D − 1, labelled; a valid page past the end and `page=2147483647` → 200, empty groups, the same `totalMatched`/`totalPages` as page 1; an OU code reference data does not know → 502 `DEPENDENCY_FAILED`; no usersgroups placement request is made. Expected red: `page=2147483647` (int overflow → 500) and the D − 1 search. Red (`./gradlew test --tests '*HearingSearchIT' --no-fail-fast`): 18 tests, 1 failed; `search_for_a_page_past_the_end_should_be_empty_with_the_totals_of_page_one` → `[page 2147483647] expected: 200 but was: 500` (`IndexOutOfBoundsException: fromIndex = -200`). The D − 1 case already passes on T008's date rule; tomorrow's refusal, the unknown OU code (502) and the absent placement read pass as pins
- [x] T011 [US1] Green: page size becomes the constant 100 (remove `pageSize` from `BulkResultingProperties`, `page-size` from `application.yaml`, `BULK_PAGE_SIZE` from `README.md` and the runbook, and `Limits.pageSize` from `HearingSearchService`); compute the offset in `HearingSearchService.search` as `long` `(page − 1) × 100` clamped to the row count before narrowing. `BULK_PAGE_SIZE` was in neither `README.md` nor the runbook; `HearingSearchService.PAGE_SIZE` is 100 and `Limits` keeps `listingMaxResults` only; `HearingSearchServiceTest` pages 101 eligible hearings (100, then 1). Green: `./gradlew build test --no-fail-fast` → `BUILD SUCCESSFUL`, 83 tests, 0 failed. Gate round 2: the 0 and 100 eligible-hearing boundaries are pinned (0 rows → 0 pages and no progression call; 100 rows → 1 page, page 2 empty with the same totals); they passed on the first run, as T011 already met them. Every row the response carries now requires a business type: red (`./gradlew test --tests '*SearchResponseAssemblerTest'`) → `Expecting code to raise a throwable.`; green: `./gradlew build -Dtest.noFailFast=true` → `BUILD SUCCESSFUL`, 121 tests, 0 failed
- [x] T012 [US1] Red: `{test}/cp/ClientsTest.java` (listing) — empty 2xx body, no `results`, non-integer `results`, and a non-integer `pageCount` → `CpDependencyException` bad response; `pageCount` 2 with `results` below the cap → `TooManyResultsException`. `HearingSearchIT`: the same answers through `GET /hearings` (502 / 422), and a total at the cap for one type → 422 with zero hearing stub requests. Expected red: the missing-`results` case (today it counts the hearings returned). The `pageCount` 2 → `TooManyResultsException` case sits in `HearingSearchServiceTest` (the cap is the service's, so the client test pins only that `pageCount` is read), with no share state, batch or progression interaction. Seam: `ListingResult` gains `Optional<Integer> pageCount` with the two-argument constructor kept. Red (`./gradlew test --tests '*ClientsTest' --tests '*HearingSearchServiceTest' --tests '*HearingSearchIT' --no-fail-fast`): 43 tests, 11 failed; the missing-`results` body `{"hearings":[]}` → `Expecting code to raise a throwable.`; `pageCount` read → `Expecting Optional to contain: 2 but was empty.`; through `GET /hearings` an empty listing body → `expected: 502 but was: 200` and `pageCount` 2 → `expected: 422 but was: 200`. The total at the cap for one type passes as a pin
- [x] T013 [US1] Green: `{main}/cp/ListingClient.java` reads `results` as a required integer and `pageCount` as an optional integer (on `ListingResult`); `HearingSearchService.loadCandidates` refuses `pageCount > 1` as `TooManyResultsException`, before any share state, batch or draft read. Green: `./gradlew build test --no-fail-fast` → `BUILD SUCCESSFUL`, 96 tests, 0 failed. Gate round 1: a negative `results` or `pageCount` is a bad response (502). Red (`./gradlew test --tests '*ClientsTest' --no-fail-fast`): 20 tests, 2 failed; `results` −1 and `pageCount` −1 → `Expecting code to raise a throwable.`; a JSON null `pageCount` (read as none) and counts too big for a long or an int (bad response) pass as pins. Green: `./gradlew build -Dtest.noFailFast=true` → `BUILD SUCCESSFUL`, 116 tests, 0 failed

### Order of checks (FR-006)

- [x] T014 [US1] Red: `{test}/web/CallerIdentityInterceptorTest.java` (unit: non-UUID → `InvalidCallerException`, UUID passes) and `HearingSearchIT` — a non-UUID `CJSCPPUID` with `page=0` → 401; no `CJSCPPUID` with a malformed date → 401; `page=0` and an empty `businessType` → 400 `INVALID_FILTER`. Seam: an empty `{main}/web/CallerIdentityInterceptor.java` implementing `HandlerInterceptor`. Expected red: non-UUID with `page=0` answers 400. Red (`./gradlew test --tests '*CallerIdentityInterceptorTest' --tests '*HearingSearchIT' --no-fail-fast`): 27 tests, 3 failed; `search_with_a_user_id_that_is_not_a_uuid_and_an_invalid_page_should_be_401` → `expected: 401 but was: 400`; the interceptor's non-UUID and missing/blank cases → `Expecting code to raise a throwable.` The missing header with a malformed date (401 from the authorisation filter) and `page=0` / empty `businessType` → `INVALID_FILTER` pass as pins
- [x] T015 [US1] Green: `CallerIdentityInterceptor.preHandle` refuses a missing or non-UUID `CJSCPPUID` with `InvalidCallerException` (mapped to 401 `UNAUTHENTICATED` by `{main}/web/ProblemDetailsHandler.java`); register it for `/hearings` only in a `WebMvcConfigurer` bean in `{main}/config/ServiceConfiguration.java` (003 adds `/batches`). Green: `./gradlew build test --no-fail-fast` → `BUILD SUCCESSFUL`, 102 tests, 0 failed
- [x] T016 [US5] Red: `{test}/search/HearingSearchServiceTest.java` — with bulk types {`ENF`, `ENF_AUTO`}: `businessType` `REM` → `BusinessTypeNotAllowedException` and no court or listing call; none given → listing called for `ENF` then `ENF_AUTO`; each row carries the code of the type that returned it; a hearing returned under both carries `ENF`; the candidate cache key includes the set of types searched. `HearingSearchIT`: `REM` → 400 `BUSINESS_TYPE_NOT_ALLOWED` with no listing request; tomorrow + `REM` + a foreign courtroom → `HEARING_DATE_OUT_OF_RANGE`; `REM` + a foreign courtroom → `BUSINESS_TYPE_NOT_ALLOWED`; every `EligibleHearing.businessType` is set. Seams: port `{main}/search/port/BulkBusinessTypes` (`Set<String> current(CallerContext)`), `{main}/search/BusinessTypeNotAllowedException.java`, `{main}/cp/FixedBulkBusinessTypes.java` returning {`ENF`, `ENF_AUTO`}. Expected red: `REM` answers `INVALID_FILTER`. Further seams: `HearingSearchService.Clients` gains the `BulkBusinessTypes` port (bound to `FixedBulkBusinessTypes`), `CandidateHearing` gains `businessType` with the six-argument constructor kept and `withBusinessType` returning the hearing unchanged; `BusinessTypeNotAllowedException` extends `InvalidFilterException`. `SearchFilterFactoryTest` now expects `REM` passed on and an empty code refused as `INVALID_FILTER`. Red (`./gradlew test --tests '*HearingSearchServiceTest*' --tests '*SearchFilterFactoryTest*' --tests '*HearingSearchIT' --no-fail-fast`): 51 tests, 7 failed; `REM` through `GET /hearings` → `expected: "BUSINESS_TYPE_NOT_ALLOWED" but was: "INVALID_FILTER"`; `REM` in the service → `CpDependencyException` instead of `BusinessTypeNotAllowedException`; rows carry `null` instead of `ENF` / `ENF_AUTO`; the cache-key case → `Wanted 3 times … But was 2 times`; every `EligibleHearing.businessType` unset. The ascending-order and tomorrow + `REM` + foreign courtroom cases pass as pins
- [x] T017 [US5] Green: `HearingSearchService.search` reads `BulkBusinessTypes.current` after the filter (date) and before the court lookup, compares a given code exactly, and searches the set in ascending code order; `CandidateHearing` gains `businessType`; the merge keeps the first; `CandidateKey` becomes (user, filter without page, types searched); `SearchFilterFactory` stops calling `BusinessType.fromValue`; `ProblemDetailsHandler` maps `BusinessTypeNotAllowedException` → 400 `BUSINESS_TYPE_NOT_ALLOWED`; `{main}/web/SearchResponseAssembler.java` sets `EligibleHearing.businessType`; bind `FixedBulkBusinessTypes` in `ServiceConfiguration`. An empty bulk type set (FR-010's 502) is left to User Story 5, whose adapter can produce one. Green: `./gradlew build test --no-fail-fast` → `BUILD SUCCESSFUL`, 111 tests, 0 failed

**Checkpoint**: US1 and US6 are complete and independently testable; the MVP can merge.

## Phase 4: User Story 4 — hearings in flight hidden from everyone, and the label (P1)

**Goal**: in-flight hearings hidden for every user, hearings shared by bulk hidden for the batch's
date, and `failedToShare` from the latest attempt with the contract's five failure statuses.

**Independent Test**: seed rows in each status for two users' batches and search as each user.

- [x] T018 [P] [US4] Red: new `{test}/batch/LabelStatusesTest.java` — DRAFT_IN_PROGRESS, CONFLICT, VALIDATION_FAILED, TECHNICAL_FAILURE and NOT_SHARED label; SUCCESS, SHARED_ELSEWHERE, NOT_ELIGIBLE and SLOTS_UNAVAILABLE do not; NOT_TAKEN is ignored; in flight is PENDING, IN_PROGRESS, UNCONFIRMED; shared by bulk is SUCCESS, SHARED_ELSEWHERE. Seam: `{main}/batch/LabelStatuses.java` holding `BatchStateRepository`'s current lists. Expected red: VALIDATION_FAILED / SLOTS_UNAVAILABLE. The seam also holds an empty shared-by-bulk list and `IGNORED_FOR_LABEL` (NOT_TAKEN); `BatchStateRepository` reads its lists from it. Red (`./gradlew test --tests '*LabelStatusesTest' --no-fail-fast`): 6 tests, 3 failed; the five failure statuses → `Expecting actual: ["DRAFT_IN_PROGRESS", "CONFLICT", "SLOTS_UNAVAILABLE", …] to contain exactly in any order` (VALIDATION_FAILED missing, SLOTS_UNAVAILABLE not expected); SLOTS_UNAVAILABLE → `not to contain … but found`; shared by bulk → `Expecting actual: [] to contain exactly in any order: ["SUCCESS", "SHARED_ELSEWHERE"]`. T020's `LabelStatuses` part lands with it, so the commit is green: the five failure statuses and SUCCESS / SHARED_ELSEWHERE. Green (`./gradlew test --tests '*LabelStatusesTest' --tests '*HearingSearchIT' --no-fail-fast`): `BUILD SUCCESSFUL`, 33 tests, 0 failed
- [x] T019 [US4] Red: new `{test}/integration/SearchLabelIT.java` (Testcontainers + WireMock, V1 statuses only) — user A's 3 hearings PENDING / IN_PROGRESS / UNCONFIRMED hidden from A and B, A's `inFlightCount` 3 and B's 0; the caller's `inFlightCount` summed across three of the caller's batches; after the batch, SUCCESS and SHARED_ELSEWHERE hidden for the batch's `hearing_day` while the hearing stub still reports the day unshared; a late SUCCESS on an older batch's row under a newer failed or NOT_TAKEN row → hidden; a NOT_TAKEN-only later batch keeps the label; a NOT_ELIGIBLE later batch removes it; an older batch's row updated last does not decide; equal `created_at` → the higher `bulk_id` decides (ids chosen so signed and unsigned order differ); NOT_TAKEN in one batch while in flight in another → hidden; a labelled hearing the stub now reports shared or with an application → dropped; row counts and contents of `bulk_resulting` and `bulk_resulting_hearing` unchanged after the searches. Seam: `BatchState.sharedByBulk(Collection<UUID>, LocalDate)` returning an empty set. Expected red: the SUCCESS-hidden and latest-batch cases. Further seams: record `{main}/search/HiddenCounts.java` (`NONE`) and `SearchPage.hiddenCounts`, set to `NONE` by the service; `HearingSearchServiceTest` gains the hiding order (a hearing in flight and shared by bulk counts once, as in flight; shared by bulk is asked only about hearings not in flight, for the searched date; the label only about those listed) and a log capture of the one counts line, with no hearing date, user id or name in any line. Bulk ids `7fffffff-ffff-4fff-bfff-ffffffffffff` and `80000000-0000-4000-8000-000000000000` order one way in PostgreSQL and the other in `UUID.compareTo`; the store is compared as `row_to_json` text before and after. Red (`./gradlew test --tests '*HearingSearchServiceTest' --tests '*SearchLabelIT' --tests '*SearchResponseAssemblerTest' --no-fail-fast`): 30 tests, 6 failed; SUCCESS / SHARED_ELSEWHERE for the day and a late SUCCESS under a newer failed or NOT_TAKEN row → `Expecting [33333333-…-000000000002, 33333333-…-000000000009, …] not to contain …`; the older batch's row updated last → `Expecting actual: Optional[true] to contain: false`; equal `created_at` → `Expecting actual: Optional[false] to contain: true`; the service's hiding order → rows `[(…, false), (…, true), …]` not as expected; the log line → `Expecting actual: [] to contain exactly`. The in-flight cases, the NOT_TAKEN-only and NOT_ELIGIBLE later batches, a SUCCESS for another hearing date, a labelled hearing hearing reports shared or with an application, and the unchanged store pass as pins
- [x] T020 [US4] Green: `{main}/batch/LabelStatuses.java` takes the five failure statuses; `{main}/batch/BatchStateRepository.java` uses the latest-attempt query and the shared-by-bulk query from `data-model.md`; `HearingSearchService` hides in this order after 001's rules — in flight, then shared by bulk — counting each hearing under the first reason; new record `{main}/search/HiddenCounts.java` (in flight, shared by bulk, draft) carried on `SearchPage` (not in the response); one log line with those counts only (no date, user id or personal data). The `LabelStatuses` part landed with T018. The latest-attempt query orders by `created_at DESC, bulk_id DESC` in SQL and excludes `IGNORED_FOR_LABEL`; the shared-by-bulk query matches `bulk_resulting.hearing_day` to the searched date; the line reads `Hidden: n in flight, n shared by bulk, n with a draft` (draft 0 until Phase 6). Green: `./gradlew build -Dtest.noFailFast=true` → `BUILD SUCCESSFUL`, 141 tests, 0 failed; regenerated `jacocoTestReport.xml` line 710/715 (0.99) / branch 238/255 (0.93)

**Checkpoint**: US4 and the label rule complete; `SearchLabelIT` green.

## Phase 5: User Story 3 — failed hearings first (P1)

**Goal**: labelled rows first by surname, then courtroom groups ordered by surname; groups by
consecutive courtroom; paging after ordering.

**Independent Test**: seed outcomes for stubbed candidates; check order, groups and labels across pages.

- [ ] T021 [P] [US3] Red: rewrite `{test}/search/HearingRowOrderTest.java` — labelled part by sort name (last name, or organisation name), first name, courtroom name, courtroom id, hearing id; the rest by courtroom name, courtroom id, sort name, first name, hearing id; case ignored, missing values last; a blank courtroom name sorts as absent; two courtrooms with one name stay apart; ids compare by lower-case canonical text (unsigned). Add to `{test}/cp/ClientsTest.java`: a blank or missing `courtroomName` → no name. Expected red: labelled-first ordering
- [ ] T022 [P] [US3] Red: new `{test}/web/SearchResponseAssemblerTest.java` — a new group starts where the labelled rows end and whenever the courtroom id changes; a courtroom in both parts gives two groups; every group carries `hearingDate` and `courtRoomId`, and `courtRoomName` only when known. Expected red: a courtroom in both parts merges into one group when adjacent
- [ ] T023 [US3] Red: `{test}/integration/SearchLabelIT.java` — 150 eligible with 3 failed in different courtrooms → those 3 first on page 1 by surname, then courtroom groups by surname; a courtroom with labelled and unlabelled rows appears in both parts and no group mixes them; 120 labelled → page 1 holds 100 labelled, page 2 the other 20 then the courtroom groups. Listing and hearing stubs generated in the test (synthetic data)
- [ ] T024 [US3] Green: `{main}/search/HearingRowOrder.java` (two parts, the keys above, unsigned id order); `{main}/cp/ReferenceDataClient.java` treats a blank name as absent; `{main}/web/SearchResponseAssembler.java` groups by courtroom and the label boundary only

**Checkpoint**: US3 complete; T021–T023 green.

## Phase 6: User Story 2 — hearings with someone else's draft hidden (P1), on `NoBulkDraftVersions`

**Goal**: every remaining hearing's draft is read fresh; any draft hides the hearing (no ownership
record is bound yet); a failed draft read fails the search; one consistent snapshot decides.

**Independent Test**: stub hearing's draft answer per candidate, seed the batch store, check what is
returned and counted.

- [ ] T025 [P] [US2] Red: new `{test}/cp/HearingDraftClientTest.java` (WireMock) — top-level integer `version` → a draft with that version; string `body` + object `__metadata__` and no `version` → a draft that is not bulk's; `targets` array (also empty) → no draft; empty body, `{}`, non-integer `version`, any other shape → `CpDependencyException` bad response; 401/403 → access denied; connect failure, 408, 429, 503, 504 after retries → unavailable; 500, 502 → failed; path `/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}/{yyyy-MM-dd}/draft-result`, Accept `application/vnd.hearing.get-draft-result-v2+json`, `CJSCPPUID` and `CPPCLIENTCORRELATIONID` passed through. Seams: sealed `{main}/search/HearingDraft.java` (`None`, `Versioned(int version)`, `NotBulks`), port `{main}/search/port/HearingDrafts` (`HearingDraft draft(UUID, LocalDate, CallerContext)`), `{main}/cp/HearingDraftClient.java` returning `None`. Expected red: the `version` case
- [ ] T026 [P] [US2] Red: `{test}/search/BoundedParallelTest.java` — once one call fails, calls not yet started are skipped, those under way are awaited, and the failure of the earliest failing item in item order is rethrown (not the first to finish). Expected red: the earliest-failure case
- [ ] T027 [US2] Green: `{main}/cp/HearingDraftClient.java` classifies the answer per `contracts/consumed-apis.md` through `CpHttpClient`; `{main}/search/BoundedParallel.java` stops on the first failure as tested
- [ ] T028 [US2] Red: new `{test}/integration/SearchDraftIT.java` — a `version` hides H for two users, the drafting one included; `targets` lists it; the stub switched to `targets` lists H again; a draft saved within the candidate cache window hides H on the next search; 150 eligible with 20 drafts → `totalMatched` 130, page 2 has 30 rows; the draft read for a candidate off the page answering 401, 403, 408, 429, 500, 502, 503, 504, a connection reset, an empty body or `{}` → 403 / 503 / 502 by the mapping; someone else's draft on a failed hearing → hidden, then listed labelled once deleted; batch store unchanged. `HearingSearchIT` with log capture: one line with in flight / shared by bulk / draft counts and 001's buckets; a hearing both in flight and drafted counts once, as in flight; no line carries the hearing date, the user id, draft content or any personal data field. `HearingSearchServiceTest`: a batch made in flight between the first read and the snapshot → hidden and in `inFlightCount`. New `{test}/batch/BatchStateRepositoryIT.java`: `snapshot` reads in one read-only `REPEATABLE READ` transaction. Seams: port `{main}/search/port/BulkDraftVersions` (`Map<UUID, Integer> versionsWritten(Collection<UUID>, LocalDate)`), `{main}/batch/NoBulkDraftVersions.java` (empty map), record `{main}/search/port/BatchSnapshot.java` (in-flight ids, shared-by-bulk ids, labelled ids, ownership versions, `inFlightCount`), `BatchState.snapshot(Collection<UUID>, LocalDate, UUID caller)`. Expected red: the drafted hearing is listed
- [ ] T029 [US2] Green: `HearingSearchService` reads one draft per hearing left after in flight and shared by bulk, at most `cp.parallelism` at once through `BoundedParallel`, never cached, before ordering and paging; then takes the `BatchSnapshot` (in flight, shared by bulk, label, ownership versions, `inFlightCount`) in one read-only `REPEATABLE READ` transaction in `{main}/batch/BatchStateRepository.java` (a `TransactionTemplate`, no lock, no network call); a hearing hidden by the first read stays hidden; a draft whose version matches the ownership record is listed with its label, any other draft hides; `HiddenCounts.draft` and the log line; bind `HearingDraftClient` and `NoBulkDraftVersions` in `ServiceConfiguration`
- [ ] T030 [P] [US2] Stubs: add draft answers to `docker/wiremock/mappings/` (one hearing answering a `version`, the others `{"targets": []}`) and move the committed stubs to the contract's example OU code `B99ZZ99`, synthetic values only; check `quickstart.md`'s first two curls against `docker compose up -d`

**Checkpoint**: US2 complete for production (every draft hides its hearing); scenario 2 waits for Phase 8.

## Phase 7: User Story 5 — only bulk business types (P2)

**Goal**: the bulk business types come from reference data, cached 5 minutes; the fixed set is deleted.

**Independent Test**: stub reference data's rota business types and listing; search with none, a bulk and a non-bulk code.

**⚠️ Gate**: reference data's filter and flag are released in a test environment (and, before merge,
in every environment this service is deployed to).

- [ ] T031 [US5] Agree with reference data's owners the filter parameter and per-entry flag names, the combination with the magistrates' jurisdiction default and validity dates, the response shape, and the answer when no entry is flagged; record them in `specs/002-search-alignment/contracts/consumed-apis.md`, resolving its NEEDS CLARIFICATION (default `bulkResulting` for both)
- [ ] T032 [P] [US5] Red: new `{test}/cp/ReferenceDataBulkBusinessTypesTest.java` (WireMock) — the filter parameter sent; only flagged entries kept; an answer with no flagged entry (unflagged, empty list, 404) → 502; 401/403 → access denied; connect failure, 408, 429, 503, 504 → unavailable; 500 → failed; the set cached for 5 minutes in one shared entry (Caffeine `Ticker` controlled); a failure not cached; Accept `application/vnd.referencedata.query.rota-business-types+json`; `CJSCPPUID` passed. Seam: `{main}/cp/ReferenceDataBulkBusinessTypes.java` returning an empty set. Expected red: the flag filter
- [ ] T033 [US5] Red: `{test}/integration/HearingSearchIT.java` against a rota business types stub — none given → both searched and merged once; `ENF` only; `REM` → 400 with no listing request; a type newly marked or unmarked applies after the 5-minute hold even with candidates cached; reference data 401, 403, 408, 429, 500, 503, 504, connection reset, no bulk type → 403 / 503 / 502 with no listing request
- [ ] T034 [US5] Green: `{main}/cp/ReferenceDataBulkBusinessTypes.java` reads `rota-business-types` with the agreed filter as the user and keeps flagged entries; shared Caffeine cache (5 minutes, one entry) in `ServiceConfiguration`; bind it and delete `{main}/cp/FixedBulkBusinessTypes.java` and `{main}/search/BusinessType.java` (and `{test}/search/BusinessTypeTest.java`); add `docker/wiremock/mappings/referencedata-rota-business-types.json` with the flag

**Checkpoint**: all six stories complete on production bindings except the ownership reader.

## Phase 8 (7a): after 004's Flyway V3 is on `main`

**Goal**: the ownership reader is built and tested, but not bound in production.

- [ ] T035 [US2] Red: with `JdbcBulkDraftVersions` bound in the test context only — `{test}/integration/SearchDraftIT.java`: bulk's recorded version → listed labelled; a moved-on version → hidden; bulk's version with NOT_ELIGIBLE latest, or with no batch rows → listed unlabelled; `{test}/integration/SearchLabelIT.java`: VALIDATION_FAILED latest → labelled. Seed helpers write `bulk_resulting.hearing_date` = `hearing_day` and `template_validation_mode` `'enforce'` (003's V2). Seam: `{main}/batch/JdbcBulkDraftVersions.java` returning an empty map. Expected red: bulk's version hidden
- [ ] T036 [US2] Green: `{main}/batch/JdbcBulkDraftVersions.java` runs the `bulk_draft_owner` query from `data-model.md` inside the snapshot transaction; production binding stays `NoBulkDraftVersions`

## Phase 9 (7b): after the ownership-evidence decision

- [ ] T037 Record the decision on the evidence ownership writers need (plan.md, Ownership record and its writers) and confirm the acceptance condition in plan.md, Activation of the ownership reader (V3 and 005's draft-saved writer on `main`; 004 and 006 built on the default; their writer tests pass)
- [ ] T038 [US2] Red: `{test}/integration/ServiceStartupIT.java` asserts the production context binds `BulkDraftVersions` to `JdbcBulkDraftVersions`; green: bind it in `ServiceConfiguration` and delete `{main}/batch/NoBulkDraftVersions.java`

## Phase 10: Polish and cross-cutting

- [ ] T039 [P] Update on landing (Phase 3 done: the date rule, `GET /config` returning `maxBatchSize` only and the fixed page size in `CLAUDE.md`, `.claude/rules/design_rules.md`, `.claude/context/azure-sdk-guide.md` and the four agent files; the rest waits for its phase): `CLAUDE.md` (002 built; the search's date rule, bulk types, drafts, order), `README.md` (date window, business types, settings), `.claude/rules/design_rules.md` "Hearing Search Rules", and the quick-reference lines in `.claude/agents/{code-reviewer,qa,software-engineer,spec-validator}.md` that still state `main`'s date window, fixed business types or `search-window-days`
- [ ] T040 [P] Run `specs/002-search-alignment/quickstart.md` end to end against `docker compose up -d`, including the refusals and the label seeding; fix the quickstart where it differs
- [ ] T041 Run `./gradlew jacocoTestReport check` and `./gradlew validateApiSpecVersions`; coverage at or above 0.88 line / 0.85 branch
- [ ] T042 Non-functional run of SC-003 outside the build (plan.md, Test approach): three users at once, 300 candidates across 10 courtrooms, draft read p50 100 ms / p95 400 ms, 10 in flight per search; 95% within 15 s; record the result in the PR

## Dependencies and execution order

- **Phase 1**: T001 gates the US1 tasks T007, T008 and T010–T015 only. T002, T003 any time before implementation.
- **Phase 2** (T005 → T006) blocks every later phase.
- **Phase 3**: T007 → T008; T010 → T011; T012 → T013; T014 → T015; T016 → T017 (after T015, for FR-006's order). T009 is independent.
- **Phase 4** after Phase 3 (shares `HearingSearchService` and `HearingSearchIT`). T018 ∥ T019, then T020.
- **Phase 5** after Phase 4 (the label must exist to order by it). T021 ∥ T022 ∥ T023, then T024.
- **Phase 6** after Phase 5. T025 ∥ T026 → T027; T028 → T029; T030 after T029.
- **Phase 7** after Phase 6 and its gate (T031). T032 ∥ T033 → T034.
- **Phase 8** after 004's V3 is on `main`; **Phase 9** after Phase 8 and the decision.
- **Phase 10** last; T039 may run per phase as wording settles.

Story order: US1 + US6 → US4 → US3 → US2 → US5 (spec: US5 lands last), then 7a/7b.
Never two committing agents at once in this repo: [P] means the tasks can be authored independently,
not committed concurrently.

## Parallel examples

- Phase 3: T009 (`ConfigIT`) alongside T007 (`SearchFilterFactoryTest`).
- Phase 4: T018 (`LabelStatusesTest`) alongside T019 (`SearchLabelIT`).
- Phase 5: T021, T022 and T023 (three test files).
- Phase 6: T025 (`HearingDraftClientTest`) alongside T026 (`BoundedParallelTest`).
- Phase 7: T032 alongside T033.

## Implementation strategy

1. **MVP**: Phases 1–3 — past dates searchable, FR-006 order, `GET /config` pinned. Mergeable alone.
2. Phase 4 then Phase 5: the label and failed-first order make failures visible.
3. Phase 6: draft hiding, fail-closed until the ownership reader is bound.
4. Phase 7 once reference data's change is released everywhere this service runs.
5. Phases 8 and 9 stay open across 003 and 004; tick them as their prerequisites land.

Run each contiguous phase with the `phase-gate` skill (test-first, then code-reviewer, qa and
spec-validator until every verdict passes).

<!-- token-budget: compacted (level=medium) on 2026-12-07T16:16:53Z; original at tasks.full.md -->
