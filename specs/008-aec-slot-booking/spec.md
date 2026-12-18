# Feature Specification: AEC next-hearing slot booking

**Feature Branch**: `008-aec-slot-booking`
**Created**: 2026-12-14
**Status**: Draft
**Input**: the Confluence page "Bulk resulting for enforcement: solution design" (https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203), version 0.34: AEC next hearing (picking the session, booking the next-hearing slot), what the service writes for each hearing (the AECB booking id), the reserve step, release, the SLOTS_UNAVAILABLE status and its failure codes, the AEC tests, dependencies and the AEC delivery slice; story CRA-416 and the AEC parts of CRA-397 and CRA-398; the courtscheduler bulk reservation in Jira LPT-2770 (CRA-468, CRA-469), a go-live dependency

This feature lets a batch carry the AECB result (adjourn to an enforcement court session). The submit names one session for the whole batch. After the 202, a background reserve step holds one next-hearing slot per taken hearing with one bulk reservation to courtscheduler. Each hearing whose slot is held then goes through the 004 pipeline with its own booking id in the next-hearing line. Hearings that get no slot become SLOTS_UNAVAILABLE ("Failed to share") and can be selected again. Constitution 1.2.0 (Principle V) lets the service make exactly three courtscheduler calls as its own system user, because courtscheduler admits only system users to them.

## Supersession

Specs 002 to 007 stay as written; where they say "deferred to a later AEC slice", this feature applies. It changes them as follows for a batch whose template has an AECB line (an AECB batch), and only where a row says so for every batch; otherwise they apply unchanged.

| Spec | Requirement | Changed by this feature |
|---|---|---|
| 002 | FR-013, FR-019, assumption on SLOTS_UNAVAILABLE | SLOTS_UNAVAILABLE sets `failedToShare` and counts as failed in failed-first ordering (FR-028) |
| 002, 003 | 002 FR-024, 003 FR-035 | Every batch: the contract is the release named in FR-030 |
| 003 | FR-003, FR-024 | `aecSession` is part of a submission's content and is recorded on the batch, with the reservation request (FR-007) |
| 003 | FR-013, FR-014, FR-017, FR-019 | AECB is accepted (FR-001, FR-003); FR-014's refusal applies only to other next-hearing lines. The check order is FR-005 |
| 003 | FR-020 | Taken rows of an AECB batch are PENDING at step `RESERVE` with no due time (FR-009) |
| 004 | FR-001 | A PENDING row at step `RESERVE` has no due time; the row poller never takes it |
| 004 | FR-008a | The reserve step's poller is under the same readiness, dispatch and shutdown rules (FR-010) |
| 004 | FR-014 | The roll-up also runs when the reserve step makes rows final (FR-012) |
| 004 | FR-036 | A share that hearing rejected because the session could not be checked is sent again in a new attempt (FR-020) |
| 004 | FR-025; contracts/consumed-apis.md (Draft line, Draft prompts, Relations, Reference data) | An AECB batch's draft takes the form of FR-019a to FR-019d |
| 005 | FR-012, FR-019 | A share's results-validation-failed from hearing's session check becomes SLOTS_UNAVAILABLE or a new share attempt (FR-020); FR-019's code list gains this feature's codes (FR-028) |
| 006 | FR-006, FR-008, FR-011, FR-015 | Reconcile also makes courtscheduler calls as the system user, under its run fencing: replays for recovery (FR-016) and releases (FR-024); a final row may still carry release work |
| 007 | FR-007, FR-024, alerts A1 and A8 | Reserve-step lines carry the batch reference, not a hearing id; new alerts and counts (FR-029) |

## User Scenarios & Testing *(mandatory)*

User Stories 1 to 3 are one increment: no AECB batch may be accepted before its slots can be held and carried into the share. Scenarios that depend on courtscheduler's or hearing's own behaviour (US2 scenario 8, US3 scenario 4) are integrated or performance tests; the rest run against stubs.

### User Story 1 - Submit an AECB batch with one session for every hearing (Priority: P1)

A legal adviser selects enforcement hearings, chooses AECB, picks one session in the bulk picker and presses "Continue and share results". The picker (the user interface, CRA-416) lists slot-based magistrates' sessions with at least as many free slots as hearings selected, plus every session that allows overbooking. The service checks the session and the next-hearing prompts and answers 202 at once.

