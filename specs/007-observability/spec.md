# Feature Specification: Observability, alerting and operability

**Feature Branch**: `007-observability`
**Created**: 2026-12-02
**Status**: Draft
**Input**: the Confluence page "Bulk resulting for enforcement: solution design" (https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203): its non-functional requirements (monitoring and alerts, start-up, resilience), the approved performance-test profile, security and identity, the correlation id, and the statuses, waits and give-ups they measure; constitution Principle VII (privacy in telemetry); stories none (cross-cutting, non-functional)

Adds readiness, log context, measurements, operational events, alerts and a runbook; changes no outcome of 001 to 006, and names and measures any line or record they already require, never a second.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - A new instance takes user traffic only when it can authorise it (Priority: P1)

After a deploy, restart or scale-up, the first court user is not refused because an instance is still loading its authorisation rules.

**Why this priority**: A refusal tells a user they are not authorised when they are; it is a go-live check. It needs nothing from 003 to 006.

**Independent Test**: Start the service against stubbed dependencies, poll readiness while it starts, record every outbound call, and send a user request as soon as it is ready.

**Acceptance Scenarios**:

1. **Given** an instance starting, **When** readiness is asked before its authorisation rules are loaded, **Then** it is not ready; once they are loaded, it is ready, and the first request from an identified user is authorised as later ones are.
2. **Given** a rule file that cannot be loaded, **When** the instance starts, **Then** it never reports ready and logs once which file failed and why.
3. **Given** usersgroups or any CP context API unavailable while starting, or the database or broker unavailable later, **Then** it becomes and stays ready and live, and no CP context API was called before it first reported ready.
4. **Given** an instance beginning to shut down, **Then** it reports not ready before it stops accepting requests, and requests in progress complete within the grace period.
5. **Given** anyone calling health, liveness or readiness, **Then** the answer is a status only; the information and measurement endpoints are not reachable by users through the gateway route.

### User Story 2 - Telemetry never carries personal data (Priority: P1)

All telemetry is free of personal data on every path, failures included (Principle VII); it governs every other story.

**Independent Test**: A canary run over synthetic data whose personal fields, headers, query parameters and failure-causing values hold distinctive markers, then a scan of everything the service and its telemetry agent emitted.

**Acceptance Scenarios**:

1. **Given** marker values in defendant names, dates of birth, addresses, URNs, account numbers, result prompt values, request headers, query parameters and values that cause database or parsing exceptions, **When** search, submit, pipeline, event application, reconcile and every failure path run, **Then** no marker appears in any log line, measurement, trace or operational event.
2. **Given** a CP call that fails with a body, or hearing rejecting a step with a reason text, **Then** the line carries the dependency, operation, status or failure kind and elapsed time, or hearing's error type and code (`UNRECOGNISED_HEARING_ERROR` for a pair 005 does not map, 005 FR-025), and never the body or text.
3. **Given** a `CPPCLIENTCORRELATIONID` or a `bulkId` equal to the user's own id or a defendant's id, **Then** the correlation header appears in no telemetry, and the batch's lines carry its `batchRef` instead of the bulkId (003 FR-033a).
4. **Given** an attendance command, **Then** its lines carry the defendant's position, never the id; **given** a log-only template difference, **Then** its line index, check, field and hearing date are logged, never the values (an undefined prompt id as `unknown`).

### User Story 3 - Support finds a failed hearing and why it failed (Priority: P2)

A court user sees only "Failed to share"; support finds the attempts and the cause, without personal data.

**Why this priority**: Without a trace support cannot tell an outage from a business rejection. Hearings are resulted without it, so P2.

**Independent Test**: With stubbed dependencies, run a batch with three injected failures (TECHNICAL_FAILURE, NOT_SHARED, DRAFT_IN_PROGRESS) and walk from each available starting point to the cause.

**Acceptance Scenarios**:

1. **Given** a hearing that became TECHNICAL_FAILURE, **When** support reads its operational event, **Then** it names the batch, hearing, step, failure code and the dependency with its status or failure kind.
2. **Given** failures reported at a court on a hearing date, **When** support lists that court's batches and opens one (003's batch reads), **Then** each hearing's status, step, failure code where recorded and last change are shown.
3. **Given** a hearing id, **When** support queries the logs by it, **Then** every bulk attempt on it, from every batch and instance, is returned in time order, each command or event line with its step and command reference, which leads into hearing's own records.
4. **Given** one hearing the service could not reach and another whose share hearing rejected, **Then** logs and measurements tell them apart, though the user sees one label.
5. **Given** a user reports a failed search or submit with its court, date and rough time, **Then** support finds its summary line by court and time and, by its `requestId`, every line of that request.

### User Story 4 - Operations are alerted when hearings fail or work stalls (Priority: P2)

An engineer is paged at once, out of hours included, for every technical failure or hearing given up as NOT_SHARED and for stalled background work; everything else is on the dashboard. The service emits signals; alert rules defined in code evaluate them.

**Why this priority**: A failure the user cannot see the reason for, or work that stops silently, must reach operations. Its signals come from 003 to 006, built first.

**Independent Test**: With stubbed dependencies, inject each alert condition and check the operational event is written once per occurrence or the measurement shows it; then stop an instance between a change's commit and its event's write.

**Acceptance Scenarios**:

1. **Given** a hearing reaches TECHNICAL_FAILURE, or reconcile gives up 100 hearings of one batch, **Then** one event is written per hearing, each naming its batch.
2. **Given** log-only mode and a template differing in three places, **Then** three `template_check_failed` events are written, also when a bulk guard refuses the submit, with no batch data stored and the refusal unchanged.
3. **Given** the event subscriber stopped or over 5 minutes behind, reconcile without a successful run for 15 minutes, due work or kept events waiting past their thresholds, **Then** the corresponding measurement shows it, even with no batch running.
4. **Given** a hearing alerted as TECHNICAL_FAILURE or NOT_SHARED later turns out shared (005, or a give-up corrected under 006), **Then** a `late_success` event names it with its previous status, and the earlier failure stays counted.
5. **Given** an instance stops after a failure commits and before its event is written, **Then** another instance writes it within 2 minutes, or the first instance to become ready does; two writes of one occurrence carry the same occurrence id. **Given** recording a TECHNICAL_FAILURE or NOT_SHARED event fails and the instance stops, **Then** the event is still written, also when a late success has since changed the hearing, every instance was stopped for a while, or the batch is old.
6. **Given** recording a measurement, record or value fails, **Then** the request, step or job run's outcome is unchanged and the failure is counted.

### User Story 5 - Operations and performance testing see how batches and the queue perform (Priority: P3)

Batch and step timings, slot and queue use, and reconcile activity are readable without the database.

**Why this priority**: Performance targets and the work-queue questions are answered from these; failure is covered by User Story 4.

**Independent Test**: Two instances, two batches of 20 submitted at once, results read from the measurement exposition and log output.

**Acceptance Scenarios**:

1. **Given** a batch completes, **Then** its summary record gives roll-up, hearings by final status, duration and first-start wait, and measurements give per-step call latency, step run time and event wait.
2. **Given** two batches with every slot in use, and an instance stopped mid-batch, **Then** slots in use, hearings due, oldest due age, first-start waits and expired claims taken again show whether one batch waited behind the other.
3. **Given** two instances, **Then** each deployment-wide value is the same from either and is not doubled.
4. **Given** reconcile runs, normal CP traffic and searches, **Then** reconcile runs, durations and actions by kind, events received and kept per name, and search duration and calls per dependency are measured.

### Edge Cases

