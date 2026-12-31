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
| 003 | FR-001 to FR-004, FR-024 | AECB requires `aecSession` and accepts up to 100 hearings within the configured limit (FR-002). The session counts towards replay identity. The original order and immutable reservation request are stored at submit (FR-008). |
| 003 | FR-029 | Only the courtscheduler calls listed in FR-025 use the system user. |
| 003 | FR-013 to FR-017, FR-019 | Every batch must pass the AECB identity check in FR-003 in every mode. AECB and its NHMC child are supported. A template with an AECB line must also pass FR-003a and the `TEMPLATE_LINK` check in every mode. FR-014's refusal applies only to unsupported next-hearing lines, also when the definitions cannot be read (FR-003). FR-005 sets the check order. |
| 003 | FR-015 | Every batch: the `PROMPT_VALUE` check compares a duration's units with reference data's labels ignoring case (FR-006) |
| 003 | FR-020 | Taken rows of an AECB batch are PENDING at step `RESERVE` with no due time (FR-009) |
| 004 | FR-001 | A PENDING row at step `RESERVE` has no due time; the row poller never takes it |
| 004 | FR-008a | The reserve step's poller is under the same readiness, dispatch and shutdown rules (FR-010) |
| 004 | FR-014 | The roll-up also runs when the reserve step makes rows final (FR-012) |
| 004 | FR-036 | A share that hearing rejected because the session could not be checked is sent again in a new attempt (FR-020) |
| 004 | FR-025; contracts/consumed-apis.md (Draft line, Draft prompts, Relations, Reference data) | An AECB batch's draft takes the form of FR-019a to FR-019d |
| 005 | FR-012, FR-019 | A share's results-validation-failed from hearing's session check becomes SLOTS_UNAVAILABLE or a new share attempt (FR-020); FR-019's code list gains this feature's codes (FR-028) |
| 006 | FR-006, FR-008, FR-011, FR-015 | Reconcile also makes courtscheduler calls as the system user, under its run fencing, but only to replay a reservation for recovery (FR-016). It records release work and never sends a release (FR-024). A final row may still carry release work |
| 007 | FR-007, FR-024, alerts A1 and A8 | Reserve-step lines carry the batch reference, not a hearing id; new alerts and counts (FR-029) |

## User Scenarios & Testing *(mandatory)*

User Stories 1 to 3 are one increment: no AECB batch may be accepted before its slots can be held and carried into the share. Scenarios that depend on courtscheduler's or hearing's own behaviour (US2 scenarios 8 and 12, US3 scenario 4) are integrated or performance tests; the rest run against stubs.

### User Story 1 - Submit an AECB batch with one session for every hearing (Priority: P1)

A legal adviser selects enforcement hearings, chooses AECB, picks one session in the bulk picker and presses "Continue and share results". The picker (the user interface, CRA-416) lists slot-based magistrates' sessions with at least as many free slots as hearings selected, plus slot-based magistrates' sessions that allow overbooking. The service checks the session and the next-hearing prompts and answers 202 at once.

**Why this priority**: AECB is in go-live scope; without it the user must adjourn each case individually. **Independent Test**: call `POST /batches` with an AECB template and a session, with the Common Platform and courtscheduler stubbed; check the answer, the stored batch, its reservation request and its rows.