**Why this priority**: AECB is in go-live scope; without it the user must adjourn each case individually. **Independent Test**: call `POST /batches` with an AECB template and a session, with the Common Platform and courtscheduler stubbed; check the answer, the stored batch, its reservation request and its rows.

**Acceptance Scenarios**:
1. **Given** three hearings, an AECB template whose next-hearing prompts are complete, and a session at a magistrates' court dated after the hearing date, **When** they are submitted, **Then** the answer is 202 with 3 taken. The batch stores the session and one reservation request: its id, the session, start time, duration and 3 slots. Each row is PENDING at step `RESERVE`, not yet due. No slot is reserved before the 202.
2. **Given** an AECB template with no session, or a session with a template that has no AECB, **Then** 400 `INVALID_REQUEST` and nothing is taken.
3. **Given** a session that courtscheduler does not return, that is inactive, not at a magistrates' court, dated before the earliest allowed date, or whose start time or duration differ from the request, **Then** 400 with that check's code (FR-004) and nothing is taken.
4. **Given** the next-hearing courthouse or date prompts do not match the session, or a required next-hearing prompt is missing, **Then** 400 `TEMPLATE_INVALID`, in every template check mode. A `bookingReference` value in the template is refused the same way.
5. **Given** a session at a magistrates' court other than the batch's court, **Then** it is accepted. No business-type check is made on the session.
6. **Given** one of five hearings is in flight in another batch, **Then** 4 are taken and the reservation asks for 4 slots. The NOT_TAKEN row never becomes SLOTS_UNAVAILABLE.
7. **Given** an accepted AECB batch, **When** it is resent with the same `bulkId` and content, **Then** the answer is the same 202 and the stored reservation request is unchanged. A resend with a different `aecSession` gives 409 `BULK_ID_REUSED`.

### User Story 2 - One bulk reservation holds a slot for each taken hearing (Priority: P1)

After the 202, the reserve step asks courtscheduler for as many slots in the session as hearings were taken, in one request. The hearings that get a slot go on to be resulted; the rest come back as "Failed to share".

**Why this priority**: the next hearing must carry a booking id, or listing cannot place it in the enforcement session. **Independent Test**: stub courtscheduler's bulk reservation to return every id, fewer ids, `SESSION_FULL`, errors and timeouts. Check each row's status, booking id and due time, the step and the batch roll-up.

**Acceptance Scenarios**:
1. **Given** 50 taken hearings and a session with 60 free slots, **When** the reserve step runs, **Then** one bulk reservation for 50 slots is made as the service's system user. Each hearing stores one distinct booking id, in the order the hearings were sent, and is due at once.
2. **Given** 50 taken hearings and 30 free slots, **Then** the first 30 hearings in the order sent get ids and go on. The other 20 become SLOTS_UNAVAILABLE (`NO_SLOT_AT_RESERVE`). The holds made are kept.
3. **Given** `SESSION_FULL`, **Then** every taken hearing becomes SLOTS_UNAVAILABLE (`NO_SLOT_AT_RESERVE`), the step is done, and the batch rolls up to FAILED.
4. **Given** the reservation times out, answers 5xx, 408 or 429, or fails before it was sent, **When** the retry is made, **Then** it carries the same request id and body. When it succeeds, the ids are applied as in scenario 1, with no slot held twice.
5. **Given** retryable failures continue past the retry budget, **Then** the hearings still at `RESERVE` become TECHNICAL_FAILURE (`RESERVE_UNCERTAIN`) and are alerted. Reconcile later replays the request and releases every id it returns (FR-016).
6. **Given** the instance running the reserve step stops while the call is in flight, or after courtscheduler answered and before the ids were stored, **Then** another instance resumes the step, replays the same request, receives the same ids and stores them once.
7. **Given** a reserve step whose claim was lost while its call was in flight, **When** its answer arrives, **Then** it stores nothing and releases nothing.
8. **Given** two AECB batches into the same session at the same time, on several instances, **Then** both reservations are made, and between them they hold no more slots than the session has free.

### User Story 3 - Each hearing's next hearing carries its own booking id (Priority: P1)

The pipeline of 004 saves and shares each hearing as usual. For an AECB batch, the hearing's booking id goes into every next-hearing line, and hearing checks the hold when the results are shared.

**Why this priority**: one booking id per hearing is what lets listing confirm the held slot for that hearing's next hearing. **Independent Test**: run a stored AECB row through the 004 pipeline with hearing stubbed. Check the saved draft, the share command and the outcome of each session-check answer.