- One outage makes many hearings TECHNICAL_FAILURE at once, across several instances: one event per hearing, one notification per batch.
- No instance running, or overnight scale-down: missing data fires A5, A7 and A8 outside declared scale-down windows.
- Database or broker unavailable after start-up: readiness unchanged; deployment-wide values report no value, never zero; A5 fires for the broker.
- Reconcile dies mid-run: its last success is not updated, so A7 fires; a run cut off with work carried forward counts as running.
- Template check mode `off`: nothing counted; the mode measurement shows it.
- A give-up that finds every target already shared but cannot attribute the lines ends SHARED_ELSEWHERE with reason UNATTRIBUTED (006): shown on the dashboard only, with no operational event and no alert.
- A failure reported by URN or name: neither is logged; the runbook routes support to the hearing id.
- Batches past retention or logs past the platform's retention cannot be traced.

## Requirements *(mandatory)*

### Functional Requirements

**Readiness and health**

- **FR-001**: An instance MUST NOT report ready until its authorisation rules are loaded, so the first request is decided without loading them; loading them MUST NOT call any CP context API or use any identity.
- **FR-002**: If the rules cannot be loaded, the instance MUST stay not ready and log once which file failed and why.
- **FR-003**: Readiness MUST NOT depend on any CP context API, the broker or another instance, and MUST NOT change after start-up when the database or broker is unavailable; liveness MUST depend only on the instance.
- **FR-004**: On shutdown an instance MUST report not ready before it stops accepting requests, and in-progress requests MUST complete within the grace period.
- **FR-005**: Health answers MUST give a status only; information and measurement endpoints MUST NOT be reachable by users through the gateway route; no operational answer may carry personal data, a secret or a connection string.

**Log context**

