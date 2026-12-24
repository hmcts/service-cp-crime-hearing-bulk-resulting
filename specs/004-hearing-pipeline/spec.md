# Feature Specification: Per-hearing pipeline: save draft, attendance, share, as the submitter

**Feature Branch**: `004-hearing-pipeline`
**Created**: 2026-12-02
**Status**: Draft
**Input**: the Confluence page "Bulk resulting for enforcement: solution design" (https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203): how the background work runs, the per-hearing pipeline (setting the correlation id on commands, state changes and concurrency), what is stored for the pipeline, the batch roll-up, bulk's leftover draft, the hearing commands and their bodies, security (acting as the submitter), the hearing row and the in-flight slots, the in-flight cap and the pipeline tests; stories CRA-398 (attendance) and CRA-401 (share the results)

Once 003-batch-submit has handed a batch over, its hearing rows are PENDING and due at once, and the submitter has been told the results are being shared. For each hearing, in the background, this feature does what a resulter does by hand in Manage Hearing: save a draft, record attendance, share. It acts as the submitting user, through hearing's existing commands, and keeps the number of hearings in flight under a cap shared by every instance of the service.

Hearing reports each command's outcome only in a public event. 005-outcome-events records each outcome on the hearing row and 006-reconcile decides what happens when none comes; this feature acts only on what is recorded on the row (FR-038). In its tests hearing is stubbed and each outcome is written to the row as 005 or 006 would write it. User Stories 1 to 3 are one deliverable (the share waits for attendance, attendance for the save). User Story 4 is built with them; User Story 5 hardens them.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - The selected hearings are saved and shared as the submitter (Priority: P1)

The court user ticked enforcement hearings, entered the results once and chose "Continue and share results". Each hearing is saved with those results on every offence of every case, then shared. Hearing records the submitter as the person who resulted it, as for a hearing shared by hand.

**Why this priority**: This is what bulk resulting is for; without it a submitted batch does nothing.

**Independent Test**: Hand over a batch of three hearings with no drafts, stub hearing, record each step's outcome on the row as 005 would, and check the commands sent: order, headers and bodies.

**Acceptance Scenarios**:
1. **Given** a handed-over batch of three PENDING hearings with no draft, **When** the pipeline runs, **Then** each hearing is read and saved at version 1, and nothing more is sent for it until its save is recorded as confirmed.
2. **Given** a hearing whose save and every defendant's attendance are recorded as confirmed, **Then** the share is sent at version 1 with `courtClerk` set to the clerk profile captured at submit and the draft's result lines, each carrying `delegatedPowers` set to that profile.
3. **Given** any command sent, **Then** it carries `CJSCPPUID` set to the submitter's id stored on the batch and `CPPCLIENTCORRELATIONID` set to `bulkId:hearingId:hearingDay:attempt:step[:defendantId]`, recorded on the row before the command was sent.
4. **Given** a hearing with two cases and three offences and a template of two results, **Then** the draft and the share each carry six lines, with line ids that are the same on every replay and `orderedDate` set to the batch's hearing date.
5. **Given** a batch for yesterday's hearing (a next-day retry), **Then** every `orderedDate` is yesterday and every share line's `sharedDate` is today. **Given** a batch for a future hearing date (accepted at submit, 003 FR-005), **Then** every `orderedDate` is that hearing date and every share line's `sharedDate` is today.
6. **Given** a save, attendance or share recorded as sent, **Then** the row is next due at that step's deadline (60 seconds later, to start), and no other command is sent for the hearing meanwhile.

### User Story 2 - Attendance is recorded for every defendant before the share (Priority: P1)

The user chose one attendance for the whole batch ("Not present" by default). Bulk records it for every defendant on every hearing it has saved, replacing any attendance already recorded, and shares only once every defendant's attendance is on record, as Manage Hearing requires.

**Why this priority**: Manage Hearing will not share without attendance for every defendant.

**Independent Test**: Record a hearing's save as confirmed and check the attendance commands sent, one defendant at a time, as each confirmation is recorded; then check when the share is sent.

**Acceptance Scenarios**:
1. **Given** two defendants and attendance NOT_PRESENT, **When** the save is recorded as confirmed, **Then** attendance is sent for the first defendant only, the second once the first is confirmed, and the share once both are.
2. **Given** a defendant a clerk had recorded as IN_PERSON, **Then** the batch's attendance is sent anyway, replacing it; an organisation defendant is sent the same way, with the same three choices.
3. **Given** a save not confirmed (for example parked by 005 after a version conflict), **Then** no attendance is ever sent.
4. **Given** the same defendant id under two cases, **Then** one attendance is sent for it.
5. **Given** 006 resumes a hearing with two defendants as a new attempt, the first defendant's attendance confirmed in the earlier attempt, **Then** attendance is sent for the second defendant only, with correlation ids carrying the new attempt, the draft-ownership record names this batch and the saved version before that attendance is recorded as sent, and the share follows as usual; with both confirmed, only the share is sent.

