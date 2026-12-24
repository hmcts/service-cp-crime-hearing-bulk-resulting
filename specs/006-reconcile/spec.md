# Feature Specification: Reconcile: waits, give-up and unconfirmed hearings

**Feature Branch**: `006-reconcile`
**Created**: 2026-12-02
**Status**: Draft
**Input**: the Confluence page "Bulk resulting for enforcement: solution design" (https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203): how the background work runs, give-up, reconcile (apart from its AEC parts), concurrency, outcomes and what the user sees, the tables, the reconcile tests and the open question on starting values for the waits; stories CRA-401

Once a batch is handed over, each hearing is saved, has its attendance recorded and is shared one
step at a time (004-hearing-pipeline), and each step's outcome is learned from hearing's public
events (005-outcome-events). This feature covers what happens when an outcome does not arrive: the
wait that runs out, a scheduled reconcile that settles hearings from hearing's own record, the
give-up that turns an unconfirmed hearing into "Failed to share", and the freeing of in-flight slots
left behind. It adds no endpoint and changes no REST response.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - A hearing whose outcome never arrives stops holding up the batch (Priority: P1)

If hearing reports no outcome within the event wait (60 seconds to start), the hearing stops where
it is: it becomes UNCONFIRMED, nothing more is sent for it, and it gives back its in-flight slot so
the rest of the batch keeps moving. An attendance is sent once more before that. The hearing stays
hidden from every user's search, because it may yet turn out to be shared.

**Why this priority**: one lost event would otherwise hold a slot indefinitely; ten would stop all bulk resulting.

**Independent Test**: stub hearing to accept commands and publish no event; run one hearing to its save, attendance and share steps in turn, let the wait pass, and check the row, its slot, the commands sent and the search.

**Acceptance Scenarios**:

1. **Given** a save or share sent with no outcome, **When** the wait passes, **Then** the row is UNCONFIRMED, its slot is free, and no further command is sent for it; an outcome that arrives first moves the row on as normal.
2. **Given** an attendance accepted with no outcome, **When** the wait passes the first time, **Then** the same command is sent once more for that defendant with the same correlation id; **when** it passes again, **Then** the row is UNCONFIRMED.
3. **Given** a save or share whose call timed out after the request was sent, **When** the wait passes, **Then** it is not sent again and the row is UNCONFIRMED; an attendance in the same position gets its one repeat first.
4. **Given** an UNCONFIRMED hearing, **When** any user searches its court and date, **Then** it is not listed, and another batch cannot take it.

### User Story 2 - Unconfirmed hearings are settled from hearing's own record (Priority: P1)

Every reconcile interval (5 minutes to start), reconcile reads each UNCONFIRMED hearing's shared
results from hearing, as the user who submitted the batch, and settles it.

**Why this priority**: an event can be lost, late or never raised; hearing's record is the truth.

**Independent Test**: seed UNCONFIRMED rows (some parked by 005 as CONFLICT_PENDING or ALL_TARGETS_SHARED_PENDING) with two offences read, stub hearing's share-result query (shared on both, one or neither), run reconcile, and check the statuses, slots, batch roll-up and the user id on every hearing call.

**Acceptance Scenarios**:

1. **Given** the day is shared on every offence the row read, with one or more of this batch's result lines, **When** reconcile runs, **Then** the row is SUCCESS, with the batch's submitter as `shared_by` and the start (Europe/London) of the latest shared date of this batch's lines as `shared_at` (dev team decision, 22 Dec 2026), however recently it became UNCONFIRMED.
2. **Given** the day is shared on every offence read with none of this batch's lines (a clerk shared it in Manage Hearing), **Then** the row is SHARED_ELSEWHERE, recording the sharer's user id and shared date where given, never a name.
3. **Given** a row parked as CONFLICT_PENDING and the day not shared, or shared on only some offences read (partly shared), **When** reconcile runs after the settle delay, **Then** the row is CONFLICT and is listed with "Failed to share"; **before** the delay, **Then** it is unchanged. A partly shared day never settles a row as SUCCESS or SHARED_ELSEWHERE and never resumes one.
4. **Given** a row parked as ALL_TARGETS_SHARED_PENDING whose read shows the day not shared or partly shared, **Then** it is unchanged until its give-up deadline (read lag; never CONFLICT, never resumed); **when** a later read shows every offence shared, **Then** SUCCESS with this batch's lines, with the batch's submitter as `shared_by` and the start (Europe/London) of the latest shared date of this batch's lines as `shared_at`, otherwise SHARED_ELSEWHERE.
5. **Given** reconcile settles the last waiting hearing of a batch, **Then** the batch becomes COMPLETED, PARTIAL or FAILED by the usual roll-up.
6. **Given** hearing's read times out, fails or cannot be read, **Then** the row is unchanged on this run (unless past its give-up deadline) and the failure is logged and counted; **given** hearing refuses the submitter (401/403), **Then** the row is NOT_ELIGIBLE (NOT_PERMITTED), as any refused call is, except a row parked ALL_TARGETS_SHARED_PENDING, for which a refused read is a failed read. Every read carries the submitter's user id stored on the batch, never a system or other user's.

