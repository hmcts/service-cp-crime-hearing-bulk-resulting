# Implementation Plan: Hearing search alignment for bulk resulting

**Branch**: `002-search-alignment` | **Date**: 2026-12-03 | **Spec**: [spec.md](spec.md)

**API contract**: `api-cp-crime-hearing-bulk-resulting` **0.3.0** since 2026-12-08: 0.2.0 plus the
no-date-range wording of #19 and the `TECHNICAL_FAILURE` rename. This plan was written against
**0.2.0**, one release for search, settings and batches; the service moved from 0.1.0 to it, using a
draft `0.2.0-<sha>` build until 0.2.0 was released, which release builds reject.
**Depends on**: 001-hearing-search (on `main`), and 004-hearing-pipeline's Flyway V3 being applied for
the schema it reads (no migration of its own). Phases 1 to 6 need nothing else and merge on their
own. Phase 7a (the draft-ownership adapter and the tests that seed VALIDATION_FAILED or ownership
rows) needs 004-hearing-pipeline's Flyway V3 on `main` (see Delivery and migration).
**Consumed by**: 003 (`search.port.BulkBusinessTypes`, the listing total rule and
`CallerIdentityInterceptor`), 004 and 006 (the same draft-answer rule, applied in their own reads),
005 and 006 (the label, the shared-by-bulk rule), 007 (`HiddenCounts`).

## Summary

Changes 001's `GET /hearings` and `GET /config` to contract 0.2.0: one hearing date with no range
restriction, past or future (business-confirmed, 2026-12-07), no date setting, bulk business types read from reference data, hearings with a draft
bulk did not write hidden from everyone, the label computed from the latest attempt with the
contract's five failure statuses, labelled hearings first in surname order, and groups by
courtroom. Every Common Platform (CP) call stays a read made as the user; the search writes
nothing. **Migration: none** of its own; the schema it reads comes from 004's V3, as spec FR-023 states (Delivery and migration).

## Technical Context

