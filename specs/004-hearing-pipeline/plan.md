# Implementation Plan: Per-hearing pipeline: save draft, attendance, share, as the submitter

**Branch**: `004-hearing-pipeline` | **Date**: 2026-12-03 | **Spec**: [spec.md](spec.md)

## Summary

A background pipeline that takes each hearing row of a handed-over batch through the read, the
save, one attendance per defendant and the share, as the submitting user, through hearing's
existing commands. The hearing rows are the work queue: a poller on every instance claims due rows
with `FOR UPDATE SKIP LOCKED`, each run does one step, and a command is committed on the row as
sent, with its correlation id and deadline, before it is sent. A fixed set of numbered in-flight
slots (`bulk_inflight`, 10 to start) caps the hearings in flight across all instances; a row keeps
its slot from its first claim until a final status or UNCONFIRMED. The pipeline moves a row past a
sent step only when 005 (or 006) has recorded the outcome on it. Outcomes reach the service through
one port, the outcome source (005's event subscription today), and are recorded on the row; no
step depends on how they arrive. Nothing is dispatched while the dispatch gate is shut, which is
the default until 005's outcome source and 006's expired-wait beans are in place.

Builds against the `api-cp-crime-hearing-bulk-resulting` release 003 pins, **0.4.0** (adds nothing to it; failure codes
reach `GET /batches/{bulkId}` as `failureCode`). Depends on **003-batch-submit** (batches, rows,
due time, V2). Migration: **V3**, the one owner of the draft-ownership record (`bulk_draft_owner`,
no foreign key to the batch) and of the VALIDATION_FAILED row status: 003's V2 leaves them out,
002 ships no migration (its FR-023 is met here), and 004 is the first feature that reads and
writes the record; 005 and 006 take both from V3. Release gate before users are enabled: see Dependencies.

## Technical Context

**Language/Version**: Java 25
**Primary Dependencies**: Spring Boot 4.1 (JDBC, Flyway, actuator availability), the JDK HTTP
client (HTTP/1.1 for commands; through Spring `RestClient` for queries), cp-auth-rules-filter 1.0.7
(the submit's authorisation filter only; the pipeline makes no permission check, FR-018)
**Storage**: PostgreSQL 15; Flyway V3 (this feature) on top of V1 and V2 (003)
**Testing**: JUnit 5, AssertJ, Mockito, WireMock (hearing; usersgroups for the submit's filter only), Testcontainers PostgreSQL
(several pipeline instances in one test JVM, each with its own poller and clock, sharing one
database); see Testing
**Target Platform**: AKS via the shared `springboot-app` chart
**Project Type**: web service (background pipeline)
**Performance Goals**: per hearing 1 save, 1 attendance per defendant, 1 share and at most 3 reads of
hearing, plus one notepad read of reference data per distinct short code of the template per batch on
each instance while held (back-off budget; a restart, an eviction or another instance reads again);
a batch of 100 in under 5 minutes with 005 and 006 in place (SC-007)
**Constraints**: acts as the submitter only; no thread waits for an event or a back-off; no
database transaction spans a CP call; no personal data in telemetry
**Scale/Scope**: up to 100 hearings per batch, 3 batches at once at peak; cap 10 hearings in flight

### Decisions

| Topic | Decision |
|---|---|
| Work queue | The hearing row. Poll every 2 s; claim = `claim_owner`, new `claim_token`, `claim_expires_at` = DB `clock_timestamp()` + 2 min, `claim_deadline_at` = DB `clock_timestamp()` + the processing deadline (90 s). Rows locked with `FOR UPDATE OF h SKIP LOCKED`; never waits for another instance |
| Template pass | First in each poll: the distinct batches of due PENDING rows (oldest due first, up to the free workers) that this instance has not yet judged are judged once with 003's `TemplateLinkCheck` on the stored template, and the result is cached for the instance's life (a stored template never changes). For a batch with broken links, one transaction (Final moves' lock order: batch `FOR UPDATE`, then its due PENDING rows with no live claim `FOR UPDATE SKIP LOCKED`) moves each such row by CAS (`row_version` read under the lock, `status = 'PENDING'`, `claim_token IS NULL OR claim_expires_at < clock_timestamp()`) straight to TECHNICAL_FAILURE (TEMPLATE_LINK), with no claim, no slot and no call, then rolls the batch up. So the move never waits for a slot. The slot passes below skip batches judged broken; they take PENDING rows only of the batches judged intact, which the pass's list then leaves out, so batches waiting for a slot never keep a broken batch from being listed. A stored template that is not a JSON array, has a line that is not an object or a `childLineIds` present but not an array, or has a line id or link that is not a UUID string, is a store fault kept to its batch: logged once with the batch's log reference, never admitted to the claim, never moved, not read again by the instance; other batches carry on. A template changed after admission or after a claim (a data fix or a restore) can still reach the claim and 005's row read, which both count lines as `CASE WHEN jsonb_typeof(b.template) = 'array' THEN jsonb_array_length(b.template) END`, as 006's store does: the claim never claims a row whose batch template is not an array, or has a line that is not an object or a `childLineIds` present but not an array, and sends nothing for it: the row keeps its status, step, attempt, claim columns and slot (FR-011: a row keeps its slot for its whole pipeline, waits and back-offs included; only a final move releases it, FR-012), is set aside for a claim period by a compare-and-set on its `row_version` (`next_attempt_at` = `clock_timestamp()` + the claim, 2 min), and is named in one ERROR line by batch, hearing and `column=bulk_resulting.template`. So such rows take none of a poll's claim places until they are due again, the slot cap is never passed, and no other row is affected; once its template is restored and it is due, the row is claimed again and carries on from the step it kept; such a row is not moved to a final status, as this is an edge case in which nothing is lost (dev team decision, 31 Dec 2026). 005 fails that application before judging it, named in one ERROR line by its batch reference (the bulkId where there is none) and the column, and counts it as failed, up to the failed-application limit (5), after which the kept event is in ERROR (dev team decision, 24 Dec 2026) |
| Poll order | Up to the free workers (10): first due rows holding a slot, oldest `next_attempt_at` first; then, up to the free slots numbered at or below this instance's cap, due rows without one. Ties: earlier batch (`bulk_resulting.created_at`), then `bulk_id`, then `hearing_id`. Each claimed row is handed straight to an idle worker |
| Claimable | The dispatch gate is open, status PENDING or IN_PROGRESS, `next_attempt_at <= now()`, and no claim or `claim_expires_at < now()` (DB clock). UNCONFIRMED and final rows have no due time and are never claimed |
| Dispatch gate | `DispatchGate` port, checked at every poll with `PollGate`. The default bean is open only when `bulkresulting.pipeline.dispatch` is `on` and, checked at start-up, the `ExpiredWaitRule` and `UnconfirmedMove` beans are not 004's defaults and the `OutcomeSource` bean is not 004's `InactiveOutcomeSource`, and, at each poll, `OutcomeSource.active()` is true (the source has started since start-up; not a liveness probe). Start-up refuses `on` without both, naming the setting. `off` is the default in every environment, so PENDING rows already present wait until the gate opens. `unguarded` opens the gate without those checks, for local runs and suites before 005 and 006 land; it logs a WARN at start-up and the release gate checks that no deployed values set it. Reconcile (006) does not use this gate |
| Claim transaction | Locks, in this order, every one `SKIP LOCKED`: first the due rows that already hold a slot (up to the poll's free workers), each with its batch row `FOR SHARE`; then free slots numbered at or below this instance's cap (`FOR UPDATE`, lowest first), up to the workers left; then only as many due rows without a slot as slots it locked, each with its batch row `FOR SHARE`, each taking the next of the locked slots. A row whose batch is locked is left unclaimed, and a claim never locks a waiting row it has no slot for, so a claim made at once on another instance never skips an older waiting row for a later one (FR-008). Start-up inserts slots 1..N up to the cap and never deletes any (Slots). The only lock it may wait for is the draft-ownership record of a resumed attempt (`FOR SHARE` for the check; Resumed attempt ownership), last in the lock order, so it cannot close a cycle. First claim: PENDING → IN_PROGRESS, slot taken (both sides, see Slots), `attempt` = 1, `step_started_at` = now, `attempts` = 0. V1's `attempt` default 0 is never sent. A row moves PENDING → IN_PROGRESS only here, and only with a slot. `PipelineObserver.claimed` is called in every claim transaction with kind `first` (this move), `expired_retaken` (the previous claim expired unreleased) or `resume` (any other claim) |
| One step per run | (a) claim → (b) CAS commit "sent" + correlation id + deadline (+ repeat marker) on the `row_version` read at claim → (c) pre-send check → (d) call, no transaction → (e) record result or roll back, release the claim. Nothing is written between (a) and (b) |
| Compare-and-set | Every worker write: `WHERE bulk_id, hearing_id, row_version = :read, status = :judged, step IS NOT DISTINCT FROM :judged, claim_token = :mine, claim_deadline_at > clock_timestamp()`; it bumps `row_version`. The fence is the processing deadline, not the claim expiry (the deadline is always earlier, so it implies a live claim), and `clock_timestamp()` is used because `now()` is the transaction's start time. A lost write changes nothing; the worker releases only its own claim (`WHERE claim_token = :mine`) and ends the run |
| Processing deadline | The row's `claim_deadline_at` (DB clock, called D here) is the fence for writes. The worker also starts a monotonic clock just before the claim transaction is sent, so its own deadline never ends after D, and time queued before a worker picks the row up counts. Time left = that deadline less the write reserve (5 s). A command's request timeout is `min(read timeout, time left)` (`SendWindow`). A query is bounded by the fixed connect and read timeouts only: start-up refuses settings unless 3 × (connect + read) + write reserve + idle limit < the processing deadline (data-model.md, Settings), so a run's reads leave room for its write (a read makes at most two queries in turn, `get.hearing` then the share result or the draft, since the access re-check was removed, FR-018; the third is kept as margin and the check is unchanged) and the save's answer-by time is never already past at the claim; the save's notepad reads do not break that: the short codes not yet held are read in parallel, at most `CP_PARALLELISM` (10) at once, across the instance (one limit shared by every worker), so with no more uncached short codes than that (a template has a handful) they take about one query's time, the same as the one read the rule allows for; and the run waits for them only until its answer-by time (the monotonic deadline less the write reserve and the idle limit), after which the save backs off (`failure=deadline`) with time left to write, the read going on and its usable answer held for the next run; a run whose reads still leave no time writes nothing, as Transaction bounds say, and the row is left for its claim to expire and runs again. Expiry before (b): release the claim, row unchanged and still due. Expiry between (b) and the send: the pre-send check fails, so the command is not sent (rollback). A call under way ends by its own timeout and is classified by FR-034. A result is recorded only through the fenced CAS, so a worker past its deadline whose claim another instance has taken writes nothing. Database work follows Transaction bounds |
| Transaction bounds | PostgreSQL 15 has no transaction-wide timeout, so every transaction run under a claim (the claim transaction once its row update has returned D, 006's `UnconfirmedMove` included) is bounded at each boundary. (1) Start: `SET LOCAL idle_in_transaction_session_timeout` = the idle limit (`pipeline.idle-limit`, 1 s; start-up refuses it at or above the write reserve, data-model.md); a worker that stalls between any two statements, or before `COMMIT`, has its session ended by the server and the whole transaction rolled back; the pool discards the connection. No transaction starts with no time left on the monotonic clock. (2) Before each statement (lock, read or write): the worker checks its monotonic time left (none → roll back), then sets `lock_timeout` and `statement_timeout` with one `set_config(…, true)` computed by the server from D and `clock_timestamp()`, so a pause before it costs nothing: up to the CAS the allowance runs to D less the write reserve; after the CAS, to D plus the write reserve. One exception, 006's: up to its CAS `UnconfirmedMove` runs to D itself and checks no monotonic clock, because it makes no call to hearing and its CAS checks D (006 plan.md, Expired waits). A pause between that `set_config` and its statement is cut off by the idle limit, so a stale allowance overruns by at most 1 s. (3) The fenced CAS on the hearing row is the first write of every transaction that records a result; lock-only statements (`FOR UPDATE`, `FOR SHARE`) may come before it, in lock order, but no update or insert does. (4) After the CAS the remaining writes (slot release, roll-up) and `COMMIT` run under the post-CAS allowance and the idle limit, so the transaction commits or is rolled back by D + write reserve + 1 s (96 s), before the claim (2 min) can expire; a stall after the CAS ends the session, the CAS is undone and the row is unchanged. 004 retries none of its own transactions (the claim and the work under a claim) after a deadlock or serialisation failure (Lock order). As built (T009): the claim transaction, every lock of which is `SKIP LOCKED`, and the template pass's transactions, which hold no claim, are bounded once at their start by the idle limit and the write reserve as `lock_timeout` and `statement_timeout`, tighter than D less the write reserve; a transaction under a claim that finds no time left on the monotonic clock is rolled back and its write answered as lost |
| Pre-send check | One read, immediately before the call: claim token still this worker's with at least connect + read timeout plus the write reserve left before `claim_deadline_at` (`clock_timestamp()`), so a call that passes always has its full read timeout before its request ends at D less the reserve; `row_version` = the value (b) wrote; and, when the send is a retry (`attempts` > 0, or the attendance repeat whatever its `attempts`, including 0), `clock_timestamp()` < `step_started_at` + 15 min. The send window (5 s) since (b) is not part of this read: the write guard checks it on the monotonic clock when the client first asks for the body, which is stricter. Any failure → not sent: rollback below; a row whose budget is spent is then due at once and its next claim makes it TECHNICAL_FAILURE (DEPENDENCY_UNAVAILABLE) with no call |
| Write guard | The body is serialised before the call and sent with its exact `Content-Length` through a guarded body publisher. The publisher checks the monotonic clock started just before (b) committed when the client first asks for the body: past the send window it fails with the guard's own exception before any body byte, and the exchange is aborted (hearing cannot complete a request whose body never arrives). The first pipeline task proves with a slow-connect stub and a stalled-write stub that the JDK client asks for the body only after the connection is up; if it does not, the guard moves to a connected-socket check before the request is handed over. A test-only pause hook between the guard and the first body byte serves User Story 5 scenario 8 |
| Command result | 2xx accepted. 401/403 NOT_PERMITTED. **Not sent** (rollback, FR-034a) only on exact evidence: connection refused, connect timeout, or the guard's own exception. **Uncertain** (wait as if accepted, nothing written but the claim release): 408, 429, 5xx, read or request timeout, reset, and every other failure, including any failure whose cause cannot be shown to be one of the not-sent three. Any other status → REQUEST_REJECTED. A request that passed the guard and is delayed in the instance can still arrive late; that residual case is FR-037's, accepted, and recorded in the 005 seam (row-contract.md) |
| Query result | 2xx used (unreadable → UNREADABLE_RESPONSE); 401/403 NOT_PERMITTED; 408, 429, 5xx, timeouts, transport failures → back off; any other status → REQUEST_REJECTED. No retry inside a run |
| Back-off and budget | `next_attempt_at` = `min(now + 5, 10, 20, 40 s then every 2 min by attempts, step_started_at + 15 min)`. A retry is a send with `attempts > 0`, or the attendance repeat at any `attempts` (a new id resets `attempts` to 0 and acceptance or uncertainty leaves it there, so a repeat often has 0). Before any retry, a run at or past `step_started_at + 15 min` makes the row TECHNICAL_FAILURE (DEPENDENCY_UNAVAILABLE) with no call; the budget is checked at the claim (first action, and again once `ExpiredWaitRule` has said REPEAT, before (b)) and in the pre-send check, so a retry never starts after it is spent. Each back-off records its cause in `failure_detail` (bounded format, data-model.md), kept by the budget-end move. Both counters restart with each new correlation id, except that the save's first (b) keeps a `step_started_at` that a back-off of its reference data read already set, so FR-035's 15 minutes run from the start of the step (its pre-send check then tests the budget, as `attempts` > 0 at the claim); the attendance repeat keeps its defendant's step (FR-035), so its not-sent retries and the original's share one 15-minute budget, and a repeat called for after that budget is spent is not sent |
| Rollback (not sent) | One CAS on the `row_version` (b) wrote, step as (b) wrote it, live claim: step, `pending_defendant_id` and (for a repeat) `repeat_used_correlation_id` back to their claim-time values; for a share, its id removed from `share_correlation_ids` (every earlier try of that id was also shown not sent, or there would be no retry); correlation id, other kept share ids and `step_started_at` kept; `attempts` + 1; due at the next back-off; claim released; slot kept. Losing it leaves the row as (b) left it (uncertain), with the share id kept |
| Uncertain-send protocol | Each command try is in one of three states. **Prepared**: (b) committed; from then on it is treated as possibly sent, because a crash after (b) cannot be told apart from a send. **Not sent**: only the rollback above, on the exact evidence of Command result. **Possibly sent**: every other end, including a crash, a 2xx, any failure after the guard, and a lost rollback. A possibly sent save or share is never sent again in its attempt and never retried by the pipeline: the row waits for its outcome, and at its deadline 006's rule makes it UNCONFIRMED; 006 then reads what hearing holds and either settles it or starts a new attempt, whose share is a new correlation id that hearing refuses (STATE "207", checked before the version) if the earlier share has landed. A possibly sent attendance is repeated at most once, with the same id and value (FR-030). A live worker can pass its pre-send check just before another instance records an outcome; that request still goes out once and its result loses the CAS (005's send boundary). Nothing here deduplicates in hearing: a late save is refused once the version moved on, a late share once all its offences are shared or the version moved on, and otherwise takes effect as a late success; a late attendance can replace a clerk's later entry (spec Edge Cases). Closing these needs conditional writes or deduplication in hearing |
| Expired wait | At a claim of a row past its deadline with no outcome the worker calls the `ExpiredWaitRule` port (row-contract.md): REPEAT → repeat (b); UNCONFIRM → the `UnconfirmedMove` port under the worker's claim token; WAIT → due one event wait later, still IN_PROGRESS with its slot. A REPEAT for a row at SHARE_SENT waits again as WAIT does: only an attendance repeats, and a share is never sent again in its attempt (FR-036). 004 ships WAIT-only defaults; 006 supplies both beans, with exactly the signatures in row-contract.md. Start-up refuses a mixed pair (one 004 default with one other bean), so a rule that can say UNCONFIRM never runs against the unreachable move. Nothing to repair on upgrade |
| Slots | `bulk_inflight.token_id` is the slot number. Start-up inserts missing slots 1..N (`ON CONFLICT DO NOTHING`); never deletes. A slot is taken (`bulk_id`, `hearing_id`, `taken_at`) and recorded on the row (`inflight_slot`) in the claim transaction, and released, both sides, in the transaction that makes the row final or UNCONFIRMED. An instance takes only slots `<=` its own cap |
| Lock order | batch row → slot → hearing row → draft-ownership record, for every transaction that waits. Claims take row, batch and slot locks with `SKIP LOCKED` only, in the order Claim transaction states. Taking locks in this one order keeps the service's waiting transactions from forming a cycle. Deadlock (40P01) or serialisation failure (40001) in one of 004's own transactions (the claim and the work under a claim), as built, is not retried: the transaction rolls back and nothing is written. A claim transaction that fails claims nothing and the next poll picks the rows up; a transaction under a claim that fails ends its run (the poll logs the failed run) and leaves the claim to expire, after which a later poll claims the row again. 005's applying transactions are another matter: they are run again whole on 40P01 or 40001, up to 3 times (005's `TransientLockRetry`) |
| Final moves | One transaction, in lock order then writes: lock batch `FOR UPDATE`; lock the row's slot `FOR UPDATE` (`WHERE token_id = :slot AND bulk_id = :b AND hearing_id = :h`; acquiring, not updating); then the CAS on the row as the first write (status, code, detail, `next_attempt_at` NULL, claim cleared, `inflight_slot` NULL); then update the slot to free; then recompute the roll-up from the rows (FR-014). Each statement must affect exactly one row (the slot lock and release none when the row records no slot); anything else rolls the whole transaction back, release and roll-up included, as a lost CAS |
| Permission check | None in the pipeline (FR-018, dev team decision, 23 Dec 2026): bulk authorisation is granted at submission (003 FR-036a) for the accepted batch's lifetime. Every hearing call is made as the submitter, so hearing's own access control applies and a 401 or 403 is NOT_PERMITTED (FR-034). The access re-check and its batch sweep (PERMISSION_WITHDRAWN) are removed; `recheck_passed_at` stays in the table, unread and unwritten (data-model.md). The filter cannot be switched off: `authz.http.enabled` is fixed at `true` and any other value stops start-up (`AuthorisationRequired`, dev team decision, 24 Dec 2026) |
| Read step | `hearing.get.hearing`; if the batch's day is shared → `get-share-result-v2` and the shared-day rule; else eligibility checks in order; else `get-draft-result-v2`. Records `version_read` (L), `read_targets`; due now |
| Shared day | Day flag `hearingDays[].hasSharedResults` for the date (or the hearing-level flag on a single-day hearing). Shared lines = share-result lines with a `sharedDate`. The target set is the offence ids read (`read_targets`; at the read step, those `get.hearing` returned). `SharedDayRule` answers SHARED (every target offence has a shared line), PARTLY_SHARED (some shared line, some target offence without one) or NOT_SHARED (no shared line). PARTLY_SHARED at the read step → NOT_ELIGIBLE (PARTLY_SHARED), nothing written: hearing is SHARED for a partial share and a clerk is resulting it, and writing bulk's lines would amend shared results. SHARED: SUCCESS when one shared line is this batch's, with `shared_by` = the batch's `created_by` (the submitter, read from the batch in the row's compare-and-set, whatever sharer a line names) and `shared_at` = the latest `sharedDate` of this batch's shared lines (start of day, Europe/London) (dev team decision, 22 Dec 2026), else SHARED_ELSEWHERE with `shared_by` = first shared line's `delegatedPowers.userId` and `shared_at` = latest `sharedDate` (start of day, Europe/London), each null when absent. Flag set but no shared line (the two answers disagree): nothing is written to hearing, the row backs off (FR-035) and reads both again; at the budget's end TECHNICAL_FAILURE (DEPENDENCY_UNAVAILABLE, detail `failure=shared-flag-without-lines`). Only the read step meets this case: 005 and 006 decide from the share result alone |
| "This batch's line" | `resultLineId = UUID.nameUUIDFromBytes("bulkresulting:{bulkId}:{hearingId}:{offenceId}:{templateLineIndex}")` (type 3). A line is this batch's when its id equals that UUID for its `offenceId` and some template index |
| Draft rule | The answer is classified by the one draft-answer parser 002's `HearingDraftClient` uses (`HearingDraft`: no draft, a draft with its version, a draft that is not bulk's), moved by 004's first draft task into `cp/hearing/DraftAnswerParser` with 002's `HearingDraftClientTest` still passing, so the search and the pipeline cannot drift. Top-level integer `version` with `resultLines` absent or an empty object → no draft, with L = that version (decided 18 Dec 2026, CRA-477: an empty draft counts as no draft; it keeps its version because hearing accepts a save only at the day's last version + 1). Top-level integer `version` with result lines → a draft; bulk's own when `bulk_draft_owner` for (hearing, date) names that version (002 FR-015, the default until the leftover-draft rule is decided): L = version; any other draft → DRAFT_IN_PROGRESS. The hearing UI's compressed form (a string `body` and `__metadata__`, no top-level `version`) → a draft that is not bulk's (bulk writes only the uncompressed form) → DRAFT_IN_PROGRESS, with no decoding. A body with `targets` and no `version` → L = 0. Anything else → UNREADABLE_RESPONSE. 006's draft read applies the same parser and rule |
| Resumed attempt ownership | Claim of a row at DRAFT_SAVED, or at ATTENDANCE_SENT with no defendant awaited, `attempt` > 1, `command_correlation_id` NULL (006's resume keeps the confirmed defendants and continues at the step where the row stopped). Not a row at READ: 006's save resend (006 FR-017a) has no ownership yet, its save goes at L + 1 and 005 records ownership when it is confirmed. On the decided ownership evidence (FR-028 below, TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026): the claim reads `bulk_draft_owner` for (hearing, date) `FOR SHARE`; when it names this `bulk_id` at L + 1 (written by 005 from hearing's correlated draft-saved), the attempt goes on and nothing is written; otherwise, in the same transaction, the row moves to DRAFT_IN_PROGRESS as a final move (slot released, roll-up) and nothing is sent. The alternative (a version and line-id match is enough, the claim upserting the record) is not adopted. The check is one claim-transaction statement behind `DraftOwners`. As built, a resumed row that holds no slot is ownership-checked only when the claim has locked a free slot for it; a row the record does not show as the batch's then moves to DRAFT_IN_PROGRESS without taking that slot, but it uses one of the poll's waiting places, so another due row may wait for the next poll. Harmless: nothing is sent, and the row passed over is claimed at the next poll |
| Attendance | Distinct defendant ids from `read_targets` in order (cases, then defendants); the next is the first not in `confirmed_defendant_ids`; share once all are confirmed |
| Attendance repeat | Only when `ExpiredWaitRule` says REPEAT: (b) sets `repeat_used_correlation_id` = the current id and a new deadline; step, defendant, id, `attempts`, `step_started_at` unchanged; then sent like any command. It is a retry for the budget whatever its `attempts`: spent at the claim → TECHNICAL_FAILURE (DEPENDENCY_UNAVAILABLE) with no (b); spent by the pre-send check → not sent, rolled back, and the next claim (now `attempts` > 0) makes it TECHNICAL_FAILURE |
| Share line `sharedDate` | Today in Europe/London at (b), fixed in the committed body |
| Draft body | `DraftBuilder` (core, pure): the batch's template, the hearing's targets as read, reference data's notepad answers for the template's short codes read before the save (consumed-apis.md, Reference data; read once per short code per batch on each instance while held for the back-off budget, uncached short codes read in parallel under an instance-wide limit, answered by the run's answer-by time or backed off with `failure=deadline`) and L give the body in consumed-apis.md's Draft body, Draft line, Draft prompts and Relations, at L + 1, line ids from `ResultLineIds` (the share's). Relations: one per line (`resultLineId`, remapped `childResultLineIds`, `ruleType` `standalone` on a line with no parent, the child's rule type from its parent's `childResultDefinitions` otherwise); prompts rebuilt in the draft's typed form (`HIDDEN` for a hidden prompt choice, else its component type, else its type; a hidden name and address choice → `failure=hidden-address-prompt`), never the share prompts copied. A short code with no definition on the date or another definition than the template line's, a prompt with no prompt choice, or a prompt of a one-of (008) → TECHNICAL_FAILURE (TEMPLATE_LINK) before the save. Golden files `src/test/resources/draft` (draft spike, 18 Dec 2026) |
| Readiness | Poller gated by the `PollGate` port and the dispatch gate above: 004's default opens on `ReadinessState.ACCEPTING_TRAFFIC` and closes on `REFUSING_TRAFFIC` or context shutdown (a `SmartLifecycle` stopping before the web server); a run under way finishes or its claim expires. 007 supplies a replacement `PollGate` bean backed by its readiness gate; 006's reconcile scheduler uses the same port |
| V1 leftovers | Row `lease_owner`, `lease_until`, `current_correlation_id`; slot `owner`, `lease_until`: left unused. New typed columns per data-model.md |
| Template TEMPLATE_LINK | Template pass above: PENDING → TECHNICAL_FAILURE (TEMPLATE_LINK) by CAS on an unclaimed PENDING row, never claimed, no slot, no call; reuses 003's `TemplateLinkCheck`. A row of such a batch is never claimed by the slot passes, so it can neither hold a slot nor become IN_PROGRESS |
| Row writes | Every write by 004 that changes a row's status, step or failure code sets `updated_at` = the database's `now()` in the same statement (003's batch reads show it as `updatedAt`); 005 and 006 do the same (row contract) |
| Roll-up | Recomputed from the rows in every final move (batch locked first): `hearing_count` all rows; `not_taken_count` NOT_TAKEN; `done_count` SUCCESS + SHARED_ELSEWHERE; `failed_count` every other final status, NOT_TAKEN excluded; status once no row is PENDING, IN_PROGRESS or UNCONFIRMED, judged on the taken rows (`hearing_count − not_taken_count`): COMPLETED (done = taken), PARTIAL (0 < done < taken), FAILED (done = 0) |
| Outcome source | `pipeline.port.OutcomeSource` is the one way outcomes reach the pipeline: an implementation records each outcome on the row by the row contract and reports `active()` to the dispatch gate. 004 ships `InactiveOutcomeSource` (never active; `@ConditionalOnMissingBean`); 005 supplies the subscription's bean. A subscription model offered by hearing later replaces 005's adapter and bean, keeping the row contract; no step changes |

**Design additions to raise with the design owner**: `bulk_id` on the slot row (releases only the
row's own slot when a hearing has rows in two batches); the write guard mechanism; the batch `FOR SHARE` lock in the claim; the dispatch
gate; the partly shared day (NOT_ELIGIBLE, PARTLY_SHARED); share ids dropped when shown not sent.

### Seams with 005, 006 and 007

- **005, 006**: the row contract, lock order, the uncertain-send protocol, the shared-day rule's
  three answers and both expired-wait ports are in
  [contracts/row-contract.md](contracts/row-contract.md). 004 owns the ports; 006 supplies beans
  only and changes no class in `pipeline`. 005 supplies the `OutcomeSource` bean.
- **007**: one seam model for 003 to 007: each slice owns hook ports with defaults
  (`@ConditionalOnMissingBean`) and calls only them; 007 supplies the beans and adds no other class
  to a slice; no slice imports a 007 type, so 007 lands alongside or after. 004 writes logs only
  (MDC fields spelt as 007's telemetry contract names them; fields as in the VII check) and no
  meters, spans or operational events. Its hooks: `PollGate` (readiness), `DispatchGate`,
  `OutcomeSource`, `PipelineObserver` and `CallObserver`. `PipelineObserver` has every method
  007's [hook-calls.md](../007-observability/contracts/hook-calls.md) lists, each a no-op default,
  with these call sites, so 007 adds no method to this port:
  `claimed(bulkRef, hearingId, kind, slotHeld, claimedAt)` in every claim transaction (kind as in
  Claim transaction); `finalMove(StatusChange)` in every final-move transaction, the template pass
  included; `movedToUnconfirmed(StatusChange)` once 006's
  `UnconfirmedMove` has returned `true` (its transaction has committed; 006 makes no observer
  call); `batchRolledUp(bulkRef, previousRollup, newRollup, countsByFinalStatus, createdAt)` in
  `BatchRollup.rollUp` when a recompute changes the roll-up (005 and 006 roll up through it);
  `stepRunEnded(step, duration)` after each run, outside any transaction;
  `commandUncertain(step)` when a send's result is uncertain; `attendanceRepeated()` once a
  repeat's (b) has committed; `writeLost()` when a worker's CAS finds the row changed, or when its
  transaction is not started for lack of time on the monotonic clock (the row store answers both alike);
  `pollEnded(duration)` after each poll; `waitEndedByDeadline(step, waited)` when the expired-wait
  rule takes the row. `CallObserver.attemptEnded` is called by the command and query clients at the
  call boundary (not for a query whose thread is interrupted when it fails, a read its caller abandoned,
  which also writes no failure line, whether or not the dependency sent a status: 006 T092g; a used
  answer always records its attempt); the port lands in the first tasks so 007 can stage its call meters on it. Default
  beans: `ReadinessPollGate`, `ConfiguredDispatchGate`, `InactiveOutcomeSource`,
  `NoOpPipelineObserver` and `NoOpCallObserver`. A batch's first start is 007's
  `bulk_resulting.first_started_at` (its V6), set once by 007's `claimed` bean inside the first
  claim transaction, under a savepoint, by a `NOWAIT` upgrade of the batch row lock the claim
  already holds `FOR SHARE`, last in the claim's lock order, so a claim never waits for it and a
  busy lock only skips the write; 004 adds no column for it and V3 is unchanged. FR-043's metric-label rule is met by 007's meters using only the log
  fields.

### Spec NEEDS CLARIFICATION, defaults assumed (FR-028 decided)

- **FR-003**: claim 2 min, processing deadline 90 s enforced as above, poll order above,
  migration that leaves the previous release working (003's statements only touch columns it
  already wrote).
- **FR-045** (rolling deploy and rollback, with the access re-check removed, FR-018): the previous
  release's permission sweep treats `recheck_passed_at` NULL as "not past the re-check". So this release
  keeps writing it where that release did, `COALESCE(recheck_passed_at, now())` in the read recorded and
  in every back-off (each follows a hearing or reference data query, which that release made only after
  the re-check passed), and never reads it. Old and new instances running together, or a rollback, then
  never withdraw a row this release has read or backed off; a row still PENDING, or claimed and not yet
  read, is as exposed as it was under the previous release alone.
- **FR-028** (shared with 002 and 006, stated identically in their plans): Decided (TA decision: decided 19 Dec 2026, confirmed 22 Dec 2026): the evidence a resumed attempt's ownership write and 006's give-up and give-up-check writes must hold before recording a version, and before resuming from that draft, is evidence of the specific save bulk sent, that is hearing's correlated draft-saved applied by 005; without it no ownership is recorded and nothing is resumed: a resumed claim whose record does not name the batch ends DRAFT_IN_PROGRESS, a row whose save was never confirmed is given up NOT_SHARED at its deadline unless hearing's draft is still at the version read, when 006 resends the save once (006 FR-017a), and the hearing stays hidden while its draft is unrecorded (fail closed). No looser "version and line ids match" rule is adopted. 005's rule of 21 Dec 2026 stands: attempt 1's late draft-saved records ownership and confirms the resent save, as it is still a correlated draft-saved of a save bulk sent. On this decision 006 resumes past the save only rows whose save 005
  confirmed, so the record already names this batch, and 004's resume claim only checks it
  (Resumed attempt ownership); 006's save resend (006 FR-017a, TA decision, 21 Dec 2026), at READ with
  hearing's draft still at L, has no record and is not checked. Considered and not adopted: a draft at exactly L + 1 whose keys are
  all this batch's line ids can only be bulk's own save, because hearing accepts a save only at
  the day's last version + 1 and bulk's line ids exist only in bulk's own lines; the alternative
  would have kept the upsert. Writer tests cover a competing clerk save and a crash after (b) and before the
  send, on the decided evidence. Records are never deleted to repair an earlier choice.
- **FR-025**: settled by the draft spike (STE-42, 18 Dec 2026, `draft-spike/README.md`), no longer a
  default. Six drafts saved straight to `save-draft-result-v2`, built from a share-form template, the
  hearing and reference data's definitions, loaded in Manage Hearing (edit form rebuilt), shared (one, the
  share keeping bulk's line id) and discarded (one) like the UI's own; against the six UI-written
  drafts they differed only in `version` and short-code case. The golden draft files
  (`src/test/resources/draft`) are the UI's drafts with the share files' synthetic ids. Delegated
  powers: the draft carries the top-level `delegatedPowers` boolean, written `true`; confirmed on
  STE-42 the same day (the UI writes nothing else for it; a bulk-written draft with it loads as "in
  use" and its share carries `delegatedPowers` on the line). Prompt types come from reference data's
  notepad parse, the answer Manage Hearing builds its form from (a courtroom is `HCROOM`, its
  component type, not the definition's `INT`; STE-42 loads either, 18 Dec 2026); the golden
  `BWTD-HCROOM` is the UI's own draft with the courtroom filled.
- **Empty draft (decided 18 Dec 2026, CRA-477)**: when a clerk deletes bulk's results in Manage
  Hearing, hearing keeps the draft at a higher version with `resultLines` `{}`. An empty draft counts
  as no draft: the hearing is listed by the search again and can be bulk resulted, the save going at
  that version + 1 (Draft rule). Built by T031a and T031b.

### Constitution (Principles IV and V)

This plan proposed wording for paths with no inbound request (a background run acts as the batch's
stored submitter, and records a failure on the hearing row as a bounded status and code, or a later
due time within a bounded retry budget, and logs it); constitution 1.1.6 adopted it, and 005 and 006
rely on it.

## Constitution Check

*Constitution 1.1.6.*

- I Contract first: no contract change; generated types not used by the pipeline. CP calls read
  into records holding only the fields used. PASS
- II TDD: test tasks precede implementation; compile-safe seams (ports, records, client
  interfaces) first; each test's failing run recorded before the code. Suites in Testing. PASS
- III Ports and adapters: the core (`pipeline`) depends only on the ports in `pipeline/port`; JDBC,
  HTTP, Drools and Spring lifecycle stay in `batch`, `cp`, `security` and `scheduling`; core tests
  use plain mocks, no Spring context. PASS
- IV Explicit failure: every call result classified (FR-034); nothing caught and ignored. The two
  resends are spec-named and bounded: a command shown not to have reached hearing (FR-034a), and
  the one attendance repeat (FR-030), which carries bulk's own value to a last-write-wins command.
  Failures are recorded on the row, as Principle IV states for a path with no request. PASS
- V Acting as the user: the submitter's stored id on every call; no system user, as Principle V
  states for a path with no inbound request. PASS
- VI Court consistency: unchanged at submit; the read step re-checks court and date. PASS
- VII Privacy: log context bulkId or `batchRef`, hearing id, step, attempt, `commandRef`, status,
  code; no ids of people, no bodies, no correlation id as sent. PASS
- VIII Estate: Flyway V3 additive; its one drop replaces the V1 row status check with a widening.
  PASS
- IX Public repository: synthetic fixtures only. PASS
- X Scope: no AEC code, no event handling (005), no reconcile (006), no meters (007). PASS

**Follow-ups outside this plan's files**: Technology Stack (PATCH) if V3's columns change from
data-model.md when this lands; `CLAUDE.md` feature summary.

## Testing

Unit (plain mocks, a test clock): `StepPlannerTest` (FR-038 order for every recorded state),
`BackoffTest` (sequence, cap at the budget's end, budget check before a retry, a zero-attempt repeat treated as a retry), `SharedDayRuleTest`
(incl. flag without lines; SHARED, PARTLY_SHARED and NOT_SHARED over the target set; a shared line
for an offence not read ignored; deleted and disabled shared lines, in the shape hearing's
projection returns them, judged by the row contract's predicate), `DraftRuleTest` (integer version, compressed form, legacy,
unreadable, through the shared parser; a resumed claim with and without a matching record),
`ResultLineIdsTest`, `ShareLineBuilderTest` (golden files per result), `DraftBuilderTest` (golden
files `src/test/resources/draft`, every field), `CallOutcomeHandlerTest` (every row of FR-034, each failure cause classified),
`CorrelationIdTest`, `CommandRefTest`, `ProcessingDeadlineTest`, `PipelineSettingsValidatorTest`
(every refusal), `ExpiredWaitPortsWiringTest` (default pair, a replacement pair, and each mixed pair refused at start-up).

WireMock (`cp` adapters): `HearingCommandClientIT` (headers, media types, bodies, each call result,
the write guard with slow-connect and stalled-write stubs; the first task), `HearingReadClientIT`.

Testcontainers PostgreSQL + WireMock, outcomes written as 005 and 006 would:

| Suite | Covers |
|---|---|
| `SaveAndShareIT` | US1 1-6; SC-001, SC-002; US1 5 on a fixed Europe/London clock for a past and a future hearing date: draft and share `orderedDate` = the hearing date, share `sharedDate` = today, attendance sent for the hearing day on the batch's (future) date |
| `AttendanceIT` | US2 1-5 (a clerk's later attendance kept until a repeat, or a resume that reaches a defendant not yet confirmed; a resumed attempt with one of two defendants confirmed sends only the second, then the share; with both confirmed, only the share) |
| `ReadStepIT` | US3 1-3, 6-8; flag without lines; a partly shared day (NOT_ELIGIBLE, PARTLY_SHARED, no command); a day shared on every offence with one of this batch's lines and a clerk's (SUCCESS, `shared_by` the batch's `created_by` whatever sharer the line names, `shared_at` the start of the shared day, Europe/London); this batch's line dated before another sharer's (`shared_at` this batch's day) (dev team decision, 22 Dec 2026) |
| `TemplatePassIT` | US3 7 with every slot held by other batches: each row TECHNICAL_FAILURE (TEMPLATE_LINK) with no slot, no claim and no call; the batch rolled up; a row claimed meanwhile by an expired claim is left to the next pass |
| `DispatchGateIT` | `off` claims nothing while PENDING rows are due; `on` refused at start-up with 004's default wait pair or outcome source, naming the setting; `on` with test beans claims once `active()` is true; `unguarded` claims and logs the WARN |
| `RollupTest` (unit) | NOT_TAKEN counted in neither done nor failed; COMPLETED, PARTIAL, FAILED judged on taken rows; `updated_at` set by every status, step or failure-code change |
| `PipelinePermissionReadsIT` | FR-018 and FR-034's 401/403 row (not SC-008, a deployed check below): a batch submitted through the authorisation filter and processed by the pipeline makes exactly one usersgroups permissions read (the submit's); every hearing read and save is sent as the submitter; hearing's 401 or 403 on the read or the save still ends each row NOT_ELIGIBLE (NOT_PERMITTED) |
| `SlotsIT` (3 instances) | US4 1-4; SC-003; cap 15, 5 and mixed 10/5; final-move CAS loss rolls back the release |
| `FaultIT` (3 instances) | US5 1, 2, 4-8; SC-004; both sides of the restart window: an instance stopped after (b) commits and before the send (nothing in the WireMock journal; the row waits as possibly sent and is never resent in the attempt), and one stopped after the send and before its result is recorded (one request; the outcome written as 005 would moves the row on); a share rolled back as not sent drops its id from `share_correlation_ids`, and a lost rollback keeps it; the attendance overwrite race (a clerk's attendance written between bulk's attendance and its repeat is replaced, as the spec accepts); an expired worker against a second instance holding the new token; a worker with a current token past `claim_deadline_at` writes nothing (DB clock); a lock wait that would outlast the deadline ends by `lock_timeout`; a retry whose budget ends between (b) and the pre-send check is not sent; a repeat with `attempts` = 0 whose budget ends between its (b) and the pre-send check is not sent and its next claim makes it TECHNICAL_FAILURE; a worker paused (test hook) after its `set_config` and before the statement, and one paused after the CAS before the next statement, past the idle limit: session ended, nothing written, row and slot unchanged; a final move whose slot lock waits ends by the allowance; the guard pause hook |
| `OutageIT` (test clock) | US5 3; SC-005 (10 and 20 minutes) |
| `PrivacyIT` | SC-009: marker values in names, dates of birth, URNs, account numbers, clerk name and prompts; logs, failure details and rows scanned |
| `MigrationV3IT` | FR-045: V1 → V2 → V3 with rows present; 003's statements still succeed on V3 |

`SaveAndShareIT` also carries the hearing UI's parity fixture line (from 003's tests, with
`autoPopulateBooleanResult` as a result definition id) through storage into the share body,
unchanged.

Left elsewhere: SC-007 (three batches, clerks'
single-case shares under 10 s) is a deployed performance test; SC-008 (a bulk-role-only
submitter accepted by hearing) and the downstream checks are release-gate tests in an environment;
SC-011 and joint 005/006 races (early outcome applied after (b), late success after a final move,
confirmation racing the expired-wait rule) are joint suites added when 005 and 006 land, including
`ExpiredWaitWiringIT`: 004's poller with 006's two beans, an expired attendance repeated once and
then moved to UNCONFIRMED, an expired save and share moved to UNCONFIRMED, and a lost move leaving
the row due again; and `MixedOutcomeRestartIT`, the joint journey: three hearings through the real `POST /batches`, 005's listener
and 006's writers, with 002's ownership reader bound: A saves, attends and shares, its worker is
stopped after the share is sent and before its result is recorded, and hearing's share success
arrives after the row has gone UNCONFIRMED (late success, SUCCESS); B's save is confirmed and its
share answered results-validation-failed (VALIDATION_FAILED, labelled "Failed to share" in 002's
search through the recorded draft version); C's share is answered STATE "207" while the stubbed
share result shows no line (park, then at the deadline SHARED_ELSEWHERE with UNATTRIBUTED, no
label, and, with 007's beans, no `hearing_not_shared`). The batch ends PARTIAL with two done and
one failed, every slot released and no row in flight. Repeated with C's day showing only another
clerk's partial share and no 207: C is given up NOT_SHARED (with 007's beans, one
`hearing_not_shared`), the batch still PARTIAL. Tests
assert the lightweight `hearing-resulted-success` path that advances the row, never downstream
full-result consumers. A shared `PipelineInvariants` query (both slot sides agree, no slot above
the largest cap held by a new taker, one live claim per row) runs after every multi-instance test.

## Project Structure

### Documentation (this feature)

```text
specs/004-hearing-pipeline/
├── plan.md
├── data-model.md
├── quickstart.md
└── contracts/
    ├── consumed-apis.md
    └── row-contract.md
```

### Source Code

```text
src/main/java/uk/gov/hmcts/cp/bulkresulting/
├── pipeline/      core: PipelineWorker (the save step lives here, beside the share; there is
│                  no SaveStep class), StepPlanner (FR-038 order), ReadStep,
│                  AttendanceStep, ShareStep, CallOutcomeHandler (FR-034), Backoff,
│                  ProcessingDeadline, SharedDayRule, DraftRule, ResultLineIds, ShareLineBuilder,
│                  DraftBuilder, CorrelationId, CommandRef, records
│                  (HearingRowSnapshot, HearingRowRef (bulk id, hearing id), Step (the V1 step
│                  values), ReadTargets, Template, CourtClerk, CallResult, ResultDefinition,
│                  DraftLine, DraftPrompt, SaveCommand)
│   ├── port/      HearingRows (claims, CAS writes, rollback), InflightSlots, BatchRollup,
│   │              DraftOwners, Batches (read: submitter, template, clerk, date, attendance),
│   │              HearingCommands, HearingQueries, ExpiredWaitRule and
│   │              ExpiredWaitDecision, UnconfirmedMove, PollGate, DispatchGate, OutcomeSource,
│   │              PipelineObserver, CallObserver, TemplateLinks (judged per batch),
│   │              ResultDefinitions (reference data's notepad definitions, read for the save)
│   └── defaults/  WaitAgainExpiredWaitRule, UnreachableUnconfirmedMove, InactiveOutcomeSource,
│                  NoOpPipelineObserver, NoOpCallObserver
├── batch/         JdbcHearingRows, JdbcInflightSlots, BatchRollup, JdbcDraftOwners,
│                  JdbcBatches
├── cp/            GuardedCommandClient (JDK client, guarded body publisher), HearingCommandClient,
│                  PipelineQueryHttp (package-private, the query transport: Spring RestClient
│                  on the JDK client, timeouts per instance, no retry, returns a QueryResult
│                  sorted by FR-034's query column, logs a failure once with the dependency,
│                  status and elapsed time; a call whose thread is interrupted when it
│                  fails, abandoned by its caller, writes no line and no attempt, an
│                  answered failure included, 006 T092g), HearingReadClient on it (get.hearing, draft v2,
│                  share result v2; get.hearing's path, media type and answer mapping are 003's
│                  HearingClient's, extended with the fields 004 reads),
│                  hearing/DraftAnswerParser (moved from 002's HearingDraftClient, shared),
│                  NotepadDefinitionsClient (referencedata.notepad.parse-result-definition, as
│                  the submitter, held per batch and short code, misses read in parallel; 003's call 7 can reuse its
│                  single read), DraftBody (the save-draft-result-v2 body)
├── scheduling/    PipelinePoller (SmartLifecycle, fixed delay; template pass first),
│                  ReadinessPollGate (PollGate), ConfiguredDispatchGate (DispatchGate)
└── config/        PipelineProperties (+ start-up validator), PipelineConfiguration
src/main/resources/db/migration/V3__hearing_pipeline.sql
src/main/resources/application.yaml   bulkresulting.pipeline.*, bulkresulting.inflight.max-hearings
docker/wiremock/   save, attendance and share answering 202; get.hearing, draft and share-result
                   reads for the synthetic hearings (synthetic)
src/test/…         unit tests and *IT suites as in Testing
```

**Structure Decision**: one service; the pipeline core lives in `pipeline` and owns its ports in
`pipeline/port`; `batch`, `cp`, `security` and `scheduling` hold the adapters.

## Dependencies and release gate

Build order: 003 → 004 → 005 → 006; 007 alongside or after (no slice waits for 007: seam model
above). 002's ownership reader needs V3 applied; 002's code may be built first behind that
dependency. Before dispatch is switched on in an environment, and before users are enabled, all
of, each with its owner:

- 005 and 006 deployed, the subscription provisioned and the listener active (outcomes recorded;
  expired waits handled), and `bulkresulting.pipeline.dispatch` set to `on`, never `unguarded`, in
  the environment's values. Owner: the delivery team.
- The write guard shown on the deployed transport (service mesh sidecar and ingress included), not
  only on stubs: a stalled-connect and a stalled-write call in the environment, with no request
  reaching hearing past the send window. Owner: the delivery team, with the platform team.
- The hearing UI's bulk resulting component. Owner: the hearing UI's delivery team. (The golden draft
  files came from the draft spike, 18 Dec 2026.)
- A submitter holding only the bulk permission completes every read and write the flow needs with one
  `CJSCPPUID` (003's listing range search, hearing's six calls and the share's per-hearing access
  check, 005's and 006's reads), in an environment with the permission rule enabled (SC-008). Stub tests cannot show this. Owners: the listing,
  hearing and usersgroups teams for their rules; the release owner for the check.
- Hearing's deployed rules refuse (401 or 403) each of the six pipeline calls, `get.hearing`,
  `get-draft-result-v2`, `get-share-result-v2`, `save-draft-result-v2`,
  `update-defendant-attendance-on-hearing-day` and `share-days-results`, for a submitter who does not
  hold the permissions hearing requires for that call (FR-018:
  bulk makes no permission check after the submit, so hearing's is the one that applies while a batch
  runs, including a batch held while dispatch is off). Evidence: each call run on STE as an existing test
  user without those permissions, each refusal recorded before release. A disabled account is not part
  of the gate (dev team decision, 23 Dec 2026: a batch runs for minutes after the submit's check). A user who
  holds hearing rights through another role (dual-role) keeps them by design. Owners: the hearing team
  for its rules; the release owner runs and records the check.
- The results validator's blocking switch confirmed per environment, with no blocking rule for bulk
  results; a blocking-validation fixture is run separately from this check, so VALIDATION_FAILED
  is exercised whatever the setting. Owners: the hearing and results validator teams.
- A bulk share shown to send neither SPI-out nor a police email (007 SC-011). Owner: the release
  owner.
- Attendance and share for a future hearing date (share lines with `orderedDate` after `sharedDate`),
  and the order date the resulting NOW carries, confirmed in a CP test environment (design O70).
  Owner: the hearing team.

## Complexity Tracking

None.