**Acceptance Scenarios**:
1. **Given** three hearings, an AECB template whose next-hearing prompts are complete, and a session at a magistrates' court dated after the hearing date, **When** they are submitted, **Then** the answer is 202 with 3 taken. The batch stores the session and one reservation request: its id, the session, start time and 3 slots. Each row is PENDING at step `RESERVE`, not yet due. No slot is reserved before the 202.
2. **Given** an AECB template with no session, or a session with a template that has no AECB, **Then** 400 `INVALID_REQUEST` and nothing is taken.
3. **Given** a missing, non-magistrates or duration-based session, a session dated before the earliest allowed date, or a hearing start before the session opens, at or after its end, or on a different UTC date, **Then** the answer is 400 with the first applicable session code (FR-004) and nothing is taken. An inactive session gives `SESSION_NOT_FOUND`, because courtscheduler's lookup does not return it.
4. **Given** a missing required NHMC prompt or a courthouse, date or time that disagrees with the selection, **Then** the answer is 400 `TEMPLATE_INVALID` in every template check mode. Supplying `bookingReference` or `existingHearingId` in the template fails the same way.
5. **Given** a session at a magistrates' court other than the batch's court, **Then** it is accepted. No business-type check is made on the session.
6. **Given** one of five hearings is in flight in another batch, **Then** 4 are taken and the reservation asks for 4 slots. The NOT_TAKEN row never becomes SLOTS_UNAVAILABLE.
7. **Given** an accepted AECB batch, **When** the same user resends the same content and `bulkId` with the hearing ids reordered, **Then** the original 202, reservation request and allocation priority are unchanged. Changing any `aecSession` value gives 409 `BULK_ID_REUSED`.
8. **Given** a configured limit above 100, **When** 101 hearings are submitted with AECB, **Then** 400 `BATCH_SIZE_EXCEEDED` and no reservation. With a limit of 50, the same applies to 51. With a limit of 100 or higher, 100 taken hearings require one request for 100 slots.
9. **Given** an NHMC estimated duration of `20 MINUTES` or `1 DAYS`, and reference data whose unit labels are `Minutes` and `Days`, **Then** it passes in every mode, `enforce` included, whatever the session's length. One that is missing, zero or unreadable gives 400 `TEMPLATE_INVALID` in every mode. An `aecSession` that carries a `duration` gives 400 `INVALID_REQUEST`, as any undeclared property does.
10. **Given** a session from 10:00 to 13:00 with no hourly options in the session lookup, **When** the clerk selects 10:00 or 11:00, **Then** either start passes and the reservation uses the selected time. A start of 09:59 or 13:00 gives 400 `SESSION_TIME_MISMATCH`.
11. **Given** a line sent as TEXT whose definition on the hearing date is AECB and no `aecSession`, **Then** the template check returns 400 `TEMPLATE_INVALID` with `LINE_FIELD` on `shortCode` in `enforce`, `log-only` and `off`. The reverse mismatch (sent AECB, defined TEXT, valid session and NHMC child supplied) fails the same way, never as `AECB_NOT_SUPPORTED`. Neither submission takes hearings or reserves slots.
12. **Given** a session whose court name in courtscheduler is spelt differently from reference data, **When** the NHMC courthouse is reference data's name for the session's OU code, **Then** the courthouse check passes. The name of a different court gives 400 `TEMPLATE_INVALID` in every mode.
13. **Given** an AECB line and a valid session, **When** the line has no child, links to a line that is not in the template or is not a next-hearing line, links to two NHMC lines, or links to an NHMC line that another line also links to, **Then** the answer is 400 `TEMPLATE_INVALID` in `enforce`, `log-only` and `off`. No hearing is taken and no slot is reserved.
14. **Given** a template with two AECB lines, each linked to an NHMC line of its own, **Then** the answer is 400 `TEMPLATE_INVALID` in `enforce`, `log-only` and `off`, with a `STRUCTURE` problem on the second AECB line's `resultDefinitionId`. No hearing is taken and no slot is reserved.
15. **Given** an NHMC line that no line links to, or that is linked only from a line that is not AECB, **Then** the answer is 400 `AECB_NOT_SUPPORTED` in every mode, even when an AECB line in the same template has no child.
16. **Given** an AECB line linked to a line sent as NHMC whose definition is NEXH, or sent as NEXH whose definition is NHMC, **Then** the answer is 400 `TEMPLATE_INVALID` in every mode. This feature's checks report only `LINE_FIELD` on `shortCode` for that child; in `enforce`, 003 FR-015's checks may add others.
17. **Given** the result definitions cannot be read, **When** a template with an AECB line and its NHMC child is submitted, **Then** the answer is the read failure's (503 `DEPENDENCY_UNAVAILABLE` when reference data gives no answer), not 400. With a line sent as NEXH, or as NHMC that no AECB line links to, it is 400 `AECB_NOT_SUPPORTED`.

### User Story 2 - One bulk reservation holds a slot for each taken hearing (Priority: P1)

After the 202, the reserve step asks courtscheduler for as many slots in the session as hearings were taken, in one request. The hearings that get a slot go on to be resulted; the rest come back as "Failed to share".

**Why this priority**: the next hearing must carry a booking id, or listing cannot place it in the enforcement session. **Independent Test**: stub courtscheduler's bulk reservation to return every id, fewer ids, `SESSION_FULL`, errors and timeouts. Check each row's status, booking id and due time, the step and the batch roll-up.

**Acceptance Scenarios**:
1. **Given** 50 taken hearings and a session with 60 free slots, **When** the reserve step runs, **Then** one bulk reservation for 50 slots is made as the service's system user. The 200 response includes `_metadata` alongside `bookingIds`. Each hearing stores one distinct booking id, in the order the hearings were sent, and is due at once.
2. **Given** 50 taken hearings and 30 free slots, **Then** the first 30 hearings in the order sent get ids and go on. The other 20 become SLOTS_UNAVAILABLE (`NO_SLOT_AT_RESERVE`). The holds made are kept.
3. **Given** `SESSION_FULL`, **Then** every taken hearing becomes SLOTS_UNAVAILABLE (`NO_SLOT_AT_RESERVE`), the step is done, and the batch rolls up to FAILED.
4. **Given** the reservation times out, answers 5xx, 408 or 429, fails before it was sent, or loses its connection after it was sent, **When** the retry is made, **Then** it carries the same request id and body. When it succeeds, the ids are applied as in scenario 1, with no slot held twice.
5. **Given** retryable failures continue past the retry budget, **Then** the hearings still at `RESERVE` become TECHNICAL_FAILURE (`RESERVE_UNCERTAIN`) and are alerted. Reconcile later replays the request, and every id it returns is released (FR-016, FR-024).
6. **Given** the instance running the reserve step stops while the call is in flight, or after courtscheduler answered and before the ids were stored, **Then** another instance resumes the step, replays the same request, receives the same ids and stores them once.
7. **Given** a reserve step whose claim was lost while its call was in flight, **When** its answer arrives, **Then** it stores nothing and releases nothing.
8. **Given** two AECB batches competing for the same session on several instances, **Then** the combined grants respect the session's capacity unless it allows overbooking.
9. **Given** a session withdrawn after acceptance, **When** courtscheduler returns 422 `{"error":"SESSION_NOT_AVAILABLE"}`, **Then** the waiting hearings become SLOTS_UNAVAILABLE (`SESSION_GONE_AT_RESERVE`) and a non-paging alert is raised.
10. **Given** 422 with `error` equal to `SESSION_NOT_SUPPORTED`, `REQUEST_ID_REUSED` or an unknown value, or a body containing only `code`, **Then** the reserve step fails with `RESERVE_REJECTED` without retry.
11. **Given** an uncertain request in recovery, **When** replay returns ids, **Then** record them for release even if the original holds were released or expired, or the replay created fresh holds after an earlier refusal. No hearing is restarted. A terminal refusal ends recovery with no release.
12. **Given** a bulk hold racing a single reservation for the last slots in a session without overbooking, **Then** their combined grants cannot exceed the available slots.
13. **Given** hearings C, A, B in that order, with A not taken, **When** a replay lists B first and only one slot is granted, **Then** C gets the id, B gets `NO_SLOT_AT_RESERVE` and A remains NOT_TAKEN.

