# Slice seams: Reconcile

What 006 supplies to the pipeline and what it reuses from 002 to 005. Each rule lives in one
slice; the others call it. Names in *italics* are fixed by the owning slice's plan.

## Supplied by 006

| Seam | Used by | Contract |
|---|---|---|
| `ReconcileExpiredWaitRule` implementing *004's `pipeline.port.ExpiredWaitRule`*: `ExpiredWaitDecision decide(Step step, String currentCorrelationId, String repeatMarker)` | 004's poller, on a claimed row at DRAFT_SENT, ATTENDANCE_SENT with a defendant, or SHARE_SENT, past its deadline with no outcome | Pure, writes nothing. `REPEAT` when the step is ATTENDANCE_SENT and `repeatMarker` is not `currentCorrelationId` (004 records and sends it); otherwise `UNCONFIRM`. Never `WAIT` |
| `JdbcReconcileStore` implementing *004's `pipeline.port.UnconfirmedMove`*: `boolean moveToUnconfirmed(HearingRowRef row, int rowVersion, UUID claimToken)` | 004's poller, on `UNCONFIRM` | 004 calls the port outside `JdbcHearingRows.underClaim` (`PipelineWorker.expiredWait`), with no bounds, so 006's adapter opens and bounds its own transaction (`lock_timeout` and `statement_timeout` computed by the server from the row's `claim_deadline_at − clock_timestamp()`); the CAS on `claim_token` and `claim_deadline_at` keeps it safe; never under 006's run lease or cutoff. One transaction: read the row's `inflight_slot` unlocked, lock that slot, then the row `FOR UPDATE`, re-check `inflight_slot` unchanged (else lost), then take `t = clock_timestamp()`; CAS on `row_version`, status IN_PROGRESS, step, `claim_token` and `claim_deadline_at > t` (004's write fence, never `now()`; the deadline is earlier than `claim_expires_at`); free the slot matched on `token_id`, `hearing_id` and `bulk_id`, clearing all holder columns, and in the same transaction set status UNCONFIRMED, clear the claim, `next_attempt_at` and `inflight_slot`, `last_unconfirmed_at = t` and, if null, `first_unconfirmed_at = t`, `updated_at = now()`. `false` when the CAS lost (row changed, or processing deadline passed at `t`, claim live or not); 004 then releases only its own claim and ends the run. **No observer call**: once it returns `true` (committed), 004 calls `PipelineObserver.movedToUnconfirmed` |
| Resumed row (IN_PROGRESS, `attempt` + 1, `resumed_at` set, due now, slot and `inflight_slot` set together or neither; `pending_defendant_id`, `command_correlation_id` and `repeat_used_correlation_id` null; `version_read`, `read_targets`, `confirmed_defendant_ids` and `share_correlation_ids` kept; step ATTENDANCE_SENT with no defendant awaited when any defendant is confirmed, else DRAFT_SAVED) | 004's poller, once dispatch is on | Continues at the step where it stopped: 004's `StepPlanner` sends the attendance of the next defendant not confirmed, in read order, or the share once all are; skips the permission re-check (004 FR-018). On the decided ownership evidence (FR-028 in 002, 004 and 006), 006 resumes past the save only rows whose save 005 confirmed, so `bulk_draft_owner` already names this batch at `version_read + 1`; 004's claim only checks it, and with no matching record the row becomes DRAFT_IN_PROGRESS with nothing sent (004 FR-028) |
| Save-resend row (IN_PROGRESS, READ, `attempt` + 1, `resumed_at` set, due now, slot as above; `command_correlation_id`, `pending_defendant_id` and `repeat_used_correlation_id` null; `version_read`, `read_targets` and `share_correlation_ids` kept) | 004's poller, once dispatch is on | 004 sends the save at `version_read + 1` without reading again; hearing refuses it (VERSION "101") if anything was saved since. Not checked by 004's resumed-attempt ownership check (it has no ownership yet); 005 records ownership when it confirms the resent save, or attempt 1's late one (005 rule 9). One resume per row, a save resend included: a second would first need a `save_correlation_ids` column |
| Final statuses CONFLICT, NOT_SHARED (OUTCOME_NOT_CONFIRMED), NOT_ELIGIBLE (NOT_PERMITTED), SUCCESS, SHARED_ELSEWHERE (UNATTRIBUTED for a given-up ALL_TARGETS_SHARED_PENDING row) | 002's search, 004's roll-up, 007 | Labels and counts as 002 and 007 define them; SHARED_ELSEWHERE, UNATTRIBUTED included, is done and hidden with no label |
| Log lines with 007's field spellings, and the `ReconcileObserver` hook port with a no-op default (plan, Logging): `hearingGivenUp` (with the resulting status, failure code and whether the draft read was made), `giveUpCorrected`, `giveUpExpired`, `runFinished` (run id, `runResult`, start, end, counts), the fields 007's hook-calls.md names | 007 | 007 supplies the hook's bean, which records the operational events (`hearing_not_shared` for NOT_SHARED only), job status and job measurements, and decides alerting; 007 changes no 006 class |

004 ships `WaitAgainExpiredWaitRule` and `UnreachableUnconfirmedMove`, both
`@ConditionalOnMissingBean`; 006's two beans replace them in the context and 006 changes no class in
`pipeline`. 004's start-up refuses dispatch `on` while either bean is 004's default, so 006's
`ReconcileExpiredWaitRule` and `JdbcReconcileStore` must be in the context wherever dispatch is on;
before 006 lands, only `off` or the local `unguarded` setting can run, and with `unguarded` 004's
default re-arms an expired wait one event wait later (004 FR-033). The first claim after 006
deploys applies the real rule. No repair is needed.

## Reused from earlier slices

| Rule or component | Owner | Used for |
|---|---|---|
| Shared-day rule (*`SharedDayRule.judge(shareLines, targetOffenceIds, thisBatchsLine)`*, with the offence ids in the row's `read_targets`): SHARED (every target offence has a shared line; this batch's → SUCCESS with the batch's submitter and the latest date of this batch's lines, else SHARED_ELSEWHERE with sharer and date where given), PARTLY_SHARED, NOT_SHARED | 004 FR-020; row-contract "Shared-day rule" | Settling (a) and (b) on SHARED only; PARTLY_SHARED counts as not shared for (c) and (e) and never resumes (d); an ALL_TARGETS_SHARED_PENDING row waits it out until (e); give-up checks |
| Deterministic result line ids (*`ResultLineIds`*, over a line's `offenceId`, the row and the template) | 004 FR-024 | "This batch's lines" in share reads |
| Hearing read client for `get-share-result-v2` and `get-draft-result-v2` (*`cp.HearingReadClient`*, implementing *`pipeline.port.HearingQueries`* over the package-private *`cp.PipelineQueryHttp`*; `pipeline.QueryResult` classified by the caller, no in-process retry; a non-Ok result logged once by `PipelineQueryHttp`) | 004 FR-016 | Both reads, on reconcile's own instance built through its public constructor with reconcile's timeouts (not a `HearingQueries` bean); no 004 class changes |
| Draft answer parser (*`cp/hearing/DraftAnswerParser`*, moved by 004 from 002's `HearingDraftClient`) classifying into *`search.HearingDraft`*, and the ownership record read (*`DraftOwners.namesBatchAt`*) | 004 (shared with 002) | Every draft read; 006 has no parser of its own. 004's draft rule is private to `ReadStep` (`draft`, `bulksOwn`), so 006's `ReconcileDecider` applies the classification with the ownership record (read by the candidate query, re-checked through `namesBatchAt` in the resume's transaction) |
| Slot taking: lowest free slot at or below the cap, holder `hearing_id`, `bulk_id`, `taken_at`, and the row's `inflight_slot` | 004 FR-010, FR-013 (rule private to `JdbcHearingRows`' claim; the `InflightSlots` port has only `ensure`) | Resume and save resend: re-implemented in 006's `JdbcReconcileStore` with the same rule, no 004 change; pinned by T043's cap-lowered case |
| Batch roll-up and slot locks and release in the same transaction (*`BatchRollup.rollUp`*, *`BatchRollup.freeSlot`*, *`BatchLocks.lockBatch`*, *`BatchLocks.lockSlot`*, all package-private) | 004 FR-014 | Every final status and correction; reachable because `JdbcReconcileStore` is in package `batch` |
| Event wait setting (*`bulkresulting.pipeline.event-wait`*) | 004 FR-032, FR-044 | Settle delay |
| Attendance-repeat marker (*`repeat_used_correlation_id`*); recording and sending the repeat | 004 FR-030, FR-045 | `ExpiredWaitRule` input |
| Send boundary: `command_correlation_id` sent only while the step shows it sent; `share_correlation_ids` holds only shares that may have been sent (004 removes an id on its not-sent rollback) | 004 row-contract "Send boundary" | Resume keeps the array; no line names an unsent command |
| Row writes: `updated_at = now()` with every status, step or failure-code change; every slot release clears `inflight_slot` in the same transaction | 004 row-contract header | Every 006 write |
| Lock order batch → slot → row → `bulk_draft_owner` | 004 row-contract "Lock order" | Every 006 transaction, after the lease row: a give-up or other final status batch → slot → row compare-and-set → batch roll-up; the move to UNCONFIRMED slot → row compare-and-set only (005 relies on it) |
| Dispatch gate (*`DispatchGate`*) | 004 | Not used by reconcile: the scheduler runs while dispatch is off |
| Parks CONFLICT_PENDING and ALL_TARGETS_SHARED_PENDING in `failure_code`, with `first_unconfirmed_at` and `last_unconfirmed_at` | 005 FR-015 | Settling rule (c), ALL_TARGETS_SHARED_PENDING-only settling and its UNATTRIBUTED give-up |
| Draft-ownership record `bulk_draft_owner` (`hearing_id`, `hearing_day`, `version_written`, `bulk_id`), written on a confirmed save; its upsert never replaces a higher version | table: 004's V3 (which meets 002 FR-023); rule: 005 FR-014 | Read for a resume; never written by 006 (FR-028) |
| Outcomes (late answers, late successes) through *`pipeline.port.OutcomeSource`* (005's subscription bean for now) | 004, 005 FR-001 | Nothing in 006 depends on how they arrive |
| Telemetry reference replacing a withheld bulkId (*`batch_ref`*) | 003 FR-033a | Every log line |
| Readiness gate (*`PollGate`*, 004's port; 007 supplies a replacement bean) | 004 | Scheduler |
| Log field spellings (batch, hearing, job run), no 007 type imported | 007's telemetry contract (007 FR-007, FR-015) | Every line |

## Joint tests

006 takes part in 004's `ExpiredWaitWiringIT` and `MixedOutcomeRestartIT`. `ExpiredWaitWiringIT` is
not a class of its own: its cases are covered by `ExpiredWaitIT`, `ReconcileWiringIT` and
`MixedOutcomeRestartIT` (006 tasks T024, T026 and T053). `MixedOutcomeRestartIT`: three hearings through
the real submit, 005's listener and 006's writers, one worker stopped at the committed send
boundary, ending PARTIAL with counts equal to the rows and every slot released).
