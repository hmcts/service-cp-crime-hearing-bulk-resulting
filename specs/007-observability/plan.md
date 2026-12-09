# Implementation Plan: Observability, alerting and operability

**Branch**: `007-observability` | **Date**: 2026-12-03 | **Spec**: [spec.md](spec.md)

**API contract**: `api-cp-crime-hearing-bulk-resulting` **0.4.0**, the release 003 pins (draft, not yet released), unchanged
by this feature. The support view is its `GET /batches` and `GET /batches/{bulkId}`, built by 003.
**Depends on**: Part A needs only `main` (001) and 002, except its last task, the CP call meters, which needs 004's `CallObserver` port. Part B needs 003 to 006 and its migration
`V6__operational_telemetry.sql` (after 006's V5), so it lands after 006 (delivery order 003 → 004 → 005 → 006; this feature alongside or after).

## Summary

Make the service safe to start, supportable and alertable without changing any outcome of 001 to
006. An instance reports ready only once its authorisation rules have been read, compiled together
and run once through the library's engine, and nothing else after start-up decides readiness. Every
log line carries the service's own `requestId`, or the batch, hearing and command reference, in one
spelling everywhere; a logback filter keeps user ids and exception text out of every line, the
authorisation library's included; automatically collected telemetry records allowlisted routes,
never URL values, headers, bodies or exception messages. Measurements are Micrometer meters with
bounded tags, exported through OpenTelemetry to Application Insights and Log Analytics next to the
Application Insights Java agent's own telemetry; the export route is a deployment setting. Each
alertable occurrence is recorded with the change that caused it, under a savepoint so a recording
failure never fails the change, and written at least once as an operational event. Alert rules are
KQL rules over Log Analytics, kept in this repository as code with a routing class each: **PAGE**
(A1, A2, A5 to A8) or **DASHBOARD** (A4, A9, A10 and every other signal); recipients are deployment
configuration (the team's Teams channel before production; in production application support with
escalation to the delivery team, and the platform's on-call for infrastructure-type alerts); the
dashboard and the runbook sit beside them.

## Technical Context

**Language/Version**: Java 25
**Primary Dependencies**: Spring Boot 4.1 (actuator, JDBC, Flyway); Micrometer, with the OTLP
registry of `spring-boot-starter-opentelemetry` and the Prometheus registry the template already
has; logstash-logback-encoder 9.0; cp-auth-rules-filter 1.0.7 and its Drools; the Application
Insights Java agent supplied by the base image, configured by `lib/applicationinsights.json`
**Storage**: PostgreSQL. Reads the tables of 003 to 006 and takes no lock on any of their rows.
Part B adds, in `V6__operational_telemetry.sql` after 006's V5, two small tables of its own, the
nullable `bulk_resulting.first_started_at` and one partial index (data-model.md; Migration, below).
Its only statements inside a 003 to 006 transaction are the recorded-event insert and the set-once
first-start write, each under a savepoint. Part A needs no schema
**Testing**: JUnit 5, AssertJ, Mockito, Testcontainers PostgreSQL, WireMock; a logback list
appender for log scans; a `SimpleMeterRegistry` for meters; an in-memory span exporter; the
Application Insights agent jar as a test-only dependency for `AgentTelemetryIT` (Testing, below)
**Target Platform**: AKS via the shared `springboot-app` chart; context path `/bulkresulting`, port 4550
**Performance Goals**: no added CP call; one snapshot read per instance every 30 s; on a request,
step or run path no telemetry work beyond an in-memory meter update, an MDC put, a buffered
after-commit action and, for an operational event (or a batch's first claim), one statement under a
savepoint in a transaction that already exists
**Constraints**: no personal data, user id or correlation header in any telemetry; no behaviour or
timing change to 001 to 006; telemetry failures contained; no CP call and no identity at start-up

## Decisions

1. **Readiness.** An `ApplicationRunner`, `AuthorisationRulesWarmUp`, resolves the rule files with the
   library's own setting (`authz.http.drools-classpath-pattern`, today `classpath:/acl/**/*.drl`) and
   reads them as the engine does (byte-order mark and zero-width characters removed). It then makes
   three checks, in order: (a) each file compiled alone with Drools' `KieHelper.verify()`, which names
   a failing file; (b) every file compiled together, built and one session created and disposed,
   exactly as the engine builds its rule base, so a combined failure that per-file checks miss is
   caught; (c) one call of the library's `DroolsAuthzEngine.evaluate` with a probe provider that holds
   no user and no group and the action `bulkresulting.root` (`method=GET`, `path=/`), which makes the
   engine read its rule files and run Drools' one-time initialisation before any user request.
   `evaluate` swallows failures and returns `false`, so its result is not the check; instead the
   privacy filter (Decision 5), which already intercepts the engine's logger, reports to the warm-up
   any `Drools verification errors` or `Drools evaluation failed` line written on the warm-up's
   thread during (c). A health indicator `authorisationRules` joins the readiness group and is DOWN
   until all three pass. Any failure leaves it DOWN for the life of the instance with one ERROR line
   (`ruleFile` or `combined`, `reason`); the runner does not throw, so the failure is logged once
   rather than on every restart. When authorisation is switched off (`authz.http.enabled=false`) the
   engine bean is absent (it is injected through an `ObjectProvider`), no check runs, the indicator is
   UP once started and the settings line shows `authzEnabled=false`. No HTTP call is made.
   Readiness is `readinessState` plus `authorisationRules` and nothing else: no database, broker or
   CP check, and the JMS health contributor stays off (005). Liveness is `livenessState` only.
   `ServiceReadiness.isReady()` (started, rules loaded, context not closing) backs the `PollGate` bean
   this feature supplies for 004's port, which 004's poller and 006's reconcile use, and gates the
   operational-event sweep. The library still builds a rule base and a session on every request and
   calls usersgroups per request; the warm-up removes the first file read and Drools' first-use
   initialisation from the first request, not the per-request build (open point on compiling authorisation rules once).
2. **Shutdown and health.** Graceful shutdown stays. On context close the web server context
   publishes `REFUSING_TRAFFIC` before the server stops, and `ServiceReadiness` closes on
   `ContextClosedEvent`; `spring.lifecycle.timeout-per-shutdown-phase` is 25 s, inside the chart's
   grace period. Health answers status only (`show-details: never`, `show-components: never`).
   **Only `health` is exposed over HTTP by default** (`management.endpoints.web.exposure.include`
   from `MANAGEMENT_ENDPOINTS_EXPOSURE`, default `health`, where the template exposed `health, info,
   prometheus`): the service's route also forwards `/bulkresulting/actuator/**`, and measurements are
   pushed, not scraped, so `info` and `prometheus` are switched on only where a deployment asks for
   them (local runs; an in-cluster scrape on a separate management port). **Exposure rule for every
   deployment**: its values MUST NOT add `info` or `prometheus` to `MANAGEMENT_ENDPOINTS_EXPOSURE` on
   the port the users' route reaches; a deployment that needs them serves them on a separate
   management port (`MANAGEMENT_SERVER_PORT`) that the route does not forward. Checked in each
   environment before go-live (quickstart): both answer 404 through the users' route.
3. **Request boundary.** `RequestLogContextFilter` (order `HIGHEST_PRECEDENCE`; `ActionHeaderFilter`
   moves from `HIGHEST_PRECEDENCE` to `HIGHEST_PRECEDENCE + 5`; the authorisation filter stays at
   `HIGHEST_PRECEDENCE + 30`) encloses the authorisation filter and Spring MVC. It sets MDC
   `requestId` (random UUID) and `operation` (from the shared action map `Actions`, which
   `ActionHeaderFilter` also uses; `unmapped` otherwise), opens a request-scoped `RequestSummary`,
   and clears all three in `finally`. The name avoids Spring's own `RequestContextFilter` bean. The
   correlation header is never read for logging. `MdcPropagation` copies the MDC into
   `BoundedParallel` tasks, since virtual threads inherit none.
4. **Batch and work log context.** 003 to 006 write their lines with MDC keys spelt exactly as
   contracts/telemetry.md names them and import no 007 type. This feature's own code opens
   try-with-resources scopes through `LogContext` (batch: `bulkId` or `batchRef`; hearing; step:
   `origin`, `step`, `attempt`, `commandRef`; job run: `job`, `runId`). `LogFieldCaptureIT` runs over
   every slice's integration tests and asserts that each MDC key written is a `LogField`. Every field
   an alert or a support query reads is written through the MDC, not as a structured argument,
   because the agent records MDC entries as properties and does not see structured arguments.
   `commandRef` is 004's command reference (004 FR-043), never rebuilt here.
5. **Privacy filter.** A logback `TurboFilter`, `PrivacyTurboFilter`, runs before a line is created:
   (a) it drops the authorisation library's lines that carry the user id, the identity URL or
   exception text (`IdentityClient` at every level, the `DroolsAuthzEngine` evaluation failure, the
   `AuthzAutoConfiguration` start-up line) and writes the service's replacement; (b) a line passed a
   throwable that is not one of the service's own exception types is re-logged with no throwable and
   with `exceptionClass` (the class of the exception and of each cause) and `stackFrames` (class and
   method names and line numbers, at most 30) as fields, never a message, and the original is
   dropped. A thread-local re-entry guard lets the replacement lines pass the filter unexamined. The
   agent captures log events from the same pipeline, so it never sees the original. Service code
   logs a data-echoing failure by class and its own message.
6. **Agent and traces.** `lib/applicationinsights.json`: the health sampling override matches
   `/bulkresulting/actuator/health` (today's pattern misses the context path). **Allowlisted routes**:
   telemetry processors rewrite each request URL (every URL attribute the agent reads for a request:
   `url.path` and `url.query` under the current HTTP conventions, `http.target` and `http.url` under
   the older ones; `url.query` is removed) to the scheme, host, context path and first path
   segment only, with every further segment as `{…}` and the query removed; the first segment is
   kept only when it is one of the contract's literal segments (`hearings`, `config`, `batches`,
   `actuator`, or none for the root) and is otherwise replaced by `{…}` too, as is the whole path of a request
   outside the context path, and each dependency URL (`url.full`, `http.url`)
   to the scheme, host and the context API root (its first two segments), so a malformed id, a path
   rejected before MVC or a 404 carries no value; a span name that is not one of the allowlisted
   route templates is replaced by `<method> unmatched`. **Exceptions**: a sampling override at 0 %
   for telemetry type `exception` drops every exception the agent would record from a request,
   dependency or log, so no exception message reaches Application Insights; the service's own
   failure lines (Decision 5) carry the class and frames in `AppTraces` instead. Header capture stays
   off; JDBC masking stays on. Each line and meter carries a `deployment` dimension (agent custom
   dimension and Micrometer common tag, both from `DEPLOYMENT_NAME`), which every alert query filters
   on. In process, `RouteOnlyServerRequestObservationConvention` tags `uri` with the `Actions` route
   template, or `unmatched`, never the request path, also for requests refused before MVC, and a
   `RedactingSpanExporter` wraps the OTLP span exporter, removing exception messages and any URL
   attribute from exported spans. The CP `RestClient` is built without an observation registry (its
   URIs are already expanded); the service times its own calls. `AgentTelemetryIT` proves the agent
   settings (Testing).
7. **Measurements and export.** Meters are Micrometer, named in contracts/telemetry.md, registered by
   `BulkMetrics` behind the core port `OperationalTelemetry`; 003 to 006 reach them only through their
   own hook ports (Seam model). Tags come from bounded enums; distributions use fixed buckets and a
   one-minute maximum. **Export route is a deployment setting** (contracts/telemetry.md, "Export"):
   *direct*, the agent's Micrometer capture sends every meter to Application Insights; *collector*,
   the OTLP registry (`OTEL_METRICS_ENABLED`, `OTEL_METRICS_URL`) pushes to an in-cluster
   OpenTelemetry collector that forwards to Azure Monitor, and the agent's Micrometer capture is
   switched off so nothing is counted twice. Both land in the same Log Analytics tables with the same
   names, so the alert rules do not change with the route.
8. **CP call measurements.** `CpHttpClient.getJson` and `getJsonOrAbsent` (003's read where a 404
   is absent, used by the organisation unit and `get.hearing` reads) take a `CpOperation` (dependency
   and action name, contracts/consumed-apis.md) in place of the dependency string, and a
   `CallObserver` that records `bulk.cp.call.duration` and `bulk.cp.call.retries` per attempt, with
   `origin` and `step` from the MDC, and logs retries and the final failure with the call fields.
   The `CallObserver` port and its no-op default are 004's; `CpHttpClient` and 004's command and
   query clients all take it. So the CP call meters are staged: the `CpOperation` change lands with
   Part A, and the observer wiring and its meters land once 004's port is on `main` (Delivery).
9. **Deployment-wide values.** `DeploymentSnapshot` is read every 30 s on every instance in one
   `REPEATABLE READ, READ ONLY` transaction on the database clock, so every value of one snapshot
   describes one moment (data-model.md gives the statements and their bounds). A failed read, or a
   snapshot older than three intervals, makes every deployment gauge report no value (NaN, which the
   exporters drop), never zero or the last value. Each instance also reports
   `bulk.snapshot.taken.at`; dashboards and alert rules take a deployment value from the instance
   with the newest snapshot in each minute, never a sum or a maximum over instances. Free slots are
   counted against the instance's own cap; instances agree whenever they run with one cap, and during
   a rollout that changes the cap the freshest snapshot's value is the one shown.
10. **Operational events: recorded under a savepoint, written twice, recovered from the store.**
    The core port `OperationalEvents.record(event)` is called by this feature's hook beans inside the
    transaction of the change, where each slice calls its hook. It inserts a `bulk_operational_event`
    row inside a savepoint (`PROPAGATION_NESTED`); this insert is the only statement this feature runs
    in a neighbour's transaction, and it touches only its own table (no foreign key), so it takes no
    lock on any 003 to 006 row. After commit the committing instance writes the WARN line at once and
    marks the row written (its own short transaction, contained). `OperationalEventSweep`, on every
    ready instance every 30 s, takes due rows in pages of 100 (`FOR UPDATE SKIP LOCKED`) until fewer
    than 100 remain or 20 s have passed, each page its own transaction bounded by a 5 s transaction
    timeout and local statement and lock timeouts (data-model.md), so no page holds locks for long: an
    unwritten row older than 1 minute (its instance stopped, or the mark failed) is written and
    becomes due again 3 minutes later; a row written once and due again is written a second time and
    marked done (kept as the occurrence's durable record until the purge increment). So every recorded event is written within 2 minutes of its commit (or of the first
    instance becoming ready) and once more about 3 minutes later by whichever instance is alive,
    which covers a line lost in an instance's export buffer; rules count each `occurrenceId` once.
    Delivery is at least two local writes, not confirmed ingestion: the service has no
    acknowledgement from Log Analytics, so nothing is written after the second write (data-model.md
    states the residual loss and why it is accepted). The 15-minute notification is proved end to end
    instead: in each environment before go-live each PAGE condition is injected and its notification
    timed through the deployed export and alert route (quickstart).
    **Insert failure.** If the savepoint insert fails, the savepoint is rolled back (in PostgreSQL a
    failed statement would otherwise abort the whole transaction), the change goes on unaffected,
    `bulk.telemetry.failures{source=record_write}` is counted and an after-commit action writes the
    event directly. That direct write is not durable, so the two PAGE events have a durable recovery
    that needs no row of this feature: their `occurrenceId` is derived, not random (a name-based UUID
    of the event name, the telemetry reference and the hearing id; a hearing reaches TECHNICAL_FAILURE, or is
    given up, at most once per batch). Recorded rows of the five events are kept after their second
    write, marked done, so `INSERT … ON CONFLICT (occurrence_id) DO NOTHING` never duplicates one.
    Two paths insert a missing row, marked `recovered` (data-model.md): the **store check**, run by
    each sweep pass from a stored watermark (`bulk_job_status`, job `event_store_check`) less 110 s,
    over every hearing row now TECHNICAL_FAILURE or NOT_SHARED changed since then, whatever its batch's age,
    so an outage of every instance is covered by the first ready instance; and the **late-success
    call** (005's `lateSuccess`, 006's `giveUpCorrected`), which carries the previous status and
    inserts the earlier failure's derived row with its own `late_success` row, so a late success that
    replaces the status before any check cannot hide the failure. `template_check_failed`, `late_success`
    and `give_up_unverified_expired` (none of them PAGE) have no row in 003 to 006 that shows them, so
    for them the direct write is the fallback and the double fault (insert failure, then the instance
    stopping before that write) is a counted loss (Open points). For the PAGE events the only loss
    left is a third fault: the insert failing for the failure and again for its late success, with
    the instance stopping before both direct writes.
    Log-only template differences reach it through 003's `TemplateCheckRecorder.difference`, each
    inserted in a short transaction of its own before the submit is answered, refused or not; if that
    insert fails the difference is written straight away and the failure is counted.
11. **Job status.** This feature's bean behind 006's `ReconcileObserver.runFinished` sets
    `bulk_job_status.last_success_at` to the run's end when it ended `completed` or `cut_off`; a
    `failed` run leaves it. The write is a monotonic upsert (`GREATEST` of stored and new), its own
    short transaction on the telemetry executor (Decision 13), after the run, so an older run's end
    arriving late never replaces a newer one. The bean keeps the latest end not yet stored as a
    pending value; each 30 s snapshot tick retries the upsert, and a committed upsert clears the
    pending value only if it still equals the end that upsert wrote, so a newer end that arrived
    during the write stays pending. If the instance stops before the write commits, the end is lost
    and the next successful run on any instance stores a newer one; A7 fires only when no success is
    stored for 15 minutes, three runs at 006's default interval (data-model.md). The row is inserted
    at start-up if missing. 006's own tables keep no run times (its `bulk_job_lock.locked_at` is the
    start of any run, not the last success).
12. **First-start wait and batch summary.** 004 calls `PipelineObserver.claimed` inside every claim
    transaction (Seam model). For kind `first` (and `expired_retaken`), when the batch's
    `first_started_at` is still null, this feature's bean sets it once to the claim's database time,
    in that transaction, under a savepoint (data-model.md): it commits with the claim, so neither a
    claiming instance that stops nor a late outcome can lose or change it. Lock order: 004's claim
    already holds the batch row `FOR SHARE` (after the rows, before the slots); the bean upgrades that
    lock with `FOR NO KEY UPDATE NOWAIT`, last, so it never waits and closes no cycle; once the
    column is set, a plain read finds it and no later claim touches the batch row. If the lock is not
    free at once (two instances' first claims of one batch in the same instant), the savepoint is
    rolled back, the claim goes on unchanged, the busy case is counted and the batch's next first
    claim sets the value, which can then be late by about one poll interval; the meter's description,
    the summary line's field and the dashboard tile call it the first recorded start.
    `PipelineObserver.batchRolledUp`, called by 004's `BatchRollup` inside the transaction of a
    recompute that changes the roll-up (004, 005 and 006 all roll up through it), leads after commit
    to `bulk.batches.finished` (first final roll-up only) and `bulk.batch.duration`, and inserts under
    the same savepoint rule a `batch_rolled_up` row, due at once. The sweep writes that row's `batch
    rolled up` line once at its next pass, reading `first_started_at` then and recording
    `bulk.batch.first.start.wait`, and deletes it; the summary line is durable with the roll-up. If the row's insert failed, the line is written directly after commit
    with what is stored then. A late success that changes the roll-up writes a new summary line, not
    another `bulk.batches.finished`.
13. **Containment and commit.** Every meter call, line write, snapshot read and own-table write goes
    through `ContainedTelemetry`, which catches `RuntimeException`, counts
    `bulk.telemetry.failures{source}` and logs at most once a minute per source (`RateLimitedLog`).
    Hook calls made inside a change's transaction are buffered and acted on only in `afterCommit`; a
    rolled-back attempt (lost compare-and-set, deadlock retry, a statement failing after the CAS)
    discards its buffer, so nothing is counted, logged or marked for a change that did not commit, and
    a retried transaction counts once. Writes to this feature's own tables after commit run on a
    small `TelemetryExecutor` (one thread, a bounded queue; a full queue drops and counts), never on a
    request, worker or reconcile thread, so they add no time to 001 to 006.
14. **Summary lines.** `RequestLogContextFilter` writes exactly one `search completed` or
    `submit completed` line per search or submit request in its `finally`, so a request refused by
    the authorisation filter (401, 403) or by MVC binding (a malformed date) has its line too, with
    the same timing fields as a success. Inner stages enrich the request's `RequestSummary` with
    checked values only: the search through `SearchCounts` (replacing 001's three count lines, 002's
    hidden-count lines and the no-courtroom warning), the submit through 003's `SubmitObserver`. The
    court is written once reference data has resolved the OU code. **The search never logs the date
    searched**, whatever listing answers: a user may type a date of birth, and an age in days would
    give it back from the line's timestamp. It writes `hearingDateRelative` instead, `today`, `past`
    or `future` against the Europe/London date (the service's Europe/London `Clock`, which classifies search dates), and nothing when
    the date is missing or malformed. The summary's `listed` count is the number of hearing records
    `ListingClient` parsed, not the upstream `results` value. The submit writes `hearingDate` only
    once hearing has shown the batch's hearings on it, so it is a hearing's date, not a typed value;
    `page` only on a successful search within its pages.
15. **Start-up settings line.** One INFO `settings in force` line per instance with the settings map,
    read from the typed properties of 001 to 006; never a URL, hostname, secret or connection string.
16. **Alerts, dashboard and runbook as code.** `doc/alerts/` holds `names.kql` (shared functions:
    deployment scoping, the freshest-snapshot selector, ingestion time), one `.kql` file per rule and
    `alert-rules.yaml` (signal, query file, frequency, window, threshold, missing-data rule, split
    dimension, routing class, infrastructure flag, runbook anchor); a Gradle task `composeAlertQueries`
    prepends `names.kql` to each rule and tile into `build/alerts/`, the text the platform applies.
    `doc/dashboard/` holds the tile queries and a workbook template; `doc/runbooks/alerts.md` has one
    entry per alert and the support lookups (contracts/telemetry.md, "Support lookups"). Recipients
    are not in the repository: the infrastructure code binds each routing class to action groups per
    environment (contracts/alerts.md).

### Seam model with 003 to 006

Each slice owns hook ports with defaults (`@ConditionalOnMissingBean`) and calls only them; no slice
imports a 007 type, so 003 to 006 build and test without this feature. This feature supplies the
beans, in `observability/hooks`. [contracts/hook-calls.md](contracts/hook-calls.md) lists, per port,
the calls this feature's beans consume. Every one is named by the slice's own plan, with its method
and call site and a no-op default (004's `PipelineObserver` and 005's `OutcomeEventObserver` carry
all of theirs), so this feature adds no method, call site or class to a slice and changes no 006
class; reconcile settlements and resumes are counted from `runFinished`'s counts, and a reconcile
compare-and-set that loses is not measured (006 drops it and judges the row again next run).

| Slice | Hook port (its default) | This feature's bean records |
|---|---|---|
| 001/002 | none: `HearingSearchService` and `CpHttpClient` are edited (counts into `RequestSummary`; 004's `CallObserver` once it exists) | search summary line; CP call meters after 004 |
| 003 | `TemplateCheckRecorder` (`TemplateCheckMetrics`: `modeInForce`, `difference`); `SubmitObserver` (`LoggingSubmitObserver`), both named by 003's plan | mode gauge, `bulk.template.check.failures`, `template_check_failed`; submit summary fields, `bulk.batches.submitted`, `bulk.batch.hearings` |
| 004 | `PollGate` (`ReadinessPollGate`), `PipelineObserver` (no-op), `CallObserver` (no-op) | readiness gate; claims, step runs, event waits, status changes, stale writes, `hearing_technical_failure`, first start, roll-ups; CP call meters |
| 005 | `OutcomeEventObserver` (no-op), called by the subscriber behind 005's outcome source port | events received, lag, stale writes, status changes, `late_success`; consumer count read from the listener container |
| 006 | 004's `PollGate`, `ReconcileObserver` (no-op), its four named calls only | give-ups (UNATTRIBUTED ones on the dashboard only), corrections, `hearing_not_shared`, `late_success`, `give_up_unverified_expired`, settlements from the run's counts, job status, `bulk.job.runs`, `bulk.reconcile.actions` |

Run results use one vocabulary: `completed`, `cut_off`, `failed`.

### Open points

Each is built on its default. "Buildable now" means the default can be built and tested in this
repository; "environment" means it is a deployment or platform task outside it and blocks no task here.

- Migration: granted as `V6__operational_telemetry.sql` after 006's V5, owned by Part B (Migration,
  below). Part A buildable now.
- Routing (decided): an alert pages only when an engineer must act at once (A1, A2, A5 to A8);
  everything else is on the dashboard and notifies nobody. Before production every PAGE alert
  notifies the team's Teams channel and nobody is paged. In production, PAGE alerts go to the application support incident
  process (Second Line Support) with escalation to the delivery team, and the rules flagged
  `infrastructure` (A5, A6, A7) also reach the platform's on-call. Notification within 15 minutes.
  Recipients are action groups in the deployment's infrastructure code, never in this repository.
  Environment; the production route is confirmed with application support and the platform team
  before production go-live (a go-live gate), and the runbook is handed over then.
- [NEEDS CLARIFICATION: where do the alert and dashboard code live? Default: in this repository,
  composed by `composeAlertQueries` and applied by the platform's infrastructure code.] Buildable now;
  moved if the platform names another home.
- [NEEDS CLARIFICATION: which export route does each environment use? Default: both wired, exactly
  one switched on per environment by its deployment settings.] Buildable now; the choice is
  environment.
- A6 and A5's oldest-message part read the subscription's dead-letter depth and oldest waiting
  message, which only the messaging platform can supply: owner, the messaging platform's owner (the
  platform team). Consumer count and the lag of received events cannot see a subscription that keeps
  a consumer connected and delivers nothing, so both signals are a production go-live gate: each
  rule is in force before production, proved by two drills in the environment, an event
  dead-lettered (A6) and delivery stalled while a consumer stays connected, with a test event
  published (A5's oldest-message part), each notifying through the deployed route within 15
  minutes. Before production they may be `inForce: false` in `alert-rules.yaml` until the signal
  arrives, and the runbook states the gap meanwhile. Rules buildable now; signals and drills
  environment.
- [NEEDS CLARIFICATION: how are scale-down windows declared? Default: an alert processing rule on
  the platform suppresses A5, A7 and A8 inside them.] Environment.
- [NEEDS CLARIFICATION: may CI run KQL in the Kusto emulator container? Default: yes, as
  `AlertQueriesIT` in a separate Gradle task; if not, the same fixtures are run once in the first
  environment's workspace before go-live.] Buildable now.
- [NEEDS CLARIFICATION: should the authorisation library compile its rules once and keep the
  rule base? Default: not a go-live prerequisite; if SC-001's first-search time fails, a library
  change is raised.] Environment (SC-001).
- FR-025's accepted double fault, as the spec states it: for `template_check_failed`, `late_success`
  and `give_up_unverified_expired`, an insert failure followed by the instance stopping before the
  direct write loses that occurrence, and the failure is counted; none of the three pages anyone.
  `hearing_technical_failure` and `hearing_not_shared` are recovered by the store check and the late-success
  call (Decision 10).
- Waits the thresholds measure: event wait 60 s, reconcile every 5 minutes, give-up after 30 minutes,
  as 004 to 006 configure them; thresholds are tuned in performance testing. Template check mode:
  `enforce` by default (003). Support access to batch reads: 003's rules admit the existing
  usersgroups group "Second Line Support" to `GET /batches/{bulkId}` and `GET /batches?court`; no new
  role, and this feature adds no rule.
- Outcome source: 005 receives outcomes from the shared durable event subscription for now, and the
  pipeline learns them through one port, so a subscription model offered by hearing can replace the
  subscriber later without touching the steps. The event meters (received, lag, consumers) and A5
  belong to the subscriber behind that port and are revisited if it is replaced. The subscription's
  event-volume load (consumer CPU, subscription depth, discard time at a production-like rate of the
  six events) is checked in performance testing.
- UNATTRIBUTED give-ups: a give-up that finds every target shared but cannot attribute the lines
  ends SHARED_ELSEWHERE with reason UNATTRIBUTED (006). It writes no `hearing_not_shared` event and
  pages nobody; it is counted as `bulk.give.ups{kind=unattributed}` and
  `bulk.hearings.finished{status=SHARED_ELSEWHERE, failure_code=UNATTRIBUTED}` and shown on the
  dashboard. It reaches this feature through 006's `hearingGivenUp` call carrying the resulting
  status and reason (contracts/hook-calls.md). Retention: the platform's for logs and measurements; batch data until the purge
  increment.

### Migration

**`V6__operational_telemetry.sql`, granted, after 006's V5.** This feature was to need no
migration. It cannot meet four requirements on the existing schema, so Part B adds one migration
after the versions of 003 to 006, with the DDL in data-model.md:

| Requirement | State needed | Why the existing schema cannot hold it |
|---|---|---|
| FR-025 (an event survives an instance stopping between commit and write) | `bulk_operational_event`, kept after its writes | `late_success` and a refused submit's template differences leave no row in 003 to 006 to derive the event from; a late success replaces the status the PAGE events are derived from |
| FR-025 (the store check from a watermark, over batches of any age) | `bulk_job_status` row `event_store_check`; partial index `bulk_resulting_hearing_failed_idx` | a look-back from the current time misses changes made while every instance was stopped; without the index the check would scan every retained row |
| FR-023 (the job's last success the same from every instance) | `bulk_job_status` | 006 keeps no run end; `bulk_job_lock.locked_at` is the start of any run; a value in memory differs per instance |
| FR-013 (the batch's first-start wait) | `bulk_resulting.first_started_at`, nullable | a slot's `taken_at` is cleared on release and a claim's times are overwritten by the next claim; a write after commit is lost if the claiming instance stops first |

The tables are new and owned by this feature, with no foreign key. The column and the index are
additive changes to 003's tables: the column is null for every existing row and written only by this
feature's bean, once per batch, inside 004's claim transaction (Decision 12). Folding any of it into
003's V2, 004's V3 or 006's V5 would make those slices own state they never write.

There is no degraded Part B: every Part B bean needs V6, and Part B ships with its
migration or not at all. Rolling deploy: Flyway runs before the application context starts, so every
instance of the release that carries the migration has the tables before any hook bean, the sweep or
the snapshot runs; instances of the previous release ignore them (additive), and their hook ports keep
their no-op defaults (a batch whose first claim such an instance makes has no first start). Part A ships without any schema.

### Delivery

- **Part A** (User Stories 1 and 2, no schema): readiness, shutdown and health; the request boundary,
  MDC propagation and the search summary line; the privacy filter, agent settings and span exporter;
  `CpOperation` on every CP read. It can land at any point after 002; no slice waits for it.
- **CP call meters** (the last Part A task, no schema): `CpHttpClient` takes 004's `CallObserver`
  and this feature's bean records the call meters. It needs 004's port on `main`; if the rest of
  Part A is done first, this task waits for 004 and nothing else does.
- **Part B** (User Stories 3 to 5, after 006, with `V6__operational_telemetry.sql`): hook
  beans for the calls 003 to 006 name, operational events, job status, first start, the snapshot,
  alert rules, dashboard and runbook.

## Testing

Each first test task lands a compile-safe seam (the port interfaces, `LogField`, `MeterNames`,
`OperationalEventName`, empty beans returning nothing, and for Part B the granted migration), so the
recorded red run fails on an assertion, not on compilation. `AlertRulesContractTest` is the
failing-first test for every rule, tile and runbook file: each file is added after a case that
names it fails.

Unit (plain mocks, a test clock, a `SimpleMeterRegistry`): `PrivacyTurboFilterTest` (each library
line dropped and replaced; a foreign throwable re-logged with class and frames only; the re-entry
guard), `AuthorisationRulesWarmUpTest` (per-file, combined and engine-line failures; authorisation
off), `RouteOnlyServerRequestObservationConventionTest`, `RedactingSpanExporterTest`,
`ContainedTelemetryTest`, `RateLimitedLogTest`, `DeploymentGaugesTest` (NaN on failure and on a stale
snapshot), `OperationalEventSweepTest` (paging, the two writes, the single write of a
`batch_rolled_up` row), `OccurrenceIdTest` (derived ids stable across writes and recovery),
`PendingWriteTest` (a committed upsert clears only the value it wrote), `HookBeansTest` (buffered calls
acted on after commit only; discarded on rollback), `StartupSettingsLogTest`, `ActionsTest`.

`AlertRulesContractTest` (plain JUnit over `doc/` and `build/alerts/`): every rule in
`alert-rules.yaml` has a query file, a runbook anchor and a composed query; PAGE is exactly A1, A2,
A5 to A8; every event rule's query time range is 2 days and no composed event query filters on
`TimeGenerated`; every meter, event and field name a composed query uses is one `MeterNames`,
`OperationalEventName` or `LogField` defines; every query starts from the deployment-scoped functions
of `names.kql`; no file holds a host, environment name, person or link.

WireMock and Testcontainers PostgreSQL suites:

| Suite | Covers | Needs |
|---|---|---|
| `ReadinessIT` | US1 1-3; FR-001 to FR-003: WireMock journal reset before start and empty when readiness first reads UP; a broken rule file, and a pair of files that compile alone but not together, each leave readiness DOWN with one line; usersgroups and CP stubs down at start; database stopped after start leaves readiness UP | Part A |
| `ShutdownIT` | US1 4-5; FR-004, FR-005: readiness DOWN before the server stops while a slow request completes; health answers status only; `info` and `prometheus` 404 with the default exposure | Part A |
| `TelemetryCanaryIT` | US2 1-4; SC-004 (in-process half); FR-014 to FR-017: marker values in every personal field, header, query parameter, a malformed bulkId, an unmatched path and a value that makes the database and the JSON parser throw; scans log lines, meters (names and tags) and exported spans from the in-memory exporter; no searched date is logged; withheld bulkId found by `batchRef`; attendance lines carry the position; a date-of-birth marker sent as the search date, on a day the listing stub has hearings for, appears in no line | Part A; Part B paths when present |
| `AgentTelemetryIT` (Gradle task `agentTest`) | FR-017; SC-004 (agent half): the boot jar started with the agent and a connection string pointing at a WireMock ingestion endpoint; the same markers, including non-UUID ids, malformed ids, 401, 403 and 404 paths, a marker as the first path segment under the context path (`/bulkresulting/<marker>`, and with further segments), a marker in the query and a path outside the context path, each recorded with no marker in its exported URL, name or any property; every request and dependency envelope scanned whole (URL, name, target and every property, so each URL attribute the agent version emits, `url.path` included, is covered); no exception telemetry; health sampled | Part A |
| `RequestSummaryIT` | US3 5; FR-011: one summary line per search and submit for a success, an authorisation refusal, a binding error and a refusal by the service, each with the same timing fields and `requestId`; no search line carries `hearingDate` or any date value, with or without hearings listed; `hearingDateRelative` is `today`, `past` or `future` on fixed clocks either side of local midnight, and absent for a missing or malformed date; `http.server.requests` carries the route or `unmatched` | Part A (submit with 003) |
| `LogFieldCaptureIT` | FR-008; SC-005; SC-009: runs with every slice's integration tests; every MDC key is a `LogField`; every hearing line carries batch and hearing ids; every command or event line carries step, attempt and `commandRef`. The existing assertions of 001 to 006 that change are only log-line assertions (001's and 002's count lines, 003's summary line), listed in the task | Part B |
| `OperationalEventDeliveryIT` (two contexts, one database) | US4 1, 2, 5, 6; FR-024, FR-025; FR-023: 100 give-ups give 100 events; three template differences on a refused submit give three events and the refusal unchanged; one context stopped after commit and before the write, the other writes within 2 minutes with the same `occurrenceId`; burst of 300 events with one context alive drained within 2 minutes; the insert made to fail (savepoint): change committed, failure counted, event written directly; the insert made to fail for a TECHNICAL_FAILURE move and for a give-up, and the context stopped before its direct write: the other context's store check writes each event within 2 minutes with the derived `occurrenceId`, marked `recovered`; the same with a late success committed before any check (the late-success call recovers it), with both contexts stopped for 10 minutes before one restarts (the watermark covers the gap), and for a batch older than the status window; a store check over rows already recorded and written twice inserts nothing; the same fault for a `late_success`: lost and counted (the accepted double fault); a failure after the CAS and a retried transaction: nothing counted for the rolled-back attempt; a sweep page held past its timeout rolls back and its rows are written by the next pass; two reconcile ends stored out of order keep the later one, a dropped or failed job-status write is stored on the next snapshot tick, a newer end arriving during a write stays pending, and a context stopped with an end pending is followed by the next run's end | Part B |
| `SupportWalkIT` | US3 1-4; SC-003 (stub half); FR-029, FR-030: a batch with injected TECHNICAL_FAILURE, NOT_SHARED and DRAFT_IN_PROGRESS; from the operational event, from court and date through 003's batch reads, from a hearing id in the captured log lines, and from a `batchRef` of a withheld batch including an attendance command reference, each reaches status, step and failure code; a call failure and a hearing rejection are told apart | Part B |
| `PipelineTelemetryIT` (two contexts) | US5 1-4; SC-006 (stub half), SC-007: two batches of 20 with every slot in use and an instance stopped mid-batch; claims by kind including an expired claim retaken by a slot holder; first-start waits, including the first claim's transaction rolled back (no value; the next first claim sets it), the claiming context stopped after its claim commits (the value is kept and a retake does not change it), two contexts claiming the batch's first rows in the same instant (one sets it, or the next first claim does; neither claim waits or fails), an outcome recorded before any retake (the value is kept) and the rolling-up context stopped before the summary (the other context writes it); stall measurements with no batch running (US4 3); `late_success` after NOT_SHARED (US4 4); final-status counts over the run equal the batch store; deployment gauges agree between contexts at each snapshot | Part B |
| `DeploymentGaugesIT` | FR-020; SC-007: three contexts agree on every deployment value at one snapshot; the database stopped gives NaN within 90 s; snapshot cost measured with 100 000 retained final rows | Part B |
| `AlertQueriesIT` (Kusto emulator, Gradle task `alertQueryTest`) | FR-026, FR-027 (logic half): each composed rule over fixture tables; occurrences either side of an evaluation boundary and a delayed rewrite notify once per batch; at the 24-hour edge, a prior occurrence ingested just inside the window suppresses and one ingested just outside does not; a prior write generated 26 hours before it was ingested, inside the window, still suppresses the rewrite; an occurrence recorded more than 23 hours before its first ingestion neither notifies nor suppresses; A5 lag with fewer than 20 events (one event over the threshold fires) and at 20 and 100 events; A5 consumers with one or more minute buckets missing, all missing, and zero in every bucket; two deployments in one workspace neither mask nor fire each other; missing data fires A5, A7 and A8 | Part B |

Operational scenarios covered here: a hung hearing given up and alerted, and TECHNICAL_FAILURE after
the outage budget alerted (`OperationalEventDeliveryIT`, `PipelineTelemetryIT`); the log-only template
counter rising (`OperationalEventDeliveryIT`); late success after NOT_SHARED (`PipelineTelemetryIT`);
slots-in-use measurement (`PipelineTelemetryIT`); first request after start (`ReadinessIT`; SC-001 in
an environment).

Left elsewhere (environment checks before go-live, in the quickstart): SC-001 (20 starts, first
search within 15 s); SC-002's notification half (each PAGE rule notifies through the deployed route
within 15 minutes of the condition's commit, measured from the commit; the dead-letter and
stalled-delivery drills for A6 and A5 before production; each DASHBOARD condition shows without
notifying); the
agent version the base image carries matching `AgentTelemetryIT`'s; SC-006 and SC-008 (performance
runs); SC-010 and SC-011 (downstream).

## Constitution Check (constitution 1.1.6)

- **I Contract First**: no endpoint, model or contract change; CP interfaces consumed as they are
  (contracts/consumed-apis.md). PASS
- **II TDD**: Testing, above: every scenario and success criterion has a named suite or an
  environment check; non-Java artefacts fail first through `AlertRulesContractTest` and
  `AlertQueriesIT`. PASS
- **III Ports and adapters**: the core sees `OperationalTelemetry`, `OperationalEvents`, `JobStatus` and
  `ServiceReadiness`; slices see only their own hook ports; Micrometer, JDBC and logback stay in
  adapters. PASS
- **IV Explicit failure**: CP failures still map to 403/502/503. Telemetry failures are contained, not
  rethrown, and the recorded-event insert runs under a savepoint: a justified departure (Complexity
  Tracking). PASS with exception
- **V Acting as the user**: no CP call at start-up or for telemetry; the probe provider is not an
  identity and nothing is sent. PASS
- **VI Court consistency**: no submit rule touched; the submit gains only its `SubmitObserver` call,
  which 003's plan names. PASS
- **VII Privacy in telemetry**: `requestId` replaces the correlation header; user ids, defendant ids
  and exception messages are filtered, the library's, the framework's and the agent's included; URLs
  carry allowlisted routes only; only record identifiers and values checked against a record are
  written; the search's date is never logged, only whether it was today, past or future. PASS
- **VIII Estate conventions**: template layout kept (`logback.xml` gains a filter, not a new shape).
  Two departures from the template's shape, both deliberate: actuator exposure reduced from
  `health, info, prometheus` to an environment-driven default of `health` (the route forwards the
  actuator path and measurements are pushed); `ActionHeaderFilter` moved to `HIGHEST_PRECEDENCE + 5`
  so the request boundary encloses it. V6 is additive: two new tables, one nullable column and two
  indexes, no drop or rename (Principle VIII). PASS
- **IX Public repository**: rules, dashboard and runbook name no host, environment, person or link;
  recipients live in deployment configuration. PASS
- **X Scope**: names and measures only what 001 to 006 specify; A3 and every AEC measurement stay with
  the deferred AEC slice. Its schema comes in V6, granted after 003 to 006's versions and named in
  the constitution's Technology Stack. PASS

## Project Structure

### Documentation (this feature)

```text
specs/007-observability/
├── spec.md
├── plan.md               # this file
├── data-model.md         # V6, snapshot statements, transition and claim matrix
├── quickstart.md
└── contracts/
    ├── consumed-apis.md  # authorisation library, CP operations timed, event fields read
    ├── telemetry.md      # log fields, lines, meters, operational events, export, agent, support lookups
    ├── alerts.md         # A1, A2, A4 to A10 as KQL rules, scoping, routing, dashboard
    └── hook-calls.md     # the calls each slice's plan names that this feature's beans consume
```

### Source code

```text
src/main/java/uk/gov/hmcts/cp/bulkresulting/
├── observability/
│   ├── port/          OperationalTelemetry, OperationalEvents, JobStatus, ServiceReadiness
│   ├── readiness/     AuthorisationRulesWarmUp, AuthorisationRulesHealthIndicator,
│   │                  ProbeUserAndGroupProvider, EngineVerdictCapture, ReadinessGate (ServiceReadiness)
│   ├── logging/       RequestLogContextFilter, RequestSummary, LogField, LogContext, MdcPropagation,
│   │                  PrivacyTurboFilter, StartupSettingsLog, RateLimitedLog
│   ├── metrics/       BulkMetrics (OperationalTelemetry), MeterNames, CpCallTelemetry,
│   │                  DeploymentGauges, DeploymentSnapshot, ContainedTelemetry, TelemetryExecutor,
│   │                  RouteOnlyServerRequestObservationConvention, RedactingSpanExporter
│   ├── events/        OperationalEvent, OperationalEventName, OccurrenceIds, OperationalEventOutbox
│   │                  (JDBC, savepoint), OperationalEventWriter (after commit), OperationalEventSweep
│   │                  (@Scheduled), OperationalEventStoreCheck, BatchSummaryWriter
│   └── hooks/         SubmitTelemetry, TemplateCheckTelemetry, ReadinessPollGateBean,
│                      PipelineTelemetry, OutcomeEventTelemetry, ReconcileTelemetry, AfterCommitBuffer
├── batch/             DeploymentSnapshotRepository, JobStatusRepository, FirstStartWriter (JDBC,
│                      savepoint, NOWAIT), PendingWrites (compare-and-clear retry on the snapshot tick)
├── cp/                CpOperation (new); CpHttpClient (operation, observer, call fields);
│                      ReferenceDataClient, ListingClient, HearingQueryClient, ProgressionClient
├── filters/           Actions (new, shared map); ActionHeaderFilter (uses Actions; new order)
├── search/            SearchCounts (new); HearingSearchService (counts into RequestSummary); BoundedParallel (MDC)
├── config/            BulkResultingProperties (`telemetry.*`), ObservabilityConfiguration
└── web/               ProblemDetailsHandler (call fields, no exception text)
src/main/resources/
├── logback.xml        PrivacyTurboFilter registered
├── application.yaml   readiness group, health exposure, show-details never, distributions, shutdown,
│                      `deployment` common tag
└── db/migration/V6__operational_telemetry.sql   Part B's schema (data-model.md)
lib/applicationinsights.json   sampling paths, exception override, URL and name allowlist, custom dimension
doc/alerts/            names.kql, alert-rules.yaml, a1-hearing-technical.kql … a10-give-up-unverified.kql
doc/dashboard/         tile queries (*.kql), workbook template
doc/runbooks/alerts.md one entry per alert; support lookups
src/test/java/uk/gov/hmcts/cp/bulkresulting/
├── observability/…    unit tests per class above; AlertRulesContractTest
└── integration/       suites in Testing, above
```

**Structure Decision**: one Spring Boot service, as 001. Observability code sits in its own
`observability` package behind core ports; slices meet it only through their hook ports and the call
sites listed in contracts/hook-calls.md.

## Complexity Tracking

| Departure | Why needed | Simpler alternative rejected because |
|---|---|---|
| Principle IV: telemetry failures are caught, counted and logged at most once a minute, not rethrown (FR-023) | A failed meter, line, snapshot or own-table write must never fail a share, a request or a run | Rethrowing would let a monitoring outage fail court users' work |
| The recorded-event insert and the first-start write run inside the change's or claim's transaction, under a savepoint | FR-025 and FR-013 need the record to commit with the change; FR-023 needs its failure not to fail the change. The savepoint meets both; the store check and the late-success call recover the PAGE events if the insert fails, leaving only the double fault named in Open points for the others; the first-start write never waits (`NOWAIT`) | Writing after commit loses the record when an instance stops; writing without a savepoint lets a telemetry failure abort the change |
| A migration after the pre-assigned versions (V6: two new tables, a nullable column on the batch row, two indexes; granted) | FR-013, FR-023 and FR-025 need state shared by every instance and durable with the change | Deriving events from hearing rows cannot recover `late_success`, a refused submit's template differences or a failure a late success has replaced; a job time in memory differs per instance; a slot's time is cleared on release |
| Re-logging library and framework lines through a filter | The authorisation library logs the user id, the identity URL and exception text | Turning those loggers off would hide authorisation failures from support |
| Each event written twice, then marked done without an ingestion acknowledgement | The service cannot learn when Log Analytics has ingested a line, so a second write by any live instance covers a line lost in a stopped instance's export buffer; the residual (both exports lost) is accepted because every PAGE condition also shows in the hearing-status gauges and the batch store, and notification timing is proved end to end in each environment | Stopping after one write makes one export the only chance; writing until acknowledged is impossible, as no acknowledgement exists |
