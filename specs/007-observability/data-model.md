# Data Model: Observability, alerting and operability

This feature mostly reads the batch store that 003 to 006 write. Part B needs **two small tables**
of its own, **one nullable column** on the batch row and a partial index on the hearing rows,
created by the additive, forward-only Flyway migration `V6__operational_telemetry.sql` (granted),
after 006's `V5__reconcile.sql` (plan.md, "Migration"). The column,
`bulk_resulting.first_started_at`, is set once per batch by this feature's hook bean inside 004's
first successful claim transaction (below); apart from it, the only V6 write made inside a 003 to
006 transaction is the recorded-event insert. Part A (readiness, request log context, privacy)
needs no schema.

Column and index names of 003 to 006 are quoted from their `data-model.md` files.

## Migration `V6__operational_telemetry.sql`

```sql
-- Observability (007): recorded operational events, scheduled job status, batch first start.
CREATE TABLE bulk_operational_event (
    occurrence_id UUID        PRIMARY KEY,
    event_name    VARCHAR(40) NOT NULL,
    fields        JSONB       NOT NULL,
    recorded_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    written_count SMALLINT    NOT NULL DEFAULT 0,
    next_write_at TIMESTAMPTZ          DEFAULT now() + INTERVAL '1 minute',
    CONSTRAINT bulk_operational_event_name_check CHECK (event_name IN (
        'hearing_technical_failure', 'hearing_not_shared', 'template_check_failed',
        'give_up_unverified_expired', 'late_success', 'batch_rolled_up')),
    CONSTRAINT bulk_operational_event_written_check CHECK (written_count IN (0, 1, 2)),
    CONSTRAINT bulk_operational_event_due_check CHECK ((written_count = 2) = (next_write_at IS NULL))
);

CREATE INDEX bulk_operational_event_due_idx ON bulk_operational_event (next_write_at)
    WHERE next_write_at IS NOT NULL;

CREATE TABLE bulk_job_status (
    job             VARCHAR(40) PRIMARY KEY,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_success_at TIMESTAMPTZ
);

ALTER TABLE bulk_resulting ADD COLUMN first_started_at TIMESTAMPTZ;

CREATE INDEX bulk_resulting_hearing_failed_idx ON bulk_resulting_hearing (updated_at)
    WHERE status IN ('TECHNICAL_FAILURE', 'NOT_SHARED');
```

Additive only: two new tables, one nullable column with no default (no table rewrite), two indexes;
no foreign key, no drop, rename or data change. The previous release ignores all of it. Flyway runs
before the context starts, so in a rolling deploy every instance whose hook beans use them already
has them; an instance of the previous release claims without setting `first_started_at`, which
leaves it null until a claim by the new release sets it (the wait is then not observed for a batch
whose first claim was made by the previous release).

## `bulk_operational_event` (recorded operational events, FR-024, FR-025; batch summaries, FR-013)

One row per alertable occurrence or late success, from the commit of the change it reports; once it
has been written to telemetry twice it is kept, marked done, as the durable record that the
occurrence happened (the recovery below relies on it), until the purge increment. And one
`batch_rolled_up` row per roll-up change, from the roll-up's commit until its summary line is written
once, then deleted. Holds only log-field values (contracts/telemetry.md); never personal data, a user
id or a body.

| Column | Type | Notes |
|---|---|---|
| `occurrence_id` | UUID PK | The same on every write of the event. Derived for `hearing_technical_failure` and `hearing_not_shared`: a name-based UUID of the event name, the telemetry reference (`bulkId`, or `batchRef` when withheld) and the hearing id, since each happens at most once per hearing row; random for the others |
| `event_name` | VARCHAR(40) | One of the six names in the check (five events and `batch_rolled_up`) |
| `fields` | JSONB | The event's fields, already checked: `bulkId` or `batchRef`, `hearingId`, `step`, `attempt`, `commandRef`, statuses, failure code, cause |
| `recorded_at` | TIMESTAMPTZ | Database clock; written on every line as `recordedAt` |
| `written_count` | SMALLINT | 0 until first written, then 1, then 2 (done) |
| `next_write_at` | TIMESTAMPTZ null | When the sweep next takes the row; null once done |

