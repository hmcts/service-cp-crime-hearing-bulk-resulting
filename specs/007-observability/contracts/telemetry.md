# Telemetry contract: Observability, alerting and operability

What the service emits for operations, support and performance testing. Alert rules, the dashboard and
the runbook are built against these names, so renaming one is a breaking change to them.

## Log lines

JSON on standard output (`logback.xml`, `LoggingEventCompositeJsonEncoder`): `timestamp`, `message`,
`logger`, `thread`, `level`, the MDC fields below, trace ids and an `exception` object. The same events
reach Log Analytics through the Application Insights agent (table `AppTraces`, MDC fields as
`Properties`). The message is the service's own text and interpolates nothing outside the fields below.

### Log fields (MDC; one name and format everywhere)

Every field an alert or a support query reads is put in the MDC for the line, never passed only as a
structured argument: the agent records MDC entries and does not see structured arguments. Every line
and meter in Log Analytics also carries `deployment` (agent custom dimension, Micrometer common tag,
both from `DEPLOYMENT_NAME`), which alert rules filter on.

| Field | On | Value and check |
|---|---|---|
| `requestId`, `operation` | every line of an inbound request | a random UUID the service gives the request; the authorisation action mapped from method and path (`bulkresulting.search-hearings`, `bulkresulting.get-config`, `bulkresulting.root`, `bulkresulting.submit-batch`, `bulkresulting.list-batches`, `bulkresulting.get-batch`), else `unmapped` |
| `bulkId` | lines about a batch | written only once 003 has decided it may be (003 FR-033a); never a withheld one |
| `batchRef` | in place of `bulkId`, and as the first segment of `commandRef` | 003's generated reference for a withheld bulkId |
| `hearingId` | lines about one hearing | only once hearing has returned it, or as read from the batch store |
| `origin` | background work and CP call lines | `search`, `submit`, `pipeline`, `events`, `reconcile` |
| `step`, `attempt` | pipeline, event and status-change lines | `read`, `save`, `att`, `share`; the attempt number of the correlation id |
| `commandRef` | lines about a command sent or an event matched, and the status change it caused | 004's command reference: the correlation id with an attendance's defendant id replaced by its position (`…:att:1`) and a withheld bulkId by `batchRef` |
| `fromStatus`, `toStatus`, `failureCode` | status-change lines and operational events | the statuses and failure codes of 003 to 006 |
| `dependency`, `cpOperation`, `httpStatus`, `failureKind`, `elapsedMs`, `callAttempt` | CP call lines; all but `elapsedMs` and `callAttempt` also on a failure's status-change line | `CpOperation` values (consumed-apis.md); `httpStatus` absent when no answer; `failureKind` one of `timeout`, `connect_failure`, `reset`, `unreadable`, `send_window` (004's write guard: the send window passed before the first body byte, so the command was not sent) |
| `hearingErrorType`, `hearingErrorCode` | rejection lines and events | only a pair 005 maps (`VERSION` 101 or 102; `STATE` 201, 202, 206 or 207); any other pair as `UNRECOGNISED_HEARING_ERROR` with no type or code |
| `giveUpVerified`, `draftRead`, `parkingReason` | `hearing_not_shared`, `give_up_unverified_expired` | `true`/`false`; `ALL_TARGETS_SHARED_PENDING`, `CONFLICT_PENDING` or absent |
| `eventName`, `eventId` | kept-event lines | one of the six names; the CP event id |
| `job`, `runId`, `runResult` | scheduled job lines | `reconcile`; a UUID per run; `completed`, `cut_off`, `failed` |
| `slot` | in-flight slot lines | the slot number |
| `operationalEvent`, `occurrenceId`, `recordedAt`, `recovered` | operational events | a name below; the occurrence id (derived for `hearing_technical_failure` and `hearing_not_shared`, random otherwise; the same on every write); the database time the occurrence was recorded, ISO form, the same on every write; `true` only on an event the store check or a late-success call recovered |
| `templateLineIndex`, `check`, `field` | `template_check_failed` | zero-based index; 003's check; a line field name, or a reference-data prompt or definition id, else `unknown` |
| `courtCentreId`, `ouCode`, `hearingDate`, `hearingDateRelative`, `page`, `outcome`, counts | search and submit summary lines | court only once resolved by reference data (search) or shown by hearing (submit); `hearingDate`, ISO form, on the submit line only, once hearing has shown the batch's hearings on that date; the search line never carries the date searched (a user may type a date of birth, and an age in days would give it back from the timestamp), only `hearingDateRelative`: `today`, `past` or `future` against the Europe/London date, absent when the date is missing or malformed; `page` only on a successful search and within its pages |
| `rollup`, `durationMs`, `firstStartWaitMs`, counts by final status | batch summary lines | |
| `settings` | the start-up settings line | map of setting name to value (below) |
| `ruleFile`, `reason` | the rule-loading failure line | file name; the compiler's message (rule files hold no personal data) |
| `telemetrySource` | telemetry failure lines | `store_read`, `record_write`, `measurement`, `line_write`, `own_write`, `executor_full`, `first_start_busy` |
| `exceptionClass`, `stackFrames` | lines whose throwable the privacy filter replaced | the class of the exception and each cause; class, method and line of at most 30 frames; never a message |