- **FR-006**: Every line of an inbound request MUST carry a service-issued `requestId` and the request's `operation`. The caller's `CPPCLIENTCORRELATIONID` MUST NOT be written to telemetry in any form.
- **FR-007**: Every line about a batch or one of its hearings MUST carry its bulkId (or `batchRef`, FR-015) and hearing id; a line about a command sent or an event matched MUST also carry step, attempt and the command reference of 004 FR-043, which leads into hearing's own records.
- **FR-008**: Each field MUST have one name and format everywhere, so one query by request id, bulkId or `batchRef`, hearing id or command reference returns every line about it from every instance.
- **FR-009**: Each hearing status change MUST be logged once, by the writer whose change took effect, with previous and new status, step, attempt and, for a failure, its failure code and cause (dependency and status or failure kind, or hearing's mapped error).
- **FR-010**: A CP call that fails, is retried or times out MUST be logged with dependency, operation, status or failure kind, attempt and elapsed time; successful calls and unissued CP-wide events MUST be counted, not logged one by one.
- **FR-011**: Each search and each submit, successful or not, MUST write one summary line with its outcome, court, hearing date, the hearings counted at each stage it reached, and calls per dependency. A search's line MUST NOT carry the date searched, which a user may have typed from a date of birth; it carries only whether that date was today, in the past or in the future.
- **FR-012**: Each instance MUST log once at start-up the settings support relies on (caps, template check mode, waits, budgets, reconcile interval), never a secret, connection string or hostname.
- **FR-013**: Each batch reaching its roll-up MUST write one batch summary record (roll-up, hearings by final status, duration, first-start wait), rewritten if a late success changes the roll-up; each scheduled job run MUST write one summary line.

**Privacy in telemetry (Principle VII)**

- **FR-014**: No telemetry, at any level, MAY contain a defendant's name, date of birth, address or id; a URN; an account number; offence wording; template content; the clerk profile; any user id; or any request, response or event body. Only record identifiers and values that pass a check tying them to a record the service knows MAY appear.
- **FR-015**: A bulkId that 003 FR-033a withholds MUST be replaced by the batch's `batchRef` in every field and command reference, from every instance.
- **FR-016**: A hearing rejection MUST be logged by mapped error type and code only; an exception that may echo data MUST be logged by type and the service's own message only.
- **FR-017**: Automatically collected telemetry MUST NOT record headers, bodies or bound statement values; recorded URLs MUST carry the route only, with no path or query values.

**Measurements**

- **FR-018**: The service MUST measure: submits and batches (outcomes, sizes, roll-ups, durations, first-start wait, in progress); hearings (current statuses from the store, final-status changes by status, failure code and step, durations, give-ups, late successes, oldest UNCONFIRMED); CP calls (latency and retries by dependency, operation, origin and step); pipeline (step run time, event wait, uncertain commands, attendance resends, due hearings, oldest due age, claims, discarded worker writes, slots, cap, and time with every slot in use); events (received and kept per name, lag, consumers, kept events by state and oldest age); jobs (runs by result, duration, last success age, reconcile actions by kind); template checks (failures by check, mode); telemetry (pending events, failures).
- **FR-019**: Every dimension MUST come from a bounded set (no batch, hearing, person or correlation id); distributions MUST share bucket boundaries across instances and report their largest value per collection window.
- **FR-020**: Deployment-wide values MUST be read from the batch store so every instance reports the same value; an unreadable value MUST be reported absent, never zero or stale.
- **FR-021**: A status change, claim, retry or reconcile action MUST be counted once, by the writer whose change took effect; rows inserted at submit (PENDING or NOT_TAKEN) and a batch recorded REFUSED at submit are not status changes.
- **FR-022**: The measurements MUST answer the work-queue questions in performance testing: longest call per step and dependency, longest step run against the processing deadline, claim expiry and retake, and whether one batch waits behind another.
- **FR-023**: Each scheduled job's last success (completed or cut off with work carried forward) MUST be kept in the service's database, so its age is right whichever instance ran it. Telemetry failures MUST NOT change any outcome, status, response or timing of 001 to 006; they are counted and logged at most once a minute per source.

**Alerts, dashboard and runbook**

- **FR-024**: Each alertable occurrence and each late success MUST be written as one operational event with a stable name, an occurrence id and its fields; where 003 to 006 already require a record of the occurrence, that record is this event.
- **FR-025**: An operational event MUST NOT be lost once its occurrence commits: it is written at least once, within 2 minutes of the commit or of the first instance becoming ready, every write carrying the same occurrence id. A `hearing_technical_failure` or `hearing_not_shared` event MUST be recoverable from durable state whatever happens to the hearing afterwards (a late success included), however old its batch and however long every instance was stopped. A log-only template difference on a submit a bulk guard refuses MUST still be recorded, without storing any batch data or changing the refusal. One double fault is accepted: if recording a `template_check_failed`, `late_success` or `give_up_unverified_expired` event fails and the instance then stops before writing it, that occurrence may be lost and the recording failure is counted; none of the three pages anyone.
- **FR-026**: The alert rules below MUST be defined in code over the service's telemetry, each with signal, condition, threshold, routing class and runbook entry, and the service MUST emit every signal except the messaging platform's. Routing has two classes only: PAGE is an alert, which notifies for a condition that needs an engineer to act immediately; DASHBOARD is not an alert: the condition shows on the service's dashboard, also defined in code, and notifies nobody in any environment, with no ticket. Every other signal of FR-018 is DASHBOARD.
- **FR-027**: Rules MUST be evaluated at least every 5 minutes and a PAGE alert MUST notify within 15 minutes of its condition first holding; each occurrence id counts once; hearing alerts group into one notification per batch; missing data for A5, A7 and A8 counts as firing outside scale-down windows. The 15 minutes MUST be shown in each environment before go-live by injecting each PAGE condition and timing its notification end to end through the deployed route. Before production every PAGE alert notifies the team's Teams channel and nobody is paged. In production, PAGE alerts go to the application support incident process (Second Line Support) with escalation to the delivery team, and the infrastructure-type alerts (A5, A6, A7) also reach the platform's on-call. Recipients are deployment configuration, not code. A6 and A5's oldest-waiting-message part depend on signals the messaging platform supplies; both MUST be in force before production go-live, each shown by a drill (an event dead-lettered; delivery stalled while a consumer stays connected) that notifies within 15 minutes.
- **FR-027a**: Measurements MUST reach the platform's monitoring store alongside the automatically collected telemetry, with the same names whichever route they take; the export route MUST be a deployment setting, not code.
- **FR-028**: The runbook MUST have one entry per alert: meaning, how to find the batch and hearings (also from a URN, a name or a withheld bulkId), how to close on a late success, and what to do, including that dead-lettered hearing commands are never replayed for a NOT_SHARED hearing and the service's own dead-lettered events are safe to replay.

| # | Alert | Fires when | Threshold | Routing |
|---|---|---|---|---|
| A1 | Hearing failed for a technical reason | a hearing becomes TECHNICAL_FAILURE | any | PAGE |
| A2 | Hearing not shared (given up) | a hearing is given up as NOT_SHARED | any | PAGE |
| A4 | Template differs from reference data | a difference in log-only mode | any | DASHBOARD |
| A5 | Event subscriber behind or not listening | lag (95th percentile) over the threshold, no consumer in every one of the last 5 minutes, or oldest waiting message at the threshold | 5 minutes | PAGE |
| A6 | Events dead-lettered | dead-letter depth above zero | 0 | PAGE |
| A7 | Reconcile not running | time since last success | 15 minutes | PAGE |
| A8 | Work not being picked up | oldest due hearing's age | 20 minutes (proposed) | PAGE |
| A9 | Kept events not applied | any in error, or oldest waiting | 5 minutes (proposed) | DASHBOARD |
| A10 | Give-up left unverified | a give-up's verification period ends unverified (006) | any | DASHBOARD |

**Support**

- **FR-029**: Support MUST be able to find a failed hearing's batch, status, step and failure code (where recorded) from its operational event, from a court and hearing date through 003's batch reads, or from a hearing id in one log query, without any defendant data, clerk name or prompt value.
- **FR-030**: For hearings labelled "Failed to share", logs and measurements MUST tell apart: a call that could not complete, a refusal or rejection by hearing, no outcome confirmed in time, and another user's draft or change.

### Key Entities

- **Log context**: the record identifiers and checked values a line may carry; **Measurement**: a count, current value or distribution with bounded dimensions, per instance or deployment-wide.
- **Operational event**: one record per alertable occurrence or late success, with name, occurrence id and fields; no personal data.
- **Recorded operational event**: kept from its occurrence's commit until written to telemetry. **Scheduled job status**: per job, when it last succeeded, the same from every instance.
- **Batch summary record**: one per roll-up of a batch. **Alert rule**: signal, condition, threshold, routing class (PAGE or DASHBOARD), runbook entry (A1, A2, A4 to A10; A3 is unused).
- **Readiness condition**: started and authorisation rules loaded; nothing else.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: Over at least 20 starts (fresh, rolling deploy, scale-up from zero), no request is refused because of start-up, and the first search after ready is answered within 15 seconds.
- **SC-002**: Each alert condition injected against stubs emits its signal once per occurrence with its fields; in each environment before go-live each PAGE alert, A5's stalled-delivery part and A6 included, notifies through the deployed route within 15 minutes of its condition, each DASHBOARD condition shows on the dashboard without notifying anyone, and none fires in fault-free performance runs.
- **SC-003**: Support identifies the batch, status, step and failure code of a TECHNICAL_FAILURE, a NOT_SHARED and a DRAFT_IN_PROGRESS hearing within 5 minutes from each available starting point, without the database or defendant data.
- **SC-004**: The canary run finds zero markers, defendant ids and user ids in logs, measurements, traces and operational events; every batch with a withheld bulkId is found by its `batchRef`.
- **SC-005**: 100% of lines about a hearing carry its batch and hearing ids, and 100% of command or event lines carry step, attempt and command reference.
- **SC-006**: For performance scenarios 1, 2 and 6, batch, step, queue and search timings are read without the database, and current statuses equal the batch store at the end of the run.
- **SC-007**: With three instances, deployment-wide values agree at each collection and final-status counts over an isolated interval equal the batch store.
- **SC-008**: The approved performance-test scenarios 1, 2, 3, 5, 6 and 8 pass with single-case resulting alongside, each read from these measurements and records: one batch of 100 under 5 minutes; 3 × 100 each under 10 minutes with clerks' shares under 10 seconds; busy hour with no build-up, lag under 1 minute and NOWs within 15 minutes, none later than 1 hour after its share; stress with no failure or double share; search under 15 seconds at the 95th percentile; downstream complete with one GoB update per case; a validator outage not stopping shares; restart with no double share, lost hearing or row left claimed.
- **SC-010**: Downstream of a bulk share, the notices match single-hearing resulting: BWTD and BWTU produce the Arrest Warning and the Warrant of Arrest for Non-payment of Money Owed; WDN, TEXT and ACNOTE produce none; NBWT produces what reference data then defines.
- **SC-011**: Before go-live in each environment, a bulk share of an enforcement case is shown to send no SPI-out message and no police email.
- **SC-009**: The acceptance tests of 001 to 006 pass with no change to any outcome; only log field-name assertions change.

## Assumptions

- The authorisation library loads its rules on first use today; SC-001 confirms the fix at go-live.
- Hearing keeps the command correlation id as the client correlation id on its events and records, searchable by its start.
- A client could choose a bulkId that is another person's id the service cannot recognise; it names only the batch, and the user interface generates a random one.
- Platform direction: OpenTelemetry is the estate's standard, Spring Boot services use Micrometer, telemetry lands in Application Insights / Log Analytics, and alert rules and dashboards are defined in code; where that code lives is the platform's choice. The routing classes are a starting point, tuned once a support model exists.
- Thresholds are starting values tuned in performance testing, with the waits they measure; A8, A9 and A10 are proposals to confirm there. No alert on permission refusals; the failure-code dimension lets one be added without a release.
- Log and measurement retention are the platform's; batch detail retention is not yet decided.

## Dependencies and prerequisites

- **Features**: 002 (search counts), 003 (submit, template checks, `batchRef`, batch reads), 004 (steps, claims, slots, command reference, failure codes; its poller starts only once ready), 005 (subscription, kept events, late success), 006 (reconcile actions, give-ups, run record).
- **API contract**: no change; the support view is the batch reads of api 0.4.0, the release 003 pins.
- **Support access and hearing team**: support reads batches across courts through 003's batch reads, which also admit the existing usersgroups group "Second Line Support" (no new role); the client correlation id kept on hearing's events and records; hearing rules admitting the bulk permission.
- **Platform**: the export route (direct or through an in-cluster collector); a home for alert rules and dashboards as code; the production alert route confirmed by application support and the platform team before production go-live; the paging tool and missing-data handling and scale-down windows; the subscription's dead-letter depth and oldest waiting message, owned by the messaging platform's owner and in force before production go-live; instance counts; readiness probe wiring; gateway route; retention.
- **Performance testing**: the approved profile, thresholds and the start-up checks; the load of the shared event subscription at a production-like rate of the six hearing events (consumer CPU, subscription depth, discard time).
- **Constitution**: no amendment for privacy (Principle VII); telemetry failure containment recorded in Complexity Tracking (Principle IV); the granted V6 migration is additive (Principle VIII).

## Out of scope

- Any change to the outcomes of 001 to 006 or to the contract; a failures list, filter or dashboard for court users.
- The paging tool, on-call rota and Azure platform metrics for the broker, cluster and database; monitoring downstream of a successful share or hearing's own queues.
- AEC next-hearing slot booking (deferred).
- Batch data retention and purge; changing how outcomes are received; a circuit breaker.
