# Feature Specification: Submit a batch for bulk resulting

**Feature Branch**: `003-batch-submit`
**Created**: 2026-12-02
**Status**: Draft
**Input**: the Confluence page "Bulk resulting for enforcement: solution design" (https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203): the server side of submit, the settings (batch size, template check mode), the bulk results, template checks, what is stored for the pipeline, taking the hearings (without AEC), security (acting as the user; what the service itself checks; the interim rule and its release restriction), the tables and their migration, the REST API (`POST /batches`, `GET /batches/{bulkId}`, `GET /batches`) and the submit tests; stories CRA-397, CRA-398 (submit part) and CRA-394 (enabling the bulk resulting permission rule)

This feature adds `POST /batches` (check the submission, take the hearings, hand them over, answer 202) and two support reads, `GET /batches/{bulkId}` and `GET /batches?court&days`. It is the first feature to write the batch store. Search (001, 002) is unchanged: a taken hearing is in flight, so every search hides it and the submitter's banner counts it. Processing the hearings is 004-hearing-pipeline.

## User Scenarios & Testing *(mandatory)*

User Stories 1 to 4 are one increment: no hearing may be taken before the checks of User Stories 2 and 3 are in place (constitution Principle VI). User Story 7 lands once the bulk resulting role and permission exist.

### User Story 1 - Submit the selected hearings and carry on working (Priority: P1)

A legal adviser has selected enforcement hearings from one court and one hearing date, entered the results once and chosen the attendance. They press "Continue and share results"; the service checks the submission, takes the hearings and answers at once, so the user sees "Results submitted" and carries on.

**Why this priority**: without it nothing can be resulted in bulk; every other story protects this action. **Independent Test**: call `POST /batches` with the Common Platform APIs stubbed; check the answer, the stored batch and hearing rows, and that a search made afterwards hides the hearings.

