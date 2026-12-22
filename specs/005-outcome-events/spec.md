# Feature Specification: Hearing outcome events for bulk resulting

**Feature Branch**: `005-outcome-events`
**Created**: 2026-12-02
**Status**: Draft
**Input**: the Confluence page "Bulk resulting for enforcement: solution design" (https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203): the per-hearing pipeline (the event subscriber), rejections as events, correlation id and matching, late events, state changes and concurrency, outcomes and what the user sees, the tables, event subscription and load, and the outcome tests; stories CRA-399 (server side: the banner count and each hearing's outcome) and CRA-395 AC2 (the "Failed to share" label)

The per-hearing pipeline (`004-hearing-pipeline`) sends hearing's save draft, attendance and share commands as the submitter, each with a correlation id of its own. Hearing answers only through its public events. This feature receives those events, keeps the ones that answer bulk's commands, and records each step's confirmation and each hearing's outcome. Search (`002-search-alignment`) shows the result: a hearing is hidden while in flight, gone once shared, and listed again with "Failed to share" when it did not share.

## Changes from the service on main *(context)*

- The service consumes no events today. It gains the subscription, a store of kept events and a sweep that applies any left unapplied. Nothing records an outcome or rolls a batch up today. This feature is the first to write VALIDATION_FAILED and the draft-ownership record (both created by 004's migration) and the first to park a hearing as UNCONFIRMED.
- No change to the REST API.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - A bulk-shared hearing is recorded as shared (Priority: P1)
A legal adviser submits a batch and carries on working. As hearing shares each hearing, the service records it as shared; the hearing leaves every user's search and the adviser's "being shared" count.

**Why this priority**: Without it no bulk share is ever recorded as done; every hearing would stay hidden and counted until reconcile gave up on it.

**Independent Test**: With a hearing waiting at its share, publish hearing's share success with that share's correlation id; the row is SUCCESS, its in-flight slot is free, the submitter's in-flight count is one lower and no search lists it.

**Acceptance Scenarios**:
1. **Given** a hearing waiting on bulk's share, **When** hearing publishes its share success with that share's correlation id (even with an empty payload), **Then** the hearing is SUCCESS, recording the submitter as who shared it and when bulk received the success, its slot is freed, it no longer counts as in flight, and no user's search lists it.
2. **Given** a row UNCONFIRMED, parked, NOT_SHARED or in any failure status, **When** a share success arrives for a share that row sent, in any attempt, **Then** the row becomes SUCCESS once, its failure code and detail are cleared, the submitter and the time bulk received the success replace any sharer and shared time, and its batch is recomputed (a late success always wins).
3. **Given** user A's batch 1 gave a hearing up as NOT_SHARED and user B's batch 2 has since taken it, **When** batch 1's success arrives late, **Then** batch 1's row and batch are updated once, and batch 2's row, slot and user B's in-flight count are unchanged.
4. **Given** bulk's share is refused with STATE "207" (all targets already shared), **When** the read of the day's shared results, made as the submitter, shows every offence bulk read shared, with this batch's lines among them, **Then** it is SUCCESS, with the submitter as who shared it and the latest shared date of this batch's lines; **when** only other lines, **Then** it is SHARED_ELSEWHERE, with the sharer's user id and time where hearing gives them.
5. **Given** the same refusal, **When** that read fails in a way that may pass or does not yet show every offence shared, **Then** the hearing is parked UNCONFIRMED with ALL_TARGETS_SHARED_PENDING, stays hidden, is never resumed and is never made CONFLICT; **when** hearing refuses the read (401, 403), **Then** it is NOT_ELIGIBLE; **when** it rejects it as a bad request, **Then** it is TECHNICAL_FAILURE.
6. **Given** a row that 006 has resumed into a later attempt, or one parked with CONFLICT_PENDING, **When** a STATE "207" for a share it sent is applied, **Then** the row is settled or parked with ALL_TARGETS_SHARED_PENDING as in scenarios 4 and 5, and no command is sent for it that had not passed 004's last check before the send when this was applied; a 207 also answered with VERSION "102" for the same share ends the same way in either order; a row already final is unchanged and no read is made.
7. **Given** a share success whose correlation id names a share the row does not yet record as sent, **Then** it is kept and the row is unchanged; **when** the row records that share, **Then** the success is applied; **when** the row becomes final first, **Then** the event is recorded as applied with no change.
### User Story 2 - A hearing that fails to share comes back with the label (Priority: P1)
When hearing refuses bulk's save or share, the service records why. The hearing is listed again in every user's search with "Failed to share", ready to be retried or resulted individually. A hearing no longer eligible gets no label; one whose result is in doubt stays hidden until reconcile settles it.

**Why this priority**: The label is the only sign of failure users get (CRA-395 AC2, CRA-399); an unrecorded failure leaves a hearing hidden and unresulted.

**Independent Test**: For each row of the FR-012 table, publish the event in the shape hearing sends it, with the step's correlation id; check the status, failure code, slot release, label and in-flight count.

**Acceptance Scenarios**:
1. **Given** bulk's share is blocked by the results validator, **When** `public.hearing.results-validation-failed` arrives for it, **Then** the hearing is VALIDATION_FAILED, its draft is left in place, and every user's search lists it with "Failed to share".
2. **Given** bulk's save or share is refused with STATE "201", "202" or "206", or answered by `public.hearing.share-results-failed`, **Then** the hearing is NOT_ELIGIBLE and is listed, without a label, only if search still finds it eligible.
3. **Given** bulk's save is refused with VERSION "101" or its share with VERSION "102", **Then** the hearing is parked UNCONFIRMED with CONFLICT_PENDING, its slot is freed, and it stays hidden from every search until reconcile settles it.
4. **Given** a rejection with a type or code the service does not recognise, **Then** the hearing is TECHNICAL_FAILURE, keeping hearing's type and code, and is listed with "Failed to share".
5. **Given** a hearing that failed to share, **When** any user searches its court and date, **Then** they see it labelled; **when** it is included in a later batch, **Then** the label gives way to that batch's outcome.
6. **Given** a hearing whose save was confirmed and whose share then failed, **When** users A and B search, **Then** both see it labelled and selectable for retry, because the draft on it is the one bulk wrote; **when** a clerk then saves a newer draft, **Then** neither sees it.
### User Story 3 - Each confirmed step moves the hearing on at once (Priority: P1)
The pipeline sends one command at a time for a hearing and waits for hearing's answer. Each confirmation moves the hearing to its next step straight away, so a batch moves at hearing's pace.

**Why this priority**: Without confirmations no hearing gets past its save, and attendance is never sent on a draft not confirmed as bulk's.

**Independent Test**: With a row waiting at its save, publish `public.hearing.draft-result-saved` with the save's correlation id; the row is DRAFT_SAVED and due now, the draft-ownership record holds the hearing, day, version written and batch, and the pipeline's next run sends the first attendance. Repeat for each defendant's attendance.

**Acceptance Scenarios**:
1. **Given** a row waiting on its save, **When** the draft-saved arrives, **Then** the row is DRAFT_SAVED and due at once, and the ownership record for that hearing and day holds the version bulk wrote and the batch.
2. **Given** a hearing with two defendants waiting on the first defendant's attendance, **When** that defendant's attendance-updated arrives, **Then** the defendant is confirmed and the pipeline's next run sends the second defendant's attendance.
3. **Given** a row whose wait ended (UNCONFIRMED, not parked), **When** the awaited answer arrives late, **Then** the row moves on as if it had come in time, once it holds an in-flight slot again.
4. **Given** an answer that arrives while a pipeline worker is still busy with that step, **When** it is applied, **Then** the next command is sent on the next poll without waiting for the worker, the worker's own late write changes nothing, and a command that had not yet passed 004's last check before the send (for example a repeat attendance) is not sent; one that had passed it goes out once and the answer it draws changes nothing.
5. **Given** a save sent twice that draws both a draft-saved and a VERSION "101", in either order, **Then** the row changes once and the ownership record is written either way; **given** instead a row given up as NOT_SHARED while waiting on its save, **When** its draft-saved arrives late, **Then** the row stays NOT_SHARED and the ownership record is written, so search lists the hearing with the label rather than hiding it as someone else's draft.
6. **Given** an answer whose correlation id names a command the row has not yet recorded as sent, **Then** it is kept unapplied, without counting as a failed application; **when** the row records that command, **Then** the answer is applied once, so no answer to a command bulk sent is lost.
### User Story 4 - Duplicates, redelivery and outages change nothing twice (Priority: P1)
The broker can redeliver, hearing can publish one answer twice, and the service can be down while events are published. None of this may share, count or label a hearing twice, or lose an answer.

**Why this priority**: A double change corrupts batch counts and labels; a lost answer leaves a hearing hidden until reconcile gives up.

**Independent Test**: Redeliver events, replay from the dead-letter queue, publish two successes for one share, stop the subscriber mid-batch, stop instances around each commit point and run two instances; each hearing changes once and the batch completes.

**Acceptance Scenarios**:
1. **Given** an event already received, **When** the broker delivers it again or it is replayed from the dead-letter queue, or hearing publishes a second success for the same share, **Then** nothing changes twice: the hearing is SUCCESS once and counted once.
2. **Given** the service cannot store an event, **Then** it is redelivered up to 5 times and then dead-lettered; a replay applies it once.
3. **Given** the subscriber is stopped mid-batch and restarted, **Then** every answer published meanwhile is applied once and the batch completes.
4. **Given** a final or parked row, **When** any answer arrives other than a share success or a STATE "207" for a share it sent, or attempt 1's draft-saved for a row parked CONFLICT_PENDING at its resent save (FR-014), **Then** the event is recorded as applied with no change to the row.
5. **Given** the pipeline, this feature and reconcile changing rows of one batch at once, **Then** no change is lost, nothing deadlocks and the batch counts stay right.
6. **Given** an instance stops at any point while receiving or applying an event, **Then** the event is applied exactly once after restart, and the row, slot, ownership record and batch counts change exactly once; with two instances, each event is taken and applied by one of them.
7. **Given** an event whose application fails every time, **Then** it is retried and marked ERROR after the fifth failure, counted across restarts, logged once, with the row unchanged.
### User Story 5 - Hearing's events for other work are dropped cheaply (Priority: P2)
The six events are published for every hearing on the Common Platform. Only answers to bulk's own commands matter; all others must cost as little as possible and leave no trace.

**Why this priority**: The subscription carries the whole platform's traffic for these events; correctness does not depend on this, the service's load does.

**Independent Test**: Publish the six events with no correlation id, ordinary ids and bulk-format ids naming batches the service does not hold; nothing is stored or logged at information level or above, and the batch store is read only for bulk-format ids, once each.

**Acceptance Scenarios**:
1. **Given** an event with no client correlation id or one not in the bulk format, even with an invalid payload, **Then** it is acknowledged and dropped with no read or write of stored state and no log line at information level or above.
2. **Given** a bulk-format event naming a batch the service does not hold or refused at submit, a hearing not in that batch, or a day other than the batch's, **Then** it is dropped, not stored, after one read of the batch store.
3. **Given** a message that cannot be read as an event, **Then** it is dead-lettered after its redeliveries, and its log line carries only its event name.
### User Story 6 - Support can see each batch's outcome (Priority: P3)
Support can see from the batch store whether a batch completed, partly completed or failed, with its counts. There is no user screen for it (CRA-399).

**Why this priority**: Users are told only through the label; the roll-up serves support and a deferred status screen.

**Independent Test**: Settle every hearing of a batch through events and check the batch's status and counts; then deliver a late success and check they are recomputed.

**Acceptance Scenarios**:
1. **Given** a batch of 5 with 1 NOT_TAKEN, **When** the others end SUCCESS, SHARED_ELSEWHERE, NOT_ELIGIBLE and VALIDATION_FAILED, **Then** the batch is PARTIAL: 2 done, 2 not done, 1 not taken.
2. **Given** a batch with one hearing still UNCONFIRMED, **Then** it stays IN_PROGRESS; **given** a FAILED batch whose only hearing then gets a late share success, **Then** it becomes COMPLETED.
3. **Given** a batch refused at submit (003), **When** a bulk-format event names it, **Then** the event is dropped and the batch stays REFUSED.
### Edge Cases
- Hearing's rejection codes arrive as strings (VERSION "101", "102"; STATE "201", "202", "206", "207"); any other code is TECHNICAL_FAILURE, never ignored.
- A STATE "207" applied after the row is final (CONFLICT, NOT_SHARED or any other) changes nothing; only a share success changes a final row.
- An event whose payload lacks a required field, or disagrees with its correlation id, is ERROR with the reason and changes nothing (reconcile handles the hearing); one whose name does not answer the step in its correlation id (a draft-saved carrying a share's id) is recorded as applied with no change.
- Two different answers to one command: the first changes the row; the second changes nothing, except that a draft-saved still writes the ownership record, a share success still wins and a STATE "207" is still recorded; a repeat attendance answer for a defendant already confirmed changes nothing.
- Attendance has no failure event; a refused or lost attendance shows only as a missing confirmation, which is 006's.
- While no instance runs (for example overnight scale-down), the durable subscription keeps every matching event; on start the backlog drains and foreign events are dropped.

## Requirements *(mandatory)*

### Functional Requirements
**Receiving events**
- **FR-001**: The service MUST learn hearing's answers through one outcome source, so that a subscription model offered by hearing can later replace it without changing the pipeline's steps. For now that source is one shared durable subscription to the Common Platform public event topic, named `bulkresulting-service.hearing-outcomes`, selecting exactly `public.hearing.draft-result-saved`, `public.hearing.defendant-attendance-updated`, `public.events.hearing.hearing-resulted-success`, `public.hearing.manage-results-failed`, `public.hearing.share-results-failed` and `public.hearing.results-validation-failed`. The name and selection MUST stay fixed, because changing either abandons waiting events.
- **FR-002**: Every instance MUST consume that one subscription so that each message is taken by one instance.
- **FR-003**: Hearing carries bulk's client correlation id onto each answer: `<bulkId>:<hearingId>:<hearingDay>:<attempt>:<step>[:<defendantId>]`, with `step` one of `save`, `att` or `share`, and `defendantId` present with `att` only (issued by 004 FR-017).
- **FR-004**: An event with no client correlation id, or one not in the bulk format, MUST be acknowledged and dropped, whatever its payload, with no read or write of stored state and no log line at information level or above (it is counted, 007).
- **FR-005**: A bulk-format event MUST be kept when it names a batch the service holds that was not refused at submit, a hearing row of that batch and the batch's date, whatever the row's state; any other MUST be acknowledged and dropped, not stored, after at most one read of the batch store. A kept event naming a command the row does not yet record as sent (004 FR-005, FR-017a) MUST wait, without counting as a failed application, and be applied once the row records it; if the row becomes final first, it is recorded as applied with no change.
- **FR-006**: A message that cannot be read as an event MUST NOT be acknowledged as handled; it is redelivered and then dead-lettered, and its log line carries only its event name.
- **FR-007**: A kept event MUST be stored durably before its message is acknowledged. If it cannot be stored it MUST be redelivered (up to 5 times, then the dead-letter queue). An event already stored MUST be acknowledged with no further effect, so redelivery and replay apply it once.
- **FR-008**: A kept event MUST hold only its identity, name, correlation id, times, state, reason, failure count and the payload fields needed to match and record it (hearing id, defendant id, hearing day, rejection type and code, last updated version, evaluated rule ids). It MUST NOT hold the payload as received, free-text reasons, validator messages, offence titles, user ids or users' names. A missing or malformed field needed to match the event makes it ERROR.

**Applying events**
- **FR-009**: Each kept event MUST be applied promptly and its state MUST be exactly one of RECEIVED, APPLIED and ERROR; any left unapplied MUST be retried (every minute to start). Each MUST end APPLIED (with or without a change) or ERROR with a reason, never dropped silently. Failed applications are counted durably, across restarts and instances, and the event is ERROR at the limit (5 to start); both values are configurable.
- **FR-010**: An event that ends ERROR MUST stay stored with its reason and be logged once at warning level with its event id and name, bulkId (or `batchRef`, 003 FR-033a) and hearing id (shown on 007's dashboard).
- **FR-011**: An event MUST be judged against its row as it stands when applied. It is ERROR if its payload disagrees with its correlation id; it is recorded as applied with no change when it does not answer the step named, when the row no longer records the command as sent, when the row is final or parked, or when the row has moved past the command, except as FR-014, FR-016 and FR-018 say. So one command's answers change a row at most once.
- **FR-012**: The service MUST record hearing's answers to bulk's commands as follows:

| Step | Event | Rejection type and code | The hearing becomes |
|---|---|---|---|
| `save` | draft-result-saved | none | save confirmed (FR-013) |
| `att` | defendant-attendance-updated, for that defendant | none | that defendant confirmed (FR-013) |
| `share` | hearing-resulted-success | none | SUCCESS (FR-016) |
| `save` or `share` | manage-results-failed | VERSION "101" or "102" | parked: UNCONFIRMED, CONFLICT_PENDING (FR-015) |
| `save` or `share` | manage-results-failed | STATE "201", "202" or "206" | NOT_ELIGIBLE, with the error's name as failure code |
| `share` | manage-results-failed | STATE "207" | as FR-018 says |
| `save` or `share` | manage-results-failed | any other | TECHNICAL_FAILURE, UNRECOGNISED_HEARING_ERROR, keeping hearing's type and code |
| `share` | share-results-failed | none | NOT_ELIGIBLE, SHARE_RESULTS_FAILED |
| `share` | results-validation-failed | none | VALIDATION_FAILED, RESULTS_VALIDATION_FAILED; draft left in place |

- **FR-013**: A confirmation MUST move the row on (save: DRAFT_SAVED; attendance: that defendant confirmed), clear its failure code and detail, and make it due at once so the pipeline sends the next command without waiting for any worker still busy with the step; that worker's later write MUST change nothing.
- **FR-014**: A draft-saved for a save the row sent MUST write the draft-ownership record for that hearing and date (version written and batch), whatever the row's status except SUCCESS and SHARED_ELSEWHERE, never replacing a record with a higher version. A draft-saved for attempt 1's save, once the row is in its later attempt (006 resumes a row at most once), is judged as the current attempt's would be and writes the record at the same version (the row's version read is never rewritten, so the version read plus one names that save's draft); where the row is still at its own resent save (stepped back to READ, or at DRAFT_SENT waiting, or parked CONFLICT_PENDING because hearing refused the resend), it also confirms the save (FR-013).
- **FR-015**: A park MUST make the row UNCONFIRMED with CONFLICT_PENDING or ALL_TARGETS_SHARED_PENDING, keep its step, record when it first and last became UNCONFIRMED, keep it hidden and stop all further commands for it. This feature changes a parked row again only by FR-016, FR-018, or FR-014's confirmation of a resent save parked CONFLICT_PENDING by attempt 1's save landing. CONFLICT_PENDING means someone else may have changed the hearing; ALL_TARGETS_SHARED_PENDING means hearing has said the day is shared, so it MUST end SUCCESS or SHARED_ELSEWHERE (006 gives up on one whose lines it cannot attribute as SHARED_ELSEWHERE, reason UNATTRIBUTED) and never NOT_SHARED, CONFLICT or a resume. A 207 replaces CONFLICT_PENDING with ALL_TARGETS_SHARED_PENDING.
- **FR-016**: A share success for a share that may have reached hearing (recorded by 004 FR-017a), in any attempt, MUST make the row SUCCESS whatever its status, clear its failure code and detail, and record the batch's submitter as the sharer and the time bulk received the success as the shared time ("a late success always wins"; Sachin, technical decision, 22 Dec 2026). It changes only that row and its own batch.
- **FR-017**: A row made UNCONFIRMED because its wait ended (006's expired-wait rule, 006 FR-002), and not parked, MUST be moved on by the late answer it was waiting for: a confirmation puts it back in progress, needing an in-flight slot again; a failure settles or parks it per FR-012. Its first UNCONFIRMED time is kept.
- **FR-018**: A STATE "207" for a share the row sent, in any attempt, MUST be recorded whatever the row has done since, unless the row is already parked with ALL_TARGETS_SHARED_PENDING or final (then no change and no read). The service reads the day's shared results as the submitter and applies 004 FR-020's shared-day rule over the offences the row read (SUCCESS with the submitter and the latest shared date of this batch's lines; SHARED_ELSEWHERE with the sharer's user id and time where given); the read's failures follow 004 FR-034 (401 or 403 NOT_ELIGIBLE (NOT_PERMITTED), a bad request TECHNICAL_FAILURE (REQUEST_REJECTED)), except that a failure that may pass, or a day not yet shown shared on every one of those offences, parks the row with ALL_TARGETS_SHARED_PENDING, stopping any resumed attempt. It changes only that row and its own batch. A failed read is logged once, without a body.
- **FR-019**: Each outcome MUST be recorded on the row with its status, a failure code from CONFLICT_PENDING, ALL_TARGETS_SHARED_PENDING, NOT_PERMITTED, SAVE_RESULTS_NOT_PERMITTED, SHARE_NOT_PERMITTED, HEARING_LOCKED, SHARE_RESULTS_FAILED, RESULTS_VALIDATION_FAILED, UNRECOGNISED_HEARING_ERROR or REQUEST_REJECTED (none for SUCCESS and SHARED_ELSEWHERE here; 006 writes UNATTRIBUTED), and a detail of non-identifying facts only. Users see only the label.

**Consistency**
- **FR-020**: Applying an event MUST be all or nothing across the row, its slot, the ownership record and the batch's counts and status, MUST happen at most once whatever the redeliveries, sweeps, restarts or instances, and MUST leave the event unapplied for retry if interrupted.
- **FR-021**: Applying events concurrently with the pipeline and reconcile MUST NOT lose or blindly overwrite another's change, MUST NOT deadlock, and MUST NOT erase the row's record of the commands it sent.
- **FR-022**: A move to a final status or UNCONFIRMED MUST, in the same change, free the slot that row holds (never another row's slot for the same hearing) and leave the row neither claimed nor due.

**Roll-up and search**
- **FR-023**: Each move to a final status MUST update the batch by 004's roll-up rule (004 FR-014) in the same change; a late success MUST recompute a batch already COMPLETED, PARTIAL or FAILED. A batch refused at submit is never rolled up.
- **FR-024**: The statuses recorded here are what search reads to hide, label and count hearings (002): a hearing stops being hidden as in flight, and stops counting for its submitter, in the change that makes it final; while UNCONFIRMED it stays hidden and counted.

**Records, privacy and calls**
- **FR-025**: Log lines about kept events MUST follow 007's log context (007 FR-007, FR-015) and carry only identifiers and codes (event name and id, bulkId or the `batchRef` that replaces it under 003 FR-033a, hearing id, attempt, step, the command reference of 004 FR-043, statuses, failure code, and hearing's error type and code only for a pair FR-012 maps, an unmapped pair logged as UNRECOGNISED_HEARING_ERROR); never the correlation id as received, payloads, free-text reasons, validator messages, user or defendant ids or names, dates of birth, URNs or account numbers.
- **FR-026**: This feature MUST NOT send any hearing command. Its only Common Platform call is the read of FR-018, made as the submitter with the pipeline's timeouts.

### Key Entities
- **Outcome event**: one of hearing's six public events, with an event id, a name, a payload and bulk's correlation id (one per command sent, naming the batch, hearing, date, attempt, step and, for attendance, the defendant).
- **Kept event**: an answer to a bulk command, stored once per event id; state RECEIVED, APPLIED or ERROR, with a reason and a count of failed applications.
- **Hearing row**: written here are its status, step progress, failure code and detail, sharer and shared time (SUCCESS and SHARED_ELSEWHERE) and its first and last UNCONFIRMED times; its in-flight slot is freed here. Its record of the commands it sent is read, never erased.
- **Batch**: its status (IN_PROGRESS, COMPLETED, PARTIAL, FAILED; REFUSED untouched) and counts are written here.
- **Draft-ownership record**: the hearing, date, version bulk wrote and batch; written here on a confirmed save.

## Success Criteria *(mandatory)*

### Measurable Outcomes
- **SC-001**: Every row of the FR-012 table is covered by a test that delivers the event through the subscription, in the shape hearing sends it, for a hearing waiting on that step, and finds the stated status, failure code, slot release and search result.
- **SC-002**: In performance-test scenarios 2 (three batches of 100 at once) and 3 (the busy hour), with clerks' live traffic, each of bulk's answers is applied within 1 minute of hearing publishing it (or within one further sweep interval if left for the sweep), and none is left unapplied between scenario 3's batches.
- **SC-003**: Across the redelivery, replay, duplicate-success and termination tests, each event is stored once and ends APPLIED or ERROR once: zero double changes to a row, slot, ownership record or batch; a failure count survives a restart and the event is ERROR at exactly the limit.
- **SC-004**: With the service stopped for 10 minutes mid-batch and then started, every answer published meanwhile is applied once and every hearing whose share succeeded ends SUCCESS.
- **SC-005**: An event not in the bulk format, or naming a batch, hearing or date the service does not hold, leaves nothing stored and no log line at information level or above; one not in the bulk format costs no batch-store read, one in the bulk format at most one.
- **SC-006**: After any sequence of answers for a batch (late successes, the two-batch case and every 207 interleaving with a version rejection or a resume, in both orders), each batch's status and counts agree with its rows, no slot is held by a final or UNCONFIRMED hearing, and no hearing that hearing has said is shared is resumed or made CONFLICT.
- **SC-007**: Tests deliver payloads carrying users' names and ids, free-text reasons, validator messages and offence titles; no stored event, failure detail or log line holds any of them or the payload as received, and the defendant id is stored only for matching (FR-008), never in a failure detail or log line.
- **SC-008**: Early and late answers are handled: the row changes once, no command is sent that had not passed 004's last check before the send when the answer or settling outcome was applied (one that had goes out once, writes nothing and its answer changes nothing), and no answer to a command bulk sent is lost. Across all tests no hearing command is sent and every Common Platform call carries the submitter's id.

## Assumptions

- Outcomes come from the shared durable subscription for now. If hearing offers a subscription model for its events, the service moves to it by replacing the source behind FR-001's outcome source; the steps and the rules here do not change. Performance testing checks the event-volume load (SC-002): consumer CPU, subscription depth and time to drop foreign events at a production-like rate of the six events.
- Hearing carries the client correlation id onto all six events, failure paths included, and its codes and payload fields are stable; fixtures follow what hearing actually sends.
- Stated difference from the solution design's table list, to raise with the design owner before planning: kept events hold named fields and a failure count rather than the `payload` column the design lists (Principle VII and a durable ERROR limit). The hearing row also holds the UNCONFIRMED times and every share id sent (the latter held by 004).
- Early answers are matched by correlation id: kept, and applied once the row records the command. With the command recorded before it is sent this is rare, so a kept event that never matches costs one stored row until its hearing row is final.
- Stated difference from the solution design's handling of rejections, to raise with the design owner: the design settles a STATE "207" with one read (our lines SUCCESS, otherwise SHARED_ELSEWHERE); when that read fails or does not yet show the day shared (the read model lags), this spec parks the row for reconcile (FR-018) rather than calling it SHARED_ELSEWHERE.
- A STATE "207" is recorded until the row is final, and a transient or lagging read parks the hearing for reconcile rather than retrying here; an unrecognised rejection is TECHNICAL_FAILURE so it shows the label and is alerted. A save refused with STATE "201" because the day was shared after bulk's read is NOT_ELIGIBLE, as the design maps it, so the batch counts it as not done.
- The leftover-draft rule and how long the label lasts (an open design question) are search rules owned by 002; if that question drops the leftover-draft rule, the ownership write of FR-014 goes with it.
- The results validator's blocking switch is off today, so VALIDATION_FAILED is not expected at go-live but is handled. Starting values (sweep every minute, 5 failed applications, 5 redeliveries) may be tuned by performance testing.

## Dependencies and prerequisites

- **002-search-alignment**: reads the statuses and the draft-ownership record for hiding, the label, failed-first and retry selection. VALIDATION_FAILED and the record are created by 004's migration.
- **003-batch-submit**: batches and rows exist, with the submitter's id and hearing date; a batch whose every hearing was NOT_TAKEN is REFUSED.
- **004-hearing-pipeline**: issues the correlation ids (FR-017) and records each command as sent before sending it, un-recording only a try not sent (FR-005, FR-034a); keeps every attempt's share id that may have been sent (FR-017a); owns the outcome source port and the dispatch gate that keeps commands unsent until this feature's source is active (FR-008a); deterministic result line ids (FR-024); the shared-day rule (FR-020) and call-outcome table (FR-034); the in-flight slot, a confirmation taking effect while a worker holds the row (FR-039), the roll-up rule (FR-014) and changes that neither deadlock nor overwrite (FR-006).
- **006-reconcile** (follows): the expired-wait rule, which calls for the one attendance repeat or makes the row UNCONFIRMED (FR-001, FR-002); settling parked rows, ALL_TARGETS_SHARED_PENDING only as SUCCESS or SHARED_ELSEWHERE (UNATTRIBUTED at a give-up) (FR-013, FR-019); the one resume (FR-016, FR-017), the give-up and its verification (FR-021a), and the joint interleaving tests. Until it lands, a hearing whose answer never comes stays in flight (004 FR-033).
- **007-observability** (follows): subscriber lag, dead-lettered events, kept events in ERROR or waiting too long, foreign-event counts and the late-success event.
- **API contract**: no endpoint or field added; builds against api 0.4.0, the release 003 pins. `failedToShare` and `inFlightCount` carry what 002 defines.
- **Hearing (cross-team)**: the six public events with the correlation id carried over and the codes of FR-012; the access rule on the day's shared-results read must admit the bulk permission (a permission check) or permission.
- **Platform**: the public event topic, the durable subscription and its redelivery and dead-letter settings in each environment.
- **Constitution**: Principles IV and V as amended in 1.1.6 for paths with no inbound request; the Technology Stack gains the kept-event store and the subscription (PATCH) when this lands.

## Out of scope

- Sending commands, the read step, retries and back-off, and the claim on a row (004); waits, repeat attendance, UNCONFIRMED on timeout, settling parked rows, the give-up and freeing orphaned slots (006).
- Search rules, including how a shared hearing is kept out of search while hearing's read model lags (002); moving to a subscription model offered by hearing (a later change behind FR-001's outcome source), and any change to hearing.
- Metrics, alerts, dashboards and the runbook (007); removing the subscription from an environment; purging kept events, batch data and draft-ownership records (once retention is decided; a later increment).
- AEC next-hearing slot booking: deferred to a later AEC slice.
- A batch status screen, a failed-only filter, a dashboard, batch read endpoints, and business-rule validation of results (a later story).
- The user interface: the banner, the label and the "Result individually" link belong to the bulk resulting component of the existing hearing user interface.