Never written, at any level: `CPPCLIENTCORRELATIONID` in any form; `CJSCPPUID` or any other user id;
defendant names, dates of birth, addresses or ids; URNs; account numbers; offence wording; prompt values
or other template content; the clerk profile; any request, response or event body; an exception's
message unless it is one of the service's own exception types.

### Lines with a fixed shape

| Line (message) | Level | Fields |
|---|---|---|
| `search completed` | INFO; WARN on a refusal | written once per request by the request boundary, also for a refusal by the authorisation filter or by binding; `outcome` (`success`, HTTP status of an early refusal, or problem code), `elapsedMs`, `courtCentreId`, `ouCode`, `hearingDateRelative` (never the date), `page`; counts `listed` (parsed hearing records, not the upstream `results` value), `unreadable`, `multiDay`, `noCourtroom`, `sharedOrApplication`, `notReturned`, `hiddenInFlight`, `hiddenDraft`, `failedLabelled`, `returned`; `calls` (dependency to count). Replaces 001's and 002's count lines |
| `submit completed` | INFO; WARN on a refusal | written once per request by the request boundary, as the search's; `outcome` (`accepted`, HTTP status of an early refusal, or problem code), `elapsedMs`, `courtCentreId`, `hearingDate`, `bulkId`/`batchRef` once decided, counts `requested`, `taken`, `notTaken`, `templateDifferences`; `calls` |
| `cp call failed` / `cp call retried` | ERROR on the final failure; WARN per retry | `dependency`, `cpOperation`, `httpStatus` or `failureKind`, `callAttempt`, `elapsedMs`, `origin`, `step` |
| `hearing status changed` | INFO; WARN when it is an operational event | `bulkId`/`batchRef`, `hearingId`, `fromStatus`, `toStatus`, `step`, `attempt`, `commandRef` when a command or its event caused it, failure fields |
| `batch rolled up` | INFO | written once, at the next sweep pass after the roll-up commits (within about 30 s), by whichever instance's sweep takes its record (data-model.md); `bulkId`/`batchRef`, `rollup`, counts by final status, `durationMs`, `firstStartWaitMs` (from the batch's first recorded start; absent when none is stored) |
| `job run finished` | INFO; WARN on `failed` | `job`, `runId`, `runResult`, start, end, 006's counts; on `failed` only, `sqlState` (the SQLSTATE of 006's failed change, `unknown` when it carried none; for any other failure, such as a query failing, the SQLSTATE it carries, or `none` when it carries none; never exception text) |
| `settings in force` | INFO, once per instance | `settings`: `maxBatchSize`, `inflightMaxHearings`, `templateValidationMode`, `eventWait`, `backoffBudget`, `reconcileInterval`, `giveUpBudget`, `cpMaxAttempts`, `cpReadTimeout`, `snapshotInterval`, `metricsExportRoute`, `authzEnabled`, `denyWhenNoRules`; never a URL, hostname, secret or connection string |
| `authorisation rules failed to load` | ERROR, once | `ruleFile`, `reason` |
| `telemetry failure` | WARN, at most once a minute per source | `telemetrySource`, exception class |