### User Story 3 - Each hearing's next hearing carries its own booking id (Priority: P1)

The pipeline of 004 saves and shares each hearing as usual. For an AECB batch, the hearing's booking id goes into every next-hearing line, and hearing checks the hold when the results are shared.

**Why this priority**: one booking id per hearing is what lets listing confirm the held slot for that hearing's next hearing. **Independent Test**: run a stored AECB row through the 004 pipeline with hearing stubbed. Check the saved draft, the share command and the outcome of each session-check answer.

**Acceptance Scenarios**:
1. **Given** a hearing with a stored booking id and three offences, **When** its draft is saved and shared, **Then** the AECB next-hearing line on every offence carries that booking id as `bookingReference`. This applies in the draft (on a line that is not deleted) and in the share.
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

- Courtscheduler grants all requested slots when the session allows overbooking. Enforcement sessions are expected to disallow it. The service applies the returned ids in either case (FR-012).
- If the session is withdrawn after acceptance, 422 `SESSION_NOT_AVAILABLE` follows FR-018. This is a business outcome with a non-paging alert (business-confirmed, 14 Dec 2026).
- A successful replay returns the original ids in grant order, even if released, confirmed or expired. It does not renew holds. During normal processing, hearing checks the booking at share and can re-hold an expired booking if capacity remains. Recovery after `RESERVE_UNCERTAIN` only releases ids (FR-016).
- Concurrent identical requests can grant only once. Only the current claim holder may apply the answer. Refusals are not retained, so a later replay after a lost refusal can create a new grant. Do not retry a known terminal refusal.
- A hearing reselected after SLOTS_UNAVAILABLE comes in a new batch, with a new reservation request. If a leftover draft carries the old id, hearing releases that id when the new draft is saved without it.
- One AECB line together with other bulk results in one template: accepted, and every hearing still gets one booking id.
- A submit whose every hearing is NOT_TAKEN: 409 `NO_HEARINGS_TAKEN`, as in 003, and no reservation request is stored.

## Requirements *(mandatory)*

### Functional Requirements

**Submit (US1)**
- **FR-001**: Once this feature is deployed, AECB MUST be accepted; 003 FR-014's refusal of AECB is retired, with no setting to restore it. No service setting gates it: AECB is not tested until LPT-2770 Part A is delivered, and in production no user holds the bulk resulting permission until the functionality is ready. In an environment without Part A, an AECB batch's reservation is refused and its hearings become TECHNICAL_FAILURE (`RESERVE_REJECTED`) and are alerted (FR-017); nothing is shared without a slot.
- **FR-002**: Before reading reference data, `POST /batches` MUST require `aecSession` exactly when a submitted line's `shortCode` is AECB (case-insensitive). The session MUST contain only `courtScheduleId` (UUID) and `hearingStartTime` (RFC 3339 date-time including offset or Z). Both are required. A missing, unexpected or malformed session gives 400 `INVALID_REQUEST`. For AECB, more hearing ids than the smaller of `GET /config`'s `maxBatchSize` and 100 MUST give 400 `BATCH_SIZE_EXCEEDED`. Other batches keep the configured limit.
- **FR-003**: During template validation, the service MUST check every line of every submission, including those without `aecSession`, against the definition for its `resultDefinitionId` on the hearing date. The submitted and defined short codes MUST agree on whether the line is AECB (case-insensitive). If exactly one is AECB, return 400 `TEMPLATE_INVALID` with a `LINE_FIELD` problem on `shortCode` in every mode, including `log-only` and `off`. This check uses the first definition read independently of the optional consistency checks in 003 FR-015. A missing definition still fails 003 FR-013.

  For FR-003, FR-003a and FR-006, an AECB line is one whose submitted or defined short code is AECB, and AECB's child is a line that an AECB line links to and whose submitted or defined short code is NHMC. So a line with only one matching code is refused for the mismatch (`LINE_FIELD`), never as an unsupported next-hearing line.

  An AECB line and its child MUST pass 003 FR-013. The child is exempt from the `BulkResulting` group check only as AECB's child. FR-003a applies to both in every mode, and the rest of 003 FR-015's checks as the mode says. Any other next-hearing line (NHMC that no AECB line links to, NHCCS or NEXH) MUST get 400 `AECB_NOT_SUPPORTED` with a `NEXT_HEARING_RESULT` problem, as 003 FR-014 says.

  When the first definition read fails, the submitted short codes alone decide which lines are AECB lines, AECB's children and other next-hearing lines. Any other next-hearing line still gets `AECB_NOT_SUPPORTED`. An AECB line and its child MUST NOT be refused for their short codes: without another next-hearing line, the read failure is passed on under 003 FR-030.
