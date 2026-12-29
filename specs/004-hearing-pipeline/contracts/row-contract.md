# Row contract with 005-outcome-events and 006-reconcile (FR-038)

Every write is a compare-and-set on `row_version` and bumps it. A write made under a worker's claim
also requires `claim_token` = the worker's and `claim_deadline_at > clock_timestamp()` (the
processing deadline, plan.md). "Released" = claim columns NULL. Every write that changes the
status, step or failure code sets `updated_at` = `now()` in the same statement. Every slot release,
by any writer, frees the slot (`bulk_id`, `hearing_id`, `taken_at` NULL, matched on `token_id`,
`hearing_id` and `bulk_id`) and sets the row's `inflight_slot` NULL in the same transaction.

| Transition | Writer | Status | Step / attendance fields | Attempt, correlation id | `next_attempt_at` | Claim | Slot |
|---|---|---|---|---|---|---|---|
| Template pass | 004, on an unclaimed PENDING row | TECHNICAL_FAILURE (TEMPLATE_LINK) | unchanged | unchanged | NULL | none | none held |
| Template set-aside | 004, in the claim, on a due PENDING or IN_PROGRESS row whose batch template is not a JSON array, or has a line that is not an object or a `childLineIds` present but not an array (plan.md, Template pass) | unchanged | unchanged | unchanged | `clock_timestamp()` + the claim | unchanged (none, or an expired claim as it was) | kept (FR-011) |
| Read recorded | 004 | IN_PROGRESS | READ; `version_read`, `read_targets`; `recheck_passed_at` set when NULL (written, never read: FR-045); failure detail cleared | `attempts` 0, `step_started_at` NULL (the read's budget has ended; the save's first back-off, of its reference data read, or else its (b), starts a new one, as after a confirmation); attempt and id unchanged | now | released | kept |
| Command sent (b) | 004 | unchanged | DRAFT_SENT; ATTENDANCE_SENT + `pending_defendant_id`; SHARE_SENT | id set; share id appended to `share_correlation_ids` if absent; `attempts` 0, `step_started_at` now when the id is new (the save keeps one a back-off of its reference data read already set) | now + event wait | kept | kept |
| Repeat sent (b) | 004 on 006's REPEAT | unchanged | unchanged; `repeat_used_correlation_id` = current id | unchanged | now + event wait | kept | kept |
| Call accepted (2xx) | 004 | unchanged | unchanged | unchanged | unchanged | released | kept |
| Call uncertain (FR-034) | 004 | unchanged | unchanged | unchanged | unchanged | released | kept |
| Back-off (query unavailable) | 004 | unchanged | unchanged; `recheck_passed_at` set when NULL (written, never read: FR-045); `attempts` + 1; cause in `failure_detail` | unchanged; `step_started_at` set to now when NULL (a reference data back-off at READ, where the read recorded cleared it, starts the save's 15-minute budget) | back-off, capped at the budget's end | released | kept |
| Rollback (not sent) | 004, on the version (b) wrote | unchanged | claim-time step, defendant, marker; `attempts` + 1 | id and `step_started_at` kept; a share's id removed from `share_correlation_ids` (every try of it was shown not sent), other share ids kept | back-off, capped at the budget's end | released | kept |
| Deadline passed, rule says WAIT | 004 | unchanged | unchanged | unchanged | now + event wait | released | kept |
| Deadline passed, rule says UNCONFIRM | 006's `UnconfirmedMove`, in 004's run | UNCONFIRMED | unchanged; first/last UNCONFIRMED times (006 FR-003) | unchanged | NULL | cleared | released; `inflight_slot` NULL |
| Save confirmed | 005 (FR-012, FR-013) | unchanged, or IN_PROGRESS from UNCONFIRMED (005 FR-017) | DRAFT_SAVED; failure code and detail cleared | `attempts` 0, `step_started_at` NULL; id unchanged | now | cleared | untouched |
| Attendance confirmed for D | 005 (FR-012, FR-013) | as above | D added to `confirmed_defendant_ids`; `pending_defendant_id` NULL | `attempts` 0, `step_started_at` NULL; id unchanged | now | cleared | untouched |
| Park | 005 (FR-015) | UNCONFIRMED; the park reason in `failure_code` (CONFLICT_PENDING or ALL_TARGETS_SHARED_PENDING) | unchanged | unchanged | NULL | cleared | released; `inflight_slot` NULL |
| Resume | 006 (FR-017) | IN_PROGRESS from UNCONFIRMED | ATTENDANCE_SENT with no defendant awaited when any defendant is confirmed, else DRAFT_SAVED; defendant, marker, `attempts`, `step_started_at` cleared; confirmed set, `version_read`, `read_targets` kept (the draft is not read again) | `attempt` + 1; id NULL; `share_correlation_ids` kept | now | none | taken if free |
| Save resend | 006 (FR-017a) | IN_PROGRESS from UNCONFIRMED, from DRAFT_SENT | READ; defendant, marker, `attempts`, `step_started_at` cleared; `version_read`, `read_targets` kept (not read again) | `attempt` + 1; id NULL; `share_correlation_ids` kept | now | none | taken if free |
| Final | 004, 005, 006 | new status | unchanged | unchanged; `share_correlation_ids` never cleared | NULL | cleared | released; `inflight_slot` NULL |
| Late share success | 005 (FR-016), for an id in `share_correlation_ids` | SUCCESS from any status, final included | unchanged; failure code and detail cleared; `shared_by` = the batch's `created_by`, `shared_at` = the kept event's `received_at` (dev team decision, 22 Dec 2026) | unchanged | NULL | cleared | released if held, `inflight_slot` NULL (only a PENDING or IN_PROGRESS row can hold one, V3's slot check) |

Accepted and uncertain write the same row change; they differ in the run's log line
(`result=accepted|uncertain`). An outcome that arrives before 004's (b) commit is kept by 005
(FR-005) and applied by 005's retry once the row records the command (FR-009); it then lands as
"Save confirmed" or "Attendance confirmed" above while the worker may still hold the claim, and
the worker's later write loses the CAS (FR-039).

## Send boundary and uncertain sends (FR-036, FR-037)

A command is **recorded as sent** from its (b) commit: 005 treats it as possibly sent from then on,
because a crash after (b) cannot be told from a send. For 005's matching: the current command is
`command_correlation_id` while `step` is that command's sent step (and an attendance whose id is
`repeat_used_correlation_id`); a share of any attempt is recorded as sent exactly when its id is in
`share_correlation_ids`. Only 004's not-sent rollback takes a command back, on exact evidence;
005 then answers any event for it `COMMAND_NOT_SENT` (none can exist).

A possibly sent save or share is never sent again in its attempt; a new attempt (006's resume)
sends a new share id only after 006 has read the day as not shared, and hearing refuses it (STATE
"207", checked before the version) if the earlier one landed; it sends the save again (006's save resend) only after 006 has read
hearing's draft still at `version_read`, and hearing refuses it (VERSION "101") if anything was saved
since. 006 resumes a row once only. A possibly sent attendance is repeated at most once, same id and
value.

**Residual late request**: the pre-send check is the last read before the call, so an outcome 005
applies after it does not stop the request; a request that passed the write guard and was delayed
in its instance can also reach hearing after the row moved on. Each such request goes out once; its
call result loses the CAS and the answer it draws is judged against the row as it then stands (005
rules 4 and 10: no change). Hearing's checks are the only guard on what it does: a save is refused
once the day's version moved on; a share is refused when all its offences are shared (only while
the hearing is SHARED) or the day's version moved on, and otherwise takes effect, which 005 records
as a late success; an attendance carries bulk's own value and may overwrite a clerk's later entry,
as the spec accepts. On an attendance repeat this includes an original send that 005 confirms
after the repeat was recorded: the confirmation applies once, the repeat's later result loses the
CAS. Hearing does not deduplicate by correlation id; anything stronger needs a change in hearing.

## Shared-day rule (FR-020), used by 004, 005 and 006

`SharedDayRule.judge(shareLines, targetOffenceIds, thisBatchsLine)` over hearing's
`get-share-result-v2` lines (a line with a `sharedDate` is shared) and the row's target set (the
offence ids in `read_targets`; at the read step, those `get.hearing` returned):

| Answer | When | 004 read step | 005 STATE "207" | 006 settling |
|---|---|---|---|---|
| SHARED, this batch's | every target offence has a shared line, one of them this batch's | SUCCESS (the batch's submitter, latest date of this batch's lines) | SUCCESS (submitter, own date) | (a) SUCCESS (submitter, own date) |
| SHARED, others' | every target offence has a shared line, none this batch's | SHARED_ELSEWHERE (sharer, date) | SHARED_ELSEWHERE | (b) SHARED_ELSEWHERE |
| PARTLY_SHARED | some shared line, some target offence without one | NOT_ELIGIBLE (PARTLY_SHARED) | park ALL_TARGETS_SHARED_PENDING (read lags hearing's 207) | not settled by (a) or (b); counts as not shared for (c) and (e); never resumed |
| NOT_SHARED | no shared line | flag set: back off; flag not set: not reached | park ALL_TARGETS_SHARED_PENDING | not shared: (c), (d), (e) |

006's give-up (e) of a row parked ALL_TARGETS_SHARED_PENDING, whose lines it cannot attribute,
ends SHARED_ELSEWHERE with failure code UNATTRIBUTED (counted as done by the roll-up; no label).
The park is positive evidence of full coverage, not a reading of the share result: bulk's share
carries a line for every offence in `read_targets` and for no other (FR-023), and hearing answers a
share with STATE "207" only when every offence the command carries is already shared for the day
(its own all-targets-shared check). So the command's target set is the row's target set, and a
park records that hearing held every target offence shared; a later read showing some offences,
none, or failing is the read lagging behind hearing. A row not parked ALL_TARGETS_SHARED_PENDING
never ends UNATTRIBUTED: a partly shared or unreadable day at its deadline is given up NOT_SHARED.

A shared line for an offence outside the target set counts for neither side of the test.

**Deleted and disabled lines.** Hearing's share-result read returns lines flagged `isDeleted` or
`disabled` with their `sharedDate`, and hearing's own all-targets-shared check counts every shared
line of an offence. [NEEDS CLARIFICATION: does a shared line flagged deleted or disabled count as
coverage of its offence, and as this batch's line for attribution? Default: yes for both, as
hearing's own check counts it (an offence once shared stays shared for the day, and a bulk line a
clerk later deleted was still shared by bulk).] The same predicate is applied by 004's read step,
005's 207 read and 006's settling, through this one `SharedDayRule`; its tests use share-result
fixtures in the shape hearing's projection returns, with deleted and disabled lines, confirmed with
the hearing team.

## First action of a run (FR-038)

1. Batch template links broken: never reached by a claim; the template pass (plan.md) has moved
   the row to TECHNICAL_FAILURE (TEMPLATE_LINK) without a slot.
2. No slot → take one in the claim, or stay due.
3. `attempts` > 0 and the budget spent → TECHNICAL_FAILURE (DEPENDENCY_UNAVAILABLE), no call. The
   pre-send check repeats this test immediately before a retry is sent (plan.md), so a budget that
   ends between the claim and the call stops the send. The attendance repeat counts as a retry
   whatever its `attempts` (often 0): see step 7. A confirmation (005) or a resume (006) sets
   `attempts` to 0 and `step_started_at` to NULL, because the confirmed command's budget has ended
   and the next step is a new command, not a retry: with no `step_started_at` no budget is running,
   the test does not apply, and the next command's (b) starts a new one.
4. No step → read (no permission check of the pipeline's own: FR-018).
5. READ → save.
6. DRAFT_SAVED, or ATTENDANCE_SENT with no defendant awaited → attendance for the next defendant
   not confirmed, or the share once all are; a resumed attempt keeps the confirmed set, so it
   carries on from the first defendant not confirmed. A resumed attempt's first claim checks
   `bulk_draft_owner` first (it must name this batch at L + 1, written by 005 from hearing's
   correlated draft-saved, else DRAFT_IN_PROGRESS and nothing sent; nothing is written here; plan.md,
   FR-028). A save resend at READ (step 5) is not
   checked: it has no ownership yet.
7. DRAFT_SENT, ATTENDANCE_SENT with a defendant, SHARE_SENT → deadline passed: `ExpiredWaitRule`
   (REPEAT → budget spent: TECHNICAL_FAILURE (DEPENDENCY_UNAVAILABLE), no (b); otherwise repeat (b), and the
   pre-send check tests the budget again, `attempts` = 0 included; UNCONFIRM → `UnconfirmedMove`;
   WAIT → due one event wait later).

## Expired-wait ports (owned by 004, package `pipeline.port`)

```java
public interface ExpiredWaitRule {
    ExpiredWaitDecision decide(Step step, String currentCorrelationId, String repeatMarker);
}
public enum ExpiredWaitDecision { REPEAT, UNCONFIRM, WAIT }

public interface UnconfirmedMove {
    /** One fenced transaction; false when the compare-and-set was lost. */
    boolean moveToUnconfirmed(HearingRowRef row, int rowVersion, UUID claimToken);
}
```

`decide` is pure and writes nothing. 004 ships `WaitAgainExpiredWaitRule` (always WAIT) and
`UnreachableUnconfirmedMove` (throws if ever called), both `@ConditionalOnMissingBean`. 006 supplies
both beans (its rule as 006 FR-002 states; its move in `JdbcReconcileStore`: slot → row lock order,
the worker's claim token and row version in the CAS together with `claim_deadline_at >
clock_timestamp()`, the slot locked before the CAS and freed both sides after it, no batch lock
since the roll-up is unchanged, run under plan.md's Transaction bounds on the connection 004
prepares). The move runs only under the worker's claim fence and plan.md's Transaction bounds,
never under 006's run lease or cutoff, which govern 006's scheduled job alone. It makes no observer
call: once it returns `true` (committed), 004 calls `PipelineObserver.movedToUnconfirmed`. 006
implements these two interfaces with exactly these signatures: no snapshot-based variant, and no
move made from inside `decide`. 006 does not delete 004's defaults; they step aside under
`@ConditionalOnMissingBean`. Start-up refuses a mixed pair (one default with one replacement).
006 changes no class in `pipeline`.

## Lock order

batch row → slot → hearing row → `bulk_draft_owner`, for every transaction that waits; 005 and 006
follow it. 004's claim takes row, batch (`FOR SHARE`) and slot locks with `SKIP LOCKED` only, in this
order: due rows already holding a slot, then free slots at or below the instance's cap, then only as
many waiting rows as slots it locked (plan.md, Claim transaction), so it never waits for them (007's first-start write at the `claimed` call upgrades the batch lock with
`NOWAIT`, last, and is skipped if the lock is busy); the one lock it may wait for is the draft-ownership record of a resumed
attempt, which is last in the order. Locks are acquired in this order with
lock-only statements; in a worker's transaction the fenced CAS on the hearing row is then the first
write (plan.md, Transaction bounds).
