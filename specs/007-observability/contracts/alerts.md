# Alert rules: Observability, alerting and operability

The service emits the signals; alert rules evaluate them. Each rule is a scheduled KQL query over the
workspace-based Application Insights tables in Log Analytics (`AppTraces`, `AppMetrics`) or the
messaging platform's metrics, kept in this repository as code:

- `doc/alerts/names.kql`: shared functions every query uses: `bulkTraces()` and `bulkMetrics()`
  (deployment scoping, below), `freshest(name)` (each minute's deployment value from the instance with
  the newest `bulk.snapshot.taken.at`), `ingested()` (ingestion time, replaceable in tests), and the
  meter, logger and event names;
- `doc/alerts/<id>-<slug>.kql`: the rule's query;
- `doc/alerts/alert-rules.yaml`: one entry per row below (id, title, query file, frequency, window,
  query time range (2 days for event rules, the platform's maximum), threshold, missing-data rule, split dimension, routing class, `infrastructure` flag, `inForce`,
  runbook anchor);
- `doc/dashboard/`: one `.kql` per dashboard tile and a workbook template;
- `doc/runbooks/alerts.md`: one entry per alert (`#a1` …) and the support lookups.

KQL files cannot include one another, so the Gradle task `composeAlertQueries` prepends `names.kql`
to each rule and tile and writes the result to `build/alerts/`; that composed text is what the
platform's infrastructure code applies and what the tests check. `AlertRulesContractTest` checks that
every rule has a query file, a composed query and a runbook entry, that PAGE is exactly A1, A2, A5,
A6, A7 and A8, that every query reads only through `bulkTraces()` or `bulkMetrics()`, and that every
name a query uses is one the code defines (`MeterNames`, `OperationalEventName`, `LogField`).
`AlertQueriesIT` runs the composed queries in the Kusto emulator over fixture tables (plan.md,
Testing).

## Deployment scoping

A workspace may hold several deployments. `bulkTraces()` and `bulkMetrics()` keep only rows with
`AppRoleName == "service-cp-crime-hearing-bulk-resulting"` and `deployment` equal to the value the
infrastructure code substitutes for the environment (a parameter of `names.kql`, never written in the
repository). Missing-data handling is therefore per deployment: another deployment's samples cannot
mask this one's absence or fire its rules.

## Routing classes

- **PAGE**: a condition that needs an engineer to act at once, out of hours included. The rule
  carries the class; who is notified is deployment wiring: the infrastructure code binds the class to
  action groups per environment, never in this repository. Before production every PAGE alert
  notifies the team's Teams channel and nobody is paged. In production, PAGE alerts
  go to the application support incident process (Second Line Support) with escalation to the
  delivery team, and rules flagged `infrastructure` (A5, A6, A7) also reach the platform's on-call.
  Notification within 15 minutes of the condition first holding. The production route is confirmed
  with application support and the platform team before production go-live (a go-live gate), the
  runbook is handed over then, and the PAGE rules are verified against that route.
- **DASHBOARD**: not an alert. Shown on the service's dashboard, with no notification in any
  environment (the Teams channel included) and no ticket. Every signal of the telemetry contract not
  listed as PAGE is DASHBOARD; its rule (A4, A9, A10) has no action group.

## Rules

Thresholds are starting values, tuned in performance testing with the waits they measure.

| # | Signal | Condition | Threshold | Missing data | Alert identity (one notification per) | Routing |
|---|---|---|---|---|---|---|
| A1 | `AppTraces`, `operationalEvent = hearing_technical_failure` | a batch's first new `occurrenceId` in 24 h | any | not applicable | batch (`bulkId`, else `batchRef`), listing its hearings | PAGE |
| A2 | `AppTraces`, `operationalEvent = hearing_not_shared` | as A1 | any | not applicable | batch, as A1 | PAGE |
| A4 | `AppTraces`, `operationalEvent = template_check_failed` | any new `occurrenceId` | any | not applicable | submit (batch, else `requestId`) | DASHBOARD |
| A5 | `bulk.event.lag.exceeded` over the lag timer's count, summed over instances; `bulk.event.consumers` summed over instances per minute; oldest waiting message age (platform) | the 95th percentile of lag over the threshold in the last 5 minutes at any volume (more than `n − ceil(0.95 n)` of `n` events over it; one event when `n` < 20); or no consumer in every one of the last 5 complete minutes (a minute with no sample counting as none); or oldest message at the threshold | 5 minutes | firing, outside scale-down windows | deployment | PAGE, infrastructure |
| A6 | dead-letter depth of the subscription (messaging platform) | above zero | 0 | not applicable | deployment | PAGE, infrastructure; may be `inForce: false` before production until the signal is supplied; in force before production go-live |
| A7 | `freshest(bulk.job.last.success.age)`, `job=reconcile` | reaches the threshold | 15 minutes | firing, outside scale-down windows | deployment | PAGE, infrastructure |
| A8 | `freshest(bulk.queue.oldest.due.age)` | reaches the threshold | 20 minutes (proposed) | firing, outside scale-down windows | deployment | PAGE |
| A9 | `freshest(bulk.event.inbox)` `state=ERROR`; `freshest(bulk.event.inbox.oldest.age)` | any ERROR row; or oldest RECEIVED at the threshold | 5 minutes (proposed) | no data does not fire | deployment | DASHBOARD |
| A10 | `AppTraces`, `operationalEvent = give_up_unverified_expired` | any new `occurrenceId` | any | not applicable | batch | DASHBOARD |

A3 is unused; it is kept for the deferred AEC slice. There is no alert on permission refusals;
`bulk.hearings.finished{failure_code}` lets one be added on the platform without a release.

**Platform signals (A6; A5's oldest-message part).** The subscription's dead-letter depth and oldest
waiting message come only from the messaging platform; their owner is the messaging platform's owner
(the platform team). Consumer count and the lag of received events cannot see a subscription that
keeps a consumer connected and delivers nothing, so both are a production go-live gate. Before
production each may be `inForce: false` until its signal arrives, and the runbook states the gap
meanwhile (A5 then runs on lag and consumers). Before production go-live each is in force and proved
by a drill in the environment, its notification timed through the deployed route within 15 minutes:
an event dead-lettered on the subscription (A6), and delivery stalled while a consumer stays
connected, with a test event published (A5's oldest-message part).

The dashboard also shows every `hearing_technical_failure` and `hearing_not_shared` occurrence by batch
(including those after a batch's notification), `late_success` events (support closes an A1 or A2 on
one), give-ups that ended SHARED_ELSEWHERE with reason UNATTRIBUTED (`bulk.give.ups{kind=unattributed}`,
no alert), every deployment gauge, CP call latency by dependency, operation and step, step run time, event
wait and the lag percentile by event, claims, search duration and `bulk.telemetry.failures`.

## Evaluation (each environment, verified before go-live)

- Every rule runs every 5 minutes. A PAGE rule notifies within 15 minutes of the instant its
  condition first holds, measured from the change's commit: for an event, its first write follows
  the commit within seconds (2 minutes at most); for an age, when it reaches the threshold (A5
  consumers: the disconnect plus 5 minutes; A7: the last success plus 15 minutes). The budget is
  evaluation (5) plus ingestion delay plus the one-minute metric export.
- **Each `occurrenceId` counts once.** Event rules select by `ingested()` over the evaluation period
  (ingested in `(now − window, now]`), so consecutive runs never see one record twice, and drop any
  `occurrenceId` ingested in `(now − window − 24 h, now − window]` (the second write, a recovered
  write or a delayed rewrite). Membership of both sides is by ingestion time. `TimeGenerated` is
  bounded only by the rule's query time range, 2 days, which the platform applies to every table
  the query reads and which cannot be wider; the queries add no `TimeGenerated` filter of their own.
- **Why 2 days covers every record that matters.** A record can be generated long before it is
  ingested (an export buffer held for hours), so an ingestion window alone does not bound
  `TimeGenerated`. Each event therefore carries `recordedAt`, the database time of the occurrence,
  the same on every write, and every write is generated after it. Event rules raise only an
  occurrence recorded within 23 hours of the evaluation (`recordedAt > now − 23 h`), and the earlier
  side keeps only records that were eligible when they were ingested (`recordedAt > ingested − 23
  h`). Any earlier record that could have notified was ingested after `now − 24 h − window`, so it was
  recorded after `now − 47 h − window` and generated after that, less the instances' clock skew
  (NTP-synchronised; an allowance of 10 minutes keeps the bound under 48 h). Every such record lies
  inside the 2-day range and is seen. A record outside it never notified, so leaving it out cannot
  repeat a notification, and the eligibility filter stops it suppressing one. An occurrence first
  ingested more than 23 hours after it was recorded does not notify; it shows on the dashboard, and
  A5, A7 and A8 cover the outage that would delay it so long.
- **Each batch notifies once per event name in 24 hours.** A1 and A2 also drop any batch with an
  eligible occurrence of the same event ingested in the same earlier 24-hour ingestion window, so a batch whose failures fall into
  several evaluation windows notifies once; its later occurrences appear on the dashboard. The alert
  dimension is the batch, giving each batch a stable alert identity; event rules do not auto-resolve.
- **Deployment gauges are taken once**: the freshest instance's value, never a sum or maximum.
- **Missing data** for A5, A7 and A8 fires: the query returns a row when no sample arrived in the window.
  An alert processing rule on the platform suppresses them inside declared scale-down windows.
- Gauge rules resolve when the condition clears.
- `AlertQueriesIT` checks: events either side of an evaluation boundary, a delayed rewrite, a prior
  occurrence ingested just inside and just outside the 24-hour window, a prior write generated 26
  hours before its ingestion inside the window (it suppresses the rewrite), an occurrence recorded
  49 hours ago and ingested 23 hours ago with a rewrite now (neither notifies), two deployments in one workspace, A5's lag at
  fewer than 20, exactly 20 and 100 events, A5's consumers with some, all and no minute buckets
  missing, and missing data. The fixtures run with the rule's 2-day query time range applied, as
  the platform applies it. In each environment, before go-live, the deployed rules' query time range
  is confirmed as 2 days and notification latency from commit is measured through the deployed
  route for every PAGE rule, the A6 and stalled-delivery drills included.

## Query shapes

Names and functions come from `names.kql`; `window` is the rule's evaluation period.

```kusto
// A1 (A2 the same with its event name; A4 and A10 without the batch filter)
let window = 5m;
let event = "hearing_technical_failure";
let raised = bulkTraces()
    | where ingested() > ago(window)
    | where tostring(Properties.operationalEvent) == event
    | where todatetime(Properties.recordedAt) > ago(23h)      // eligible: recorded within 23 h
    | extend occurrenceId = tostring(Properties.occurrenceId),
             batch = coalesce(tostring(Properties.bulkId), tostring(Properties.batchRef)),
             hearingId = tostring(Properties.hearingId);
// No TimeGenerated filter: the rule's 2-day query time range is the only bound (Evaluation)
let earlier = bulkTraces()
    | where ingested() > ago(1d + window) and ingested() <= ago(window)
    | where tostring(Properties.operationalEvent) == event
    | where todatetime(Properties.recordedAt) > ingested() - 23h   // eligible when ingested
    | extend occurrenceId = tostring(Properties.occurrenceId),
             batch = coalesce(tostring(Properties.bulkId), tostring(Properties.batchRef));
raised
| join kind=leftanti (earlier | distinct occurrenceId) on occurrenceId
| join kind=leftanti (earlier | distinct batch) on batch
| summarize hearings = make_set(hearingId, 100), occurrences = dcount(occurrenceId) by batch

// A7 (A8 the same shape on bulk.queue.oldest.due.age, threshold 1200)
freshest("bulk.job.last.success.age")
| where tostring(Properties.job) == "reconcile" and TimeGenerated > ago(10m)
| summarize arg_max(TimeGenerated, value)
| project age = value
| union (print age = real(null))
| summarize age = max(age)
| where isnull(age) or age >= 900

// A5, lag part
bulkMetrics()
| where TimeGenerated > ago(5m)
| where Name in ("bulk.event.lag.exceeded", "bulk.event.lag")
| summarize over = sumif(Sum, Name == "bulk.event.lag.exceeded"),
            events = sumif(ItemCount, Name == "bulk.event.lag")
| where events > 0 and over > events - ceiling(0.95 * events)   // nearest-rank p95 at any volume

// A5, consumer part: the last 5 complete minutes, a missing minute counted as no consumer
let to = bin(now(), 1m);
let from = to - 5m;
bulkMetrics()
| where TimeGenerated >= from and TimeGenerated < to and Name == "bulk.event.consumers"
| summarize perInstance = max(Max) by minute = bin(TimeGenerated, 1m), AppRoleInstance
| summarize consumers = sum(perInstance) by minute
| union (range minute from from to to - 1m step 1m | extend consumers = 0.0)
| summarize consumers = max(consumers) by minute
| summarize minutes = count(), listeningMinutes = countif(consumers > 0)
| where minutes == 5 and listeningMinutes == 0
```

The consumer part fills every one of the five minutes (a minute with no sample from any instance
counts as zero consumers), checks that all five are present (`minutes == 5`), and fires when none
had a consumer. One minute with a consumer holds the rule off by design: the condition is "no
consumer for 5 minutes", so a subscriber that disconnects is caught at the first evaluation whose
five minutes follow the disconnect, at most 11 minutes after it, well within the 15-minute budget
from the condition first holding. A subscriber whose consumer count stays above zero while it
receives nothing is caught by the lag part when events arrive late; when no event arrives at all,
only the platform's oldest-message part can see it, which is why that part must be in force, and
drilled, before production go-live (Platform signals, above).
