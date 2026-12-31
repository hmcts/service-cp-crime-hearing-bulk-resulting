# Feature Specification: Hearing search alignment for bulk resulting

**Feature Branch**: `002-search-alignment`
**Created**: 2026-12-02
**Status**: Draft
**Input**: the Confluence page "Bulk resulting for enforcement: solution design" (https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203); stories CRA-395 (as updated on 3 Dec 2026) and CRA-396

## Changes from feature 001 *(context)*

Feature 001 is built and on `main`. This feature changes its search as below; anything not listed is
unchanged, and spec 001 stays as the record of what it specified.

| Area | Today on `main` | After this feature |
|---|---|---|
| Hearing date | Today to today + 28 days; a past date is refused | Any date, past or future; no range restriction (business-confirmed, 2026-12-07) |
| `GET /config` | `maxBatchSize`, `searchWindowDays` | `maxBatchSize` only; no date setting |
| Business type | Fixed `ENF` / `ENF_AUTO` | The bulk business types in reference data |
| Hearing row | No business type | Each row carries the code of the bulk business type it was found under |
| Drafts | Not read | A hearing with a draft bulk did not write is hidden from everyone |
| In flight (hidden) | PENDING, IN_PROGRESS, UNCONFIRMED | Unchanged; hidden from every user |
| "Failed to share" | Five failure statuses; NOT_TAKEN ignored | The contract's five: adds VALIDATION_FAILED, drops SLOTS_UNAVAILABLE; latest batch decides |
| Order and groups | Hearing date, courtroom, defendant's first name | Labelled hearings first, by defendant's surname; then by courtroom, then surname; groups by courtroom |

## User Scenarios & Testing *(mandatory)*

Stories are delivered in number order, except User Story 5, which lands last (Dependencies).

### User Story 1 - Search any hearing date, past or future (Priority: P1)