- **FR-003a**: In every template check mode, a template MUST have at most one AECB line, because a hearing is adjourned to one enforcement court hearing and gets one booking id (dev team decision, 31 Dec 2026). Two AECB lines could name different hearing types; progression groups next hearings by session and hearing type, so it would send listing two requests for one booking. The AECB line MUST have a next-hearing child: its `childLineIds` MUST hold exactly one id, that of an NHMC line that no other line links to. An NHMC line is one whose definition on the hearing date is NHMC and whose submitted short code is NHMC (case-insensitive). These checks MUST NOT rely on 003's `STRUCTURE` check, which allows several AECB lines, is satisfied by an NHMC line anywhere in the template, and does not refuse in `log-only` or run in `off`. For a template with an AECB line, 003 FR-015's `TEMPLATE_LINK` check MUST also run and refuse in every mode. A failure MUST give 400 `TEMPLATE_INVALID` before any hearing is taken, with these problems, each listed once:
  - A second or later AECB line, in template order: `STRUCTURE` on its `resultDefinitionId`. The child rules below and FR-006 are not checked for that line or its child, so a child that carries `existingHearingId`, for example, adds no problem. The child still counts as AECB's child, so it never gives `AECB_NOT_SUPPORTED`. `TEMPLATE_LINK` still covers every line.
  - No child: `STRUCTURE` on the AECB line's `childLineIds`, expecting NHMC.
  - A child with neither short code NHMC, or a second child: `STRUCTURE` on that link.
  - A link to no line, a child with two parents, a repeated line id or a cycle: `TEMPLATE_LINK`.
  - A child with only one of its two short codes NHMC: `LINE_FIELD` on its `shortCode`, and no `STRUCTURE` or `NEXT_HEARING_RESULT` problem from this feature's checks. FR-006 is not checked on it. In `enforce` and `log-only`, 003 FR-015's checks still run on it and may report other differences.

  `AECB_NOT_SUPPORTED` is still decided first (003 FR-019), so an unsupported next-hearing line (FR-003) decides the answer even when the template also fails this check.
- **FR-004**: Before taking any hearing, the service MUST call `GET /sessions?ids={courtScheduleId}` as its system user, with `Accept: application/vnd.courtscheduler.search.court-schedules-by-id+json`, and check the matching entry in `courtSchedules`. Courtscheduler takes the action it authorises from that media type and answers 403 without it. The first failing check MUST give 400 `SessionCheckProblem`, in this order:
  1. No matching id → `SESSION_NOT_FOUND`. The lookup returns active sessions only, so an inactive session gives this too.
  2. `jurisdiction` other than `MAGISTRATES` → `SESSION_NOT_MAGISTRATES`.
  3. Duration-based (`slotBased=false`) → `SESSION_NOT_SLOT_BASED`.
  4. Session date before the later of today in Europe/London and the day after the hearing date → `SESSION_DATE_NOT_ALLOWED`.
  5. Compare the three times as instants. Require `sessionStartTime <= hearingStartTime < sessionEndTime` and the UTC date of `hearingStartTime` to equal `sessionDate`. Otherwise return `SESSION_TIME_MISMATCH`. The lookup by id does not populate hourly options. Accept any start in this interval without checking `slotStartTimes`.

  Courtscheduler leaves null fields out of its answer. An entry whose `jurisdiction`, `slotBased`, `sessionDate`, `sessionStartTime` or `sessionEndTime` is missing, null or unreadable MUST give 502 `DEPENDENCY_FAILED` before checks 2 to 5.

  The session MAY be at any magistrates' court. The service MUST NOT filter by business type, refuse for lack of capacity at submit or compare the per-hearing estimate with the length of the whole session.