### User Story 3 - Give up after the budget, and show the failure (Priority: P1)

A hearing that cannot be confirmed within the give-up budget (30 minutes to start) of first becoming
UNCONFIRMED becomes NOT_SHARED, leaves the in-flight set, is listed again for every user with
"Failed to share", and an engineer is alerted (007). A give-up made while hearing could not be read
is checked again later; if bulk's share did succeed, the success wins. A row hearing already said
was shared on every offence (parked ALL_TARGETS_SHARED_PENDING) is never NOT_SHARED.

**Why this priority**: "Failed to share" is the only sign of failure users get; a hearing must never stay hidden and unresolved.

**Independent Test**: seed a row UNCONFIRMED 31 minutes ago with the day not shared; run reconcile; check NOT_SHARED, the slot, the label in search and the give-up log line. Repeat with reads failing at the give-up and showing this batch's lines later, with no success event.

**Acceptance Scenarios**:

1. **Given** an UNCONFIRMED row past its give-up deadline whose read shows the day not shared, **When** reconcile runs, **Then** it is NOT_SHARED (OUTCOME_NOT_CONFIRMED), verified, out of the in-flight set, and the batch is rolled up; partly shared, **Then** the same, unverified.
2. **Given** a NOT_SHARED hearing still eligible, **When** any user searches, **Then** it is listed with "Failed to share" and can be submitted again.
3. **Given** a give-up, **Then** one warning log line records the bulkId, hearing id, last step and whether it was verified.
4. **Given** reads that fail, **When** reconcile runs one second before the deadline, **Then** the row is unchanged; **at or after** it, **Then** it is given up as unverified; with the budget configured to 10 minutes, a row is given up 11 minutes after it first became UNCONFIRMED.
5. **Given** more rows past their deadline than one run can read, **Then** rows not read stay UNCONFIRMED and are read first by the next run; no row is given up without a read on the run that gives it up.
6. **Given** a row given up at its save step, **Then** no draft-ownership record is written for it (FR-020), and search treats the draft it finds as 002 does for any draft not recorded as bulk's.
7. **Given** an unverified give-up whose hearing bulk did share, with no success event, **When** a later check shows the day shared on every offence with this batch's lines, **Then** the row is SUCCESS, with the batch's submitter as `shared_by` and the start (Europe/London) of the latest shared date of this batch's lines as `shared_at`, and its batch rolled up again; **when** it shows the day not shared, or shared by others only, **Then** it stays NOT_SHARED, verified; partly shared, **Then** unverified.
8. **Given** a NOT_SHARED or resumed row, **When** a share success with this batch's correlation id arrives late or by replay, **Then** the row is SUCCESS, with the batch's submitter as `shared_by` and the time bulk received the success as `shared_at` (005 FR-016), and reconcile never changes it back.
9. **Given** an unverified give-up still unreadable when the verification period (24 hours to start) ends, **Then** it stays NOT_SHARED, is no longer read, and a warning log line records it.
10. **Given** a row parked as ALL_TARGETS_SHARED_PENDING not shown shared on every offence by its deadline (or not read), **Then** it is SHARED_ELSEWHERE (UNATTRIBUTED): done in the roll-up, hidden with no label, on the dashboard only and with no alert; a later share success with this batch's correlation id still makes it SUCCESS, with the batch's submitter as `shared_by` and the time bulk received the success as `shared_at` (005 FR-016).
11. **Given** unverified give-ups, up to the supported number, and then a backlog of UNCONFIRMED rows larger than any run can read, **Then** every give-up is still checked within its verification period; **given** more than the supported number, **Then** each one not reached in time ends unverified at its period end and is logged.
12. **Given** a STATE "207" for bulk's share applied after the give-up, **Then** the row is unchanged (only a share success changes a final row); an unverified give-up is still corrected by its later check (scenario 7).