Status changes are written once, after commit, by the writer whose change took effect: the slice's own
line where its plan has one, otherwise this feature's bean from the hook call (data-model.md, the
transition matrix). A change that is an operational event is that event's line, not a second one.

### Exceptions

A line passed a throwable that is not one of the service's own exception types is re-logged by the
`TurboFilter` with no throwable and the fields `exceptionClass` and `stackFrames`, with no message; a
re-entry guard lets the replacement pass. The original is dropped before it is created, so neither
the encoder nor the agent sees its message. The agent's own exception telemetry (from request and
dependency spans and from logs) is sampled at 0 % ("Telemetry agent", below), and in-process spans are
exported through `RedactingSpanExporter`, which removes exception messages and URL attributes. Service code still logs a data-echoing failure (database, JSON parsing, a CP
answer) by class and the service's own message.

### Library log lines

The same filter drops these lines before they are created and writes a replacement:

| Logger | Dropped because | Replacement |
|---|---|---|
| `uk.gov.moj.cpp.authz.http.IdentityClient` (every level) | carries the user id | ERROR `authorisation permissions read failed` with `dependency=usersgroups`, `failureKind` (exception class); the debug and warn lines are dropped without replacement |
| `uk.gov.moj.cpp.authz.drools.DroolsAuthzEngine`, the evaluation failure | passes the exception, whose message may hold request values | ERROR `authorisation rule evaluation failed` with the exception class |
| `uk.gov.moj.cpp.authz.http.config.AuthzAutoConfiguration` start-up line | carries the identity URL | none: the settings line covers `authzEnabled` and `denyWhenNoRules` |

## Measurements (Micrometer)

Every distribution uses fixed service-level buckets shared by all instances and reports its maximum per
one-minute window (`distributionStatisticExpiry` 1 minute, buffer length 1). Tags are bounded enums; no
id of any kind is a tag. Every meter carries the common tags `service`, `cluster`, `region` and `deployment`. In Log
Analytics each meter is a row set in `AppMetrics` (`Name`, `ItemCount`, `Sum`, `Min`, `Max`,
`Properties` holding the tags, `AppRoleInstance`); buckets are not exported there, so alert rules read
`Max`, sums and the published percentile.