**Acceptance Scenarios**:
1. **Given** a hearing with a stored booking id and three offences, **When** its draft is saved and shared, **Then** every AECB next-hearing line on every offence carries that booking id as `bookingReference`. This applies in the draft (on a line that is not deleted) and in the share.
2. **Given** hearing's session check at share finds the hold gone and the session full, **Then** the row becomes SLOTS_UNAVAILABLE (`SESSION_LOST_AT_SHARE`) and the draft is left in place.
3. **Given** hearing reports that the session could not be checked, **Then** the share is sent again in a new attempt with the row's back-off. When the budget is spent, the row becomes TECHNICAL_FAILURE (`SESSION_CHECK_UNAVAILABLE`).
4. **Given** a hearing's hold expired overnight and the session still has room, **When** it is shared, **Then** hearing re-holds it under the same id and the share succeeds.

### User Story 4 - Slots not used are given back (Priority: P2)

A hearing that bulk will not result does not keep its slot: the service releases the booking id once the hearing's outcome is final and its draft does not carry the id.

**Why this priority**: a slot held for a hearing that bulk will not result blocks a real case until the purge. **Independent Test**: drive rows to each final status before and after their draft is saved, and stop the instance around the release call. Check which booking ids are released, that each is released at least once, and that a failed release changes no status.

**Acceptance Scenarios**:
1. **Given** a hearing with a booking id becomes NOT_ELIGIBLE, DRAFT_IN_PROGRESS, SHARED_ELSEWHERE or TECHNICAL_FAILURE before its draft is saved, **Then** its booking id is released.
2. **Given** a hearing parked as CONFLICT_PENDING at save, **Then** its hold is kept while parked. **When** reconcile settles it as CONFLICT or SHARED_ELSEWHERE, **then** its booking id is released.
3. **Given** a hearing whose saved draft carries the booking id (UNCONFIRMED, NOT_SHARED, CONFLICT after a share, or SLOTS_UNAVAILABLE at share), **Then** the hold is kept.
4. **Given** a release fails, or the instance stops just before or after the release call, **Then** the hearing's status is unchanged and the release is made again until its attempts are spent. A release still failing then is counted and alerted.

### Edge Cases

- A session that allows overbooking: enforcement sessions do not allow it, so picking one is a user error (business-confirmed, 14 Dec 2026). The service relies on neither behaviour: it applies whatever ids courtscheduler returns (FR-012), so the batch either goes ahead in full or partly, or gets `NO_SLOT_AT_RESERVE`.
- A session withdrawn between the submit and the reserve step: if courtscheduler answers with a code that names the session as unknown or inactive, the hearings become SLOTS_UNAVAILABLE (`SESSION_GONE_AT_RESERVE`) with a non-paging alert. Without such a code, the answer is a defect (FR-017). A withdrawn session is a business outcome, not a fault, so nobody is paged (business-confirmed, 14 Dec 2026).
- A replay returns ids whose holds were purged in the meantime: they are stored like fresh ids. Hearing's session check at share re-holds them if the session has room; otherwise US3 scenario 2 applies.
- The same request sent twice at once (a retry reaching courtscheduler while the first is still running): courtscheduler's concern. Whatever ids come back, only the claim holder's write is stored; a 5xx is retried (FR-015) and `REQUEST_ID_REUSED` is a defect (FR-017).
- A hearing reselected after SLOTS_UNAVAILABLE comes in a new batch, with a new reservation request. If a leftover draft carries the old id, hearing releases that id when the new draft is saved without it.
- AECB together with other bulk results in one template: accepted, and every hearing still gets one booking id.
- A submit whose every hearing is NOT_TAKEN: 409 `NO_HEARINGS_TAKEN`, as in 003, and no reservation request is stored.

## Requirements *(mandatory)*

### Functional Requirements