### User Story 4 - Resume once a hearing at the step where it stopped (Priority: P2)

When an UNCONFIRMED hearing is not shared, reconcile gives it one more try from the step where it
stopped, within its budget, run by the normal pipeline under the cap: with this batch's draft saved
on it, confirmed by hearing (005), from the attendance of the defendant it was waiting for, or the
share once every defendant is confirmed; with its save unconfirmed and hearing's draft still at the
version the row read, by sending the save again. It never reads the draft again for its version or
offences.

**Why this priority**: it turns most lost outcomes into successes with no user action. The likely reason no event comes back is hearing being down, not a lost event, and resending is safe: hearing refuses a second share (STATE "207") before its version check, a share does not change the draft version, and a resent save is refused (VERSION "101") once anything is saved since.

**Independent Test**: seed UNCONFIRMED rows with the day not shared: one stopped at attendance for the second of two defendants, the first confirmed, and one stopped at its share, each with the ownership record and the draft at the version the row wrote; and one stopped at its save, with hearing's draft still at the version read; run reconcile; check each row is due at the step where it stopped (the second defendant, the share, the save), keeps the version and offences it read, holds or waits for a slot, and is never resumed twice.

**Acceptance Scenarios**:

1. **Given** a row stopped after its confirmed save, not parked, not resumed before, past the settle delay and within its budget, **When** reconcile runs, **Then** it is IN_PROGRESS in a new attempt (new correlation ids), due now, taking a free slot no higher than the cap if one is free, with the version and offences it read, its confirmed defendants and its share ids kept.
2. **Given** such a row stopped at attendance for its second defendant, the first confirmed, **Then** the pipeline sends the second defendant's attendance and then the share; the first defendant's attendance is not sent again.
3. **Given** such a row stopped at its share, every defendant confirmed, **Then** only the share is sent again; if bulk's earlier share landed, hearing answers STATE "207" and 005 applies its 207 rule (005 FR-018).
4. **Given** a row stopped at its save step with no confirmation, the day not shared and hearing's draft still at the version the row read, **When** reconcile runs, **Then** it is IN_PROGRESS at the read step in a new attempt, keeping that version and its offences, and the save is sent again at that version plus one; if anything was saved since, hearing refuses it (VERSION "101") and the row is parked CONFLICT_PENDING.
5. **Given** a row stopped at its save step with no confirmation and hearing's draft at the version read plus one, **Then** it is not resumed, no ownership is recorded, and it is given up NOT_SHARED at its deadline (FR-020).
6. **Given** no slot is free, **Then** the row stays due and takes one when a poller claims it; it never runs without one.
7. **Given** a resumed hearing becomes UNCONFIRMED again, **Then** it is not resumed again; its budget still counts from its first UNCONFIRMED.
8. **Given** a row past its save step with no draft, a draft at another version or no ownership record naming this batch; a row at its save step with another writer's draft or a draft at neither the version read nor the next; or a partly shared day, **Then** the row is not resumed.
9. **Given** a parked row, or one whose budget has ended by the time of reconcile's change, **Then** it is never resumed.
10. **Given** the cap lowered from 10 to 5 with slots 1 to 5 held, **When** a row is resumed, **Then** it takes no slot above 5.

### User Story 5 - The in-flight cap never shrinks (Priority: P2)

Reconcile frees any in-flight slot that no active hearing row records, judged from the rows, never
from how long the slot has been held.

**Why this priority**: a slot left behind by a fault lowers the cap for every user.

**Independent Test**: set a slot-holding hearing to a final status without freeing its slot; run reconcile; check that slot is free and a long-held slot of an active hearing is not.

**Acceptance Scenarios**:

1. **Given** a taken slot no PENDING or IN_PROGRESS row records, **When** reconcile runs, **Then** it is free.
2. **Given** a slot recorded by a PENDING or IN_PROGRESS row, however old, or an orphaned slot re-taken by another row before reconcile frees it, **Then** it is not freed.