### User Story 3 - A hearing that cannot be bulk resulted is stopped before anything is written (Priority: P1)

Between search and a hearing's turn, a clerk may have shared it or started a draft, or the hearing may have changed. The pipeline checks the hearing first, as the submitter, and stops without writing anything when it is not safe to go on.

**Why this priority**: Writing to a hearing someone else is resulting, or that is no longer an eligible enforcement hearing, would corrupt court records.

**Independent Test**: Stub hearing's queries for each case below, run the read step, and check the status and code recorded, the batch roll-up, and that no command was sent.

**Acceptance Scenarios**:
1. **Given** the hearing day already shared on every offence read, with one or more of this batch's lines, **Then** the row is SUCCESS, with the batch's submitter as who shared it and the latest shared date of this batch's lines, and nothing is written to hearing; **given** none of them, **Then** SHARED_ELSEWHERE, with the sharer's id and shared date where hearing gives them; **given** it shared on only some offences, **Then** NOT_ELIGIBLE (PARTLY_SHARED) and nothing is written.
2. **Given** the hearing now has more than one day, is not on the batch's date, is not at the batch's court centre, has a court application or has no offence, **Then** the row is NOT_ELIGIBLE with MULTI_DAY, WRONG_DATE, WRONG_COURT, HAS_APPLICATION or NO_OFFENCES.
3. **Given** a draft saved by another user, **Then** the row is DRAFT_IN_PROGRESS; **given** hearing's legacy no-draft answer (no `version`), **Then** the hearing is saved at version 1; **given** bulk's own leftover draft at version 3, **Then** it is saved over at version 4.
4. *(Removed, dev team decision, 23 Dec 2026: the access re-check and its batch sweep; see FR-018.)*
5. *(Removed with scenario 4: the pipeline reads no permissions from usersgroups.)*
6. **Given** hearing answers 401 or 403 for a hearing, **Then** that hearing becomes NOT_ELIGIBLE (NOT_PERMITTED) and no other hearing is changed by it.
7. **Given** a stored template with broken links accepted under template check mode `log-only` or `off`, **Then** each hearing becomes TECHNICAL_FAILURE (TEMPLATE_LINK) before any call, without a slot, even while every slot is held.
8. **Given** a batch of three, one NOT_TAKEN, **When** one is found SHARED_ELSEWHERE and the other NOT_ELIGIBLE, **Then** the batch becomes PARTIAL (3 hearings, 1 done, 1 not done, 1 not taken); **given** every taken hearing NOT_ELIGIBLE, **Then** FAILED.

### User Story 4 - Hearing and its clerks are protected by a cap on hearings in flight (Priority: P1)

Clerks resulting single hearings share hearing's command capacity with bulk. However many instances run, no more than the configured number of hearings (10 to start) are in flight at once, and batches from different courts are served in turn.

**Why this priority**: A batch of 100 must not slow a clerk's single-case share, which times out after 60 seconds.

**Independent Test**: Run three instances against 100 due hearings with a cap of 10, hearing stubbed and outcomes recorded slowly; sample how many hearings hold a slot, and which start next.

**Acceptance Scenarios**:
1. **Given** three instances, 100 due hearings and a cap of 10, **Then** at no moment do more than 10 hold a slot; the eleventh starts only when a slot is freed, a hearing waiting for an outcome still holds its slot, and a hearing moving to a final status releases its slot in the same change.
2. **Given** every slot held, **When** a held hearing's outcome is recorded, **Then** its next step runs on the next poll, ahead of hearings waiting for a slot.
3. **Given** the cap raised from 10 to 15 and the service restarted, **Then** up to 15 run at once; **given** it lowered to 5, **Then** hearings holding slots 6 to 10 finish and no hearing then takes a slot above 5; **given** instances at 10 and 5 during a rolling deploy, **Then** the one at 5 never takes a slot above 5 and no more than 10 hold a slot.
4. **Given** batch A's hearings became due before batch B's, **Then** free slots go oldest due first, so B is served in turn and not overtaken by later hearings.

### User Story 5 - Work carries on through crashes, slow calls and hearing outages (Priority: P2)