Lifecycle (database clock throughout):

| From | To | By |
|---|---|---|
| none | inserted, `written_count` 0, due at `recorded_at` + 1 min | the hook bean, inside the change's transaction under a savepoint (a submit's template differences: a transaction of their own); rolled back with the change |
| `written_count` 0 | `written_count` 1, due at now + 3 min | the committing instance after writing the line (own short transaction, contained), or the sweep after writing an unwritten due row |
| `written_count` 1, due | `written_count` 2, `next_write_at` null (kept) | the sweep, after writing the line a second time |
| none | inserted `recovered`, `written_count` 0, due now | the store check, or a late-success call (below), only where a PAGE event's row is missing |
| `batch_rolled_up`, inserted due at `recorded_at` | deleted | the sweep, after writing the `batch rolled up` line once (no second write; not an alert source) |

The sweep: every 30 s on every ready instance, `SELECT … WHERE next_write_at <= now() ORDER BY
next_write_at LIMIT 100 FOR UPDATE SKIP LOCKED` (partial index `bulk_operational_event_due_idx`, so
done rows cost nothing), one transaction per page, repeated until a page has fewer than 100 rows or 20 s have passed. Each page
transaction is bounded on its own: `SET LOCAL statement_timeout = '2s'` and `SET LOCAL lock_timeout =
'1s'`, and a transaction timeout of 5 s (`bulkresulting.telemetry.sweep-page-timeout`); the page
does nothing in the transaction but select, write up to 100 lines to the local logger and update
those rows (or delete a `batch_rolled_up` row). A page that times out rolls back: its rows stay due and are taken by the next
pass, and any line already written for them is written again with the same `occurrenceId`, which
rules count once. So a pass holds row locks for at most 5 s per page and runs for at most 25 s.
A `batch_rolled_up` row is never marked: the page writes its line and deletes it. One
instance drains several thousand rows a pass, so a burst of 300 events with one instance alive is
written within 2 minutes. The check is widened, never narrowed, when the AEC slice adds its event.

**Recovery of the two PAGE events** (when the savepoint insert failed). The hearing row shows the
occurrence (status TECHNICAL_FAILURE or NOT_SHARED) until a later change replaces it, and only a late success
replaces either. So recovery has two parts, and neither depends on the row's current status, the
batch's age or how long every instance was stopped:

- **Store check.** Each sweep pass, before taking pages, runs in its own short transaction (same
  local timeouts), from a stored watermark, not from the current time:

  ```sql
  SELECT b.bulk_id, b.batch_ref, h.hearing_id, h.status, h.step, h.attempt, h.failure_code,
         h.updated_at
  FROM bulk_resulting_hearing h
  JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
  WHERE h.status IN ('TECHNICAL_FAILURE', 'NOT_SHARED')
    AND h.updated_at > :checkedUpTo - INTERVAL '110 seconds'
  ORDER BY h.updated_at LIMIT 1000;
  ```

  (partial index `bulk_resulting_hearing_failed_idx`; no batch-age filter). For each row it inserts
  the event with its derived `occurrence_id`, `recovered`, `next_write_at = now()` and the fields the
  row holds, by `INSERT … ON CONFLICT (occurrence_id) DO NOTHING`. `:checkedUpTo` is
  `bulk_job_status.last_success_at` for job `event_store_check` (its `created_at` when null); after
  the inserts commit, the check advances it by the monotonic upsert below to its own transaction's
  start, or, when the page was full, to the last row's `updated_at`, so a backlog is worked through
  page by page. A final move's `updated_at` is its transaction's start, and 004's, 005's and 006's
  final-move transactions are short (no CP call inside; 004's bounded at 96 s), so the 110 s overlap
  sees every change that committed after the previous check began. After an outage of every
  instance, the first ready instance's check covers the whole gap.
- **Late success.** A late success can replace TECHNICAL_FAILURE or NOT_SHARED before any check sees it. Its
  call (005's `lateSuccess`, 006's `giveUpCorrected`) carries the previous status, so the bean
  inserts, in the same savepoint as the `late_success` row, the derived failure event with
  `ON CONFLICT (occurrence_id) DO NOTHING`, marked `recovered`.

Why it never duplicates: rows of the five events are kept after their second write (not deleted), so
a conflict always means the occurrence is already recorded, whenever the check or the late success
runs. Why it does not miss: the failure and its row commit together unless the savepoint insert
failed, and then the hearing row shows the failure until a late success, which recovers it itself.
The one loss left is a third fault: the savepoint insert failing for the failure and again for its
late success, with the instance stopping before the direct writes; each insert failure is counted.
`recovered` is held in `fields`.

Delivery guarantee, stated plainly. The service has no acknowledgement from Log Analytics: the agent
sends lines asynchronously and exposes no per-line ingestion result, and the service holds no
credential to query the workspace. The guarantee is therefore at least two writes to the local log,
by any live instances, at least 3 minutes apart, not confirmed ingestion; the row is then kept,
marked done, and never written again. An event is lost only if both written lines are lost in export, which needs the
agent's export to fail for both (for example, the writing instance stopping within seconds of each
write, twice). That is acceptable because FR-025 asks that the event be written, the second write
already covers the single-stop case, and the condition behind every PAGE event is also visible
without the event: `bulk.hearings{status}` and `bulk.hearings.finished{status, failure_code}` on the
dashboard, and the batch store read by 003's batch view. Writing more often would not help: without
an acknowledgement, nothing would ever tell the service to stop. What closes the gap is the
end-to-end check in each environment before go-live: each PAGE condition is injected and its
notification timed through the deployed export and alert route (quickstart).