### User Story 6 - Reconcile runs once at a time and never fights the pipeline (Priority: P2)

However many instances run, reconcile runs on one at a time, sends no commands, and loses safely to
a worker or event that changes a row first.

**Why this priority**: reconcile, the workers and the event listener change the same rows.

**Independent Test**: two or three instances on one database; fire the schedules together, kill the runner mid-run, and run reconcile alongside workers and events on one batch.

**Acceptance Scenarios**:

1. **Given** schedules firing together, **Then** exactly one instance runs reconcile.
2. **Given** the running instance dies mid-run, **Then** another runs reconcile after its lock lapses, and no change is half-applied.
3. **Given** an outcome applied or a worker claim while reconcile judges a row, **Then** reconcile's change loses and the row is judged again next run.
4. **Given** any run, **Then** no command is sent to any Common Platform context.
5. **Given** a run that overruns its turn, **Then** none of its changes lands after another run has started.
6. **Given** inconsistent timing settings, **When** the service starts, **Then** it refuses to start and names the setting; every run ends with one log line giving its outcome and counts.

### Edge Cases

- Hearing unavailable for a whole run: rows before their deadline are unchanged; rows past it are given up unverified and checked again later.
- Hearing's read model lags: no row is judged "not shared" until the settle delay has passed.
- A share lands after a give-up, or an instance is killed after sending a command: the hearing is shared once and the row ends SUCCESS when bulk's share landed.
- A clerk saves a draft over bulk's while UNCONFIRMED: no resume; given up at the deadline; 002 hides the hearing.
- A clerk changes attendance after bulk's: a resume sends attendance only for defendants not yet confirmed, so a clerk's change for a confirmed defendant is kept, and one for a defendant not yet confirmed is overwritten.
- Hearing down when a command was sent, so no outcome arrives: the resume sends again what may not have landed (the save only while hearing's draft is still at the version read); hearing refuses a second share (STATE "207") and a save over a newer draft (VERSION "101").
- The submitter's permission is withdrawn: UNCONFIRMED rows become NOT_ELIGIBLE; give-up checks fail until their period ends.
- A search racing a settlement may list a just-shared hearing once, with no label: a stated tolerance of the search's snapshot, not tested deterministically.
- Reconcile not running: rows stay UNCONFIRMED and hidden; alerting is 007's. An instance clock ahead of the database's settles, resumes or gives up nothing early.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: A sent command whose event wait passes with no outcome MUST be handled as soon as it falls due, by the pipeline's poller (004 FR-033), not on the reconcile schedule. This feature owns the rule the poller applies (FR-002).
- **FR-002**: An expired attendance (accepted, or timed out after sending) whose repeat is unused MUST call for its one repeat, unchanged (recorded and sent by 004 FR-030); any other expiry MUST move the row to UNCONFIRMED. Nothing else is resent (004 FR-036).
- **FR-003**: Every move to UNCONFIRMED this feature makes MUST free the row's slot, leave it unclaimed and not due, and record when it first and last became UNCONFIRMED (005's parks do the same, 005 FR-015, FR-022).
- **FR-004**: An UNCONFIRMED row MUST send nothing more unless a late answer (005) or a resume (FR-017) moves it on, and MUST stay in flight (hidden, not takeable) until it is final.
- **FR-005**: Reconcile MUST run on a schedule (every 5 minutes by default) on at most one instance at a time; when the instance running it dies, another MUST run it within a bounded time.
- **FR-006**: No change of a run MUST land after the run's turn has ended or after another run has started, however late or slowly the run proceeds.
- **FR-007**: Each run MUST free orphaned slots, check unverified give-ups, then settle UNCONFIRMED rows earliest deadline first; work not reached MUST be carried forward unchanged, and a backlog MUST NOT stop give-ups being checked.
- **FR-008**: Reconcile MUST NOT send any command; its only Common Platform calls are FR-011's reads.
- **FR-009**: Reconcile's changes MUST lose safely to a concurrent worker, event or run, leave no row half-changed or claimed, and never change a row a worker is running.
- **FR-010**: Every deadline, budget and delay MUST be measured on one clock shared by every instance, so an instance whose own clock runs ahead acts no earlier.
- **FR-011**: Reconcile MUST read a hearing's shared results for the batch's hearing date, and its draft only when that can decide a resume or a give-up, at most once per row per run, as the batch's submitter, with no system-user fallback.
- **FR-012**: A failed or unreadable read MUST NOT be taken as "not shared" and MUST leave the row unchanged, except at its give-up deadline; a refused read MUST make an UNCONFIRMED row NOT_ELIGIBLE (NOT_PERMITTED), as 004 FR-034 maps it, except a row parked ALL_TARGETS_SHARED_PENDING, for which it is a failed read. Each MUST be logged and counted.
- **FR-013**: After a read, judged by 004 FR-020's shared-day rule over the offences the row read, the first of these that holds MUST decide the row (data-model.md, Settling): (a) the day shared on every offence, with one or more of this batch's lines: SUCCESS, with the batch's submitter as the sharer and the latest shared date of this batch's lines (dev team decision, 22 Dec 2026); (b) the day shared on every offence, with none of this batch's lines: SHARED_ELSEWHERE, with the sharer and shared date where hearing gives them; (c) parked as CONFLICT_PENDING and the day not shared or partly shared: CONFLICT; (d) FR-016 holds: resumed (a save resend, FR-017a, included); (e) past its deadline: given up (FR-019); otherwise the row is unchanged. Only (a) and (b) may be decided before the settle delay. A partly shared day counts as not shared, except that it never resumes a row. A row parked as ALL_TARGETS_SHARED_PENDING MUST be settled only by (a), (b) or (e), waiting out a day not shown shared on every offence until its deadline.
- **FR-014**: Every final status reconcile writes MUST take the row out of the in-flight set and roll up its batch (004 FR-014), so search (002) lists CONFLICT and NOT_SHARED hearings with "Failed to share", NOT_ELIGIBLE ones with no label, and hides shared ones.
- **FR-015**: Reconcile MUST NOT change a final row except under FR-021a.
- **FR-016**: A row MUST be resumed only when it is not parked, has not been resumed, its budget has not ended, the day is not shared (partly shared included), and either its draft is this batch's at the version it wrote, as FR-020's evidence rule decides, or, at its save step with no confirmation, hearing's draft is still at the version the row read (FR-017a).
- **FR-017**: A resumed row MUST continue at the step where it stopped, in a new attempt, due now, holding a slot no higher than the cap if one is free. It MUST NOT read the draft again for its version or offences: the version and offences read, the defendants whose attendance is confirmed and the shares that may have been sent are kept, and only the awaited defendant, the current command and the attendance-repeat marker are cleared. Past its save, it is set at attendance with no defendant awaited when any defendant is confirmed, otherwise at the saved draft, so 004 sends the next defendant not yet confirmed, in the order read, or the share once all are. Its attendance carries the batch's choice and overwrites any recorded since for a defendant not yet confirmed.
- **FR-017a**: A row stopped at its save step with no confirmation MUST be resumed by sending the save again when the draft read shows hearing's draft still at the version the row read (bulk's save never landed): it goes back to the read step in a new attempt, keeping the version and offences read, and 004 sends the save at that version plus one, which hearing refuses (VERSION "101") if anything was saved since. A draft at the version read plus one with no confirmation MUST NOT be resumed: bulk cannot prove it wrote it, and the row is given up at its deadline (FR-019, FR-020).
- **FR-018**: A resumed row without a slot MUST wait for one, and MUST NOT be resumed a second time, even after a late answer moved it back in progress. One resume is a hard limit: 005 (data-model rule 9) treats attempt 1 as the only earlier attempt whose save can still be confirmed, so allowing a second resume would first need the hearing row to keep every attempt's save correlation id (a `save_correlation_ids` column).
- **FR-018a**: A row waiting for its resent save (IN_PROGRESS at the read or save step, or parked CONFLICT_PENDING by the resend's own VERSION "101" or "102") MUST NOT be given up or settled as CONFLICT before the settle delay has passed since it last became UNCONFIRMED: 005 confirms the resent save when attempt 1's draft-saved arrives late, and records ownership at the version read plus one.
- **FR-019**: A row MUST be given up on the first run at or after its deadline (first UNCONFIRMED plus the budget, and not within the settle delay of last becoming UNCONFIRMED) that reads it and cannot settle it: as NOT_SHARED (OUTCOME_NOT_CONFIRMED), recorded as verified or unverified; or, for a row parked ALL_TARGETS_SHARED_PENDING, as SHARED_ELSEWHERE (UNATTRIBUTED), with no verification.
- **FR-020**: Reconcile MUST record or rely on bulk's ownership of a draft only on the decided evidence, and never displace a newer bulk draft's record. The evidence is decided (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026; shared with 002 and 004): only hearing's correlated draft-saved for the save bulk sent, applied by 005 (005 FR-014), records ownership; without it nothing is recorded and nothing is resumed: a resumed claim whose record does not name the batch ends DRAFT_IN_PROGRESS, a row whose save was never confirmed is given up NOT_SHARED at its deadline unless hearing's draft is still at the version read, when 006 resends the save once (006 FR-017a), and the hearing stays hidden while its draft is unrecorded (fail closed). No "version and line ids match" rule applies, and 005's rule that attempt 1's late draft-saved records ownership stands. This feature resumes past the save only rows whose save 005 confirmed and writes no ownership record. A save resend (FR-017a) relies on no ownership record and writes none: hearing's draft at the version read shows bulk's save never landed, and ownership is recorded only when 005 confirms the resent save.
- **FR-021**: Each give-up MUST write one warning log line, in 007's log context (007 FR-007, FR-015), with the bulkId (or the `batchRef` that replaces it under 003 FR-033a), hearing id, last step, resulting status and code, and verification. A NOT_SHARED give-up is one 007 alerts an engineer on at once; an UNATTRIBUTED give-up, a correction and an unverified give-up at its period end are shown on the dashboard only.
- **FR-021a**: Unverified give-ups MUST be checked again until verified or the verification period ends, each at least once within its period while no more than a supported number (stated in the plan) are unverified, however large the UNCONFIRMED backlog; beyond that number, one not reached in time ends unverified at its period end; a check showing the day shared on every offence with this batch's lines MUST make the row SUCCESS, with the batch's submitter as the sharer and the latest shared date of this batch's lines, and roll up the batch. Each correction, and each give-up left unverified at the end of its period, MUST be logged.
- **FR-022**: A late share success with this batch's correlation id (005 FR-016) MUST always win, recording the batch's submitter as `shared_by` and the time bulk received the success as `shared_at` (dev team decision, 22 Dec 2026); nothing here may block or reverse it.
- **FR-023**: Each run MUST free every taken slot that no PENDING or IN_PROGRESS row records, judged from the rows (slots above a lowered cap included), and never a slot another row has since taken.
- **FR-026**: The interval, give-up budget, lock holds (at most and at least), run margin, connect timeout, read timeout, reads in flight, give-up checks per run, the most give-up checks per run and verification period MUST be configuration; the service MUST refuse to start on inconsistent values. None is published by `GET /config`. Starting values, dev team decision, 23 Dec 2026, to be confirmed by performance testing on STE-42: event wait 60 s (004's setting), interval 5 min, give-up budget 30 min, read timeout 10 s, 10 reads in flight, 10 give-up checks per run, verification period 24 h; the other settings' starting values are the plan's (Settings).
- **FR-027**: Each run MUST end with one log line giving its outcome (completed, cut off or failed) and counts. No log line may carry personal data, a user id or a response body.

### Key Entities

- **Batch** (003): the submitter's user id, hearing date, status and roll-up; rolled up here when its last row is settled or a give-up is corrected.
- **Hearing row** (003, 004, 005): status, step and attempt. This feature adds: resumed, given up at, last checked at, give-up verified.
- **Statuses written here**: UNCONFIRMED and IN_PROGRESS on a resume (in flight); final SUCCESS, SHARED_ELSEWHERE, CONFLICT, NOT_ELIGIBLE, NOT_SHARED. Parking reasons (005): CONFLICT_PENDING, ALL_TARGETS_SHARED_PENDING; failure codes here: OUTCOME_NOT_CONFIRMED, NOT_PERMITTED, UNATTRIBUTED (on SHARED_ELSEWHERE).
- **In-flight slot** (004): one of the capped slots, held by one hearing, freed only through that hearing.
- **Hearing's record**: the share result and draft, read from hearing as the submitter, never stored.
- **Draft-ownership record** (004's store; written by 005, read here; FR-020): which bulk batch wrote a hearing's draft.

## Success Criteria *(mandatory)*

- **SC-001**: When hearing never reports an outcome, the slot is free within 70 seconds of a save or share being sent, and 130 seconds of an attendance's first send (starting values).
- **SC-002**: Within a threshold workload of 100 overdue rows, every row is settled or given up within 39 minutes of first becoming UNCONFIRMED (43 if the previous runner has gone down), starting values.
- **SC-003**: Across the fault-injection tests (killed instance, lost, late and replayed events, clerk sharing, slot re-taken, cap lowered), no hearing is shared twice, each ends in exactly one final status, batch counts match rows, the draft-ownership record never goes back to an older version, and no slot above the cap is taken.
- **SC-004**: An orphaned slot is free by the end of the next run.
- **SC-005**: With three instances, exactly one runs at a time, no change lands after another run starts, and runs start at most one interval apart (9 minutes 15 seconds if the runner dies: the interval plus the 4 min 15 s lease).
- **SC-006**: Every give-up, correction and expired unverified give-up has its log line; no log line holds personal data, a user id or a response body.
- **SC-007**: Every acceptance scenario and edge case of this feature passes as an automated test.

## Assumptions

- The give-up budget counts from the first UNCONFIRMED; neither a resume nor a late answer resets it. The settle delay is the event wait (004's setting); it applies before CONFLICT, a resume and a give-up, not before SUCCESS or SHARED_ELSEWHERE.
- An attendance that timed out after sending is treated as accepted. A failed read does not hold back a give-up; it is recorded as unverified and checked again.
- Another sharer found after an unverified give-up leaves the row NOT_SHARED. A row parked ALL_TARGETS_SHARED_PENDING is one hearing said was shared on every offence, so its give-up ends SHARED_ELSEWHERE (UNATTRIBUTED), never NOT_SHARED (005 FR-015).
- Reconcile's read settings (10 s timeout, 10 in flight, 10 checks per run) and the 24-hour verification period are starting values (dev team decision, 23 Dec 2026; FR-026), to be confirmed by performance testing on STE-42.
- Reconcile's reads act as the stored submitter with no inbound request; this is the slice's reading of constitution Principles IV and V for background work.
- Hearing's access rules for the two queries admit existing groups until they admit the bulk permission (a permission check).

## Dependencies and prerequisites

- **002-search-alignment**: hides in-flight hearings; labels CONFLICT and NOT_SHARED; recognises bulk's leftover draft.
- **003-batch-submit**: the batch, its rows and the submitter's user id.
- **004-hearing-pipeline**: poller, claims, numbered slots and the cap; event wait (FR-032); sending the attendance repeat (FR-030); running a resumed row; the shared-day rule (FR-020); the roll-up rule (FR-014); the one table of call outcomes (FR-034); the dispatch switch, which stays off until this feature's expired-wait rule is in place (FR-008a). Reconcile runs whether dispatch is on or off.
- **005-outcome-events**: parking as CONFLICT_PENDING and ALL_TARGETS_SHARED_PENDING (FR-015); the draft-ownership record on a confirmed save (FR-014); late answers (FR-017) and late successes (FR-016), through its outcome source; STATE "207" (FR-018).
- **007-observability**: names, measurements, the dashboard and the alerts on this feature's signals.
- **API contract**: `api-cp-crime-hearing-bulk-resulting` 0.4.0, the release 003 pins; this feature adds nothing to it.
- **Hearing context (external)**: `hearing.get-share-result-v2` and `hearing.get-draft-result-v2`, as the submitter. No hearing change.

## Out of scope

- AEC next-hearing slot booking: deferred to a later AEC slice.
- Sending commands and back-off (004); applying events and the late-success rule (005); alert rules, dashboards and the runbook (007).
- An access re-check of a resumed row: there is none to make or skip, as the pipeline makes no permission check after the submit (004 FR-018, dev team decision, 23 Dec 2026); a resumed row's commands, sent as the submitter, rely on hearing's own access control.
- Data purge and retention (not yet decided); how long the "Failed to share" label lasts (an open design question); a failed-only filter or status screen; a second resume; any change to Common Platform contexts or the user interface.