**Acceptance Scenarios**:
1. **Given** three hearings at the court on the hearing date, each in an `ENF` or `ENF_AUTO` session, and a WDN template that matches reference data, **When** they are submitted with attendance "In person" (or none, recorded as "Not present"), **Then** the answer is 202 with the `bulkId`, 3 taken and no NOT_TAKEN hearings; the batch is IN_PROGRESS with the court centre, hearing date, template as sent, attendance, submitter, court clerk profile and template check mode; each hearing is PENDING and due at once.
2. **Given** an accepted batch, **When** any user searches that court and date, **Then** none of its hearings is listed and the submitter's in-flight count includes them.
3. **Given** an accepted batch, **When** the same user resends the same submission with the same `bulkId`, alone or at the same moment as the first, **Then** there is one batch and every answer is the same 202 body.
4. **Given** hearings on a past date (yesterday's, not resulted), today's date or a future date, **When** they are submitted with that hearing date and every other check passes, **Then** the submission is accepted (202).
5. **Given** any accepted submission, **Then** the answer did not wait for any hearing to be processed, no hearing command was sent, and every Common Platform call carried the submitter's `CJSCPPUID` unchanged.

### User Story 2 - Only hearings of this court, this date and an enforcement session are taken (Priority: P1)

A request can name any hearing, so before taking any, the service proves from the Common Platform APIs that every hearing is at the batch's court centre, on its hearing date and in a session of a bulk business type.

**Why this priority**: a hearing from elsewhere would be resulted with results nobody chose for it (Principle VI). **Independent Test**: stub hearing, listing and reference data so that one hearing fails each check in turn; check the code, the hearings named and that nothing was stored.

**Acceptance Scenarios**:
1. **Given** one requested hearing at another court centre, **Then** the answer is 400 `HEARING_NOT_AT_COURT` naming it, and no hearing is taken.
2. **Given** one hearing with no hearing day on the batch's date, **Then** 400 `HEARING_NOT_ON_DATE` naming it; **given** one hearing does not return to the submitter, 400 `HEARING_NOT_FOUND`.
3. **Given** one hearing listed only in a session that is not of a bulk business type, **Then** 400 `HEARING_NOT_BULK_BUSINESS_TYPE` naming it, even if a search listed it in an `ENF` session a minute earlier.
4. **Given** a future hearing date on which a requested hearing has no hearing day, **Then** 400 `HEARING_NOT_ON_DATE` naming it: the date is not refused for being in the future, and the normal checks decide, as for any date (business-confirmed, 8 Dec 2026). **Given** a court centre id that reference data does not hold, 400 `COURT_NOT_FOUND`.
5. **Given** a submitter with no placement at the court, **When** every hearing passes the checks, **Then** the submission is accepted.
6. **Given** reference data newly marks a third business type as bulk, **When** at most 5 minutes have passed, **Then** hearings in its sessions are accepted, with no release.
7. **Given** one hearing not found and another at another court, **Then** the answer is 400 `HEARING_NOT_FOUND` naming only the first.

### User Story 3 - Only the bulk results, exactly as reference data defines them, are applied (Priority: P1)

The template is the full result lines the hearing user interface builds for a single hearing, sent once. One submit becomes up to 100 shares, so the service compares the template with reference data for the hearing date and never changes it. Bulk guards refuse in every template check mode; other differences refuse in `enforce`, are logged and counted in `log-only`, and are not looked for in `off`.

**Why this priority**: a wrong line would be shared to every hearing, NOWs and GoB act on it, and there is no bulk amend. **Independent Test**: stub reference data for the hearing date and submit, in each mode, a template that breaks each check; check the answer, the problems listed, what was stored, and the log and count.

**Acceptance Scenarios**:
1. **Given** a line whose result has no definition on the hearing date in the `BulkResulting` group, or a financial result, **When** it is submitted in any mode, **Then** 400 `TEMPLATE_INVALID` with a `NOT_BULK_RESULT` or `FINANCIAL_RESULT` problem, and nothing is taken.
2. **Given** a template containing AECB or a next-hearing line, **Then** in every mode 400 `AECB_NOT_SUPPORTED` naming only those lines, and nothing is taken; **given** the ordinary AECB template, whose next-hearing child is not in the `BulkResulting` group, or one with a financial line as well, **Then** the answer is still `AECB_NOT_SUPPORTED`, not `TEMPLATE_INVALID`.
3. **Given** `enforce` and a line whose label or category differs from its definition, **Then** 400 `TEMPLATE_INVALID` naming the line index, field, expected and sent values and the hearing date.
4. **Given** `enforce` and, in turn, a prompt fault (unknown id, wrong reference or label, repeated, required prompt missing), a value fault (wrong type, out of bounds, not in its fixed list, a future-date prompt not after the hearing date), a structure fault (child not allowed, mandatory child missing, one-of broken, result excluded from results) or a broken template link (two lines with one id, a link to no line, two parents, a cycle), **Then** each is refused with its problem.
5. **Given** `log-only` and any template of scenarios 3 or 4, **Then** it is accepted, the batch records `log-only`, and each difference is logged without its value and counted by check.
6. **Given** `off` and the same templates, **Then** they are accepted with no such check and no prompts, fixed lists or child rules read; scenarios 1 and 2 are still refused.
7. **Given** a template of TEXT alone that passes the checks, **Then** it is accepted.
8. **Given** the lines the hearing user interface builds for each bulk result other than AECB, with every prompt type they use, **Then** every check passes in `enforce`.
9. **Given** `enforce` or `log-only` and reference data gives no answer for prompts, fixed lists and child rules, **Then** 503 `DEPENDENCY_UNAVAILABLE` and nothing is taken, even when another line would fail a guard; in `off` that outage does not affect the submit.

### User Story 4 - A hearing is never in two running batches (Priority: P1)

**Why this priority**: a hearing processed by two batches at once would be saved and shared twice. **Independent Test**: seed a batch holding some hearings in flight, or run overlapping submits in parallel; check which batch took each hearing and the answers.

**Acceptance Scenarios**:
1. **Given** one of five requested hearings is in flight in another batch, **Then** 202 with 4 taken and that hearing listed as not taken; its row is NOT_TAKEN and names the batch that holds it.
2. **Given** every requested hearing is in flight elsewhere, **Then** 409 `NO_HEARINGS_TAKEN` listing them; the batch is REFUSED with every row NOT_TAKEN and nothing scheduled; a replay returns the same 409.
3. **Given** two overlapping submits at the same moment, **Then** each shared hearing is taken by exactly one and NOT_TAKEN in the other.
4. **Given** a NOT_TAKEN row, **Then** it neither hides the hearing from search, nor counts in a banner, nor decides the "Failed to share" label.
5. **Given** the holding batch has finished with a hearing, **When** it is submitted under a new `bulkId`, **Then** it is taken.

### User Story 5 - A submission the service cannot accept is refused cleanly (Priority: P2)

**Why this priority**: the refusal is the only failure the user sees at once (on the warning screen); it must be clear and leave nothing half done. **Independent Test**: send each kind of invalid request and stub each Common Platform API failing; check the status, the code and that nothing was stored.

**Acceptance Scenarios**:
1. **Given** a batch size of 100, **When** 101 hearing ids are submitted, **Then** 400 `BATCH_SIZE_EXCEEDED` with no Common Platform call; 100 are accepted; a changed size is followed by the submit and `GET /config` after a restart.
2. **Given** a missing field, unreadable body, undeclared property, empty hearing list or template, or a hearing id given twice, **Then** 400 `INVALID_REQUEST`; **given** no `CJSCPPUID`, 401.
3. **Given** a `bulkId` already used by another user, or by the same user with different content, **Then** 409 `BULK_ID_REUSED` and nothing changes.
4. **Given** usersgroups gives no answer when the submitter's profile is read, **Then** 503 `AUTHORISATION_UNAVAILABLE`; **given** it refuses that read (401 or 403), 502 `DEPENDENCY_FAILED`.
5. **Given** hearing, listing or reference data gives no answer, **Then** 503 `DEPENDENCY_UNAVAILABLE`; an error or unreadable answer, 502 `DEPENDENCY_FAILED`; a refusal of the submitter, even for one hearing, 403 `DEPENDENCY_ACCESS_DENIED`. Nothing is taken.

### User Story 6 - Support can see what a batch did (Priority: P3)

**Why this priority**: there is no status screen for users; support needs the record, but resulting works without it. **Independent Test**: seed batches, call both reads, check content and order, and that no defendant data is returned.

**Acceptance Scenarios**:
1. **Given** a batch, **When** `GET /batches/{bulkId}` is called, **Then** it returns the batch's details, counts and each hearing's status, step, failure code and last change, and no defendant data; an unknown `bulkId` gives 404 `BATCH_NOT_FOUND`.
2. **Given** batches at a court over 40 days, **When** `GET /batches?court=…&days=7` is called, **Then** only the last 7 days' are returned, newest first; without `days`, 30; `days` outside 1 to 90 or a bad `court` gives 400 `INVALID_FILTER`.

### User Story 7 - Only holders of the bulk resulting permission can use the service (Priority: P2)

Once the "Bulk resulting for Enforcement" permission exists in usersgroups (CRA-394), the interim rule that admits any identified caller is replaced by the permission rule for every endpoint. This is done for search, config and the submit (FR-036a); the batch reads join the rule when they are built.

**Why this priority**: no environment beyond the development test environments may run the service until it lands. **Independent Test**: stub usersgroups to grant the permission, the "Second Line Support" group or neither, or to fail; call every endpoint.

**Acceptance Scenarios**:
1. **Given** an identified caller without the permission, **When** they call any endpoint of the service, **Then** 403, the endpoint makes no call of its own and nothing is stored; a caller with the permission gets the same answers as before.
2. **Given** a member of the usersgroups group "Second Line Support" without the permission, **When** they call `GET /batches/{bulkId}` or `GET /batches`, **Then** they get the batch reads; any other endpoint gives them 403.
3. **Given** usersgroups is unreachable when the caller's permissions are read, **When** they call any endpoint, **Then** 403 from the authorisation filter, no hearing is taken and nothing is called or stored.

### Edge Cases

- Replays: after the batch has moved on, the 202 recorded at submit, with nothing checked again; after a refusal by a check, checked afresh (nothing was kept); with changed content (a hearing removed after a timeout), 409 `BULK_ID_REUSED`.
- The holding batch finishes during the submit: the hearing is taken or NOT_TAKEN, never both, never lost.
- An already-shared, multi-day, court-application or someone-else's-draft hearing passing the checks is taken; 004 settles it.
- A result valid today but not on the hearing date, or not yet in the `BulkResulting` group, is refused as `NOT_BULK_RESULT`, naming the date.
- Reference data without the bulk business-type filter yields no bulk business type: the submit answers 502.
- Listing truncates its answer for a bulk business type and a requested hearing is missing: 422 `TOO_MANY_RESULTS`.
- The mode changes between submit and processing: the batch keeps its submit-time mode; an unknown mode stops start-up.
- A broken template link accepted in `log-only` or `off` never reaches hearing: 004 stops such a batch (004 FR-026a).
- usersgroups unreachable when the caller's permissions are read: the submit, behind the permission (FR-036a), gets the authorisation filter's 403 before it runs (FR-037). If the filter admitted the caller and the profile read then gets no answer, the submit answers 503 `AUTHORISATION_UNAVAILABLE` (FR-006).
- A submit or batch read sent with an `application/vnd.` media type, or another method on a batch path (for example `DELETE /batches`): 415 or 406 before authorisation, or the authorisation filter's 403 (FR-031, FR-031a).

## Requirements *(mandatory)*

### Functional Requirements

**Submission**
- **FR-001**: `POST /batches` MUST accept a client-generated `bulkId`, a court centre id, one hearing date, one or more distinct hearing ids, a template, and an optional attendance type (`IN_PERSON`, `BY_VIDEO`, `NOT_PRESENT`; default `NOT_PRESENT`). The template is one or more result lines in the share-line shape the hearing user interface builds for a single hearing, with template-local line ids and parent-child links, and no hearing, case, defendant or offence ids, result line ids or dates.
- **FR-002**: A request without a valid `CJSCPPUID` MUST get 401. A missing, unreadable or non-conforming body (an undeclared property included), an empty hearing list or template, or a repeated hearing id MUST get 400 `INVALID_REQUEST`.
- **FR-003**: A request whose `bulkId` is already kept MUST, from the same user with the same content (hearing order ignored, template order significant), get the original answer (202 or 409 `NO_HEARINGS_TAKEN`) with no check repeated and nothing taken or scheduled; otherwise 409 `BULK_ID_REUSED`, changing nothing. Concurrent requests with one `bulkId` MUST yield at most one batch.
- **FR-004**: More hearing ids than the configured batch size (100 to start; the value `GET /config` publishes) MUST get 400 `BATCH_SIZE_EXCEEDED`.
- **FR-005**: Any hearing date, past or future, MUST be accepted: there is no date-range check at submit (business-confirmed, 8 Dec 2026, as 002 FR-002 for the search). `HEARING_DATE_OUT_OF_RANGE` is retired: no hearing date gives it. A missing or malformed date is `INVALID_REQUEST` (FR-002).
- **FR-006**: Before taking any hearing, the service MUST read the submitter's profile (user id, first and last name) from usersgroups and keep it as the court clerk. No answer MUST give 503 `AUTHORISATION_UNAVAILABLE`; a refusal (401 or 403), any other failure or an incomplete profile 502 `DEPENDENCY_FAILED`; never 401 or 403, which the user interface shows as signed out or unauthorised.

**Court consistency (Principle VI)**
- **FR-007**: A court centre id that reference data does not hold MUST get 400 `COURT_NOT_FOUND`.
- **FR-008**: Every requested hearing MUST be read from hearing and the submit refused with 400 if any is not returned (`HEARING_NOT_FOUND`), is at another court centre (`HEARING_NOT_AT_COURT`) or has no hearing day on the hearing date (`HEARING_NOT_ON_DATE`). The first of these checks, in that order, that any hearing fails decides the code; the answer names every hearing failing it.
- **FR-009**: Every requested hearing MUST be listed by listing at the court on the hearing date in a session of a bulk business type, read fresh at submit; otherwise 400 `HEARING_NOT_BULK_BUSINESS_TYPE` naming each. If listing's answer is truncated and a requested hearing is not in it, 422 `TOO_MANY_RESULTS`.
- **FR-010**: The bulk business types MUST come from reference data as 002 reads them, never from the request or a fixed list; none at all MUST give 502 `DEPENDENCY_FAILED`.
- **FR-011**: These facts MUST come from the Common Platform APIs at submit, never from the request beyond its ids or from a search. The user's court placements MUST NOT be checked, and no other eligibility rule applies at submit.

**The template**
- **FR-012**: The template MUST be checked against reference data for the hearing date and MUST NOT be changed, completed or rebuilt.
- **FR-013**: In every template check mode, a line whose result has no definition valid on the hearing date with `BulkResulting` in its group (`NOT_BULK_RESULT`), or whose result is financial (`FINANCIAL_RESULT`), MUST get 400 `TEMPLATE_INVALID`.
- **FR-014**: In every mode, a template with an AECB or next-hearing line MUST get 400 `AECB_NOT_SUPPORTED` naming only those lines (`NEXT_HEARING_RESULT`). This check MUST be decided before any FR-013 or FR-015 check is reported, so such a template never gets `TEMPLATE_INVALID`; the result definitions are read first, and should that read fail, the lines' sent short codes still decide, so a failure to read reference data never answers a template sent with an AECB or next-hearing short code (dev team decision, 22 Dec 2026).
- **FR-015**: The consistency checks MUST compare each line with its definition for the hearing date and the lines with each other: `LINE_FIELD` (line fields match), `PROMPT` (prompts belong to the definition, as the user interface sends them; no forbidden repeat; required prompts present), `PROMPT_VALUE` (each value valid for its prompt type, bounds and fixed list; a future-date prompt after the hearing date), `TEMPLATE_LINK` (line ids unique, every link names a line, one parent at most, no cycle) and `STRUCTURE` (allowed children, mandatory children, one-of rules, no result excluded from results). They MUST pass for the hearing user interface's own lines (parity fixtures).
- **FR-016**: The template check mode MUST be a start-up setting with values `enforce` (default), `log-only` and `off`; any other value MUST stop start-up. It MUST be logged at start-up, recorded on every batch and not published by `GET /config`. In `enforce` an FR-015 difference MUST get 400 `TEMPLATE_INVALID`; in `log-only` the submit MUST proceed with each difference logged without values and counted by check (`bulk_template_check_failures`); in `off` FR-015 MUST NOT run. Every environment starts in `enforce`, the default; an environment may set `log-only` without a code change (dev team decision, 22 Dec 2026).
- **FR-017**: `TEMPLATE_INVALID` MUST list every problem found, and `AECB_NOT_SUPPORTED` every AECB or next-hearing line (a line whose sent short code, or whose result definition on the hearing date, is one; when the result definitions cannot be read, every line whose sent short code is one, with no expected value), each with the line's zero-based index, the check, the field or prompt, expected and sent values where they apply, and the hearing date. Values MUST appear only in the answer to the submitter.
- **FR-018**: The submit MUST NOT apply any business rule on combining results, so TEXT or ACNOTE alone is accepted (an accepted go-live risk; business-rule validation of results in bulk is a later story).

**Order and atomicity**
- **FR-019**: Checks that need no Common Platform call (FR-002 to FR-004, and a replay under FR-003) MUST come first; then the submitter, court and hearing checks (FR-006 to FR-011); then the template: first `AECB_NOT_SUPPORTED` (FR-014), then `TEMPLATE_INVALID` (FR-013, FR-015, FR-016), as the contract orders them; within `TEMPLATE_INVALID` a failure to read reference data refuses the submit (FR-030) even when another check would also refuse, and one answer lists all problems. The first refusal decides the answer. A submit refused by a check (any 400, 403, 409 `BULK_ID_REUSED`, 422, 502 or 503 decided before the hearings are taken) MUST store nothing and take no hearing (007 FR-025 records `log-only` differences of a refused submit separately). Two answers differ: a submit whose checks pass but which takes no hearing is recorded as REFUSED and answered 409 `NO_HEARINGS_TAKEN` (FR-022); and when the store cannot confirm whether the take committed and reading the batch back by its `bulkId` finds none or fails, the answer is 503 and the batch may still be recorded (a read that finds nothing cannot prove the commit will not complete after it), so a resend with the same `bulkId` is answered as a replay (FR-003).

**Taking the hearings and handing over (without AEC)**
- **FR-020**: When nothing refuses the submit, the service MUST atomically record the batch and one row per requested hearing: PENDING and due at once if taken, or NOT_TAKEN naming the holding batch if the hearing is in flight in another batch. A hearing MUST have at most one in-flight row across all batches, whatever the concurrency.
- **FR-021**: When at least one hearing is taken, the batch MUST be IN_PROGRESS and the answer 202 with the `bulkId`, the number taken and the NOT_TAKEN hearing ids.
- **FR-022**: When none is taken, the batch MUST be REFUSED with every row NOT_TAKEN, nothing scheduled, and the answer 409 `NO_HEARINGS_TAKEN` with the hearing ids.
- **FR-023**: A NOT_TAKEN row MUST NOT hide a hearing, count in a banner or decide the "Failed to share" label.
- **FR-024**: The batch MUST record what later features need and nothing more: `bulkId`, submitter's user id, what recognises a resend of the same submission (FR-003), creation time, court centre, hearing date, the template as sent and in order, attendance type, court clerk profile, template check mode, status, the telemetry reference (FR-033a) and counts (hearings, not taken, done, not done). Each row MUST record the hearing id, its case ids, status, holding batch (NOT_TAKEN) and due time. No delegated-powers choice is taken or stored.
- **FR-025**: The answer MUST NOT wait for processing; the submit MUST NOT send hearing commands, read drafts or shared results, take an in-flight slot or consume events.

**Batch reads (support)**
- **FR-026**: `GET /batches/{bulkId}` MUST return the `bulkId`, creation time, submitter's user id, court centre id, hearing date, status, attendance, template check mode, the template's short codes in order, the taken and NOT_TAKEN counts, and per hearing its id, status, case ids, holding batch (NOT_TAKEN), last step (once 004 records one), failure code (when recorded) and last change. Unknown gives 404 `BATCH_NOT_FOUND`; malformed 400 `INVALID_REQUEST`.
- **FR-027**: `GET /batches` MUST take a required `court` (the court centre id) and optional `days` (1 to 90, default 30), and return the batches at that court created in that many days, newest first, with `bulkId`, creation time, submitter, hearing date, status and counts. A bad `court` or `days` gives 400 `INVALID_FILTER`.
- **FR-028**: The batch reads MUST NOT call a Common Platform API, MUST NOT be limited by the caller's placements and MUST NOT return defendant data, the clerk's name or prompt values. A batch read that the batch store cannot read, or cannot answer within its bound (a statement or idle timeout), answers 503 `DEPENDENCY_UNAVAILABLE`, as any batch store failure does (FR-030), and only then. A stored batch holding data the contract does not define (a template line with no `shortCode` string or a template that is not an array; an unknown status, step, attendance or template check mode; a missing status or template check mode; a null case id or a case id array that is not one-dimensional; a NOT_TAKEN row with no holding batch; a negative hearing or not-taken count, or more not taken than hearings) is corrupted, while a missing step means no step is recorded yet and a missing attendance reads as `NOT_PRESENT`: both reads answer 503 `BATCH_DATA_CORRUPTED`, never a 500 and never the data left out or mapped to other data, with the detail "The stored batch is corrupted and cannot be read: <reason>. Contact support with batch reference <reference>", where the reference is the batch's `batch_ref`, or its `bulkId` when none was generated (FR-033a), so a withheld `bulkId` is never shown; an ERROR line names the same reference and the column, and no stored value (dev team decision, 22 Dec 2026).

**Across the feature**
- **FR-029**: Every Common Platform call MUST be made as the submitter (`CJSCPPUID` unchanged, `CPPCLIENTCORRELATIONID` when sent), with timeouts; all are reads and may be retried within the search's bounds.
- **FR-030**: Other than the not-found and empty answers named above, a Common Platform API that gives no answer MUST give 503 `DEPENDENCY_UNAVAILABLE`; one that refuses the submitter, on any read but the profile read of FR-006, 403 `DEPENDENCY_ACCESS_DENIED`; any other failure 502 `DEPENDENCY_FAILED`; never 500 and never a pass (Principle IV).
- **FR-031**: Authorisation actions MUST come from method and path: `bulkresulting.submit-batch`, `bulkresulting.get-batch`, `bulkresulting.list-batches`, each pinned by a test. The interim rule is removed: `bulkresulting.submit-batch` needs the permission (FR-036a), and no rule admits the two batch reads until they are built (FR-036). The method-and-path mechanism (a GET mapping also serves HEAD, other methods on a mapped path get no action, and a caller's `CPP-ACTION` is never kept) is delivered ahead of this feature, with the guard of FR-031a; this feature adds only the three batch mappings. OPTIONS requests and paths under the authorisation filter's excluded path prefixes (`authz.http.exclude-path-prefixes`, `/actuator` and `/error` today) are passed through without an action and without the media-type check of FR-031a, as the authorisation filter does not authorise them.
- **FR-031a**: A request whose `Content-Type` carries an `application/vnd.` media type MUST be refused with 415, and one with such a media type in any part of any `Accept` header with 406, before authorisation runs, because the shared authorisation filter ranks a vendor media type above `CPP-ACTION` and would otherwise let the caller choose the action. Like the authorisation filter's 401 and 403, these answers may carry no `code` (FR-032). OPTIONS and the excluded path prefixes of FR-031 are not checked. The guard relies on running before the authorisation filter: `authz.http.filter-order` must not be set at or below `HIGHEST_PRECEDENCE`. Delivered ahead of this feature; it applies to the batch endpoints unchanged.
- **FR-032**: Every refusal the service answers MUST be an RFC 9457 problem detail with a `code` (the authorisation filter's own 401 and 403, and the media-type guard's 415 and 406 of FR-031a, may carry none); hearing refusals and `NO_HEARINGS_TAKEN` carry the hearing ids, template refusals the problems; none carries defendant data, exception text or a downstream body.
- **FR-033**: Log lines MUST carry only identifiers and non-identifying facts, never defendant names, dates of birth, URNs or account numbers, the submitter's user id, the clerk's name, a prompt value or a body.
- **FR-033a**: A `bulkId` equal to the submitter's user id or to a defendant id in the requested hearings MUST NOT be written to telemetry; such a batch gets a generated reference, from which neither can be recovered, used wherever its `bulkId` would be logged, here and by 004 to 007. This includes trace and metric data recorded for the service's own HTTP routes.
- **FR-034**: The batch store MUST be able to record a batch as REFUSED, which V1's batch status check does not admit, while keeping every batch already stored. Schema changes MUST be additive and forward-only (Principle VIII), adding only what this feature writes; the plan chooses the migration.
- **FR-035**: Requests, answers and problem details MUST follow `api-cp-crime-hearing-bulk-resulting` 0.4.0 (the release that removes `HEARING_DATE_OUT_OF_RANGE` from `POST /batches` and adds `BATCH_DATA_CORRUPTED` to the batch reads' 503). Met: 0.4.0 was released on 22 Dec 2026 and the service is built against it (T058, T075).

**Enabling the permission rule (User Story 7)**
- **FR-036a**: `bulkresulting.submit-batch` MUST be admitted only by a rule requiring "Bulk resulting for Enforcement", action "Home page link" (CRA-394), the same rule as search and config; no rule admits it for any identified caller. A caller without it gets the authorisation filter's 403 with no call made by the endpoint and nothing stored. While `bulkresulting.submit.enabled` is false, the default until FR-007 to FR-018 are built, a UI stub answers a permitted submit with 202 and takes and stores nothing.
- **FR-036**: Once the role and permission exist (CRA-394), the interim rule MUST be removed and the permission rule enabled for every action the service maps, the submit rule of FR-036a included, in one rule change with no code gate; every endpoint MUST then give 403 to an identified caller without "Bulk resulting for Enforcement", with no call made by the endpoint and nothing stored, except that the two batch reads MUST also admit members of the existing usersgroups group "Second Line Support" (no new role, no court scope).
- **FR-037**: With the permission rule enabled, a request made while usersgroups is unreachable MUST NOT be admitted. The authorisation filter then reads the caller as holding no group or permission and answers its own 403 on every endpoint, before the endpoint makes any call; the submit's 503 `AUTHORISATION_UNAVAILABLE` (FR-006) applies only to a caller the filter admitted. The hearing user interface shows that 403 as unauthorised access; a different answer would need a change to the shared authorisation filter, outside this feature.

### Key Entities

- **Batch submission**: one court centre, one hearing date, up to the batch size of hearings, one template, one attendance type.
- **Template line**: one result as single-hearing resulting would share it, without targets, line ids or dates; its index is fixed.
- **Batch**: one per `bulkId`. Statuses written here: IN_PROGRESS, REFUSED; later features roll up to COMPLETED, PARTIAL, FAILED.
- **Batch hearing row**: one per requested hearing. Statuses written here: PENDING (taken, due at once), NOT_TAKEN (with the holding batch).
- **Court clerk profile**: the submitter's user id and name; the only personal data this feature stores.
- **Bulk business type**: a rota business type reference data marks as bulk resulting (today `ENF`, `ENF_AUTO`).

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: 95% of valid 100-hearing submissions are answered in under 10 seconds when the Common Platform APIs answer normally.
- **SC-002**: Every refusal (400, 401, 403, 409 `BULK_ID_REUSED`, 422, 502, 503) leaves no batch, row or template stored and no hearing taken, except a 503 after the store's acknowledgement of the take was lost, which a resend with the same `bulkId` settles as a replay; a submission with no hearing taken leaves only its REFUSED batch and NOT_TAKEN rows.
- **SC-003**: Three simultaneous submits of the same 100 hearings: each hearing is taken by exactly one batch, and in each batch taken plus not taken equals 100.
- **SC-004**: Five replays of an accepted submission give one batch and five answers identical to the first.
- **SC-005**: Zero false refusals: the hearing user interface's lines for each bulk result other than AECB pass every check in `enforce`.
- **SC-006**: Every refusal code, dependency failure and new authorisation action is exercised by an automated test through the public interface, against the 0.4.0 contract (the release that removes `HEARING_DATE_OUT_OF_RANGE` from `POST /batches`). Met: every refusal body is read as its 0.4.0 variant and `BATCH_DATA_CORRUPTED` is exercised on both batch reads (T058, T075 to T077).
- **SC-007**: No log line in those tests contains personal data listed in FR-033; a withheld `bulkId` never appears in telemetry.
- **SC-008**: Once User Story 7 lands, tests show 403 from every endpoint for a caller without the permission (the batch reads admitting "Second Line Support"), and 403 from every endpoint while usersgroups is unreachable, with nothing called or stored.

## Assumptions

- Template check mode per environment: `enforce` everywhere; an environment may set `log-only` (dev team decision, 22 Dec 2026).
- Batch reads are for support: under the permission rule, holders of the permission and members of "Second Line Support", with no court scope.
- `days` up to 90 follows the proposed 90-day retention of batch data (not yet decided). SC-001's 10 seconds is a starting value for performance testing, done in the NFT environment. Until then CI bounds one 100-hearing submit with stubbed dependency latency at 5 s (`SubmitTimingIT`), and an informational p95 run on STE-42 follows the deploy of #37 (dev team decision, 22 Dec 2026). No business-rule validation of results at go-live.
- The user interface sends the court centre id of the court it searched; the request carries no search filter.
- A user holding only the bulk permission needs hearing's and listing's access rules to admit that permission; until then such a submit answers 403 `DEPENDENCY_ACCESS_DENIED`, and test users hold an existing resulting group.
- Until 004 is deployed a taken hearing stays PENDING and hidden from search, so the feature is not offered to users before 004 to 006.
- Stated difference from the solution design's search rules, to raise with the design owner: the design lets the submit's business-type check use the 5-minute listing-candidate cache; FR-009 reads listing fresh, so a session's business type changed since the search is caught (US2 sc 3).

## Dependencies and prerequisites

- **Slices**: 001 (on `main`); 002 before this (its reference-data list of bulk business types); 004 processes the PENDING rows and stops a batch with broken template links (004 FR-026a); 005 and 006 are not needed.
- **REST contract**: `api-cp-crime-hearing-bulk-resulting` 0.4.0 (the release that removes `HEARING_DATE_OUT_OF_RANGE` from `POST /batches`), released before the code (Principle I).
- **Release restriction and gates**: while the interim rule admits any identified caller, the service stays in the development test environments; it is promoted only after User Story 7. In each environment, search and submit are given to users only once a user holding only the bulk permission is shown to complete every search and submit read there; command dispatch is switched on only after 004's release gate (the bulk-only command and reconcile checks), and PENDING rows wait meanwhile.
- **Hearing, listing, usersgroups**: hearing's single-hearing query and listing's range search, whose access rules must admit the bulk permission (a permission check); usersgroups' logged-in user details, and the "Bulk resulting for Enforcement" permission (on a role chosen by administrators; non-selectable recommended) before User Story 7.
- **Reference data**: organisation unit by id; the bulk flag and filter on rota business types, live before deployment; result definitions by id and date; the notepad definition query; `BulkResulting` in each bulk result's group.
- **Parity fixtures**: synthetic lines from the hearing user interface's share-line builder for each bulk result other than AECB, every prompt type included, supplied by that team or captured once.
- **Consumer**: the bulk resulting component of the existing hearing user interface shows refusals on the warning screen and NOT_TAKEN hearings on "Results submitted", resends a submission answered 503 with the same `bulkId`, never a new one; it should not offer AECB.

## Out of scope

- AEC next-hearing slot booking: deferred to a later AEC slice.
- Saving drafts, attendance, sharing, per-hearing stamping and the batch roll-up (004 to 006); hearing's events (005); waits, give-up and reconcile (006); metrics beyond the `log-only` count, dashboards and alerts (007); search and `GET /config` (002).
- Business-rule validation of results (a later story) and result lines built by the service (parked); the purge of old batch data (once retention is decided).
- Any check of the user's court placements; any system-user route; changes to the Common Platform services; the user interface.