**Submit (US1)**
- **FR-001**: Once this feature is deployed, AECB MUST be accepted; 003 FR-014's refusal of AECB is retired, with no setting to restore it. No service setting gates it: AECB is not tested until LPT-2770 Part A is delivered, and in production no user holds the bulk resulting permission until the functionality is ready. In an environment without Part A, an AECB batch's reservation is refused and its hearings become TECHNICAL_FAILURE (`RESERVE_REJECTED`) and are alerted (FR-017); nothing is shared without a slot.
- **FR-002**: `POST /batches` MUST accept an optional `aecSession` (court schedule id, hearing start time, duration). It MUST be present when the template has a line whose result's short code is AECB, and absent otherwise; else 400 `INVALID_REQUEST`.
- **FR-003**: An AECB line and its next-hearing child (NHMC) MUST pass 003 FR-013. The child is exempt from the `BulkResulting` group check only as AECB's child, and FR-015's structure checks apply to it. Any other next-hearing line (NHMC on its own, NHCC, NHCCS, NEXH or AEC) MUST get 400 `AECB_NOT_SUPPORTED` with a `NEXT_HEARING_RESULT` problem, as 003 FR-014 says.
- **FR-004**: Before taking any hearing, the service MUST read the session from courtscheduler by its id, as its own system user. It MUST refuse with 400, in this order and each with its own code: a session not returned (`SESSION_NOT_FOUND`); inactive (`SESSION_INACTIVE`); not at a magistrates' court (`SESSION_NOT_MAGISTRATES`); dated before the later of today and the day after the hearing date (`SESSION_DATE_NOT_ALLOWED`); or a start time or duration that differ from `aecSession` (`SESSION_TIME_MISMATCH`). "Today" is the date in the UK. The session MAY be at any magistrates' court; its business type MUST NOT be checked.
- **FR-005**: The order of checks MUST be: FR-002 with the checks that need no Common Platform call (003 FR-002 to FR-004); then the submitter, court and hearing checks (003 FR-006 to FR-011); then the session (FR-004); then the template, with FR-003 and FR-006 inside `TEMPLATE_INVALID` or `AECB_NOT_SUPPORTED` as 003 FR-019 orders them. The first refusal decides the answer.
- **FR-006**: In every template check mode, the next-hearing prompts courts need (hearing type, courthouse, estimated duration and date) MUST be present, and the courthouse and date MUST match the session; else 400 `TEMPLATE_INVALID`. A `bookingReference` value in the template MUST be refused the same way.
- **FR-007**: A session read that gets no answer MUST give 503 `DEPENDENCY_UNAVAILABLE`. "No answer" means a connect failure, timeout, 408, 429, 503 or 504 after the read retries 003 FR-029 allows. A refusal of the system user (401 or 403), or any other failure, MUST give 502 `DEPENDENCY_FAILED` and be alerted, never 403 to the user. Nothing is taken.
- **FR-008**: When the submit takes at least one hearing, the same change MUST store one reservation request for the batch, and MUST NOT change it afterwards. The request holds a request id generated once, the session's court schedule id, start time and duration, and the number of taken hearings. A replay of the submit (003 FR-003) MUST NOT create another.
- **FR-009**: Taken rows of an AECB batch MUST be PENDING at step `RESERVE` with no due time, and the batch's reserve step MUST be due at once. NOT_TAKEN rows MUST NOT count towards the reservation, and the reserve step MUST NOT change them. No slot is reserved before the 202.