A legal adviser picks one hearing date — today, any earlier date or any later date — for example to
retry the next day the hearings that failed to share, or to check a session already in the diary.
There is no restriction either direction (business-confirmed, 2026-12-07; this replaces CRA-395's
original "4 week" window and resolves FR-002's earlier open clarification).

**Why this priority**: Today every past date is refused, so a failed hearing cannot be retried later.

**Independent Test**: `GET /hearings` with a fixed clock, searching today, yesterday, a year ago and a year from now.

**Acceptance Scenarios** (today is D in Europe/London):
1. **Given** D, D − 1, D − 365, D + 1 or D + 365, **When** the user searches it, **Then** the search runs and returns that date's hearings, a hearing that failed on D − 1 included, labelled.
2. **Given** no hearing date or one that is not a date, **Then** the answer is 400 `INVALID_FILTER`.
3. **Given** a user with no placement at the court, **When** they search it, **Then** the search runs.

### User Story 2 - Hearings someone else is resulting are hidden from everyone (Priority: P1)

A hearing with a draft that bulk did not write is being resulted in Manage Hearing. It is left out of
every user's search, so nobody selects it only for it to fail.

**Why this priority**: Otherwise such hearings are selected, fail and come back labelled.

**Independent Test**: Stub hearing's draft answer per candidate, seed the batch store and the
draft-ownership record, and check which hearings are returned and counted.

**Acceptance Scenarios**:
1. **Given** a clerk has saved a draft on hearing H, **When** any user searches, that clerk included, **Then** H is neither returned nor counted; **once** the draft is deleted, H is listed again.
2. **Given** H failed in a bulk batch and its draft is still the version bulk wrote, **Then** H is listed with `failedToShare` true; **given** someone has since changed that draft, **Then** H is hidden. (Accepted once 004's V3 provides the draft-ownership record.)
3. **Given** a search listed H, **When** a clerk then saves a draft on H and the search is repeated a minute later, **Then** H is hidden.
4. **Given** 150 eligible hearings of which 20 have such drafts, **Then** `totalMatched` is 130, page 2 has 30 rows, and the numbers hidden are logged as counts.
5. **Given** hearing refuses the draft read for any candidate, on the page or not, **Then** 403 `DEPENDENCY_ACCESS_DENIED`; no answer, 503 `DEPENDENCY_UNAVAILABLE`; an error or an unusable answer, 502 `DEPENDENCY_FAILED`.

### User Story 3 - Failed hearings first, ready to try again (Priority: P1)

Hearings labelled "Failed to share" are listed at the top in one part, by the displayed defendant's
surname, so a failure is never lost on a later page. They are ordinary rows: selectable for a bulk
retry or resulted individually. The user interface heads that part "date: Failed to share" and each
courtroom group "date: Courtroom", from the hearing date and courtroom every group already carries.

**Why this priority**: With no failure list or dashboard, failed-first ordering is what makes a failure visible.

**Independent Test**: Seed the batch store with outcomes for stubbed candidates; check order, groups and labels across pages.

**Acceptance Scenarios**:
1. **Given** 150 eligible hearings of which 3, in different courtrooms, failed, **Then** the 3 are the first rows of page 1, labelled, in order of the displayed defendant's surname (the organisation name for an organisation), followed by the rest grouped by courtroom and ordered by surname within each.
2. **Given** a courtroom with labelled and unlabelled hearings, **Then** its labelled rows are in the labelled part and the rest in its courtroom group, and no group mixes them.
3. **Given** a listed hearing whose latest attempt is DRAFT_IN_PROGRESS, CONFLICT, VALIDATION_FAILED, TECHNICAL_FAILURE or NOT_SHARED, **Then** it is labelled; SUCCESS, SHARED_ELSEWHERE, NOT_ELIGIBLE or no attempt, **Then** it is not. (The VALIDATION_FAILED case is accepted once 004's V3 adds that status.)
4. **Given** a labelled hearing then recorded NOT_TAKEN in a later batch whose rows are all NOT_TAKEN, **Then** it keeps its label (a batch refused at submit is tested in 003); **given** a NOT_ELIGIBLE row in a later batch, **Then** the label goes, whichever row was updated last.
5. **Given** 120 labelled hearings, **Then** page 1 holds 100 of them and page 2 starts with the other 20, followed by the courtroom groups; the labelled part counts towards the 100 rows of each page.
6. **Given** two batches with the same creation time, **Then** the one with the higher `bulkId` decides the label; **given** two rows equal on every display key, **Then** the lower hearing id comes first.

### User Story 4 - Hearings in flight are hidden from everyone (Priority: P1)

From submit until it shares or fails, a hearing in a batch is hidden from every user's search. Only
the banner count is per user.

**Why this priority**: Two users searching seconds apart could otherwise both submit the same hearing.

**Independent Test**: Seed rows in each status for two users' batches and search as each user.

**Acceptance Scenarios**:
1. **Given** user A submitted 3 hearings, now PENDING, IN_PROGRESS or UNCONFIRMED, **When** user B searches 10 seconds later, **Then** B neither sees nor counts them and B's `inFlightCount` excludes them; A's is 3.
2. **Given** the batch has finished, **Then** shared hearings stay out and a failed, still eligible hearing is listed labelled for both users.
3. **Given** any search, **Then** the batch store and the draft-ownership record are unchanged.

### User Story 5 - Only bulk business types can be searched (Priority: P2)

The business-type filter accepts only the bulk business types in reference data (today `ENF` and
`ENF_AUTO`). Adding one is a reference data change, not a release.

**Why this priority**: Guards direct API calls. It lands last: it needs reference data's change first.

**Independent Test**: Stub reference data's bulk business types and listing; search with none, a bulk and a non-bulk code.

**Acceptance Scenarios**:
1. **Given** bulk types `ENF` and `ENF_AUTO`, **When** the user searches with none, **Then** both are searched and merged, each hearing once; **with** `ENF`, only `ENF`.
2. **Given** a non-bulk code such as `REM`, **Then** 400 `BUSINESS_TYPE_NOT_ALLOWED` and listing is not called.
3. **Given** reference data newly marks or unmarks a bulk type, **Then** within 5 minutes searches accept or refuse it, and include or leave it out when none is given, with no release.
4. **Given** reference data gives no answer, **Then** 503; refuses the user, 403; an error or no bulk type, 502; listing is not called.
5. **Given** a search with none, **Then** each row carries `ENF` or `ENF_AUTO`, the type whose listing answer returned it; **given** a hearing returned under both, **Then** it is listed once with `ENF`.

### User Story 6 - Settings the user interface follows (Priority: P2)

`GET /config` gives the hearing user interface's bulk component the batch size (selection cap).

**Why this priority**: It must change without a user interface release.

**Independent Test**: `GET /config` with different configured values.

**Acceptance Scenarios**:
1. **Given** batch size 100, **Then** `GET /config` returns `maxBatchSize` 100 and nothing else.
2. **Given** the value changed in configuration and the service restarted, **Then** `GET /config` returns it.
3. **Given** no `CJSCPPUID`, **Then** 401.

### Edge Cases

- A date older than batch retention: searched as any other; its hearings carry no label, as their rows are gone.
- Someone else's draft on a hearing that failed in bulk: hidden while that draft exists; listed labelled once it is deleted.
- Bulk's own draft with a non-failure latest attempt, or with no batch rows left: listed with no label.
- An answer from hearing with neither a draft version nor the no-draft shape (an empty body, say): the search fails (502).
- A draft started after the search: not caught here; the hearing pipeline catches it (004).
- A hearing NOT_TAKEN by one batch while in flight in another: hidden until the other batch ends.
- A labelled hearing that is no longer eligible (shared, or an application added): dropped.
- Hearings with no courtroom: excluded and counted in the log, as today; more likely on past dates.
- A courtroom with no name in reference data sorts after named ones; two courtrooms with one name stay separate groups.
- In the labelled part, ordered by surname, one courtroom's rows can form several groups; the user interface shows the part under one header.
- Reference data that ignores the bulk filter: no entry is marked bulk, so the search answers 502.
- Listing's total at or above the cap for any business type: 422 `TOO_MANY_RESULTS` even if hiding would leave fewer; no total: 502.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: Feature 001's search rules and tests MUST stay in force except where this spec changes them: listing's range search on the one date, multi-day hearings dropped, candidates cached per user and filter, the share state checked fresh, account numbers for the page shown, every call as the user with 403/503/502 mapping, coded problem details and no personal data in logs.
- **FR-002**: `GET /hearings` MUST accept one `hearingDate` with no date-range restriction: any past or future date is valid (business-confirmed, 2026-12-07; this replaces CRA-395's original "4 week" window). A missing or malformed date MUST give 400 `INVALID_FILTER`. `400 HEARING_DATE_OUT_OF_RANGE` is retired: no `hearingDate` value gives it.
- **FR-003**: `searchWindowDays` MUST be removed, and no date setting replaces it.
- **FR-004**: `GET /config` MUST return the configured `maxBatchSize` only.
- **FR-005**: The search MUST NOT read or check the user's court placements.
- **FR-005a**: `GET /hearings` and `GET /config` MUST be protected by the "Bulk resulting for Enforcement" permission (CRA-394, usersgroups), held through the "Bulk resulting" role: object "Bulk resulting for Enforcement", action "Home page link" (`{"object":"Bulk resulting for Enforcement","action":"Home page link"}`; usersgroups compares both ignoring case). The interim rule that admitted any identified caller is removed. The authorisation filter checks this before the request reaches the controller, so a caller without the permission (none, another object's, or this object with another action) is refused 403 (the rule's own answer, which may carry no code) ahead of FR-006's order, not within it. `GET /` (the service root, no business data) still admits any identified caller.
- **FR-006**: When a request has several faults, the answer MUST follow this order: identity (401), parameters (400 `INVALID_FILTER`), hearing date, business type, court known to reference data (400 `INVALID_FILTER`), courtroom at the court (400 `INVALID_FILTER`).
- **FR-007**: The bulk business types MUST come from reference data, read as the user, counting only entries it marks as bulk resulting, and MUST be no more than 5 minutes old.
- **FR-008**: With no `businessType` the search MUST cover every bulk business type; a given one MUST be a bulk business type or give 400 `BUSINESS_TYPE_NOT_ALLOWED`, and an empty one 400 `INVALID_FILTER`, on every request.
- **FR-009**: Results for several business types MUST be merged, each hearing once, and a change to the bulk business types MUST apply to the next search after it is read, cached candidates notwithstanding.
- **FR-009a**: Each hearing row MUST carry `businessType`, the code of the bulk business type whose listing answer returned the hearing; a hearing returned for more than one bulk business type MUST carry the first of those codes in ascending order.
- **FR-010**: If reference data gives no answer the search MUST give 503 `DEPENDENCY_UNAVAILABLE`; if it refuses the user, 403 `DEPENDENCY_ACCESS_DENIED`; if it errors or lists no bulk business type, 502 `DEPENDENCY_FAILED`; listing MUST NOT be called.
- **FR-011**: The search MUST give 422 `TOO_MANY_RESULTS` when listing's unpaged total for any business type reaches the configured listing cap, and 502 `DEPENDENCY_FAILED` when listing gives no total.
- **FR-012**: A hearing in flight (PENDING, IN_PROGRESS or UNCONFIRMED) in any batch MUST be hidden from every user.
- **FR-013**: `failedToShare` MUST be true exactly when the hearing's latest bulk attempt failed (DRAFT_IN_PROGRESS, CONFLICT, VALIDATION_FAILED, TECHNICAL_FAILURE or NOT_SHARED). The latest attempt is the one in the most recently created batch, then the higher `bulkId`, ignoring NOT_TAKEN rows (a batch refused at submit holds only those); a later update to an older batch's row MUST NOT change it.
- **FR-014**: The draft state of every hearing left after the share state and FR-012 MUST be read fresh on every request, never cached, before ordering and paging.
- **FR-015**: A hearing with a draft MUST be hidden from every user, the searching user included, unless the draft is the version bulk recorded writing for that hearing and date; such a hearing is listed with the label FR-013 gives it. A draft with no result lines is no draft (decided 18 Dec 2026, CRA-477; 004 plan.md, Draft rule). [NEEDS CLARIFICATION: must the latest attempt also have failed for the draft to count as bulk's own? Default: the matching version alone is enough.]
- **FR-016**: Hidden hearings MUST NOT be returned or counted in `totalMatched` or `totalPages`; the number hidden for each reason MUST be logged.
- **FR-017**: If the draft read fails for any candidate, the whole search MUST fail with 403, 503 or 502 as FR-001 maps it, an unusable answer giving 502; no page is returned without the check.
- **FR-018**: `inFlightCount` MUST count the caller's own in-flight hearings across all the caller's batches.
- **FR-019**: Labelled hearings MUST come first as one part, ordered by the displayed defendant's sort name (the surname, or the organisation name for an organisation), then first name, courtroom name, courtroom and hearing id; then the rest, ordered by courtroom name, courtroom, sort name, first name and hearing id. Names compare ignoring case, missing values last.
- **FR-020**: Paging MUST apply after hiding and ordering, 100 rows a page; labelled rows count towards the 100 and, when there are more than 100, carry on to the next page.
- **FR-021**: Rows MUST be grouped by consecutive courtroom, a new group starting where the labelled rows end; each group carries the courtroom's id, its name when known and the hearing date, and appears on every page it has rows on. The labelled part is the leading groups whose rows have `failedToShare` true; no field is added for it or for the headers.
- **FR-022**: The search MUST NOT write to the batch store or the draft-ownership record.
- **FR-023**: The batch store MUST hold the VALIDATION_FAILED hearing status and a draft-ownership record before this feature reads them. Both are created by 004's migration (V3); this feature adds no migration. The REFUSED batch status is added by 003.
- **FR-024**: Requests, responses and problem details MUST follow `api-cp-crime-hearing-bulk-resulting` 0.3.0 (0.2.0 with #19's no-date-range wording for `GET /hearings` and the `TECHNICAL_FAILURE` status name).

### Key Entities

- **Search filter**: OU code, one hearing date, optional courtroom, session and business type, page.
- **Search settings**: batch size (100), page size (100), listing cap, candidate cache (5 minutes); no date setting.
- **Bulk business type**: a rota business type reference data marks as bulk resulting; today `ENF`, `ENF_AUTO`.
- **Hearing draft**: hearing's draft result for a hearing and day; it exists when it has a version.
- **Draft-ownership record**: the draft version bulk wrote for a hearing and date, and the batch; read here, written by 005 alone.
- **Batch hearing row**: a hearing's status in one batch. In flight: PENDING, IN_PROGRESS, UNCONFIRMED. Failed (labelled): DRAFT_IN_PROGRESS, CONFLICT, VALIDATION_FAILED, TECHNICAL_FAILURE, NOT_SHARED. Not labelled: SUCCESS, SHARED_ELSEWHERE, NOT_ELIGIBLE. Ignored for the label: NOT_TAKEN.
- **Hearing row** and **group**: as in spec 001, and a hearing row also carries its business type code (FR-009a); a group is one courtroom's consecutive rows in the labelled part or the rest. Group headers are user interface wording built from the group's hearing date and courtroom name.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: Every acceptance scenario gives exactly the expected hearings, order, groups and counts, or the expected error code.
- **SC-002**: Every `hearingDate` tried — today, any earlier date and any later date — is accepted; no value gives `HEARING_DATE_OUT_OF_RANGE`.
- **SC-003**: With three users searching at once, each search reading 100 to 300 drafts and returning 100 or more hearings, 95% complete within 15 seconds.
- **SC-004**: A failed, still eligible, unhidden hearing is on page 1 of the next search whenever 100 or fewer are labelled, and otherwise on the pages before any unlabelled row.
- **SC-005**: A new batch size takes effect by configuration and restart, with no release.
- **SC-006**: Every refusal and dependency failure added or changed here is covered by an automated test through the public interface.

## Assumptions

- A matching draft version alone makes a draft bulk's own (FR-015 default).
- Business-confirmed (2026-12-07): there is no date-range restriction at all; `hearingDate` may be any past or future date (FR-002). This also touches the submit date check of 003, not yet updated to match.
- The labelled part is one block at the top, ordered by surname, ahead of the courtroom groups (CRA-395 as updated on 3 Dec 2026).
- The label lasts until the hearing is shared or a later batch's outcome replaces it.
- The ownership reader is bound in production: a draft is bulk's own only when its version is the one recorded in `bulk_draft_owner`, which 005 alone writes, on hearing's correlated draft-saved for the save bulk sent (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026); every other draft hides its hearing (fail closed).
- With no look-back, a hearing older than batch retention is reachable but has no rows, so it carries no label.
- Reference data marks bulk business types per entry once its change is made; no bulk type gives 502, to confirm with the design owner.
- SLOTS_UNAVAILABLE is left out of the label, as in the contract's `BatchHearingStatus`; no slice from 002 to 007 writes it.
- The latest attempt is the one in the most recently created batch, not the row updated last, so a late change to an older batch's row cannot bring back an old label; to confirm with the design owner.
- Authorisation for `GET /hearings` and `GET /config` is the "Bulk resulting for Enforcement" permission (FR-005a, CRA-394), no longer 001's interim rule; in an environment where usersgroups does not yet carry the permission, every search and config request is refused 403. A bulk-only user still needs the downstream dependencies' own rules to admit the bulk permission (a permission check) for their CP calls to succeed.

## Dependencies and prerequisites

- **Slices**: 001-hearing-search (on `main`). Statuses and the ownership record are written by 003 to 006; tests seed them. This feature adds no migration and depends on 004's V3 being applied, which creates the draft-ownership record and the VALIDATION_FAILED status. Its code can be built first: User Story 2 scenario 2 and the VALIDATION_FAILED part of User Story 3 scenario 3 are accepted once V3 is applied, and until then a draft always hides its hearing.
- **Contract**: `api-cp-crime-hearing-bulk-resulting` 0.2.0 released before this code, the consumer moving in step; now 0.3.0, which carries #19's no-date-range wording (api PR #13).
- **Before planning**: confirm in a test environment that listing and hearing return ended, unshared hearings for a past date.
- **Deployment gates**, in each environment: reference data's bulk resulting flag and filter on rota business types before User Story 5's reference-data read is deployed there (without them every search and submit answers 502), and in a test environment before it is built; the "Bulk resulting" role and "Bulk resulting for Enforcement" permission (CRA-394) in usersgroups and granted to the users who will search before this feature is deployed there (FR-005a; without it every search and config request answers 403), a user holding only the bulk permission shown to complete every search and submit read there first (003); the bulk-only command and reconcile checks before command dispatch is switched on (004's release gate), PENDING rows waiting meanwhile.
- **Hearing, listing, progression**: access rules that admit the bulk permission (a permission check). **Release restriction**: until a user holding only the bulk permission is shown to complete every search read in an environment, development test environments only (003).
- **Consumer**: the bulk component of the hearing user interface; not specified here.

## Out of scope

- Creating batches and reading them (003); writing any status or the ownership record (003 to 006).
- AEC next-hearing slot booking: deferred to a later AEC slice.
- A failed-only filter, failure list, dashboard or progress screen.
- Any check of the user's court placements; the user interface itself.
- Business-rule validation of results.
- Changes to Common Platform context services; metrics and alerts (007); purge of batch data and ownership records.
- Moving a future-dated hearing to today, which is done in listing.