An instance can stop at any moment, a call can hang, and hearing can be down for a while. No hearing is lost, none is shared twice, and work resumes by itself.

**Why this priority**: The happy path works without it, but a batch of 100 will meet a restart or an outage, and the user has already been told the results are being shared.

**Independent Test**: Fault injection with hearing stubbed: stop instances between steps, stall workers until another instance takes their rows, make hearing unavailable for set periods; check commands sent and rows.

**Acceptance Scenarios**:
1. **Given** an instance stops after recording a command as sent, whether or not it sent it, **Then** no instance sends it again; the row waits for its deadline and is then handled by FR-033.
2. **Given** a worker stalled until another instance has taken its row, or 005 records a confirmation while a worker holds the row, **When** the worker resumes, **Then** it sends nothing it had not begun to send and its writes change nothing; a confirmed row's next step is sent by any instance.
3. **Given** hearing refuses connections for 10 minutes, **Then** hearings holding slots retry at 5, 10, 20 and 40 seconds and then every 2 minutes, none fails, and the batch carries on when hearing returns; **given** 20 minutes, **Then** each becomes TECHNICAL_FAILURE (DEPENDENCY_UNAVAILABLE) 15 minutes after its step started and the rest of the batch continues.
4. **Given** a command answered with a 5xx, a read timeout or a reset after the request was written, **Then** it is neither retried nor backed off: the row waits for its outcome as if accepted, a save or share is never sent again in the attempt, and an attendance only as its one repeat.
5. **Given** a command (an attendance repeat included) refused before any byte was written, **Then** it is sent again after the back-off with the same correlation id, unless an outcome has been recorded first; **given** 400, 404, 409 or 415, **Then** the row is TECHNICAL_FAILURE (REQUEST_REJECTED) at once.
6. **Given** a rolling deploy mid-batch, **Then** no hearing is lost, none is left claimed and none is shared twice; **given** an UNCONFIRMED or final row, **Then** it is never claimed.
7. **Given** 006 is not yet built and a deadline passes with no outcome, **Then** nothing is sent and the row is due again one event wait later, still IN_PROGRESS with its slot; once 006 is deployed, its next claim hands it to 006's rule.
8. **Given** a request held up in an instance that froze while sending it, **When** it reaches hearing late, **Then** it is the request recorded as sent, unchanged; a late save or share is refused by hearing if anyone saved or shared since, and otherwise its outcome settles the row as 005 records it.

### Edge Cases