- **FR-005**: The order of checks MUST be: FR-002 with the checks that need no Common Platform call (003 FR-002 to FR-004); then the submitter, court and hearing checks (003 FR-006 to FR-011); then the session (FR-004); then the template, with FR-003, FR-003a and FR-006 inside `TEMPLATE_INVALID` or `AECB_NOT_SUPPORTED` as 003 FR-019 orders them. The first refusal decides the answer.
- **FR-006**: In every template check mode, NHMC MUST include hearing type, courthouse, date, time and estimated duration. The date MUST match the selected session. For the courthouse, the service MUST look up the session's `ouCode` in reference data as the submitter and compare `hCHOUSEOrganisationName` with that court's `oucodeL3Name`, the name the picker writes, ignoring case and surrounding spaces. It MUST NOT compare the prompt with courtscheduler's own copy of the court name. A failed lookup follows 003 FR-030; a session with no OU code, or one reference data does not hold, MUST give 502 `DEPENDENCY_FAILED`. The hearing time MUST match the selected `aecSession.hearingStartTime` in Europe/London. The estimated duration MUST be one or more pairs of a whole number and a unit (`MINUTES`, `HOURS`, `DAYS` or `WEEKS`, ignoring case), not all zero. The hearing user interface writes the units in capitals, while reference data labels them `Minutes`, `Hours`, `Days` and `Weeks`, so 003 FR-015's `PROMPT_VALUE` check MUST also compare duration units ignoring case, for every batch. Its test MUST use reference data's real labels. The duration's length is compared with nothing: hearing takes the next hearing's length from this prompt, and a slot-based session is booked by slots. NHMC MUST NOT carry a caller-supplied `bookingReference` or `existingHearingId`, whatever its value, empty included. The service supplies the first. The second names a hearing that already exists: progression then adds the case to that hearing and does not list a new one from the booking, so the reserved slot would go unused. Both are hidden prompts of NHMC's definition, which 003 FR-015 accepts, so this rule MUST be checked on its own. A prompt is one of the two when either its `id` or its `promptRef` is that prompt's. A failure MUST give 400 `TEMPLATE_INVALID`, with the fields 003's checks already use: a missing prompt is a `PROMPT` problem on `prompts`, with the prompt's reference as `expected`; either of these two is a `PROMPT` problem on `prompts[n].id`, with the id as `sent`; and a malformed or mismatched value is a `PROMPT_VALUE` problem on `prompts[n].value`. A problem that 003 FR-015 also finds is listed once. When no `aecSession` was sent (US1 scenario 11), the comparisons with the session are not made.
- **FR-007**: A session read that gets no answer MUST give 503 `DEPENDENCY_UNAVAILABLE`. "No answer" means a connect failure, timeout, 408, 429, 503 or 504 after the read retries 003 FR-029 allows. A refusal of the system user (401 or 403), or any other failure, MUST give 502 `DEPENDENCY_FAILED` and be alerted, never 403 to the user. Nothing is taken.
- **FR-008**: The service MUST include `aecSession` in the submission content compared under 003 FR-003. When at least one hearing is taken, the same transaction MUST persist the first submission's hearing order and one immutable reservation request for the batch (FR-011). Generate the reservation `requestId` once, independently of the client's `bulkId`. Reordering hearing ids on replay MUST preserve the original priority and MUST NOT create a second reservation. Changing the session with the same `bulkId` MUST give 409 `BULK_ID_REUSED`.
- **FR-009**: Taken rows of an AECB batch MUST be PENDING at step `RESERVE` with no due time, and the batch's reserve step MUST be due at once. NOT_TAKEN rows MUST NOT count towards the reservation, and the reserve step MUST NOT change them. No slot is reserved before the 202.

**Reserve step (US2)**
- **FR-010**: Each batch's reserve step MUST be claimed with an expiring claim, as rows are (004). It is run by its own poller on its own bounded executor (2 runs per instance to start), under 004 FR-008a's readiness, dispatch and shutdown rules, and takes no in-flight slot. The claim's expiry MUST exceed the reservation timeout (FR-027) plus a margin; start-up MUST fail otherwise.
- **FR-011**: After acceptance the reserve step MUST send one `POST /unconfirmedBookings/bulk` as the service's system user, with `Content-Type: application/vnd.courtscheduler.create.unconfirmed.bookings.bulk+json` and `Accept: application/json`. Every retry and recovery replay MUST send the same stored body.

  | Field | Stored value |
  |---|---|
  | `requestId` | Service-generated UUID string (FR-008) |
  | `courtScheduleId` | Selected session UUID |
  | `hearingStartTime` | Selected start with offset or Z, on the session's UTC date |
  | `numberOfSlots` | Count of hearings taken, from 1 to 100, excluding NOT_TAKEN |

  `duration` MUST NOT be sent. Courtscheduler makes it optional, ignores it when counting a slot-based session's capacity, and FR-004 admits no other kind of session.

  A 200 response MUST contain `bookingIds`, an ordered array of 1 to `numberOfSlots` distinct UUID strings. Ignore `_metadata`. A 422 refusal MUST be classified by the entire string in `error`. A missing or malformed `error` follows FR-017. Never parse 400 free text.