**Language/Version**: Java 25
**Primary Dependencies**: Spring Boot 4.1 (web, validation, JDBC, actuator), RestClient on the JDK HTTP client, Caffeine, cp-auth-rules-filter 1.0.7
**Storage**: PostgreSQL 15; reads V1's `bulk_resulting` and `bulk_resulting_hearing`, and `bulk_draft_owner` once 004's V3 exists ([data-model.md](data-model.md)); writes nothing
**Testing**: JUnit 5, AssertJ, Mockito; client tests against WireMock; integration tests (`*IT`) through the public endpoints on Testcontainers PostgreSQL with WireMock stubs
**Target Platform**: AKS via the shared `springboot-app` chart; in each environment only once usersgroups carries the "Bulk resulting for Enforcement" permission (FR-005a; CRA-394), since without it every search and config request is refused 403
**Project Type**: web service
**Performance Goals**: SC-003, 95% of searches within 15 s with three users at once and 100 to 300 draft reads each: draft reads at most 10 in flight per search (001's `parallelism`), never cached; bulk business types cached up to 5 minutes, shared
**Constraints**: every CP call as the user; no personal data, user id or draft content in logs; the search's own lines carry counts only; no write to the batch store or the ownership record
**Scale/Scope**: up to listing's cap (4,000) candidates per business type; 100 rows a page

## Decisions

**Authorisation** (FR-005a). The "Bulk resulting for Enforcement" permission check happens in the
authorisation filter (`cp-auth-rules-filter`, Drools rules in `acl/bulkresulting-rules.drl`),
upstream of the controller and of `CallerIdentityInterceptor`; a caller without it is refused 403
(the rule's own answer, which may carry no code) before FR-006's order even starts. The interim
rule that admitted any identified caller is removed. The rule "Allow - bulk resulting for
enforcement" admits `bulkresulting.search-hearings` and `bulkresulting.get-config` when
`userAndGroupProvider.hasPermission($a, PermissionRuleConstants.bulkResultingForEnforcementAccessPermission())`
holds, in the style of cpp-context-progression's permission rules: `PermissionRuleConstants`
(package `filters`) builds the permission JSON, object "Bulk resulting for Enforcement" and action
"Home page link", which the filter compares, ignoring case, with the permissions usersgroups
returns for the caller. `bulkresulting.root` keeps a rule admitting any identified caller. Tests:
`BulkResultingRulesTest` runs the real `.drl` through the filter's `DroolsAuthzEngine` with the
caller's permissions mocked; `HearingSearchIT` shows a caller with the permission passing and one
without it (none, another object's, this object with another action) refused 403 on both endpoints
with no CP call. The WireMock usersgroups stub grants the permission. Deployment gate (spec.md): the
permission must exist in usersgroups in an environment before this feature is deployed there.

**Order of checks** (FR-006). The first failure decides:
1. Identity: a `CJSCPPUID` that is missing (001's handling) or not a UUID → 401 `UNAUTHENTICATED`.
   `CallerIdentityInterceptor`, a `HandlerInterceptor`, is the one place this rule is applied. It
   runs after the authorisation filter and before argument binding and method validation, so a
   non-UUID caller with a faulty parameter gets 401; its exception goes through
   `ProblemDetailsHandler`. 002 registers it for `/hearings`; 003 adds `/batches` to its path list
   and changes nothing else in it. `GET /config` is not covered: the contract gives 401 there only
   for a missing header, and the endpoint does not read the user id, so a non-UUID caller gets
   `maxBatchSize` as usual.
2. Parameters → 400 `INVALID_FILTER`: Spring's binding and the generated interface's bean
   validation (`ouCode` 1 to 20 characters, `page` ≥ 1, `businessType` at least 1 character, so an
   empty `businessType=` is refused here), then `SearchFilterFactory` (blank `ouCode`, `page` ≥ 1)
   before any date check.
3. Hearing date → 400 `INVALID_FILTER` when missing or not a real date (below); no range check remains.
4. Business type → 400 `BUSINESS_TYPE_NOT_ALLOWED`, or reference data's 503 / 403 / 502 (below).
5. Court and courtroom: reference data's courtrooms for the OU code. An OU code reference data does
   not know (its list holds no such court) → 400 `INVALID_FILTER` (changed from 502 on 31 Dec 2026:
   it is bad input, and the submit already answers 400 `COURT_NOT_FOUND`); an answer with no list, or
   a court with no valid id, → 502 `DEPENDENCY_FAILED`. Then a courtroom not at the court → 400
   `INVALID_FILTER`.

**Hearing date** (FR-002, FR-003). No range check at all: `hearingDate` is accepted whatever its
value relative to today, past or future (business-confirmed, 2026-12-07) — only "is it a real,
well-formed date" is checked, giving 400 `INVALID_FILTER` otherwise; `400 HEARING_DATE_OUT_OF_RANGE`
is retired and no code path produces it. `SearchFilterFactory` drops its `Clock`-based range check
entirely (the `Clock` dependency may still be needed elsewhere; confirm before removing it outright).
003's submit date check is a separate concern, not yet updated to match. `search-window-days` and
`page-size` are removed from `BulkResultingProperties`, `application.yaml` and the deployment
values; the page size becomes the constant 100 the contract fixes.

*Contract follow-up (#19):* the released contract 0.2.0 still describes `GET /hearings` as refusing
a `hearingDate` after today with 400 `HEARING_DATE_OUT_OF_RANGE` (the `hearingDate` parameter and
the 400 description). The contract is changed in `hmcts/api-cp-crime-hearing-bulk-resulting` first:
the `hearingDate` parameter becomes "any date, past or future", and `HEARING_DATE_OUT_OF_RANGE`
leaves the `GET /hearings` 400 description (`POST /batches` is unchanged; 003's submit date check is
a separate decision). That change is released (for example 0.2.1) and `api-bulkresulting` is bumped
here. This is a merge gate, like T001: the feature does not merge to `main` until the bump has
landed. No code change waits on it, since the generated interfaces do not change.

*Status:* cleared on 2026-12-08. The no-date-range change (this repo's #19) was made in the api repo
by its PR #13, and contract **0.3.0** released it
(0.3.0 also carries api PR #12's `TECHNICAL` → `TECHNICAL_FAILURE` rename of `BatchHearingStatus`; this
service never uses the generated enum, and its batch store and `LabelStatuses` already use
`TECHNICAL_FAILURE`); `api-bulkresulting` is bumped to 0.3.0 with no code change.

**Past hearing dates** (resolved by T001). Listing's range search and hearing's `get.hearings` (with
`roomId`) return ended, unshared hearings for a past date as they do for today, so User Story 1's
default stands: past dates behave as today. Confirmed on STE-42 on 18 Dec 2026, read-only as a Legal
Adviser test user, with the parameters this service sends, against synthetic hearings at `B01LY00` on
11 Dec 2026 (7 days earlier): listing's range search for `ENF` returned 17 hearings, every test
hearing among them; `get.hearings` for the courtroom returned them with 14 unshared. Listing's
`RangeSearchQuery` and `RangeSearchQueryRequestFactory` have no rule that compares a date with
today. Only 7 days back could be tested (the environment had been rebuilt on 7 Dec 2026); with no
look-back rule in the code, older dates are expected to behave the same. Future dates need no
confirmation (#19, T043 and T044 removed the range check). The WireMock tests pin this service's
behaviour only.

**Settings** (FR-004, User Story 6). `ConfigController` implements 0.2.0's `ConfigApi` and returns
`maxBatchSize` from `bulkresulting.search.max-batch-size` (003 enforces the same value).

**Bulk business types** (FR-007 to FR-010). Core port `search.port.BulkBusinessTypes`, reused by
003's submit.
- User Stories 1 to 4 and 6 are built against `FixedBulkBusinessTypes` (`ENF`, `ENF_AUTO`), which is
  `main`'s behaviour today. User Story 5, built last once reference data's change is in a test
  environment, adds `ReferenceDataBulkBusinessTypes` and deletes the fixed adapter; there is no
  switch setting. From then on every environment needs reference data's change before this
  service is deployed to it, or every search and every submit there answers 502 (today reference
  data's rota business types declare only `typeCode` and `jurisdiction`, so no entry carries the
  flag). User Story 5 is therefore merged only once reference data's owners have released the
  filter and flag to every environment this service is deployed to; the filter, the flag, the
  no-flag answer and that rollout are reference data's change, raised with its owners as a
  dependency, not work in this repository.
- The filter parameter and the per-entry flag are both `bulkResulting`, as reference data built them
  on `team/CRA-395` (T031); no `jurisdiction` is sent (reference data then answers for the
  magistrates' jurisdiction) and validity is applied by reference data as it is today. The response
  shape and the answer when no entry is flagged are recorded in
  [contracts/consumed-apis.md](contracts/consumed-apis.md).
- The adapter reads `rota-business-types` with the bulk filter, as the user, and keeps only entries
  whose own bulk flag is `true`. An environment that ignores the unknown filter returns every type
  unflagged, so the set is empty and the search answers 502 rather than widening to every session
  type. Validity dates are applied by reference data at the time of the read; the adapter does not
  apply them again.
- The set is cached in one shared Caffeine entry for 5 minutes (it is not user specific, and the
  endpoint admits any user id). Failures are never cached.
- No answer → 503 `DEPENDENCY_UNAVAILABLE`; refused → 403 `DEPENDENCY_ACCESS_DENIED`; error,
  unreadable body or an empty set → 502 `DEPENDENCY_FAILED` (status mapping below). Listing is not
  called in any of them.
- A given `businessType` is compared exactly (case-sensitive) with the set, on every request and
  before the candidate cache is consulted. With none given, every type in the set is searched.
- The candidate cache key becomes (user, filter without page, the set of types searched), so a type
  newly marked or unmarked applies to the next search after the set is read again (FR-009).
- The types are searched in ascending code order and each candidate keeps the code of the type
  whose listing answer returned it; the merge by hearing id keeps the first, so a hearing returned
  under several types carries the lowest code. The row maps it to 0.2.0's required
  `EligibleHearing.businessType` (FR-009a).

**Dependency status mapping** (FR-001, FR-010, FR-017). The new reads use 001's `CpHttpClient`
unchanged, and its mapping is the one tested: 401 or 403 → 403 `DEPENDENCY_ACCESS_DENIED`; a
connect or read failure, or 408, 429, 503 or 504 still received after the retries → 503
`DEPENDENCY_UNAVAILABLE` (the dependency did not answer in time or was not available); 500 or 502
after the retries, any other status, or an unreadable body → 502 `DEPENDENCY_FAILED`. This is how
the service reads Principle IV's "a connect failure or a timeout → 503"; the shared mapping is not
changed here. The review guidance that still maps every dependency error to 502 or 503 are aligned to
this table before implementation (Documents).

**Listing** (FR-011). One range search per type searched, results merged by hearing id. For any
type, 422 `TOO_MANY_RESULTS` when the total (`results`) is at or above `listing-max-results`, or
when listing's `pageCount` is above 1 (listing's own page cap is configured separately and may be
lower than ours, so it returned only part of the list); decided before any share state, batch store
or draft read. Deployment rule: `BULK_LISTING_MAX_RESULTS` is set no higher than listing's
`listing.query.rangeSearch.maxPageSize` (4,000 by default); the `pageCount` check catches a breach
rather than relying on it. Changed from `main`: an empty 2xx body, or a body with no integer
`results`, is 502 `DEPENDENCY_FAILED` instead of being treated as the number of hearings returned;
a `pageCount` that is present and not an integer is 502. 003 relies on the same rule.

**Hiding** (FR-012, FR-014 to FR-017), in this order; each hidden hearing is counted under the
first reason that hides it:
1. 001's rules: multi-day, no courtroom, missing from hearing's answer for its courtroom, shared for
   the day or with an application (001's buckets and lines, unchanged).
2. In flight in any batch: a row PENDING, IN_PROGRESS or UNCONFIRMED (unchanged from 001).
3. Shared by bulk: a row SUCCESS or SHARED_ELSEWHERE for the hearing in a batch for the searched
   hearing date, in any batch, whatever newer rows say. This keeps "shared hearings stay out"
   (User Story 4 scenario 2, the edge case of a labelled hearing that has since been shared) true
   while hearing's read model has not yet caught up with a share bulk recorded, including a late
   success on an older batch's row under a newer failed or NOT_TAKEN row (005). The label rule
   below is unaffected.
4. Draft: one `hearing.get-draft-result-v2` read per hearing still left, fresh on every request and
   every page, before ordering and paging. `HearingDraftClient` classifies the answer into
   `HearingDraft` (rules in [contracts/consumed-apis.md](contracts/consumed-apis.md)) and raises
   the existing `CpDependencyException` (bad response) for an unusable shape, so
   `ProblemDetailsHandler` gives 502 with no new exception type. A draft is bulk's own when
   `bulk_draft_owner` holds that version for (hearing, searched date); bulk's own draft is listed
   with whatever label the latest attempt gives (none after NOT_ELIGIBLE or with no rows left); any
   other draft hides the hearing from every user, the searching user included. FR-015's open point
   is taken at its default: the version match alone makes the draft bulk's own, the same rule 004's
   read step applies.

A failed draft read fails the whole search (FR-017): 403, 503 or 502 by the mapping above; no page
is returned without the check. `BoundedParallel` changes so that once one call has failed, calls not
yet started are skipped, those under way are awaited, and the failure of the earliest failing
candidate in candidate order is rethrown.

**Consistency point.** Steps 2 and 3 are first read before the draft fan-out, only to avoid draft
reads for hearings already hidden. After the fan-out, one read-only `REPEATABLE READ` transaction
reads, from a single snapshot: in flight, shared by bulk, the latest attempt (label), the ownership
versions and the caller's `inFlightCount`. That snapshot decides what is returned, labelled and
counted; a hearing hidden by the first read also stays hidden in this search. So a batch committed
during the fan-out either shows in both the hidden hearing and the banner, or in neither. The
transaction holds no lock and makes no network call. The submit-time guard (V1's unique in-flight
index) is unchanged.

**Ownership record and its writers.** The search does not re-establish who wrote a draft: a
version recorded in `bulk_draft_owner` is bulk's, the same rule 004's and 006's draft reads apply.
The rule is only as sound as the evidence behind each write.

Decided (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026; FR-028, shared with 004 and 006, stated identically in their plans): the
evidence a resumed attempt's ownership and 006's give-up and give-up-check need before recording a
version, and before resuming from that draft, is evidence of the specific save bulk sent, that is
hearing's correlated draft-saved applied by 005. Without it no ownership is recorded and nothing is
resumed: a resumed claim whose record does not name the batch ends DRAFT_IN_PROGRESS, a row whose
save was never confirmed is given up NOT_SHARED at its deadline unless hearing's draft is still at
the version read, when 006 resends the save once (006 FR-017a), and the hearing stays hidden while
its draft is unrecorded (fail closed). No looser rule (a version and line-id match) is adopted: a
clerk's save at the expected version that keeps bulk's line ids would pass that match. So 005 is the
only writer: it records a version on hearing's correlated draft-saved event for the save bulk sent.
004's claim of a resumed attempt only checks the record, and 006 resumes only rows whose save 005
confirmed and writes no record. 005's rule of 21 Dec 2026 stands: attempt 1's late draft-saved
records ownership at `version_read + 1` and confirms the resent save, because it is still a
correlated draft-saved of a save bulk sent. Writer tests (a competing clerk save; a crash after
commit but before send) belong to the writers' slices; 002 tests only that a recorded version lists
the hearing and any other version hides it.

**Activation of the ownership reader.** Phase 7a builds and tests `JdbcBulkDraftVersions` once V3
is on `main`. Phase 7b binds it in production. Owner: the delivery team, in 002's activation task.
The condition first planned was V3 and 005's draft-saved writer on `main`, 004 and 006 built on the
decided evidence and their writer tests passing. A narrower condition replaced it (dev team decision,
23 Dec 2026), knowingly relaxing that one: the reader is safe once every writer
of `bulk_draft_owner` is on the decided evidence, and 005 is the only writer. The code bears this
out: the only INSERT into `bulk_draft_owner` is 005's `JdbcOutcomeTransactions.upsertOwnership`,
called from `confirmSave` and `recordOwnership`, and 004's `JdbcDraftOwners` only reads it. 004 reaching `main` and 006's writer tests are therefore not
merge gates of 002; they stay gates of PR #40 and of 006. The narrower acceptance condition, on the
decided evidence, is met as of 23 Dec 2026: V3 is on `main`; 005's
draft-saved writer, the only writer of `bulk_draft_owner`, is on `main`; and 004 is built on the
decided evidence, its resumed-attempt check being on branch `dev/004-remaining` (PR #40). 006 is not
yet built; its own spec and plan hold it to the decided evidence (it writes no record), and its
writer tests land with 006. 7b therefore follows 7a with no further wait, so a hearing whose failed
attempt left a confirmed bulk draft (for example VALIDATION_FAILED after a confirmed save) is listed
with its label. Ownership records are never deleted to make the reader safe: migrations are
forward-only and nothing is purged before the purge increment. If a writer is ever found to have
recorded versions on weaker evidence in an environment, the record gains an additive provenance
value in a later migration owned by the writer's slice, and the reader keeps only versions recorded
on the decided evidence. Since 7b `JdbcBulkDraftVersions` is bound in every environment and
`NoBulkDraftVersions` is deleted.

**Label** (FR-013). `failedToShare` is true when the latest attempt is DRAFT_IN_PROGRESS, CONFLICT,
VALIDATION_FAILED, TECHNICAL_FAILURE or NOT_SHARED. The latest attempt is the hearing's row, NOT_TAKEN rows
ignored, in the batch with the latest `created_at`, then the higher `bulk_id`; ordering is done in
SQL only. A later update to an older batch's row cannot change it. SLOTS_UNAVAILABLE is no longer a
label (V1's check still admits it; no slice writes it).

**Order, paging and groups** (FR-019 to FR-021).
- Sort name = the displayed defendant's organisation name when it has one, otherwise the last name.
- Labelled part: sort name, first name, courtroom name, courtroom id, hearing id.
- Rest: courtroom name, courtroom id, sort name, first name, hearing id.
- Names compare ignoring case, missing last; a blank courtroom name from reference data is treated
  as absent (sorted last, left out of the group). Ids compare by their canonical lower-case text,
  which is also their unsigned byte order (`main` used `UUID.compareTo`, which is signed).
- Paging after hiding and ordering, 100 rows a page; labelled rows count towards the 100. The
  offset is computed as a `long` (`(page − 1) × 100`) and clamped to the row count before it is
  narrowed, so any `page` the contract allows, up to 2,147,483,647, gives an empty page with the
  right totals instead of an overflow and a 500.
- `SearchResponseAssembler` starts a new group when the courtroom id changes or where the labelled
  rows end; a group carries `hearingDate`, `courtRoomId` (now required) and `courtRoomName` when
  known. In the labelled part one courtroom may appear as several groups; the user interface shows
  the leading groups whose rows are labelled under one heading.

**Contract and ports** (FR-024, Principle I and III). Controllers implement 0.2.0's `HearingsApi` and
`ConfigApi`. The generated `CourtSession` and the `businessType` string are mapped at the controller;
`SearchFilter` holds plain values, so the core imports no generated type (closing a gap on `main`).
The core's existing reads of 001 are put behind ports in `search.port` by a mechanical extraction
done first (no behaviour change); the existing classes implement them. Ports:

| Port | Method | Adapter |
|---|---|---|
| `Courts` | `Optional<Court> court(String ouCode, CallerContext caller)` | `ReferenceDataClient` (001's court cache stays in the service) |
| `CandidateSource` | `ListingResult rangeSearch(ListingQuery query, CallerContext caller)` | `ListingClient` |
| `ShareStates` | `Map<UUID, HearingShareState> shareStates(LocalDate day, UUID courtCentreId, UUID courtRoomId, CallerContext caller)` | `HearingQueryClient` |
| `AccountNumbers` | `Optional<String> accountNumber(UUID caseId, CallerContext caller)` | `ProgressionClient` |
| `BatchState` | `Set<UUID> inFlight(Collection<UUID> ids)`; `Set<UUID> sharedByBulk(Collection<UUID> ids, LocalDate day)`; `BatchSnapshot snapshot(Collection<UUID> ids, LocalDate day, UUID caller)` | `BatchStateRepository` |
| `BulkBusinessTypes` | `Set<String> current(CallerContext caller)` | `FixedBulkBusinessTypes`, then `ReferenceDataBulkBusinessTypes` |
| `HearingDrafts` | `HearingDraft draft(UUID hearingId, LocalDate day, CallerContext caller)` | `HearingDraftClient` |
| `BulkDraftVersions` | `Map<UUID, Integer> versionsWritten(Collection<UUID> ids, LocalDate day)` (read inside the snapshot) | `NoBulkDraftVersions`, then `JdbcBulkDraftVersions` |

The value records the ports use (`CallerContext`, `Court`, `ListingQuery`, `ListingResult`,
`HearingShareState`) and `CpDependencyException` move from `cp` to `search.port` in the extraction,
so the ports depend on nothing in an adapter package; they are plain records and one exception with
no HTTP or JSON type, and the adapters import them from the core. `BatchSnapshot` (in-flight ids,
shared-by-bulk ids, labelled ids, ownership versions, `inFlightCount`) is new in `search.port`.

**Logging** (FR-016). The search keeps 001's count lines with their buckets (multi-day dropped; no
courtroom; share state: eligible, shared or with an application, not returned by hearing) and adds
one line with the hidden counts per 002 reason: in flight, shared by bulk, draft. These lines carry
counts only, never the hearing date, a user id, draft content or the personal data fields listed in
the spec. The counts are carried in `HiddenCounts`, returned with `SearchPage` (not in the
response), so 007's summary line takes them from there. 007's line never carries the searched date
either: a date a user typed could be a date of birth, so it records only whether the date was today,
past or future (specs/007-observability/contracts/telemetry.md, `hearingDateRelative`).

**Delivery and migration** (FR-023). This feature adds no migration. `bulk_draft_owner` and the
VALIDATION_FAILED row status are created by 004's V3, their one owner (no foreign key to the batch,
so the record can outlive batch detail), before their first writer; the pre-assigned Flyway
versions stand. Consequences, for `/speckit-tasks`:
- Phases 1 to 6 (below) merge without V3. Until phase 7b, `search.port.BulkDraftVersions` is bound to
  `NoBulkDraftVersions`, which finds no record, so every draft hides its hearing: the stricter
  side of FR-015, and the production behaviour until the reader is activated (Activation of the ownership reader).
- Phase 7, "after 004's V3", is the last phase of this feature's `tasks.md` and stays open across
  003 and 004. Phase 7a (needs V3 only): `JdbcBulkDraftVersions` is built and tested, but not bound;
  User Story 2 scenario 2 and the VALIDATION_FAILED part of User Story 3 scenario 3 are tested
  through `GET /hearings` with seeded rows and the reader bound in the test context. Phase 7b
  (needs the decision under Activation of the ownership reader): the production
  binding switches to `JdbcBulkDraftVersions` and `NoBulkDraftVersions` is deleted. 004's plan
  names V3 as meeting this feature's schema needs; its tasks cross-refer to phase 7a. Until then the
  label's status set, VALIDATION_FAILED included, is covered by the label classification unit test.
- Spec FR-023 and its Dependencies line record that 004's V3 meets this feature's schema needs and
  that User Story 2 scenario 2 and the VALIDATION_FAILED part of User Story 3 scenario 3 are
  accepted once V3 exists (phase 7a).
- Seeds after V2: phase 7a's suites run on a schema with 003's V2, which adds `hearing_date` and
  `template_validation_mode` to `bulk_resulting` as NOT NULL with no default. Their seed helpers
  write `hearing_date` equal to `hearing_day` and `template_validation_mode` `enforce`; the seeds of
  phases 1 to 6 are brought to the same shape by 003's tasks when V2 lands.

**Order of work** (Principle II, compile-safe seams).
1. On contract 0.1.0, tests green throughout: the port extraction above and `SearchFilter` moved to
   plain values (the controller maps `BusinessType` and `CourtSession`).
2. The contract bump to the draft 0.2.0 build as a compile-only step: the removed `BusinessType`
   enum is replaced by its two codes at the controller, the old behaviour kept. The one change the
   bump forces is `searchWindowDays`, gone from the generated `BulkResultingConfig`; its assertions
   in `HearingSearchIT` and `ServiceStartupIT` change in the same step.
3. Each behaviour change red first, in story order. 001 tests rewritten because their expectation
   changes: `SearchFilterFactoryTest` (the date-range check removed entirely, past or future both accepted), `HearingSearchServiceTest` (fixed
   `ENF`/`ENF_AUTO` list, SLOTS_UNAVAILABLE label, missing `results` tolerated), `HearingRowOrderTest`
   (date then courtroom then first name), `ClientsTest` (listing's missing `results`).
4. Phase 7a after 004's V3; phase 7b once the ownership-evidence decision is made and followed.

Phases for tasks: 1 setup and order-of-work steps 1 and 2; 2 User Story 1 and 6; 3 User Story 4 and
the label; 4 User Story 3; 5 User Story 2 on `NoBulkDraftVersions`; 6 User Story 5; 7a after V3
(reader built, tested, not bound); 7b after the ownership-evidence decision (reader bound).

**Documents.** To clear before implementation starts (the constitution's sync report lists them):
`README.md` "How the search works" (still describes the placement check);
the repository's review guidance where it still asks for court-boundary checks;
the review guidance that still maps every dependency error to 502 or 503
(aligned to the status mapping above; done with constitution 1.1.6, whose Principle IV names 408,
429, 503 and 504 received after the retries as 503 with a connect failure or a timeout, and 500,
502 and every other error status as 502, the mapping 001's code, this plan and 003's plan apply).
On landing: repository `CLAUDE.md` feature summary,
`README.md` date window and business type wording, and the repository's review guidance where it
still states `main`'s date window, fixed business types or `searchWindowDays`. The
committed WireMock stubs move to the contract's example OU code `B99ZZ99` when this feature edits
them.

## Constitution Check

*Constitution 1.1.6.*

- I Contract first: controllers implement 0.2.0's `HearingsApi` and `ConfigApi`; generated types stop
  at the controller; CP answers are modelled only as far as read ([contracts/consumed-apis.md](contracts/consumed-apis.md)). PASS
- II TDD: each behaviour change starts with a failing assertion, never a compile error, by the order
  of work above (port extraction and plain `SearchFilter` on 0.1.0 first; the bump as a
  compile-only step; then red-first changes; the rewritten 001 tests listed). PASS
- III Ports and adapters: every read the core makes is behind a `search.port` interface whose
  signature uses only core records; the core imports no HTTP, JDBC, Spring Web or generated type. PASS
- IV Explicit failure: every new read maps to 403/502/503 by the stated table; a missing listing
  total, a partial listing answer, an unreadable draft answer and an empty business type set fail;
  no page without the draft check; no overflow on large pages. PASS
- V Acting as the user: every read carries the caller's `CJSCPPUID` and correlation header. PASS
- VI Court consistency: no placement read (FR-005); the batch rule is 003's. PASS
- VII Privacy: the search's lines carry counts only; no draft content, defendant data or user id.
  The searched date is left off them, and off 007's summary line, because a typed date could be a
  date of birth. PASS
- VIII Estate conventions: no migration; no wildcard imports; Checkstyle and PMD clean. PASS
- IX Public repository: synthetic stubs and fixtures only; the stubs move to the contract's example
  OU code. PASS
- X Scope: search only; no batch write; RESERVING and AEC not handled. PASS with a justified
  deviation (Complexity Tracking): `NoBulkDraftVersions` and `FixedBulkBusinessTypes` are stand-ins
  until their tables or reference data exist. Neither pretends to succeed: the first makes every
  draft hide its hearing (the stricter answer), the second is `main`'s behaviour today, and both
  are deleted by named phases.

## Test approach

| Spec | Test | Kind |
|---|---|---|
| US1 1, SC-002 | `SearchFilterFactoryTest`: today, D ± 1, D ± 365, `LocalDate.MIN` and `MAX` accepted (no clock: no range check remains, #19) | unit |
| US1 1–2, FR-002, FR-006, SC-002 | `HearingSearchIT`: today, tomorrow, D ± 365 and dates from 0001-01-01 to 9999-12-31 → 200, never `HEARING_DATE_OUT_OF_RANGE`; missing or malformed date (with no CP call), `page=0`, empty `businessType` → `INVALID_FILTER`; a malformed date plus a non-bulk business type plus a foreign courtroom → `INVALID_FILTER` with no CP call (the parameter check wins first); tomorrow plus non-bulk type plus a foreign courtroom → `BUSINESS_TYPE_NOT_ALLOWED`; non-bulk type plus foreign courtroom → `BUSINESS_TYPE_NOT_ALLOWED`; non-UUID caller with `page=0` → 401; no `CJSCPPUID` with a malformed date → 401 | IT |
| US1 1, 3 | `HearingSearchIT`: a past-date search (2026-12-01, the fixtures' date) lists a hearing failed on that date, labelled, with no placement read; an OU code reference data does not know → 400 `INVALID_FILTER` | IT |
| Paging | `HearingSearchIT`: a valid page beyond the end and `page=2147483647` → 200, empty `results`, correct totals | IT |
| US2 1, 3–5 | `SearchDraftIT`: a version hides H for two users, the drafting one included; `targets` lists it; deleted draft lists again; a draft saved within the candidate cache window hides H; 150 eligible with 20 drafts → `totalMatched` 130, page 2 = 30 rows; draft read 401, 403, 408, 429, 500, 502, 503, 504, connection reset, empty body, `{}` on a candidate off the page → 403 / 503 / 502 per the mapping | IT |
| US2 2, US3 3 (VALIDATION_FAILED) | `SearchDraftIT`, `SearchLabelIT` (phase 7a, after V3, reader bound in the test context): bulk's version → listed labelled; a moved-on version → hidden; bulk's version with NOT_ELIGIBLE latest or no rows → listed unlabelled; VALIDATION_FAILED latest → labelled | IT |
| US2 2, 005 US2 sc 6 (the writer end to end) | `OwnershipSearchJourneyIT` (005's listener through an embedded broker, production's reader): hearing's correlated draft-saved for bulk's save writes `bulk_draft_owner`; once the share fails, users A and B see the hearing listed labelled; a clerk's newer draft hides it; a later batch's NOT_ELIGIBLE row → listed unlabelled; a draft-saved not correlated to bulk's save (the UI's own, or another batch's) writes nothing and the hearing stays hidden until attempt 1's late correlated draft-saved records ownership | IT |
| Edge cases | `SearchDraftIT`: someone else's draft on a failed hearing → hidden, then listed labelled once deleted; a clerk's draft after a failed batch keeps the hearing out. `SearchLabelIT`: NOT_TAKEN in one batch while in flight in another → hidden until that batch ends; a labelled hearing the hearing stub now reports shared, or with an application → dropped | IT |
| Hidden counts, FR-016 | `HearingSearchIT` with log capture: a hearing both in flight and drafted counts once, as in flight; one line per bucket with the expected counts for in flight, shared by bulk and draft, and 001's buckets; no line carries the hearing date, the user id, draft content or the personal data fields listed in the spec | IT |
| Consistency point | `HearingSearchServiceTest`: a batch made in flight between the first read and the snapshot → hidden and in `inFlightCount`; `BatchStateRepositoryIT`: the snapshot is one transaction | unit, IT |
| FR-014, FR-017 | `HearingDraftClientTest` (version, compressed form, `targets`, legacy null-day answer, unusable shapes) | WireMock |
| FR-017 | `BoundedParallelTest` (skips unstarted calls after a failure, earliest failure rethrown) | unit |
| FR-013 | `LabelStatusesTest`: the five failure statuses label, SUCCESS, SHARED_ELSEWHERE and NOT_ELIGIBLE do not, NOT_TAKEN is ignored, SLOTS_UNAVAILABLE does not label | unit |
| US3 1–6, SC-004 | `HearingRowOrderTest` (both parts' keys, organisation, missing names, blank courtroom name, same-named courtrooms, id order); `SearchResponseAssemblerTest` (new group where the labelled rows end; a courtroom in both parts); `SearchLabelIT` through `GET /hearings`: 150 eligible with 3 failed in different courtrooms → the 3 first by surname then courtroom groups; a courtroom with labelled and unlabelled rows in both parts and no mixed group; status table (V1 statuses); NOT_TAKEN-only later batch keeps the label; NOT_ELIGIBLE later batch removes it; older batch's row updated last does not decide; equal `created_at` → higher `bulk_id`; 120 labelled → page 1 = 100 labelled, page 2 = 20 then courtroom groups | unit, IT |
| US4 1–3, FR-018 | `SearchLabelIT`: two users, rows in each in-flight status; the caller's `inFlightCount` summed across three of the caller's batches; after the batch, SUCCESS hidden while the hearing stub still reports the day unshared; SHARED_ELSEWHERE hidden likewise; a late SUCCESS on an older batch's row under a newer failed or NOT_TAKEN row → hidden; batch store and ownership table unchanged after searches | IT |
| US5 1–5, FR-009a | `ReferenceDataBulkBusinessTypesTest` (flag filter, unflagged answer → empty → 502, cache hold) — WireMock; `HearingSearchIT`: none → both merged once, each row's `businessType` the type that returned it, a hearing in both → `ENF` (FR-009a); `ENF` only; `REM` → 400 with no listing call; type newly marked or unmarked applies after the hold with candidates cached; reference data 401, 403, 408, 429, 500, 503, 504, connection reset, no bulk type → 403 / 503 / 502 per the mapping | WireMock, IT |
| US6 1–3 | `ConfigIT`: `{"maxBatchSize": n}` only, for two configured values; no `CJSCPPUID` → 401; a non-UUID `CJSCPPUID` → 200 | IT |
| FR-011 | `ListingClientTest`: no `results`, non-integer `results`, empty body → 502; `pageCount` 2 below the cap → 422 — WireMock; `HearingSearchIT`: the same answers through `GET /hearings`, and a total at the cap for one type → 422 before any hearing call | WireMock, IT |

SC-003 is measured in non-functional testing, outside the build, with a repeatable workload: three
users searching at once, each search with 300 candidates after the share state across 10
courtrooms, returning 100 or more hearings; hearing's draft read stubbed or measured at a median of
100 ms and a 95th percentile of 400 ms, with no retries; 10 draft reads in flight per search, so
30 at once in all. Budget: 95% of searches within 15 s. A run with retries forced on 5% of draft
reads is recorded alongside, not held to the budget.

## Project Structure

### Documentation (this feature)

```text
specs/002-search-alignment/
├── plan.md
├── data-model.md
├── quickstart.md
└── contracts/
    └── consumed-apis.md
```

### Source Code

```text
src/main/java/uk/gov/hmcts/cp/bulkresulting/
├── search/        HearingSearchService (check order, hiding order, consistency point, counts),
│                  SearchFilterFactory (date rule, no window), SearchFilter (plain values),
│                  HearingRowOrder (two parts, surname keys), BoundedParallel (stop on failure),
│                  HearingDraft (none, version, foreign), HiddenCounts, SearchPage (with HiddenCounts)
│   └── port/      Courts, CandidateSource, ShareStates, AccountNumbers, BatchState (extracted);
│                  BulkBusinessTypes, HearingDrafts, BulkDraftVersions, BatchSnapshot (new);
│                  CallerContext, Court, ListingQuery, ListingResult, HearingShareState,
│                  CpDependencyException (moved from cp)
├── batch/         BatchStateRepository (snapshot, label by latest batch, shared by bulk, five
│                  statuses), NoBulkDraftVersions (until 7b, deleted), JdbcBulkDraftVersions (7a; bound at 7b)
├── cp/            FixedBulkBusinessTypes (until US5), ReferenceDataBulkBusinessTypes (US5, with
│                  the shared 5-minute cache), HearingDraftClient, ListingClient (no total → 502,
│                  pageCount > 1 → 422), ReferenceDataClient (blank courtroom name → absent)
├── web/           CallerIdentityInterceptor (new), HearingsController and ConfigController
│                  (0.2.0, now 0.3.0), SearchResponseAssembler (courtroom groups), ProblemDetailsHandler
└── config/        BulkResultingProperties (window and page size removed), ServiceConfiguration
                   (port bindings, interceptor registration, business type cache)
src/main/resources/application.yaml   search-window-days and page-size removed
gradle/libs.versions.toml             api-bulkresulting 0.3.0 (was 0.2.0)
docker/wiremock/   draft answers, rota business types (with and without the flag), OU code B99ZZ99 (synthetic)
src/test/…         unit and WireMock tests per class; HearingSearchIT, SearchDraftIT, SearchLabelIT,
                   OwnershipSearchJourneyIT, ConfigIT, BatchStateRepositoryIT
```

**Structure Decision**: one service, as in 001; new reads behind core ports with adapters in `cp`
and `batch`.

## Complexity Tracking

| Deviation | Why | Simpler alternative rejected |
|---|---|---|
| This feature ships no migration; its ownership adapter and two acceptance scenarios land in phase 7a, after 004's V3, as spec FR-023 states | One owner for `bulk_draft_owner` and the VALIDATION_FAILED widening, created before their first writer; the pre-assigned Flyway versions stand | A V2 here: renumbers 003 to 006 and splits one table's definition across features |
| `NoBulkDraftVersions` bound until phase 7b (Principle X) | The table does not exist yet, and once it does, the evidence 004's resume and 006's give-up writes need was open until decided (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026); finding no record errs towards hiding. Retired at 7b | Waiting for V3 to ship any of 002: blocks the date, label and order changes on an unrelated slice. Binding the reader at V3: lists hearings whose draft a clerk saved |
| `FixedBulkBusinessTypes` bound until User Story 5 (Principle X) | Reference data's flag is not yet in any environment; the fixed set is `main`'s behaviour | Building User Story 5 first: blocks the slice on another team's change |