**Reserve step (US2)**
- **FR-010**: Each batch's reserve step MUST be claimed with an expiring claim, as rows are (004). It is run by its own poller on its own bounded executor (2 runs per instance to start), under 004 FR-008a's readiness, dispatch and shutdown rules, and takes no in-flight slot. The claim's expiry MUST exceed the reservation timeout (FR-027) plus a margin; start-up MUST fail otherwise.
- **FR-011**: The reserve step MUST make one bulk reservation, `POST /unconfirmedBookings/bulk` as LPT-2770's published contract defines it, as the service's system user. It sends the stored request: request id, court schedule id, hearing start time, duration and number of slots. It reads the booking ids from the answer. Every retry MUST send the same request id and body.
- **FR-012**: Every final outcome of the reserve step MUST be stored in one change, valid only while the step's claim is held. That change sets each hearing's status and failure code, marks the step done, records recovery work where FR-016 needs it, and recomputes the batch roll-up (004 FR-014). When the reservation returns booking ids, the change MUST also give each id to one taken hearing, in the order the hearings were sent. Those hearings are due at once, and every hearing left without an id becomes SLOTS_UNAVAILABLE (`NO_SLOT_AT_RESERVE`). The ids MAY arrive in any order.
- **FR-013**: `SESSION_FULL` MUST make every hearing at `RESERVE` SLOTS_UNAVAILABLE (`NO_SLOT_AT_RESERVE`).
- **FR-014**: A worker that no longer holds the step's claim when its answer arrives MUST store nothing, and MUST NOT release the ids it received: another worker's replay holds the same ids.
- **FR-015**: These MUST be retried with the same request and the row back-off (5 s doubling to 2 min): a timeout, a connect failure, a failure before the request was sent, 5xx, 408 or 429. The retry budget is 15 minutes from the first such failure; that time is stored on the batch and the budget is a start-up setting.
- **FR-016**: When the retry budget is spent, the hearings at `RESERVE` MUST become TECHNICAL_FAILURE (`RESERVE_UNCERTAIN`) and be alerted, and the batch MUST record recovery work. Reconcile MUST then replay the stored request until it gets a final answer, within a recovery window (a start-up setting, 24 hours to start, which must stay inside courtscheduler's retention of a request id). When the answer names booking ids, they MUST be recorded as release work before any release (FR-024). `SESSION_FULL` or a defect (FR-017) ends recovery with nothing to release. When the window ends without a final answer, recovery MUST stop and be alerted, and courtscheduler's purge clears any holds. No replay is made after the window.
- **FR-017**: These MUST make the hearings at `RESERVE` TECHNICAL_FAILURE (`RESERVE_REJECTED`), with no retry, and be alerted: `REQUEST_ID_REUSED`; 400; 401 or 403; any other 4xx (404, 409 and 415 included); any 422 code other than those FR-013 and FR-018 name; or a successful answer with no ids, a repeated id, an id that is not a UUID, or more ids than slots requested. Ids in a malformed answer MUST NOT be released, because the answer cannot be trusted to name the holds; courtscheduler's purge clears them.
- **FR-018**: A 422 code from the published contract that names the session as unknown or inactive MUST make the hearings at `RESERVE` SLOTS_UNAVAILABLE (`SESSION_GONE_AT_RESERVE`), with a non-paging alert (see Edge Cases).

**Pipeline (US3)**
- **FR-019**: A row's booking id MUST be written as `bookingReference` on every AECB next-hearing line of every offence, both in the saved draft (on a line that is not deleted) and in the share. Replayed booking ids MUST be treated exactly as first-time ids.
- **FR-019a**: In the saved draft, a prompt's value MUST be typed as the hearing user interface reads a stored string (`deserializeDraftResultPromptValue`). BOOLEAN and YESBOX become a JSON boolean (`"true"` is true, anything else false). DURATION becomes a list of `{label: unit, value: number}`, read from `"n UNIT n UNIT …"`. FIXLM and FIXLOM become the list split on `###`. Every other type stays the template's string. A BOOLEAN written as a string is refused by Manage Hearing.
- **FR-019b**: A template prompt of a one-of MUST be written inside one prompt `{type: "ONEOF", label, promptId, promptRef}`. 004 reads reference data's notepad parse, the answer Manage Hearing builds its form from, so the wrapper comes from the same source: the prompt choice whose `componentType` is `ONEOF` (AECB's `defendantExcusedAttendanceAtNextHearing`) gives the wrapper's label, id (`code`) and reference, its `children` are the alternatives, and the `value` is the chosen child, written as FR-019a says. Until this slice, 004 refuses a template prompt of a `ONEOF` choice as undraftable (TEMPLATE_LINK, `failure=one-of-prompt`). A definition with more than one one-of choice is refused as undraftable (TEMPLATE_LINK) until one is needed; AECB has one.
- **FR-019c**: A child line's relation MUST take its `ruleType` from the parent's notepad answer, `childResultDefinitions[]` (`code` = the child's definition, `ruleType`), the same answer 004 already reads for the save (NHMC under AECB is `mandatory`). Relations list every parent line before any child line, as Manage Hearing writes them. A line MUST be written `valid: false` while a prompt its definition requires has no value, and `valid: true` otherwise. An unfilled NHMC written `true` lets Manage Hearing share an adjournment with no next hearing.
- **FR-019d**: The next-hearing prompts that come from the session and the booking (FR-006, FR-019) MUST be written with the types Manage Hearing writes for them, not reference data's types: hearing date DATE, time TIME, courthouse NAMEADDRESS, courtroom HCROOM, hearing type FIXL, estimated duration DURATION, `bookingReference` HIDDEN. The plan MUST take the exact prompt form from a draft Manage Hearing saved with the next hearing filled in.
- **FR-020**: A results-validation-failed from the share whose evaluated rules include the session check MUST make the row SLOTS_UNAVAILABLE (`SESSION_LOST_AT_SHARE`), with the draft left in place, unless hearing reports that the session could not be checked. That case is told apart by hearing's dedicated code once O61 delivers it, and until then by the message hearing sends, read when the event arrives; only the classification is kept, never the message. The row is then sent again in a new share attempt, with a new correlation id and the row back-off, within the row's retry budget. When the budget is spent, the row becomes TECHNICAL_FAILURE (`SESSION_CHECK_UNAVAILABLE`). A late event for an earlier attempt is ignored. Any other results-validation-failed stays VALIDATION_FAILED (005 FR-012).

**Release (US4)**
- **FR-021**: When a hearing with a booking id becomes final before its draft is saved (NOT_ELIGIBLE, DRAFT_IN_PROGRESS, SHARED_ELSEWHERE or TECHNICAL_FAILURE), that id MUST be released.
- **FR-022**: A hold MUST be kept while a save is parked or its outcome is unknown, and whenever the saved draft carries the id.
- **FR-023**: When reconcile settles a row parked at save as CONFLICT or SHARED_ELSEWHERE, its id MUST be released.
- **FR-024**: A release MUST be recorded as release work in the same change as the row's final status (or, for FR-016, as the replayed ids). It is then made as one courtscheduler release call, as the service's system user, outside any transaction. It MUST be retried with the row back-off for up to 5 attempts, a start-up setting. Release work survives a restart and is made at least once. A release still failing then MUST be counted and alerted; courtscheduler's purge clears the hold. A release never changes a hearing's status.

**Across the feature**
- **FR-025**: Only the three courtscheduler calls of FR-004, FR-011 and FR-024 (with their replays) MAY use the system user (constitution 1.2.0, Principle V). Every other Common Platform call stays as the submitter.
- **FR-026**: For each reservation and release, who asked MUST be traceable from the batch store (the batch's stored submitter, with the batch's reference on the call's log line), never by the submitter's user id in an application log line (Principle VII, 003 FR-033).
- **FR-027**: The courtscheduler client MUST have connect and read timeouts. The reservation's read timeout is a start-up setting, 60 seconds to start, for performance testing to tune.
- **FR-028**: SLOTS_UNAVAILABLE MUST be a final, not-done status with failure code `NO_SLOT_AT_RESERVE`, `SESSION_GONE_AT_RESERVE` or `SESSION_LOST_AT_SHARE`. It sets "Failed to share" and counts as failed in failed-first ordering. This feature's TECHNICAL_FAILURE codes are `RESERVE_UNCERTAIN`, `RESERVE_REJECTED` and `SESSION_CHECK_UNAVAILABLE`.
- **FR-029**: Telemetry MUST add the reserve step's outcome per batch (all held, partial, full, gone, rejected or uncertain) and its duration. It MUST count `NO_SLOT_AT_RESERVE`, `SESSION_LOST_AT_SHARE`, `RESERVE_UNCERTAIN`, `RESERVE_REJECTED`, recovery outcomes and failed releases. It MUST alert: TECHNICAL_FAILURE from the reserve step (with 007 A1); a reserve step due for more than 10 minutes (with 007 A8); and, without paging, `SESSION_GONE_AT_RESERVE`, recovery stopped at the end of the window, and failed releases. Reserve-step log lines carry the batch reference and no hearing id; no line carries a booking id with defendant data (003 FR-033).
- **FR-030**: Requests, answers and problem details MUST follow the `api-cp-crime-hearing-bulk-resulting` release that adds `aecSession`, the session refusal codes of FR-004 and SLOTS_UNAVAILABLE, and keeps `AECB_NOT_SUPPORTED` for the other next-hearing lines of FR-003. Schema changes MUST be additive and forward-only (Principle VIII); the plan chooses the migration.

### Key Entities

- **AEC session**: one court schedule for the whole batch (id, start time and duration), checked at submit.
- **Reservation request**: one per AECB batch, stored at submit, never changed, and replayed as is. It holds the request id, court schedule id, start time, duration and number of slots.
- **Reserve step**: per AECB batch, due and then done. It records its claim, the time of the first retryable failure, and its recovery work and window.
- **Booking id**: one per taken hearing, from the reservation. It is carried into the draft and share, and released when FR-021, FR-023 or FR-016 says.
- **Release work**: a booking id to release, with its attempts; it survives a restart.
- **Hearing row**: adds step `RESERVE`, the booking id, and status SLOTS_UNAVAILABLE with its failure codes.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: 100 AECB hearings into one session with room: every hearing gets its own booking id and its next hearing in that session, and the session's free slots fall by exactly 100.
- **SC-002**: Three batches of 100 into three sessions at once, and two batches into one session at once on several instances: no session that does not allow overbooking holds more than its slots from bulk reservations.
- **SC-003**: Stopping the reserve step's instance at any point (before the call, during it, or between courtscheduler's answer and the stored ids) leaves each hearing with at most one booking id and no slot held twice.
- **SC-004**: Every reserve-step outcome of FR-012 to FR-018, the share outcomes of FR-020, and every release case of FR-021 to FR-024 (including a stop just before and just after the release call) are exercised by an automated test, through the public interface or the courtscheduler and hearing stubs.
- **SC-005**: In performance testing, 95% of 100-slot reservations are answered within 10 seconds (a starting value), well inside the reservation timeout.
- **SC-006**: No courtscheduler call is made as the submitter, and no other Common Platform call is made as the system user, in any test.
- **SC-007**: For the same hearing and the same prompt choices, an AECB draft built by the service equals the draft Manage Hearing saves, field for field, with line ids, `version` and the letter case of `shortCode` and `originalText` set aside. Manage Hearing loads it with "Save and continue" unavailable until the next hearing is complete, and its share links each AECB to its next hearing per offence.

## Assumptions

- AECB is used only where LPT-2770 Part A is live: test environments by instruction to testers, production because no user holds the bulk resulting permission until the functionality is ready. There is no fallback to one reservation per hearing, and the service keeps no per-session lock: courtscheduler's bulk reservation is safe under concurrent calls.
- Courtscheduler keeps a request id for days or longer, beyond the reserve step's retry budget and reconcile's recovery window.
- No upper limit on slots per reservation is needed beyond the batch size (100). `SESSION_FULL` carries no free-slot count, and none is needed.
- Holds last until courtscheduler's purge after their date, so a batch is saved and shared on the day it is submitted. A hold lost overnight is re-held at share if the session has room.
- The AECB next-hearing child (NHMC) cannot be given the `BulkResulting` group: it is the general next-hearing result used outside bulk. So FR-003 exempts it from the group check only as AECB's child (business-confirmed, 14 Dec 2026).

## Dependencies and prerequisites

- **Courtscheduler bulk reservation** (LPT-2770 Part A, CRA-468): a go-live dependency, with its contract published for the ticket's request and answer (route, media type, request fields and booking-id list). Whether a bulk reservation can race a single reservation or a share-time re-hold, and how a request id sent again while its first call is still running is handled, are courtscheduler's concern, not this feature's. Also required of courtscheduler:
  - a 422 code for an unknown or inactive session (FR-018).
- **Session search by free slots** (LPT-2770 Part B, CRA-469): for the picker. Only slot-based sessions with at least the asked number of free slots are returned (unconfirmed holds count as taken), plus every session that allows overbooking, with totals and pages counted after the filter. Listing's route that the hearing user interface uses must pass `minAvailableSlots` through.
- **Hearing**: a dedicated code when its session check could not reach courtscheduler (open item O61); until then, the classification of FR-020.
- **System user**: the service's system user is in courtscheduler's `SYSTEM_USERS` in every environment (CRA-434).
- **Reference data**: the bulk adjournment result AECB, with its next-hearing child, in every environment.
- **Draft form evidence**: `specs/004-hearing-pipeline/draft-spike/` (second round): Manage Hearing's own AECB draft, a service-built one that loaded and shared, and the reference data read (18 Dec 2026, STE-42).
- **Session set-up**: enforcement sessions are slot based, do not allow overbooking, and are sized by listing.
- **Listing and progression**: next hearings are listed into the held slot by booking id (reserve-a-slot, live since 26.37 and available in every target environment).
- **REST contract**: the `api-cp-crime-hearing-bulk-resulting` release of FR-030, released before the code (Principle I).
- **Slices**: 003 to 007 before this feature; constitution 1.2.0.
- **Consumer**: the bulk resulting component of the hearing user interface offers AECB with the session picker (CRA-416) and sends `aecSession`.

## Out of scope

- The session picker and any user interface (CRA-416).
- Changes to courtscheduler, listing, hearing or progression; Crown Court next hearings; next-hearing results other than AECB's child.
- Any system-user call other than the three of FR-025.
- The purge of old batch data (once retention is decided).