- **FR-012**: Every final outcome of the reserve step MUST be stored in one change, valid only while the step's claim is held. That change sets each hearing's status and failure code, marks the step done, records recovery work where FR-016 needs it, and recomputes the batch roll-up (004 FR-014). On a valid 200, pair ids in grant order with taken hearings in the original submission order, skipping NOT_TAKEN. Clear `RESERVE` on the rows with ids and make them due immediately for the normal pipeline. A shorter list is a partial grant. Keep the granted holds and mark the remaining taken hearings SLOTS_UNAVAILABLE (`NO_SLOT_AT_RESERVE`) without another reservation.
- **FR-013**: A 422 `{"error":"SESSION_FULL"}` MUST make every hearing at `RESERVE` SLOTS_UNAVAILABLE (`NO_SLOT_AT_RESERVE`). No free-slot count is required.
- **FR-014**: A worker that no longer holds the step's claim when its answer arrives MUST store nothing, and MUST NOT release the ids it received: another worker's replay holds the same ids.
- **FR-015**: These MUST be retried with the same request and the row back-off (5 s doubling to 2 min): a timeout, a connect failure, a failure before the request was sent, a connection reset or closed after it was sent (including while the answer is being read), 5xx, 408 or 429. Courtscheduler may already hold the slots when a connection is lost, and only a replay with the same `requestId` returns their ids. The retry budget is 15 minutes from the first such failure; that time is stored on the batch and the budget is a start-up setting.
- **FR-016**: When the retry budget is spent, the hearings at `RESERVE` MUST become TECHNICAL_FAILURE (`RESERVE_UNCERTAIN`) and be alerted. The batch MUST record recovery work. Reconcile MUST replay the stored request within a configurable recovery window (initially 24 hours), measured from the time the hearings became `RESERVE_UNCERTAIN`, which is stored on the batch. The retry budget (FR-015) and recovery window together MUST be shorter than the 30 days for which courtscheduler guarantees to keep successful grants; start-up MUST fail otherwise. No replay is allowed outside the window.
  - A valid 200 MUST record all returned ids as release work before any release (FR-024), including fresh holds created by replay after a lost refusal. Recovery MUST NOT resume processing the failed hearings.
  - `SESSION_FULL`, `SESSION_NOT_AVAILABLE` or any terminal rejection under FR-017 ends recovery with nothing to release. A malformed success MUST NOT trigger releases.
  - If the window ends without a final answer, recovery MUST stop and raise an alert. Courtscheduler's purge clears any outstanding holds.
- **FR-017**: The service MUST mark the waiting hearings TECHNICAL_FAILURE (`RESERVE_REJECTED`), alert and stop without retry for any of the following outcomes.
  - A 422 other than FR-013 or FR-018, including `REQUEST_ID_REUSED`, `SESSION_NOT_SUPPORTED` and an unknown or malformed error.
  - A 4xx other than 408, 422 or 429, including system-user access failures.
  - A 3xx, which is never followed, or a 2xx other than 200.
  - A 200 whose complete answer violates FR-011, including missing, empty, duplicate, non-UUID or excess booking ids. Never release ids from a malformed answer. Courtscheduler's purge clears any outstanding holds.
- **FR-018**: A 422 `{"error":"SESSION_NOT_AVAILABLE"}` means the session is missing or inactive. The service MUST mark the waiting hearings SLOTS_UNAVAILABLE (`SESSION_GONE_AT_RESERVE`) and raise a non-paging alert.

