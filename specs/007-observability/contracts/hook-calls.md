# Hook calls: what each slice tells this feature

Each slice owns its hook ports and their no-op defaults and imports no 007 type; this feature supplies
the beans. For each port this file lists the calls this feature's beans consume. Every call, with its
method, call site and no-op default, is named by the slice's own plan and built by the slice; this
feature adds no method, call site or class to any slice, and its beans change no outcome, status,
response or timing of the slice.

Rules for every call:

- A call made inside a change's transaction is buffered by the bean and acted on only after commit
  (`AfterCommitBuffer`); a rolled-back attempt discards it, so a lost compare-and-set, a deadlock
  retry or a statement failing after the CAS is never counted or logged as a change.
- The exceptions are the recorded row (an operational event, or a batch's `batch_rolled_up`
  summary), inserted at the call, and the batch's set-once `first_started_at`, written at a `claimed`
  call, each under a savepoint (plan.md, Decisions 10 and 12); a failure is rolled back to the
  savepoint and never fails the change.
- The bean runs no other statement in the slice's transaction, and takes no lock on any 003 to 006
  row except the batch row's `NOWAIT` upgrade for the first-start write, which never waits. Other
  writes to its own tables happen after commit on the telemetry executor.
- Arguments are the checked values of contracts/telemetry.md only. Status changes use one shape,
  `StatusChange` (writer, bulk reference, hearing id, from and to status, step, attempt, command
  reference, failure code, cause fields).

The transition and claim matrix in data-model.md says which call counts which change.

## 003 `TemplateCheckRecorder` (default `TemplateCheckMetrics`)

Named by 003's plan, with its two methods; this feature's bean replaces the default and adds none.

| Call | When | Records |
|---|---|---|
| `modeInForce(TemplateValidationMode mode)` | once at start-up, after the mode is bound | `bulk.template.validation.mode{mode}` (1 for the mode in force) |
| `difference(TemplateDifference d)`: line index, check, field, hearing date and telemetry reference (the `bulkId`, or `batchRef` when withheld); never an expected or sent value | once per `log-only` difference, before the submit is answered, accepted or refused | `bulk.template.check.failures{check}` and one `template_check_failed` row, inserted in a short transaction of its own (no submit transaction is open) |

## 003 `SubmitObserver` (default `LoggingSubmitObserver`)

Named by 003's plan as a 007 hook. 003's default bean writes the one INFO submit summary line; this
feature's bean replaces it (`@ConditionalOnMissingBean`), so there is one summary line, written by
`RequestLogContextFilter`.

| Call | When | Records |
|---|---|---|
| `submitFinished`: outcome (`accepted` or problem code), court centre id and hearing date where checked, bulkId or `batchRef` once decided, requested, taken, not taken, template differences, calls per dependency | once per submit, after the answer is decided | fields of the request's `submit completed` line (written by `RequestLogContextFilter`), `bulk.batches.submitted{outcome}`, `bulk.batch.hearings{kind}` |

A submit refused before the service code runs (authorisation, binding) gets its summary line from the
request boundary with `outcome` and no batch fields.

## 004 `PollGate` (default `ReadinessPollGate`)

Replaced by a bean that is open only while `ServiceReadiness.isReady()`: started, authorisation rules
loaded, context not closing. 006's reconcile scheduler uses the same port.

## 004 `PipelineObserver` (default `NoOpPipelineObserver`)

Every call below is named by 004's plan, with its call site and a no-op default. `movedToUnconfirmed`
is called by 004 after 006's `UnconfirmedMove` has returned `true`, that is, after the move has
committed and outside its transaction; 006 makes no observer call for the move, so there is one owner
and nothing to buffer. An instance that stops between the move's commit and the call loses that
one count, as any in-process count is lost when its instance stops; the deployment gauge
`bulk.hearings{status=UNCONFIRMED}`, read from the store, is unaffected. A move that rolls back
(`false`) is not counted.

| Call | When | Records |
|---|---|---|
| `finalMove(StatusChange)` | in the final-move transaction, the template pass's included | `bulk.hearings.finished`, `bulk.hearing.duration`, `bulk.give.ups{kind=retry_budget}`; for TECHNICAL_FAILURE a `hearing_technical_failure` row |
| `movedToUnconfirmed(StatusChange)` | by 004 after 006's `UnconfirmedMove` has returned `true` (committed); no buffering needed | `bulk.hearings.unconfirmed{writer=worker}`; never counted as finished |
| `claimed(bulkRef, hearingId, kind, slotHeld, claimedAt)`; `kind` is `first`, `resume` or `expired_retaken` | in every claim transaction | `bulk.claims{kind}` after commit; for `first` and `expired_retaken`, at the call, the batch's set-once `first_started_at` (data-model.md) |
| `batchRolledUp(bulkRef, previousRollup, newRollup, countsByFinalStatus, createdAt)` | in 004's `BatchRollup.rollUp`, when a recompute changes the roll-up; 005 and 006 roll up through it too | after commit: `bulk.batches.finished` (first final roll-up only), `bulk.batch.duration`; at the call: a `batch_rolled_up` row, from which the sweep's next pass writes the `batch rolled up` line and `bulk.batch.first.start.wait` |
| `stepRunEnded(step, duration)` | after each worker run, outside any transaction | `bulk.step.run.duration{step}` |
| `commandUncertain(step)` | when a send's result is uncertain | `bulk.commands.uncertain{step}` |
| `attendanceRepeated()` | when a repeat is recorded (its (b) committed) | `bulk.attendance.resends` |
| `writeLost()` | when a worker's CAS finds the row changed, or its transaction is not started because the processing deadline left no time (004 plan.md, Transaction bounds); 004's row store answers both alike | `bulk.stale.writes{writer=worker}` |
| `pollEnded(duration)` | after each poll | `bulk.poll.duration` |
| `waitEndedByDeadline(step, waited)` | when the expired-wait rule takes the row | `bulk.step.event.wait{outcome=deadline}` |