| Name | Type | Tags | Scope | Buckets (seconds) |
|---|---|---|---|---|
| `bulk.batches.submitted` | counter | `outcome` (`accepted` or problem code) | instance | |
| `bulk.batch.hearings` | summary (counts) | `kind` (`taken`, `not_taken`) | instance | 1, 10, 20, 50, 100, 200 |
| `bulk.batches.finished` | counter | `rollup` | instance | |
| `bulk.batch.duration` | timer | `rollup` | instance | 60, 120, 300, 600, 900, 1800, 3600 |
| `bulk.batch.first.start.wait` | timer | none | instance | 2, 10, 30, 60, 120, 300, 600 |
| `bulk.batches.in.progress` | gauge | none | deployment | |
| `bulk.hearings` | gauge | `status` | deployment | |
| `bulk.hearings.finished` | counter | `status`, `failure_code` (or `none`), `step` (or `none` for reconcile settlements, counted from 006's run counts, which carry neither code nor step) | instance | |
| `bulk.hearing.duration` | timer | `status` | instance | 30, 60, 120, 300, 600, 1800, 3600 |
| `bulk.give.ups` | counter | `kind` (`retry_budget`, `unconfirmed`, `unattributed`: a give-up that ended SHARED_ELSEWHERE with reason UNATTRIBUTED, dashboard only) | instance | |
| `bulk.late.successes` | counter | `from_status` | instance | |
| `bulk.unconfirmed.oldest.age` | gauge (s) | none | deployment | |
| `bulk.cp.call.duration` | timer | `dependency`, `operation`, `origin`, `step` (or `none`), `outcome` (`success`, `refused`, `failed`, `no_answer`) | instance | 0.1, 0.25, 0.5, 1, 2, 5, 10, 15, 30 |
| `bulk.cp.call.retries` | counter | `dependency`, `operation`, `origin`, `step`, `cause` (`status_5xx`, `status_408`, `status_429`, `no_answer`) | instance | |
| `bulk.step.run.duration` | timer | `step` | instance | 0.5, 1, 2, 5, 10, 30, 60, 90, 120 |
| `bulk.step.event.wait` | timer | `step` (`save`, `att`, `share`), `outcome` (`event`, `deadline`) | instance | 1, 2, 5, 10, 30, 60, 120 |
| `bulk.commands.uncertain` | counter | `step` | instance | |
| `bulk.attendance.resends` | counter | none | instance | |
| `bulk.queue.due` | gauge | `slot` (`held`, `waiting`) | deployment | |
| `bulk.queue.oldest.due.age` | gauge (s) | none | deployment | |
| `bulk.claims` | counter | `kind` (`first`, `resume`, `expired_retaken`) | instance | |
| `bulk.hearings.unconfirmed` | counter | `writer` (`worker`, `event`) | instance | |
| `bulk.stale.writes` | counter | `writer` (`worker`, `event`; a reconcile compare-and-set that loses is not measured, as 006 reports none) | instance | |
| `bulk.poll.duration` | timer | none | instance | 0.01, 0.05, 0.1, 0.5, 1, 2 |
| `bulk.inflight.slots` | gauge | `state` (`used`, `free`) | deployment | |
| `bulk.inflight.full` | gauge (0 or 1) | none | deployment | |
| `bulk.inflight.cap` | gauge | none | instance | |
| `bulk.events.received` | counter | `event` (six names or `other`), `kept` | instance | |
| `bulk.event.lag` | timer, with published percentile 0.95 for the dashboard (`bulk.event.lag.percentile`, tag `phi=0.95`) | `event` | instance | 1, 5, 15, 30, 60, 120, 300, 600 |
| `bulk.event.lag.exceeded` | counter: events whose lag exceeded `telemetry.event-lag-threshold` (5 minutes) | `event` | instance | |
| `bulk.event.consumers` | gauge | none | instance | |
| `bulk.event.inbox` | gauge | `state` (`RECEIVED`, `ERROR`) | deployment | |
| `bulk.event.inbox.oldest.age` | gauge (s) | none | deployment | |
| `bulk.job.runs` | counter | `job`, `result` (`completed`, `cut_off`, `failed`) | instance | |
| `bulk.job.run.duration` | timer | `job` | instance | 1, 5, 15, 30, 60, 120, 240 |
| `bulk.job.last.success.age` | gauge (s) | `job` | deployment | |
| `bulk.reconcile.actions` | counter | `action`: `settled`, `resumed`, `given_up_verified`, `given_up_unverified`, `check_made`, `check_verified`, `give_up_corrected`, `give_up_expired_unverified`, `carried_forward`, `slot_freed`, `read_failed`, `read_refused` | instance | |
| `bulk.template.check.failures` | counter | `check` | instance | |
| `bulk.template.validation.mode` | gauge (1 for the mode in force) | `mode` | instance | |
| `bulk.operational.events.pending` | gauge (rows not yet written once) | none | deployment | |
| `bulk.snapshot.taken.at` | gauge (epoch seconds of the snapshot's database time) | none | instance | |
| `bulk.telemetry.failures` | counter | `source` | instance | |
| `http.server.requests` (framework) | timer | `uri` (the `Actions` route template, or `unmatched`, also for a request refused before MVC), `method`, `status`, `outcome` | instance | 0.5, 1, 2, 5, 10, 15, 30 |

Deployment gauges are read from the batch store in one consistent snapshot. A query takes, for each
minute, the value of the instance with the newest `bulk.snapshot.taken.at` (`names.kql`,
`freshest()`), never a sum or a maximum over instances. They report NaN when the snapshot is
unreadable or stale; the exporters drop NaN, so an alert sees no data, never zero. Time spent with
every slot in use is `bulk.inflight.full` averaged over an interval times the interval, on the
freshest series.

Event lag is "receiving instance's clock minus the event's `_metadata.createdAt`"; what that time
means differs by event (contracts/consumed-apis.md), and the `event` tag keeps them apart. A5's lag
part reads `bulk.event.lag.exceeded` against the lag timer's count summed over instances, which is a
deployment-wide nearest-rank 95th-percentile test at any volume: with `n` events in 5 minutes, the
95th percentile is over the threshold exactly when more than `n − ceil(0.95 n)` of them are, so with
fewer than 20 events a single event over the threshold fires. It is not a per-instance percentile.

### Export (deployment settings, no code change)

| Route | Settings | Effect |
|---|---|---|
| Direct | agent's Micrometer capture on (`APPLICATIONINSIGHTS_INSTRUMENTATION_MICROMETER_ENABLED=true`, the default); `OTEL_METRICS_ENABLED=false` | the agent sends every meter to Application Insights, about once a minute |
| Collector | `OTEL_METRICS_ENABLED=true`, `OTEL_METRICS_URL` set to the in-cluster OpenTelemetry collector; agent's Micrometer capture off | the OTLP registry pushes every meter to the collector, which forwards to Azure Monitor |

Exactly one route is on in an environment; the settings line reports which (`metricsExportRoute`).
Logs, requests, dependencies and exceptions go through the agent on both routes. The first export check
in each environment records the exported metric names; if the exporter changes their form, the rules'
shared name list (`doc/alerts/names.kql`) is the one place that changes.

## Operational events

One WARN line per write on logger `uk.gov.hmcts.cp.bulkresulting.operational`, message
`operational event`, with `operationalEvent`, `occurrenceId`, `recordedAt` and the fields below in
the MDC. Each
occurrence is written twice: once after commit (or by the sweep within 2 minutes when its instance
stopped) and again about 3 minutes later by any live instance, which then marks the record done; it
is kept as the occurrence's durable record (data-model.md). Delivery is two local writes, not confirmed ingestion: the service has no ingestion
acknowledgement, and data-model.md states the residual loss and why it is accepted. If the record's
insert failed, the event is written directly after commit; for `hearing_technical_failure` and
`hearing_not_shared` the store check also recovers it from the hearing row within one sweep pass
(from a stored watermark, whatever the batch's age), and a late success that replaces the status
first recovers it itself, each with the same derived `occurrenceId`, `recovered=true` and the fields
the row or the call holds (no call or rejection fields). Alert rules count distinct `occurrenceId`.

| `operationalEvent` | One per | Fields |
|---|---|---|
| `hearing_technical_failure` (A1) | change of a hearing to TECHNICAL_FAILURE | `bulkId`/`batchRef`, `hearingId`, `step`, `attempt`, `fromStatus`, `toStatus`, `failureCode`; `dependency`, `cpOperation`, `httpStatus` or `failureKind` where a call caused it; `commandRef`; `hearingErrorType`, `hearingErrorCode` where hearing rejected the step |
| `hearing_not_shared` (A2) | hearing given up as NOT_SHARED (a give-up ending SHARED_ELSEWHERE with reason UNATTRIBUTED writes none) | `bulkId`/`batchRef`, `hearingId`, last `step`, `attempt`, last `commandRef`, `fromStatus`, `toStatus`, `failureCode`, `giveUpVerified`, `draftRead`, `parkingReason` |
| `template_check_failed` (A4) | one difference (line, check, field) of one submit | `bulkId`/`batchRef` (absent on a submit refused before the bulkId decision), `requestId`, `hearingDate` when shown by hearing, `templateLineIndex`, `check`, `field` |
| `give_up_unverified_expired` (A10) | give-up whose verification period ends unverified | `bulkId`/`batchRef`, `hearingId`, last `step`, `attempt`, last `commandRef`, `failureCode`, `parkingReason` |
| `late_success` | late success, or a give-up corrected | `bulkId`/`batchRef`, `hearingId`, `step`, `attempt`, `commandRef` (of the share applied, or the last command sent), `fromStatus`, `toStatus` |

A3 is unused here; it is kept for the deferred AEC slice.

## Telemetry agent (`lib/applicationinsights.json`)

- Role name `service-cp-crime-hearing-bulk-resulting`; connection string from the environment; custom
  dimension `deployment` from `DEPLOYMENT_NAME`.
- Health sampling override matches `/bulkresulting/actuator/health` and its liveness and readiness paths.
- Exception telemetry sampled at 0 % (`telemetryType: exception`), from spans and logs alike.
- Allowlisted routes: on request telemetry, telemetry processors rewrite every URL attribute the agent
  builds a request's URL and name from (`url.path`, with `url.query` deleted, under the current HTTP
  conventions; `http.target` and `http.url` under the older ones; the processors list all four, so
  either convention is covered) to scheme, host, `/bulkresulting` and the first path segment, every further segment as `{…}`, no query
  (for example `/bulkresulting/batches/{…}`). The first segment is kept only when it is one of the
  literal segments `hearings`, `config`, `batches` or `actuator` (or absent, for the root); any other
  first segment becomes `{…}` (`/bulkresulting/{…}`), and a path outside `/bulkresulting` becomes
  `/{…}`, so an unmatched request keeps no path value; on dependency telemetry, `url.full` and
  `http.url` to scheme, host and the context API root (for example `/hearing-query-api/query`); a request or dependency name that is not one of
  the allowlisted templates becomes `<method> unmatched`. A malformed id, a path refused before MVC,
  a 404 and an unknown first segment therefore carry no value; `AgentTelemetryIT` sends a canary
  marker as the first segment, with and without further segments, in the query and outside the
  context path, and checks the exported request URL, name and every property of each envelope.
- HTTP header capture off; JDBC statement masking on; no bound value captured.
- Log capture at INFO: what reaches the agent is what the service logs, after the `TurboFilter`.
- Micrometer capture switched by the export route above.
- In-process spans exported through `RedactingSpanExporter`; the server observation convention tags
  the route template or `unmatched`, never the request path.
- `AgentTelemetryIT` runs the boot jar with the agent (test-only dependency, the version the base
  image carries) against a stub ingestion endpoint and scans every payload for canary markers; the
  same check is repeated in each environment before go-live in case the base image's agent differs.

## Support lookups (the runbook's paths)

No path needs the database, a defendant field or a personal value. Batch reads are 003's; besides the
submit's own users, its rules admit the existing usersgroups group "Second Line Support" to
`GET /batches/{bulkId}` and `GET /batches?court` (no new role).

| Starting point | Path |
|---|---|
| Operational event | It names the batch (`bulkId` or `batchRef`), hearing, step, attempt, `commandRef` and failure fields. |
| Court and hearing date | `GET /batches?court&days` lists the court's batches; `GET /batches/{bulkId}` shows each hearing's status, step, failure code and last change. |
| Hearing id | One log query on `hearingId` returns every bulk line about it, every batch and instance, in time order. |
| `batchRef` (withheld bulkId) | One log query on `batchRef` returns the batch's lines, including its `submit completed` line with `courtCentreId` and `hearingDate`; with those, the court and date lookup above lists the batch, and the hearing ids match it to its `bulkId`. The `bulkId` itself is never logged. |
| `commandRef` → hearing's records | `commandRef` is 004's correlation id `bulkId:hearingId:hearingDay:attempt:step[:defendantId]` with a withheld bulkId replaced by `batchRef` and the defendant id by its position. With the `bulkId` (above), the prefix `bulkId:hearingId:hearingDay:attempt:step` finds the command's client correlation id in hearing's records; for an attendance command, the prefix without the last segment lists the attempt's attendance commands, and the position selects one in the order 004 sends them. |
| URN or name | Neither is logged. The runbook routes support to the case's hearing id, or to the court and date, and then to the paths above. |
| A user's failed search or submit | Court and rough time find the `search completed` line (with `hearingDateRelative`, never the date) or the `submit completed` line (with `hearingDate` once hearing showed it); its `requestId` returns every line of that request. |

`SupportWalkIT` walks each path over stubs, including a withheld batch and an attendance command.