- A defendant or offence added or removed between submit and the read step: the pipeline uses what hearing shows at the read.
- Bulk's save at version 1 rejected as out of sequence (someone saved after bulk's read): 005 parks the row; the save is never resent.
- A clerk shares between bulk's save and share: settled as SUCCESS or SHARED_ELSEWHERE by the shared-day rule (FR-020), via 005 or 006.
- A clerk changes attendance after bulk's attendance and before its share: shared with the clerk's entry, no extra check; the attendance repeat, or a resumed attempt overwriting a clerk's change made in between for a defendant whose attendance bulk had not yet confirmed, is accepted; a resumed attempt does not send attendance again for a defendant already confirmed.
- The day shared on every offence with some of this batch's lines and others (a clerk finished bulk's draft): SUCCESS; shared only by an earlier bulk batch's late command: SHARED_ELSEWHERE.
- A 2xx answer that cannot be read or lacks what the step needs: TECHNICAL_FAILURE (UNREADABLE_RESPONSE), no retry.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: Each hearing row of a handed-over batch MUST be the unit of work; only PENDING or IN_PROGRESS rows that are due MAY be run, never UNCONFIRMED or final ones, and no change this feature makes leaves a PENDING or IN_PROGRESS row without a due time.
- **FR-002**: No row MAY be run by two instances at once, and an instance MUST NOT wait on a row another is running.
- **FR-003**: A row held by an instance that stopped or froze MUST be run again by another within a bounded time (2 minutes to start). [NEEDS CLARIFICATION: how long a run may hold a row, fairness between batches and old and new instances together, to be settled in the build spike. Default: a row is claimed for 2 minutes with a processing deadline of 90 seconds, and each migration leaves the previous release working.]
- **FR-004**: A worker that has lost its hold on a row, or finds the row changed since it judged it, MUST change nothing; the row is judged afresh.
- **FR-005**: Each run MUST do one step (the read, or one command), and a command MUST be recorded on the row as sent, with its correlation id and deadline, before it is sent; no thread may wait for an event or sleep through a back-off.
- **FR-005a**: A worker that stalls after recording a command MUST NOT start sending it once its send window has passed; a command known not to have reached hearing is treated as not sent (FR-034a). A request already handed to the network, or sent just before an outcome or a restart, can still reach hearing late; FR-037 states its effect there.
- **FR-006**: Changes made by the pipeline, 005 and 006 to one batch MUST NOT deadlock or lose one another's change.
- **FR-007**: An instance MUST NOT take more rows than it can run at once (10 workers to start).
- **FR-008**: Rows waiting for a slot MUST be served oldest due first, so no batch is starved by another.
- **FR-008a**: An instance MUST NOT take work before it reports ready (007; readiness waits until the authorisation rules have loaded) or while command dispatch is switched off (the default), and MUST stop taking work once it begins to shut down. Dispatch MUST NOT be switched on until the outcome source (005) is active and 006's expired-wait rule is in place, so rows already PENDING are held until then.
- **FR-009**: The service MUST cap the hearings in flight across all instances at N (`bulkresulting.inflight.max-hearings`, default 10).
- **FR-010**: A row MUST hold a slot before any call; with none free it stays due.
- **FR-011**: A row MUST keep its slot for its whole pipeline, waits and back-offs included, and no other row may take it meanwhile.
- **FR-012**: Every move this feature makes to a final status MUST release the row's slot in the same change; every release, by any writer, frees the slot and clears the row's record of it together.
- **FR-013**: After the cap is lowered no hearing takes a slot above it; mixed caps during a deploy never put more hearings in flight than the largest running cap.
- **FR-014**: Each move to a final status MUST, in the same change, recompute the batch's counts (hearings, done, not done, not taken) and, once none is PENDING, IN_PROGRESS or UNCONFIRMED, its status: COMPLETED (all taken done), PARTIAL (some) or FAILED (none). SUCCESS and SHARED_ELSEWHERE are done; NOT_TAKEN is neither done nor not done; every other final status is not done. 005 (FR-023) and 006 (FR-014) apply this rule.
- **FR-015**: Every Common Platform call MUST carry `CJSCPPUID` set to the submitter's id stored on the batch; there is no system user for any step or retry.
- **FR-016**: The pipeline MUST call only hearing's `save-draft-result-v2`, `update-defendant-attendance-on-hearing-day` and `share-days-results` commands and its `get.hearing`, `get-draft-result-v2` and `get-share-result-v2` queries, each as the submitter, and, for the save only (FR-025), reference data's notepad parse (`referencedata.notepad.parse-result-definition`, the answer the hearing user interface builds its result form from) for each of the template's short codes on the hearing date, once per short code per batch on each instance while the answer is held (it expires after the back-off budget; a restart, a cache eviction or another instance reads it again) (contracts/consumed-apis.md, Reference data); never any other reference data query or the results validator.
- **FR-017**: Every command MUST carry a `CPPCLIENTCORRELATIONID` that names the batch, hearing, hearing day, attempt (from 1, raised only when 006 resumes), step and, on attendance only, the defendant, in the format of [contracts/consumed-apis.md](contracts/consumed-apis.md); a repeat of the same step reuses it.
- **FR-017a**: The service MUST remember, for each hearing row, every share correlation id that may have reached hearing, across attempts and after a final status, and only those: a share try shown not sent (FR-034a) is dropped from the record, so 005 applies a late share success (005 FR-016) only to a share that may have been sent.
- **FR-018** (removed, dev team decision, 23 Dec 2026): the pipeline MUST NOT make a permission check of its own. The only permission check is the submit's: `POST /batches` through the authorisation filter with the "Bulk resulting for Enforcement" permission rule (003 FR-036a), and bulk authorisation is granted at submission for the lifetime of the accepted batch. Every hearing call is still made as the submitter, so hearing's own access control applies: its 401 or 403 makes the row NOT_ELIGIBLE (NOT_PERMITTED) (FR-034). FR-018a (the re-check's rule) and FR-018b (the batch sweep to PERMISSION_WITHDRAWN) are removed with it. Reasons: bulk authorisation is granted at submission for the lifetime of the accepted batch, and hearing's own access control, applied to every call made as the submitter, is the control for any later change to the submitter's rights (its 401 or 403 makes the row NOT_ELIGIBLE (NOT_PERMITTED)); and a re-check per hearing cost a usersgroups read and a rules compilation each, a load that restarted a 1-CPU STE pod. Batches held while dispatch is off (FR-008a; the pre-release state, where PENDING rows can wait indefinitely) run on the submit-time authorisation too, with hearing's checks applying when they run. The authorisation filter therefore cannot be switched off (dev team decision, 24 Dec 2026): `authz.http.enabled` is `true` in `application.yaml` with no environment switch, and the service refuses to start with any other value.
- **FR-019**: The read step MUST record only the case, defendant, master defendant and offence ids, in hearing's order; nothing else of hearing's answers is stored.
- **FR-019a**: A shared day MUST be decided by FR-020; otherwise the first failing check of MULTI_DAY, WRONG_DATE, WRONG_COURT, HAS_APPLICATION, NO_OFFENCES makes the row NOT_ELIGIBLE with that code; otherwise FR-021 decides. Nothing is written to hearing.
- **FR-020**: A day is shared only when every offence the row read has a shared line; then it MUST give SUCCESS when any shared line is this batch's (FR-024), with the batch's submitter as the sharer and the latest shared date of this batch's lines (dev team decision, 22 Dec 2026), and otherwise SHARED_ELSEWHERE with the sharer's id and date where given. A day shared on only some of those offences is partly shared and settles nothing: at the read step it makes the row NOT_ELIGIBLE (PARTLY_SHARED). This is the service's one shared-day rule; 005 (FR-018) and 006 (FR-013) apply it.
- **FR-021**: A draft (a whole-number `version`) MUST be saved over when it is bulk's own leftover by 002 FR-015's rule, and otherwise make the row DRAFT_IN_PROGRESS. A whole-number `version` whose `resultLines` is absent or an empty object is no draft, with L = that version. The hearing UI's compressed form (a string `body` and `__metadata__`, no `version`) is a draft that is not bulk's (DRAFT_IN_PROGRESS). Hearing's legacy answer with a `targets` array and no `version` is no draft (L = 0); anything else is unreadable.
- **FR-022**: The read step MUST be a run of its own, after which the row is due at once for the save.
- **FR-023**: For every offence of every defendant of every case read, the pipeline MUST add one copy of each template line, in order, keeping its result fields and prompts and adding the ids of that offence, `orderedDate` (the batch's hearing date), `sharedDate` (FR-031), `delegatedPowers` (the clerk profile) and child links within that offence.
- **FR-024**: Result line ids MUST be the same on every replay and let this batch's lines be recognised on a hearing.
- **FR-025**: The save MUST carry the lines in the hearing user interface's draft form, so Manage Hearing can load, finish or discard the draft. Settled by the draft spike (STE-42, 18 Dec 2026, `draft-spike/README.md`): drafts written straight to `save-draft-result-v2` in the form contracts/consumed-apis.md gives (Draft line, Relations, Draft form) load, rebuild the edit form, share and discard in Manage Hearing like drafts it wrote itself. Each line's prompts are rebuilt in the draft's typed form from the template line and reference data's notepad answer for its short code on the hearing date, so each prompt's type is the one the hearing user interface's form gives it (`HIDDEN` for a hidden prompt choice, else its component type, such as `HCROOM`, else its type; a hidden name and address choice, which Manage Hearing never builds as an address group, makes the line undraftable); the share's flat prompts are never copied in. The notepad answers are read once per short code per batch on each instance while held (FR-016). The golden draft files are in `src/test/resources/draft`.
- **FR-026a**: A row of a batch whose template's own links are broken (003 FR-015's TEMPLATE_LINK) MUST become TECHNICAL_FAILURE (TEMPLATE_LINK) before any call and without taking a slot, even while every slot is held; no link is guessed.
- **FR-027**: The save MUST be sent at version L + 1, every save and share MUST carry a version, and a save hearing rejected MUST never be sent again.
- **FR-028**: For an attempt 006 resumed past the save (at DRAFT_SAVED, or at ATTENDANCE_SENT with no defendant awaited), the draft-ownership record MUST name this batch and the saved version before that attempt's first command is recorded as sent; otherwise nothing is sent and the row is DRAFT_IN_PROGRESS. This check MUST NOT apply to an attempt 006 resumed at READ to send the save again (006 FR-017a), which has no ownership yet: its save goes at L + 1 and 005 records ownership when it is confirmed. The ownership evidence is decided (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026; shared with 002 and 006): only hearing's correlated draft-saved for the save bulk sent, applied by 005 (005 FR-014), records ownership; without it nothing is recorded or resumed and the hearing stays hidden (fail closed). No "version and line ids match" rule applies. 005's rule that attempt 1's late draft-saved records ownership stands. This feature writes no record and only checks it.
- **FR-029**: Once the save is confirmed, the pipeline MUST send the batch's attendance for the hearing date for every distinct defendant, whatever is recorded, one at a time in the order read, the next once the previous is confirmed; a resumed attempt keeps the defendants already confirmed and continues with the first one not confirmed, in that order, or the share once all are (006 FR-017).
- **FR-030**: When 006's expired-wait rule (006 FR-002) calls for the one attendance repeat, the pipeline MUST send it with the same correlation id and value and a new deadline; a repeat not sent can be called for again.
- **FR-031**: The share MUST be sent only once every defendant's attendance is confirmed in the current attempt, at version L + 1, with `courtClerk` the clerk profile and the lines of FR-023, `sharedDate` the date sent (Europe/London).
- **FR-032**: A command recorded as sent MUST make the row due at its deadline (the event wait, 60 s to start); until then only an outcome, a resume, a final status or FR-034a changes it.
- **FR-033**: A row past its deadline with no outcome MUST be handed to 006's expired-wait rule (006 FR-002); until that rule is built, nothing is sent and the row waits another event wait, in flight. This feature MUST NOT write UNCONFIRMED.
- **FR-034**: Call results MUST be handled as follows (the service's one statement; 005 FR-018 and 006 FR-012 cite it for their reads, each with its own rule for a failure that may pass):

  | Result | Query | Command |
  |---|---|---|
  | 2xx | Use it; unreadable or incomplete gives TECHNICAL_FAILURE (UNREADABLE_RESPONSE) | Accepted: wait for the outcome |
  | 401 or 403 | NOT_ELIGIBLE (NOT_PERMITTED) | NOT_ELIGIBLE (NOT_PERMITTED) |
  | 408, 429, 5xx, read timeout, reset, or any failure after a byte was written | Back off (FR-035) | Uncertain: not resent; wait as if accepted |
  | Connection refused, connect timeout, or failure before any byte was written | Back off | Not sent (FR-034a), then back off |
  | Any other status (3xx, 400, 404, 409, 415 …) | TECHNICAL_FAILURE (REQUEST_REJECTED) | TECHNICAL_FAILURE (REQUEST_REJECTED) |
- **FR-034a**: A command not sent MUST be retried after the back-off with the same correlation id, keeping its slot; an outcome recorded first stands.
- **FR-035**: Retries MUST back off at 5, 10, 20 and 40 s, then every 2 minutes, for up to 15 minutes from the start of the step, after which the row becomes TECHNICAL_FAILURE (DEPENDENCY_UNAVAILABLE).
- **FR-036**: A command that may have reached hearing MUST NOT be sent again in the same attempt, apart from the one attendance repeat; a 401 or 403 on one row MUST NOT change others.
- **FR-037**: A command that may have reached hearing MUST never be sent again blind: a save or share goes out again only in a new attempt 006 starts after reading what hearing holds. A late request is left to hearing's own checks: a save is refused once the day's version has moved on; a share once all its offences are shared or the version has moved on, and otherwise it takes effect with bulk's lines (005's late success); a late attendance repeats bulk's value and may replace a clerk's later entry. Hearing does not deduplicate requests; closing this further needs a change in hearing.
- **FR-038**: The pipeline MUST move a row past a sent step only when its outcome is recorded on the row (005 FR-012, or a resume or save resend by 006 FR-017, FR-017a), never on a 2xx, a read or elapsed time; on each run it takes the next action the row's recorded state calls for.
- **FR-039**: An outcome recorded by 005 while a worker holds the row MUST take effect, and the worker's later write MUST change nothing in the batch store; when 005 and 006 race, the first change wins and the other is judged again. This guarantee is about the batch store only: a command the worker sent just before the outcome was recorded still reaches hearing, with the effect FR-037 states.
- **FR-040**: This feature MUST NOT map hearing's events to outcomes, settle, resume or give up a row, or send for a row in a final status or UNCONFIRMED.
- **FR-041**: The pipeline MUST make only these status changes: PENDING to IN_PROGRESS; PENDING or IN_PROGRESS to NOT_ELIGIBLE or TECHNICAL_FAILURE; IN_PROGRESS to SUCCESS, SHARED_ELSEWHERE or DRAFT_IN_PROGRESS.
- **FR-042**: Each NOT_ELIGIBLE or TECHNICAL_FAILURE outcome MUST record one code (NOT_PERMITTED, MULTI_DAY, WRONG_DATE, WRONG_COURT, HAS_APPLICATION, NO_OFFENCES, PARTLY_SHARED, REQUEST_REJECTED, UNREADABLE_RESPONSE, DEPENDENCY_UNAVAILABLE, TEMPLATE_LINK) and a detail of step, dependency and status or failure kind only. PERMISSION_WITHDRAWN is no longer produced (FR-018); rows recorded with it before then keep it and read back unchanged through `GET /batches/{bulkId}`.
- **FR-043**: Logs, metric labels, span attributes and failure details MUST carry only the bulkId (or `batchRef` where 003 FR-033a withholds it), hearing id, step, attempt, status, code and a command reference (the correlation id with an attendance's defendant id replaced by its position); never personal data, a user id, a body or the correlation id as sent.
- **FR-044**: The cap and the pipeline's timings and limits MUST be settings with the defaults above, checked at start-up; the service MUST refuse to start, naming the setting, when one is invalid or inconsistent. None is returned by `GET /config`.
- **FR-045**: Schema changes MUST be additive and forward-only, and the previous release MUST keep working while old and new instances run together.

### Key Entities

- **Batch** (written by 003): the submitter, court centre, hearing date, template, attendance, clerk profile, status (IN_PROGRESS, COMPLETED, PARTIAL, FAILED) and counts. This feature changes only status and counts.
- **Hearing row** (the unit of work): status (PENDING, IN_PROGRESS, UNCONFIRMED, or a final status), step (none, READ, DRAFT_SENT, DRAFT_SAVED, ATTENDANCE_SENT, SHARE_SENT), attempt, correlation ids, the version read, the ids read, attendance progress, due time, slot, failure code and detail.
- **In-flight slot**: one of N places a hearing holds while in flight.
- **Draft-ownership record** (created by this feature's migration; read by 002's search): which batch wrote which draft version of a hearing day.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: End to end on 100 hearings, every hearing gets, in order, one save, one attendance per defendant and one share, each carrying the submitter's id and its own correlation id; no other user id is ever sent. **SC-002**: A hearing with no failures costs exactly those commands and at most three reads of hearing, plus one notepad read of reference data per distinct short code of the template per batch on each instance while the answer is held (shared by the batch's hearings; after the back-off budget, a restart, an eviction or on another instance it is read again).
- **SC-003**: With three instances, 100 due hearings and a cap of 10, no more than 10 hold a slot at any sampled moment, every hearing runs, none is run by two instances at once; caps 15, 5 and mixed 10/5 behave as User Story 4 states.
- **SC-004**: In fault tests (kills, stalled workers, a rolling restart), no row is lost or left claimed, no stalled worker starts a send after its send window, every row held by a stopped instance runs again within FR-003's bound, and a request that reaches hearing after its row was settled changes nothing in the batch store; in hearing, a second share of a day already shared on every offence is refused and a late attendance may replace a clerk's later entry (FR-037), as the hearing stubs record.
- **SC-005**: A 10-minute hearing outage fails no hearing and the batch resumes within 2 minutes of recovery; a 20-minute one makes each slot holder TECHNICAL_FAILURE between 15 and 17 minutes after its step started.
- **SC-006**: For each result offered (WDN, NBWT, BWTD, BWTU, TEXT, ACNOTE), the share body matches the hearing user interface's golden file (delegated powers on) in every field but `shadowListed`, and the save body matches the golden draft file (`src/test/resources/draft`) in every field.
- **SC-007**: With 005 and 006 in place, one batch of 100 is shared in under 5 minutes; three batches of 100 at different courts, started within a minute, each finish in under 10 minutes while clerks' single-case shares stay under 10 seconds.
- **SC-008**: Under the permission rule, a submitter holding only the bulk permission has every command accepted.
- **SC-009**: With marker values planted in personal data, no log, metric, span or failure detail contains a marker, a user id or a body, and the row holds nothing of hearing's answers beyond FR-019 to FR-021.
- **SC-010**: Every acceptance scenario and edge case of this feature passes as an automated test.
- **SC-011**: Joint tests with 005 and 006 show an outcome recorded while a worker holds the row moves it on once, a late share success turns a TECHNICAL_FAILURE row SUCCESS and recomputes the roll-up, and a confirmation racing the expired-wait rule changes the row once.

## Assumptions

- 003 hands a batch over IN_PROGRESS with rows PENDING and due at once, storing the submitter, court centre, hearing date, ordered template, attendance (NOT_PRESENT by default) and clerk profile (003 FR-024); each hearing is in one live batch at most.
- `delegatedPowers` is stamped on every share line from the stored clerk profile; the draft carries the top-level `delegatedPowers` `true` (the hearing user interface's "Delegated powers in use" choice) and no delegated-powers field on a line. Any hearing date, past (a next-day retry) or future, reaches the pipeline, as submit accepts any date (003 FR-005, business-confirmed 8 Dec 2026): `orderedDate` is the hearing date and `sharedDate` is today; "today" and `sharedDate` use Europe/London.
- Waits, timings, back-off and cap are starting values for performance testing. 408 and 429 on a command are uncertain, as any failure after writing began.
- Defendants are taken in hearing's order, cases then defendants, each id once. Hearing's backend does not require attendance before a share; the order follows Manage Hearing.
- Bulk authorisation is granted at submission for the accepted batch's lifetime (FR-018, dev team decision, 23 Dec 2026), including a batch held while dispatch is off (FR-008a). Hearing's own access control, applied to every call made as the submitter, is the control for later changes to the submitter's rights: its 401 or 403 makes the row NOT_ELIGIBLE (NOT_PERMITTED); hearing's rules admit existing groups until they admit the bulk permission (a permission check).
- An outcome that arrives before its command is recorded as sent is kept by 005 and applied once the row records it; with the command recorded before it is sent this is rare.
- Until the leftover-draft rule is decided, the default applies: bulk's own leftover draft is recognised by the draft-ownership record (002 FR-015).

## Dependencies and prerequisites

- **003-batch-submit** (required): the handed-over batch and rows, the due time on the row, one live batch per hearing, and the submit's permission check (003 FR-036a), the only one bulk makes. **002-search-alignment**: the leftover-draft rule and draft-answer reading; its past-date search makes a next-day retry possible. Its ownership read needs this feature's migration applied.
- **005-outcome-events** and **006-reconcile** (required before dispatch is switched on): the outcome source and outcomes recorded on the row; the expired-wait rule, settling, resuming, give-up and orphaned slots. **007-observability**: readiness, alerts and queue, slot and claim measurements.
- **API contract**: `api-cp-crime-hearing-bulk-resulting` 0.4.0, the release 003 pins; this feature adds nothing to it, and its failure codes reach `GET /batches/{bulkId}` as `failureCode`.
- **Hearing (external)**: no new command; the six calls' rules must admit the bulk permission (a permission check). Release gate (FR-018): as bulk makes no check of its own after the submit, hearing's deployed rules must refuse (401 or 403) each of the six pipeline calls, `get.hearing`, `get-draft-result-v2`, `get-share-result-v2`, `save-draft-result-v2`, `update-defendant-attendance-on-hearing-day` and `share-days-results`, for a submitter who does not hold the permissions hearing requires for that call. Evidence: the release owner, with the hearing team, runs each call on STE as an existing test user without those permissions and records the refusals before release (plan.md, prerequisites). A disabled account is not part of the gate (dev team decision, 23 Dec 2026): a batch runs for minutes after the submit's check, so an account disabled in that window is not a realistic case. A user who holds hearing rights through another role (a dual-role user) keeps them by design: hearing admits them on their own rights, as it would in Manage Hearing. Go-live gates, each with an owner named in the plan: the validator's blocking switch confirmed per environment, with no blocking rule for bulk results; the write guard shown on the deployed transport.
- **Usersgroups**: the submitter's permissions (the "Bulk resulting for Enforcement" permission, on whatever role an administrator puts it), read by the submit's authorisation filter only (003 FR-036a); the pipeline makes no usersgroups call. **Downstream contexts**: their rules must admit the bulk permission (a permission check); go-live gate: the enforcement prosecutor's SPI-out and police email turned off, and a bulk share shown to send neither (007 SC-011).
- **Draft spike** (done, 18 Dec 2026, STE-42; `draft-spike/README.md`): Manage Hearing and a bulk-written draft; the template-to-draft mapping; SC-006's golden draft files. **Reference data**: the notepad parse of the template's short codes on the hearing date, with their prompt choices (the draft's prompt types, the name and address grouping and the children's rule types), the same answer Manage Hearing builds its form from. **Constitution**: Principles IV and V as amended in 1.1.6 for paths with no inbound request.

## Out of scope

- Receiving and matching hearing's events and the late-success rule (005); expired waits, settling UNCONFIRMED rows, resuming, the give-up and orphaned slots (006).
- Submit validation, taking hearings, template checks and capturing the clerk profile (003); search changes (002); alerts, dashboards, readiness and the runbook (007).
- AEC next-hearing slot booking: deferred to a later AEC slice.
- Clean-up of draft-ownership records and purge of batch data (once retention is decided); business-rule validation of results in bulk (a later story); a batch status screen; support endpoints.
- Any change to Common Platform context services, the user interface, or a check of court placements.