**Pipeline (US3)**
- **FR-019**: A row's booking id MUST be written as `bookingReference` on the AECB next-hearing line of every offence, both in the saved draft (on a line that is not deleted) and in the share. Replayed booking ids MUST be treated exactly as first-time ids.
- **FR-019a**: In the saved draft, a prompt's value MUST be typed as the hearing user interface reads a stored string (`deserializeDraftResultPromptValue`). BOOLEAN and YESBOX become a JSON boolean (`"true"` is true, anything else false). DURATION becomes a list of `{label: unit, value: number}`, read from `"n UNIT n UNIT …"`. FIXLM and FIXLOM become the list split on `###`. Every other type stays the template's string. A BOOLEAN written as a string is refused by Manage Hearing.
- **FR-019b**: A template prompt of a one-of MUST be written inside one prompt `{type: "ONEOF", label, promptId, promptRef}`. 004 reads reference data's notepad parse, the answer Manage Hearing builds its form from, so the wrapper comes from the same source: the prompt choice whose `componentType` is `ONEOF` (AECB's `defendantExcusedAttendanceAtNextHearing`) gives the wrapper's label, id (`code`) and reference, its `children` are the alternatives, and the `value` is the chosen child, written as FR-019a says. Until this slice, 004 refuses a template prompt of a `ONEOF` choice as undraftable (TEMPLATE_LINK, `failure=one-of-prompt`). A definition with more than one one-of choice is refused as undraftable (TEMPLATE_LINK) until one is needed; AECB has one.
- **FR-019c**: A child line's relation MUST take its `ruleType` from the parent's notepad answer, `childResultDefinitions[]` (`code` = the child's definition, `ruleType`), the same answer 004 already reads for the save (NHMC under AECB is `mandatory`). Relations list every parent line before any child line, as Manage Hearing writes them. A line MUST be written `valid: false` while a prompt its definition requires has no value, and `valid: true` otherwise. An unfilled NHMC written `true` lets Manage Hearing share an adjournment with no next hearing.
- **FR-019d**: The next-hearing prompts that come from the session and the booking (FR-006, FR-019) MUST be written with the types Manage Hearing writes for them, not reference data's types: hearing date DATE, time TIME, courthouse NAMEADDRESS, courtroom HCROOM, hearing type FIXL, estimated duration DURATION, `bookingReference` HIDDEN. The plan MUST take the exact prompt form from a draft Manage Hearing saved with the next hearing filled in.
- **FR-020**: A results-validation-failed from the share whose evaluated rules include the session check MUST make the row SLOTS_UNAVAILABLE (`SESSION_LOST_AT_SHARE`), with the draft left in place, unless hearing reports that the session could not be checked. That case is told apart by hearing's dedicated code once O61 delivers it, and until then by the message hearing sends, read when the event arrives; only the classification is kept, never the message. The row is then sent again in a new share attempt, with a new correlation id and the row back-off, within the row's retry budget. The budget runs from the start of the first share attempt, and the back-off carries on from one attempt to the next: applying the event and recording the new share as sent MUST keep the step's start time and attempt count, which 004 resets for a new correlation id. When the budget is spent, the row becomes TECHNICAL_FAILURE (`SESSION_CHECK_UNAVAILABLE`). A late event for an earlier attempt is ignored, except a share success, which makes the row SUCCESS whatever its attempt or status (005 FR-016). Any other results-validation-failed stays VALIDATION_FAILED (005 FR-012).

**Release (US4)**
- **FR-021**: When a hearing with a booking id becomes final before its draft is saved (NOT_ELIGIBLE, DRAFT_IN_PROGRESS, SHARED_ELSEWHERE or TECHNICAL_FAILURE), that id MUST be released.
- **FR-022**: A hold MUST be kept while a save is parked or its outcome is unknown, and whenever the saved draft carries the id.
- **FR-023**: When reconcile settles a row parked at save as CONFLICT or SHARED_ELSEWHERE, its id MUST be released.
- **FR-024**: A release MUST be recorded as release work in the same change as the row's final status (or, for FR-016, as the replayed ids). Release work MUST be due at once and claimed with an expiring claim by the reserve step's poller, on its executor and under the same rules (FR-010). Reconcile MUST NOT send releases. The release is made as one `POST /unconfirmedBooking/release`, as the service's system user, outside any transaction, with `Content-Type: application/vnd.courtscheduler.release.unconfirmed.bookings+json` and a non-empty `bookingIds`; `reason` is not sent. A 202 is success; anything else is a failed attempt. It MUST be tried up to 5 times, a start-up setting, waiting 5, 10, 20 and 40 s between attempts (the row back-off). Release work survives a restart and is made at least once. A release still failing then MUST be counted and alerted; courtscheduler's purge clears the hold. A release never changes a hearing's status.

**Across the feature**
- **FR-025**: Only the three courtscheduler calls of FR-004, FR-011 and FR-024 (with their replays) MAY use the system user (constitution 1.2.0, Principle V). Every other Common Platform call stays as the submitter.
- **FR-026**: For each reservation and release, who asked MUST be traceable from the batch store (the batch's stored submitter, with the batch's reference on the call's log line), never by the submitter's user id in an application log line (Principle VII, 003 FR-033).
- **FR-027**: The courtscheduler client MUST have connect and read timeouts. The reservation's read timeout is a start-up setting, 60 seconds to start, for performance testing to tune.
- **FR-028**: SLOTS_UNAVAILABLE MUST be a final, not-done status with failure code `NO_SLOT_AT_RESERVE`, `SESSION_GONE_AT_RESERVE` or `SESSION_LOST_AT_SHARE`. It sets "Failed to share" and counts as failed in failed-first ordering. This feature's TECHNICAL_FAILURE codes are `RESERVE_UNCERTAIN`, `RESERVE_REJECTED` and `SESSION_CHECK_UNAVAILABLE`.
- **FR-029**: Telemetry MUST add the reserve step's outcome per batch (all held, partial, full, gone, rejected or uncertain) and its duration. It MUST count `NO_SLOT_AT_RESERVE`, `SESSION_GONE_AT_RESERVE`, `SESSION_LOST_AT_SHARE`, `RESERVE_UNCERTAIN`, `RESERVE_REJECTED`, `SESSION_CHECK_UNAVAILABLE`, recovery outcomes and failed releases. It MUST alert: TECHNICAL_FAILURE from the reserve step (with 007 A1); a reserve step due for more than 10 minutes (with 007 A8); and, without paging, `SESSION_GONE_AT_RESERVE`, recovery stopped at the end of the window, and failed releases. Reserve-step log lines carry the batch reference and no hearing id; no line carries a booking id with defendant data (003 FR-033).
- **FR-030**: Requests, answers and problem details MUST follow the `api-cp-crime-hearing-bulk-resulting` contract targeted for 0.5.0. It adds `aecSession`, the AECB limit and allocation order, `SessionCheckProblem` (FR-004), `RESERVE` in `BatchHearingStep` and `SLOTS_UNAVAILABLE` in `BatchHearingStatus` and failed-first search. It keeps `AECB_NOT_SUPPORTED` for the unsupported lines of FR-003. The 202 format stays unchanged. Reservation ids, booking ids and courtscheduler error bodies MUST remain internal. Database changes MUST be additive and forward-only (Principle VIII).

### Key Entities

- **AEC session**: one court schedule and start for the whole batch.
- **Reservation request**: one per AECB batch, stored at submit, never changed, and replayed as is. It holds the request id, court schedule id, start time and number of slots.
- **Reserve step**: per AECB batch, due and then done. It records its claim, the time of the first retryable failure, and its recovery work and window.
- **Booking id**: one per granted slot, assigned to a single taken hearing. It is carried into the draft and share, and released when FR-021, FR-023 or FR-016 says.
- **Release work**: a booking id to release, with its attempts; it survives a restart.
- **Hearing row**: adds its original submission position, step `RESERVE`, the booking id when granted, and status SLOTS_UNAVAILABLE with its failure codes.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: 100 AECB hearings into one session with room: every hearing gets its own booking id and its next hearing in that session, and the session's free slots fall by exactly 100.
- **SC-002**: Exercise three batches of 100 into three sessions at once, two batches competing for one session on several instances, and a bulk hold competing with single holds. Combined grants MUST respect the available capacity of sessions that disallow overbooking.
- **SC-003**: Stopping the reserve step's instance at any point (before the call, during it, or between courtscheduler's answer and the stored ids) leaves each hearing with at most one booking id and no slot held twice.
- **SC-004**: Every reserve-step outcome of FR-012 to FR-018, the share outcomes of FR-020, and every release case of FR-021 to FR-024 (including a stop just before and just after the release call) are exercised by an automated test, through the public interface or the courtscheduler and hearing stubs.
- **SC-005**: In performance testing, 95% of 100-slot reservations are answered within 10 seconds (a starting value), well inside the reservation timeout.
- **SC-006**: No courtscheduler call is made as the submitter, and no other Common Platform call is made as the system user, in any test.
- **SC-007**: For the same hearing and the same prompt choices, an AECB draft built by the service equals the draft Manage Hearing saves, field for field, with line ids, `version` and the letter case of `shortCode` and `originalText` set aside. Manage Hearing loads it with "Save and continue" unavailable until the next hearing is complete, and its share links each AECB to its next hearing per offence.

## Assumptions

- AECB is used only where LPT-2770 Part A is live: test environments by instruction to testers, production because no user holds the bulk resulting permission until the functionality is ready. There is no fallback to one reservation per hearing, and the service keeps no per-session lock: courtscheduler's bulk reservation is safe under concurrent calls.
- Courtscheduler retains successful grants for at least 30 days. Refusals leave no record. A forgotten request can be granted again.
- Courtscheduler accepts 1 to 100 slots per reservation. AECB batches are limited at submit (FR-002) and MUST NOT be split into multiple requests.
- A hold expires at the first purge after the UTC day it was made. The grant record survives expiry. Hearing can re-hold an expired booking at share if there is room.
- The AECB next-hearing child (NHMC) cannot be given the `BulkResulting` group: it is the general next-hearing result used outside bulk. So FR-003 exempts it from the group check only as AECB's child (business-confirmed, 14 Dec 2026).

## Dependencies and prerequisites

- **Courtscheduler bulk reservation** (LPT-2770 Part A, CRA-468) is a go-live dependency. Implement against hmcts/cpp-context-listing-courtscheduler#140, whose contract is `POST /unconfirmedBookings/bulk` in `courtscheduler-api.openapi.yml`, read at commit `d7c5a286f`. That pull request is not merged: when it merges, recheck FR-011 to FR-018 against the merged contract before relying on them. Courtscheduler serialises bulk, single and share-time re-holds for each session and handles duplicate request ids. Confirm the endpoint is deployed before integrated AECB testing.
- **Session search by free slots** (LPT-2770 Part B, CRA-469): for the picker. Only slot-based sessions with at least the asked number of free slots are returned (unconfirmed holds count as taken), plus slot-based sessions that allow overbooking, with totals and pages counted after the filter. Listing's route that the hearing user interface uses must pass `minAvailableSlots` through. The filter is hmcts/cpp-context-listing-courtscheduler#141 and listing's part is hmcts/cpp-context-listing#274, neither merged yet. Release them in that order, before the user interface sends the parameter: a missing piece ignores it silently, and the user is offered sessions without enough free slots. Check the filter end to end in each environment.
- **Hearing**: a dedicated code when its session check could not reach courtscheduler (open item O61); until then, the classification of FR-020.
- **System user**: the service's system user is in the group courtscheduler admits as `SYSTEM_USERS` in every environment (CRA-434). Users and groups code elsewhere names the system group `System Users`, so membership alone is not proof. In each environment, before AECB is used there, confirm with the real user and authorisation switched on that the session read, the bulk reservation and the release are each accepted, not refused with 401 or 403.
- **Reference data**: the bulk adjournment result AECB, with its next-hearing child, in every environment.
- **Draft form evidence**: `specs/004-hearing-pipeline/draft-spike/` (second round): Manage Hearing's own AECB draft, a service-built one that loaded and shared, and the reference data read (18 Dec 2026, STE-42).
- **Session set-up**: enforcement sessions are slot based, do not allow overbooking, and are sized by listing.
- **Listing and progression**: next hearings are listed into the held slot by booking id (reserve-a-slot, live since 26.37 and available in every target environment).
- **REST contract**: the `api-cp-crime-hearing-bulk-resulting` release of FR-030, released before the code (Principle I).
- **Slices**: 003 to 007 before this feature; constitution 1.2.0.
- **Consumer**: the bulk resulting component of the hearing user interface offers AECB with the session picker (CRA-416) and sends `aecSession`. The picker must send `minAvailableSlots` with the number of hearings selected; as read on 30 Dec 2026 it sends `slots`, which listing ignores.

## Out of scope

- The session picker and any user interface (CRA-416).
- Changes to courtscheduler, listing, hearing or progression; Crown Court next hearings; next-hearing results other than AECB's child.
- Any system-user call other than the three of FR-025.
- The purge of old batch data (once retention is decided).