## `bulk_job_status` (scheduled job status, FR-023)

| Column | Type | Notes |
|---|---|---|
| `job` | VARCHAR(40) PK | `reconcile`; `event_store_check` (the store check's watermark, above); `purge` once that increment exists |
| `created_at` | TIMESTAMPTZ | Inserted at start-up if missing (`INSERT … ON CONFLICT DO NOTHING`) |
| `last_success_at` | TIMESTAMPTZ null | The latest end of a run that completed or was cut off with work carried forward; untouched by a failed run; never moves backwards |

For `reconcile`, written only by this feature's bean behind 006's `ReconcileObserver.runFinished`,
after the run, on the telemetry executor (for `event_store_check`, by the store check itself), by a
monotonic upsert, so writes from several instances may arrive in any
order and an older run's end never overwrites a newer one:

```sql
INSERT INTO bulk_job_status (job, last_success_at) VALUES (:job, :endedAt)
ON CONFLICT (job) DO UPDATE SET last_success_at =
    GREATEST(bulk_job_status.last_success_at, EXCLUDED.last_success_at);
```

(`GREATEST` ignores a null, so the first success sets the value.) Recovery of a write that fails or
is never run: the bean keeps, per job, the latest successful end it has not yet stored (an
in-memory maximum). Every snapshot tick (30 s, its own scheduler, not the executor queue) retries
the upsert for any end still pending. After a write commits, the pending value is cleared only if it
still equals the end that write carried (a compare-and-clear), so a newer end recorded while the
write was in flight stays pending for the next tick. So a dropped executor task, a full queue or a
failed write delays the value by at most one tick while the instance lives. Recovery when the
instance stops first: the pending end is lost, and the next successful run on any instance (every 5 minutes by 006's default interval) writes a newer one, and A7 fires only if no
success is stored for 15 minutes, that is, three missed runs. Each failed attempt is counted as
`bulk.telemetry.failures{source=own_write}`.

## `bulk_resulting.first_started_at` (first-start wait, FR-013)

The database time of the batch's first claim with a slot (kind `first`), set once, inside that
claim's transaction, so it commits with the claim or not at all: a claiming instance that stops
before commit leaves neither, and a late outcome cannot remove it.

Written by this feature's bean behind 004's `PipelineObserver.claimed`, which 004 calls inside every
claim transaction, for kind `first` (and for `expired_retaken`, which can only find it set unless
the batch's first claim was made by the previous release). Under a savepoint:

```sql
SELECT 1 FROM bulk_resulting
WHERE bulk_id = :bulkId AND first_started_at IS NULL
FOR NO KEY UPDATE NOWAIT;                 -- no row: already set, nothing more is done
UPDATE bulk_resulting SET first_started_at = :claimedAt
WHERE bulk_id = :bulkId AND first_started_at IS NULL;
```

Batch-lock order: 004's claim transaction locks the rows, then their batch rows `FOR SHARE SKIP
LOCKED`, then slots; this write comes last and upgrades the batch row lock it already holds, with
`NOWAIT`, so it never waits and cannot close a cycle with 004's lock order (batch → slot → row →
draft-ownership record for every transaction that waits). The bean first reads the column without a
lock and does nothing when it is set, so once the batch's first claim has committed no claim touches
the batch row again. If the lock is not free at once (another instance's claim of the same batch
holds it `FOR SHARE` at the same instant, or a final move is queued for it), the savepoint is rolled
back, nothing is written, the claim goes on unchanged and `bulk.telemetry.failures{source=first_start_busy}`
is counted; the batch's next first claim sets it, so the value can be late by about one poll
interval (2 s) in that case and is described as the first recorded start wherever it is shown
(plan.md, Decision 12). Any other failure of the savepoint is contained the same way.

Read: by the sweep when it writes a batch's `batch_rolled_up` row. First-start wait =
`first_started_at` − the batch's `created_at`. Null (a REFUSED batch, or no claim set it): the wait
is not observed and the summary line omits it.

## Read: the deployment snapshot

Every instance reads every 30 seconds (`bulkresulting.telemetry.snapshot-interval`) in one
`REPEATABLE READ, READ ONLY` transaction, so every value describes one moment, and keeps the result
with `now()` from that transaction. A failed read, or a snapshot older than three intervals, makes
every deployment gauge report NaN (no sample) and counts `bulk.telemetry.failures{source=store_read}`.
`bulk.snapshot.taken.at` (epoch seconds) lets dashboards and rules take each minute's value from the
freshest instance.

```sql
-- 1. Non-final hearing rows by status (partial indexes of V1, V3 and V5 bound it)
SELECT status, count(*) FROM bulk_resulting_hearing
WHERE status IN ('PENDING', 'IN_PROGRESS', 'UNCONFIRMED') GROUP BY status;

-- 2. Final hearing rows by status, for batches created within the status window (24 h)
SELECT h.status, count(*) FROM bulk_resulting b
JOIN bulk_resulting_hearing h ON h.bulk_id = b.bulk_id
WHERE b.created_at >= now() - :statusWindow
  AND h.status NOT IN ('PENDING', 'IN_PROGRESS', 'UNCONFIRMED')
GROUP BY h.status;

-- 3. Batches in progress; oldest UNCONFIRMED
SELECT count(*) FROM bulk_resulting WHERE status = 'IN_PROGRESS';
SELECT now() - min(first_unconfirmed_at) FROM bulk_resulting_hearing WHERE status = 'UNCONFIRMED';

-- 4. Due work, by whether the row holds a slot; oldest due
SELECT (inflight_slot IS NOT NULL) AS held, count(*), now() - min(next_attempt_at)
FROM bulk_resulting_hearing
WHERE status IN ('PENDING', 'IN_PROGRESS') AND next_attempt_at <= now()
  AND (claim_token IS NULL OR claim_expires_at < now())
GROUP BY 1;

-- 5. Slots in use (all slot rows; a few dozen at most)
SELECT count(*) FILTER (WHERE hearing_id IS NOT NULL),
       count(*) FILTER (WHERE hearing_id IS NULL AND token_id <= :cap)
FROM bulk_inflight;

-- 6. Kept events
SELECT state, count(*), now() - min(received_at) FROM bulk_event_inbox
WHERE state IN ('RECEIVED', 'ERROR') GROUP BY state;

-- 7. Own tables
SELECT job, now() - coalesce(last_success_at, created_at) FROM bulk_job_status;
SELECT count(*) FROM bulk_operational_event
WHERE written_count = 0 AND event_name <> 'batch_rolled_up';
```

| Value | Statement | Rule |
|---|---|---|
| `bulk.hearings{status}` | 1, 2 | non-final rows of every batch; final rows of batches created within the status window (`telemetry.status-window`, 24 h), so the count stays bounded while nothing is purged |
| `bulk.batches.in.progress` | 3 | |
| `bulk.unconfirmed.oldest.age` | 3 | 0 when none |
| `bulk.queue.due{slot}` | 4 | `held` or `waiting` |
| `bulk.queue.oldest.due.age` | 4 | 0 when none |
| `bulk.inflight.slots{state}` | 5 | `used`; `free` = free slots numbered up to this instance's cap |
| `bulk.inflight.full` | 5 | 1 when `free` is 0, else 0 |
| `bulk.event.inbox{state}`, `bulk.event.inbox.oldest.age` | 6 | 0 age when none |
| `bulk.job.last.success.age{job}` | 7 | |
| `bulk.operational.events.pending` | 7 | rows not yet written once |

Indexes relied on: V1's `bulk_resulting_hearing_in_flight_uidx` (partial, PENDING, IN_PROGRESS,
UNCONFIRMED) for statement 1; V1's `bulk_resulting_hearing_bulk_status_idx` on `(bulk_id, status)`
for statement 2 after a scan of `bulk_resulting` (one row per batch); 004's
`bulk_resulting_hearing_due_idx` on `(next_attempt_at, bulk_id, hearing_id)` WHERE `status IN
('PENDING','IN_PROGRESS')` for statement 4; 006's `bulk_resulting_hearing_unconfirmed_idx` for the
oldest UNCONFIRMED; 005's `bulk_event_inbox_unapplied_idx` on `(state, next_apply_at, event_id,
event_name)` WHERE `state <> 'APPLIED'` for statement 6. The snapshot adds no index to 003 to 006's
tables; `DeploymentGaugesIT` measures its cost with 100 000 retained final rows. Instances agree
whenever they run with one cap; during a rollout that changes the cap, `free` and `full` follow each
instance's own cap and the freshest snapshot is the one shown.

## Committed transitions and claims (what is counted, by whom)

This feature adds no status and no transition. Each change below is counted, logged and recorded
once, after commit, by the writer whose compare-and-set took effect (update count 1); a writer that
loses counts `bulk.stale.writes{writer}` only. The hook call carries the old and new status, the
writer, and the cause fields approved in contracts/telemetry.md. "Line" says who writes the
`hearing status changed` line: the slice's own line where its plan has one, otherwise this feature's
bean from the call. Hook names are in contracts/hook-calls.md; every call is named by the slice's
own plan.

| Change | Writer | Hook call | Counted as | Event | Line |
|---|---|---|---|---|---|
| PENDING → IN_PROGRESS, first claim with a slot | 004 | `claimed` (every claim) | `bulk.claims{kind=first}`; first start (set once, in the claim transaction) | none | 004 |
| claim of a row that already holds a slot (resume) | 004 | `claimed` | `bulk.claims{kind=resume}` | none | 004 |
| expired claim taken again (slot holder or not) | 004 | `claimed` | `bulk.claims{kind=expired_retaken}`; first start only if still unset | none | 004 |
| IN_PROGRESS → final (SUCCESS, SHARED_ELSEWHERE, NOT_ELIGIBLE, DRAFT_IN_PROGRESS, TECHNICAL_FAILURE); PENDING → TECHNICAL_FAILURE (TEMPLATE_LINK, the template pass) | 004 | `finalMove` | `bulk.hearings.finished{status, failure_code, step}`, `bulk.hearing.duration`; `bulk.give.ups{kind=retry_budget}` for DEPENDENCY_UNAVAILABLE | `hearing_technical_failure` for TECHNICAL_FAILURE | 004 |
| IN_PROGRESS → UNCONFIRMED (wait expired) | 004 through 006's `UnconfirmedMove` | `movedToUnconfirmed`, by 004 after the move has returned `true` (committed); 006 makes no call | `bulk.hearings.unconfirmed{writer=worker}`; not finished | none | 004 |
| IN_PROGRESS → final, or → UNCONFIRMED (park), by an event | 005 | `finalChange`; `parked` | final: as 004's row; park: `bulk.hearings.unconfirmed{writer=event}` | `hearing_technical_failure` for TECHNICAL_FAILURE | 005 |
| UNCONFIRMED → IN_PROGRESS (late confirmation) | 005 | `confirmationApplied` | `bulk.step.event.wait{outcome=event}` | none | 005 |
| any → SUCCESS by a late share | 005 | `lateSuccess` | `bulk.late.successes{from_status}`; `bulk.hearings.finished` only when the row was not final | `late_success`; the earlier `hearing_technical_failure` or `hearing_not_shared` if not recorded | 005 |
| UNCONFIRMED → SUCCESS, SHARED_ELSEWHERE, CONFLICT, NOT_ELIGIBLE (settled) | 006 | `runFinished`, its settled-by-status counts | `bulk.hearings.finished{failure_code=none, step=none}` per count, and `bulk.reconcile.actions` | none | none per hearing; 006's `job run finished` |
| UNCONFIRMED → SHARED_ELSEWHERE, reason UNATTRIBUTED (give-up finding every target shared, lines not attributable) | 006 | `hearingGivenUp`, with the resulting status and reason | `bulk.hearings.finished{status=SHARED_ELSEWHERE, failure_code=UNATTRIBUTED}`, `bulk.give.ups{kind=unattributed}`; dashboard only | none (no alert) | 006 |
| UNCONFIRMED → IN_PROGRESS (resume) | 006 | `runFinished`, its `resumed` count | not finished; `bulk.reconcile.actions{action=resumed}` | none | none per hearing; 006's `job run finished` |
| UNCONFIRMED → NOT_SHARED (given up) | 006 | `hearingGivenUp` | `bulk.hearings.finished`, `bulk.give.ups{kind=unconfirmed}` | `hearing_not_shared` | 006 |
| NOT_SHARED → SUCCESS or SHARED_ELSEWHERE (give-up corrected) | 006 | `giveUpCorrected` | `bulk.late.successes{from_status=NOT_SHARED}` | `late_success`; the earlier `hearing_not_shared` if not recorded | 006 |
| unverified give-up's period ends | 006 | `giveUpExpired` | `bulk.reconcile.actions{action=give_up_expired_unverified}` | `give_up_unverified_expired` | 006 |
| a write lost to a newer change | 004, 005 | `writeLost` | `bulk.stale.writes{writer}` | none | slice |
| a reconcile write lost to a newer change | 006 | none (006 drops it; 006's port has no call for it) | not measured | none | none |
| batch roll-up changed | 004's `BatchRollup` (for 004, 005, 006) | `batchRolledUp` | `bulk.batches.finished` (first final roll-up only), `bulk.batch.duration` after commit; `bulk.batch.first.start.wait` when the sweep writes the summary | `batch_rolled_up` row (not an event) | this feature (`batch rolled up`, at the next sweep pass) |
| a log-only template difference at submit | 003 | `TemplateCheckRecorder.difference` (named, once per difference) | `bulk.template.check.failures{check}` | `template_check_failed` | this feature |
| rows inserted PENDING or NOT_TAKEN; a batch inserted REFUSED | 003 | `SubmitObserver` | not a status change; NOT_TAKEN in `bulk.batch.hearings{kind=not_taken}` | none | this feature (`submit completed`) |

## In-memory records

- `LogField` (enum): every permitted log field name, one spelling.
- `MeterNames` (constants) and the tag enums: every meter name and tag value.
- `OperationalEvent` (record): name (`OperationalEventName`), occurrence id, checked fields.
- `DeploymentSnapshot` (record): the values above and the database time they were read at.
- `StatusChange` (record): writer, bulk reference, hearing id, from and to status, step, attempt,
  command reference, failure code, cause fields (the hook beans' common shape).
- `CallOrigin` (enum: `search`, `submit`, `pipeline`, `events`, `reconcile`) and `CpOperation` (enum:
  dependency and action name of each CP call, contracts/consumed-apis.md).
- `RequestSummary`, `SearchCounts`, `SubmitCounts`, `BatchSummary` (records): the summary lines' fields.

No personal data is stored by this feature.