## 004 `CallObserver` (default `NoOpCallObserver`)

Named by 004's plan.

| Call | When | Records |
|---|---|---|
| `attemptEnded`: `CpOperation`, origin, step, outcome, HTTP status or failure kind (telemetry.md's `failureKind` set, `send_window` included), elapsed, attempt number, retried or final | each attempt of each CP call (not a pipeline query abandoned by its caller, its thread interrupted when it fails: 006 T092g), also from 001 to 003's `CpHttpClient` (`getJson` and `getJsonOrAbsent`), once 004's port is on `main` | `bulk.cp.call.duration`, `bulk.cp.call.retries`; `cp call retried` / `cp call failed` lines |

## 005 `OutcomeEventObserver` (default `NoOpOutcomeEventObserver`)

Every call below is named by 005's plan, with its call site and a no-op default, and called by the
subscriber behind 005's outcome source port (the shared durable
event subscription today; a subscription model offered by hearing may replace it without touching
the pipeline steps, and these calls move with the subscriber): each message received, with its event name, whether it was kept and the lag
where `createdAt` was readable; a lost compare-and-set; each final change; a late success inside the
change's transaction.

| Call | When | Records |
|---|---|---|
| `messageReceived(eventName, kept, lag)` | per message | `bulk.events.received`, `bulk.event.lag`, `bulk.event.lag.exceeded` |
| `writeLost()` | per lost write | `bulk.stale.writes{writer=event}` |
| `finalChange(StatusChange)`, with hearing's mapped error type and code | in the transaction | `bulk.hearings.finished`; for TECHNICAL_FAILURE a `hearing_technical_failure` row |
| `lateSuccess(StatusChange)` | in the transaction | `bulk.late.successes{from_status}`, a `late_success` row and, by `ON CONFLICT DO NOTHING`, the earlier `hearing_technical_failure` or `hearing_not_shared` row if it was never recorded (plan.md, Decision 10) |
| `parked(StatusChange)` | in the transaction of a move to UNCONFIRMED | `bulk.hearings.unconfirmed{writer=event}` |
| `confirmationApplied(step, sinceSent)` | in the transaction | `bulk.step.event.wait{outcome=event}` |

The consumer count (`bulk.event.consumers`) is read by this feature from the listener container,
not through the port.

## 006 `ReconcileObserver` (default `NoOpReconcileObserver`)

Named by 006's plan: `hearingGivenUp`, `giveUpCorrected` and `giveUpExpired` inside the change's
transaction, and `runFinished` once at the end of each run. This feature changes no 006 class.

| Call | When | Records |
|---|---|---|
| `hearingGivenUp`: bulkId or `batchRef`, hearing id, resulting status and reason, last step, attempt, last command reference, failure code, park, verified, draft read | in the transaction | NOT_SHARED: `bulk.give.ups{kind=unconfirmed}`, `bulk.hearings.finished`, a `hearing_not_shared` row (derived `occurrenceId`). SHARED_ELSEWHERE with reason UNATTRIBUTED: `bulk.give.ups{kind=unattributed}`, `bulk.hearings.finished{status=SHARED_ELSEWHERE, failure_code=UNATTRIBUTED}`, no row and no alert |
| `giveUpCorrected`: previous and new status, last step, attempt, last command reference | in the transaction | `bulk.late.successes`, a `late_success` row and, by `ON CONFLICT DO NOTHING`, the earlier `hearing_not_shared` row if it was never recorded |
| `giveUpExpired`: last step, attempt, last command reference, failure code, park | in the transaction | a `give_up_unverified_expired` row |
| `runFinished`: run id, `runResult`, start, end, counts by action | at the end of each run | `bulk_job_status.last_success_at` (completed or cut off), `bulk.job.runs`, `bulk.job.run.duration`, `bulk.reconcile.actions{action}`; `bulk.hearings.finished{status, failure_code=none, step=none}` from the settled-by-status counts |

What this leaves out, by choice: a per-hearing `hearing status changed` line for a reconcile
settlement or resume (006's `job run finished` line carries the counts, and 003's batch reads show
each hearing's status), the duration of a settled hearing, and a reconcile compare-and-set that loses
(006 drops it and judges the row again on the next run).
