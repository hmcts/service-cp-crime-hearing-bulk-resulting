# Implementation Plan: Hearing outcome events for bulk resulting

**Branch**: `005-outcome-events` | **Date**: 2026-12-03 | **Spec**: [spec.md](spec.md)
**Input**: Feature specification from `specs/005-outcome-events/spec.md`

## Summary

The service learns each step's outcome from hearing's public events. One shared durable
subscription to the `public.event` topic, with no client id and one `CPPNAME` selector for the six
event names, feeds a Spring JMS listener on every instance. The listener reads the JSON envelope,
drops anything without a bulk correlation id at no cost, and checks a bulk id against the batch
store with one read. A kept event is stored in a new inbox table (`bulk_event_inbox`), keyed by its
event id and name, and committed before the transacted session acknowledges the message, so
redelivery and dead-letter replay apply it once. An applier then judges the event against the
hearing row as it stands, and records the confirmation, park or final outcome by compare-and-set,
in one transaction with the slot, the draft-ownership record and the batch roll-up. A sweep every
minute retries anything left unapplied, oldest next-application time first; failed applications
are counted on the kept event and stop at ERROR after five. The only Common Platform call is the
shared-results read for a STATE "207", made as the submitter. The subscription is one adapter
behind an outcome source: the core never sees JMS, and 004's dispatch gate sends nothing until this
source is active.

Builds against **api 0.4.0**, the release 003 pins (no endpoint or field added). Depends on **003-batch-submit** (batches,
rows, the due time, `batchRef`, REFUSED) and **004-hearing-pipeline** (V3 columns, including the
draft-ownership table and the VALIDATION_FAILED row status, commit before send, the claim, slots,
roll-up, shared-day rule, line ids, command reference, hearing query client). It needs nothing of
**007-observability**: it calls its own observer port, whose bean 007 supplies later. The row
columns and transitions this feature writes are those of 004's
[row contract](../004-hearing-pipeline/contracts/row-contract.md). **006-reconcile** follows.
Flyway: **V4**.

## Technical Context

**Language/Version**: Java 25
**Primary Dependencies**: Spring Boot 4.1 (web, JDBC, Flyway, actuator) plus `spring-boot-starter-artemis` (Jakarta JMS and the Artemis client, versions from the Boot BOM; the legacy `javax.jms` client excluded); Jackson 3 (`tools.jackson`) for the envelope; `RestClient` through 004's `HearingReadClient`
**Storage**: PostgreSQL 15. Flyway `V4__outcome_events.sql`: `bulk_event_inbox` and the first and last UNCONFIRMED times on the hearing row ([data-model.md](data-model.md))
**Testing**: JUnit 5, AssertJ, Mockito; Testcontainers PostgreSQL; WireMock for the shared-results read; an embedded Artemis broker (`artemis-jakarta-server`, test scope) with security off, a dead-letter address and `maxDeliveryAttempts` 5, started over TCP by the integration tests
**Target Platform**: AKS via the shared `springboot-app` chart; the broker reached at `ARTEMIS_BROKER_URL` with `ARTEMIS_USER` and `ARTEMIS_PASSWORD` from Key Vault through the Secrets Store CSI driver
**Project Type**: web service with a message listener
**Performance Goals**: each answer applied within 1 minute of publication (SC-002) during three batches of 100 and the busy hour, with the CP-wide stream of the six events; a foreign event costs one envelope parse and no database read
**Constraints**: acts as the submitter on its one call; no system user; no personal data or bodies in logs; at most one batch-store read per bulk-format event; no transaction spans the call or the broker acknowledgement; readiness does not depend on the broker (007)
**Scale/Scope**: one listener container per instance (concurrency 1); applier parallelism 4 per instance; sweep 100 events per run

## Decisions

- **Subscription** (FR-001, FR-002). Shared durable subscription with no client id: a client id
  carried by every replica makes the broker refuse the second instance. Topic, subscription name
  and selector are constants pinned by a test, not settings. The listener container factory sets
  pub/sub, durable, shared, concurrency 1, transacted session, a sanitised error handler, auto-start
  from `bulkresulting.events.enabled`, and takes Boot's Artemis connection factory by bean name,
  unwrapped from the caching factory.
- **Subscription provisioned before any command** (FR-001, FR-007). A topic keeps nothing for a
  subscription that does not exist yet, and the container registers asynchronously. So the
  subscription queue is provisioned before the first command can be sent: in each environment the
  broker configuration creates it (the queue Artemis uses for a shared durable subscription with
  no client id, on `public.event`, with the selector as its filter), and the rollout checks that it
  exists before 004's dispatch is switched on there. Commands are sent only while 004's dispatch
  gate is open, and it opens only once this feature's `OutcomeSource` reports active (below), so
  batches submitted earlier wait as PENDING and nothing can be lost in the gap; a listener disabled
  or stopped after that loses nothing, because the queue keeps the backlog.
- **Outcome source** (FR-001). The core (`EventIntake`, `OutcomeRules`, the applier, the sweep and
  the inbox) takes a `ReceivedEvent` and never sees JMS; `events/jms` is the only adapter that
  produces one. `SubscriptionOutcomeSource` implements 004's `pipeline.port.OutcomeSource`: its
  `active()` is true once the listener container has started with the subscription since start-up
  (`bulkresulting.events.enabled` true); it is not a liveness probe, since the durable queue keeps
  the backlog through a broker outage. A subscription model offered by hearing later replaces
  `events/jms` and this bean, keeping the intake, the inbox, the rules and 004's row contract; no
  pipeline step changes. The event-volume load (consumer CPU, subscription depth and the time to
  drop a foreign event at a production-like rate of the six events) is measured in performance
  testing (SC-002).
- **Envelope reading** (FR-004, FR-006). Jackson reads the text into a tree. Unreadable (not text,
  not a JSON object, no valid `_metadata.id` or `_metadata.name`): throw, so the session rolls back
  and the broker redelivers and dead-letters. The container's error handler logs every listener
  failure at WARN with `CPPNAME` and the class names of the cause chain only, never a message or a
  throwable, because a parse or database error's message can quote the input. No bulk correlation
  id: return normally (acknowledged), no database access, DEBUG at most, counted through the
  `OutcomeEventObserver` port. `_metadata.createdAt` is read for the lag measurement only, never stored.
- **Intake** (FR-005, FR-007, FR-008). One query reads the batch's status and hearing date and
  whether the hearing row exists. A batch not held, REFUSED, a hearing not in it, or a day other
  than the batch's: dropped after that read. Otherwise the named fields are extracted and inserted
  with `ON CONFLICT DO NOTHING` on `(event_id, event_name)`, in a short transaction; the listener
  returns only after it commits. A duplicate is acknowledged with no effect. A database failure is
  rethrown after a pause of `min(2^deliveryCount s, 30 s)`, so a short outage does not use up the
  five deliveries.
- **Keying on event id and name**. The design keys by event id. The name is added to the key at no
  cost, because hearing builds some public events from the metadata of the private event that
  caused them (raised under Open points).
- **Transaction boundary** (FR-020, Principle III). The core owns one unit-of-work port,
  `OutcomeTransactions`. `inApplication(eventKey, work)` opens one transaction, locks the kept event
  (`FOR UPDATE SKIP LOCKED`, RECEIVED and due), and hands `work` an `ApplicationScope` exposing the
  kept event, 004's `HearingRowSnapshot`, the batch facts the rules need (`created_by`, hearing
  date, `bulkId`, template line count) and the writes: `record(Decision)` (slot, row
  compare-and-set, ownership record, roll-up, through 004's `pipeline.port` ports `InflightSlots`,
  `HearingRows`, `DraftOwners` and `BatchRollup`), `markApplied(reason)`, `keepWaiting(reason)` and
  `claimForRead()`. `KeptEventStore.countFailure(eventKey, claimToken)` runs in its own transaction, counting only while the read claim it held still holds the event (or, with none, while the event is due: no live claim, and no wait or back-off another application wrote since). The
  JDBC adapter implements both with a `TransactionTemplate`; the core imports neither JDBC nor
  Spring transaction types.
- **Applying** (FR-009 to FR-019). After the receipt commits, the event key is handed to a bounded
  in-process applier; if it is full, the sweep takes the event. The rule order and the outcome
  table are in [data-model.md](data-model.md). Lock order: kept event → batch (final changes only)
  → slot → hearing row → ownership record (004's order, kept event first). The hearing row changes
  by compare-and-set on `row_version`; a lost one is re-read and judged again (up to 5 times). A
  deadlock or serialisation failure is retried (3 times), and a lock wait past the transaction's
  `lock_timeout` (2 s, `bulkresulting.events.lock-timeout`) once, before counting. Each of 005's
  transactions (the receipt, the application, the read claim, the recording with the read's answer and
  the failure count) sets `lock_timeout` and `idle_in_transaction_session_timeout` (10 s,
  `bulkresulting.events.idle-in-transaction-timeout`) transaction-local, in one statement, first. Every change clears the
  claim, so a confirmation leaves the row due now and unclaimed, and the worker that held it loses
  its own compare-and-set and writes nothing (004 row contract).
- **The send boundary with 004** (FR-013, SC-008, US1 sc 6, US3 sc 4). 004's row contract (Send
  boundary and uncertain sends) is the protocol: a command is recorded as sent from its (b) commit
  and treated as possibly sent from then on; a share is recorded as sent exactly when its id is in
  `share_correlation_ids`, from which 004 removes it only on a not-sent rollback, so a late success
  is applied only to a share that may have reached hearing, before or after the row is final. A
  request goes out once it passes 004's pre-send check, the last database read before the call. Any change this feature applies before
  that check clears the claim and bumps `row_version`, so the check fails and nothing is sent. A
  change applied after the check does not stop the request already under way: 004's write guard
  checks elapsed time only, so the request can still reach hearing. This is 004's residual late
  request (FR-037, row contract), and it covers two cases:
  - an attendance repeat whose first send's late answer is applied after the repeat passed its
    check: hearing records the same attendance again;
  - any command of a resumed attempt (an attendance or the attempt's share) that passed its check
    before an earlier attempt's share success, or its STATE "207", settles or parks the row:
    hearing records the same attendance again, or refuses the share as all targets shared.

  In both, the request already under way is the only one sent; no further command goes out, the
  worker's call result loses its compare-and-set and writes nothing, and the answer the request
  draws is judged against the settled or parked row (rules 4 and 10: no change). The row changes
  once. What is guaranteed is the batch store's outcome; the request's effect in hearing is not
  (hearing deduplicates nothing: an attendance overwrites, a share is refused only by its state and
  version checks), and a guarantee of no late send would need conditional writes or deduplication in
  hearing (004 FR-037). No fencing across instances is added. The joint tests with 004 (Test approach) cover both
  cases and the pre-check case; SC-008, US1 sc 6 and US3 sc 4 are read against this boundary
  (Open points).
- **Early events** (FR-005, US1 sc 7). An event naming a command the row has not yet
  recorded as sent stays RECEIVED with reason `AWAITING_COMMAND`, not counted as a failure, and its
  next application time moves one sweep interval on; the sweep judges it again until the row
  records the command (then it applies) or the row is final (then APPLIED with no change). With
  commit before send this is rare; 004 does not notify this feature.
- **Sweep order** (FR-009). The sweep takes RECEIVED events whose `next_apply_at` has passed, in
  order of `next_apply_at`, then event id and name, 100 per run. Every outcome that leaves an event
  RECEIVED (waiting, a counted failure, a read claim) moves its `next_apply_at` on, so events that
  keep waiting go to the back and cannot fill each run ahead of newer, applicable ones.
- **Failure count** (FR-009, FR-010). A failed application rolls back; a separate short transaction
  then adds one to `failure_count` only while the event is still RECEIVED, records a bounded
  reason, moves `next_apply_at` one sweep interval on, and sets ERROR at the limit, logging once at
  WARN. A failure an instance stops before counting is not counted, so the count never exceeds real
  failures and survives restarts.
- **STATE "207"** (FR-018). Judged first without a read. If a read is needed, the judging
  transaction claims the event for the read (a new `read_claim_token`, `next_apply_at` = now +
  `read-claim`, 1 minute) and commits; no other instance or sweep takes it while the claim lasts.
  The read is made with no transaction open, as `bulk_resulting.created_by`, with the pipeline's
  timeouts, and judged by 004's `SharedDayRule` over the row's `read_targets` offences: only a day
  shared on every one of them settles the row; a partly shared answer parks it like a lagging one,
  because hearing's 207 has said all of bulk's offences are shared. A new transaction records the outcome only if the event is still RECEIVED with that
  token, re-judging with the same answer if the compare-and-set loses. An instance that stops
  during the read leaves the claim to expire, and the event is taken again. A failure that may pass,
  or a day not yet shown shared, parks ALL_TARGETS_SHARED_PENDING rather than calling the hearing
  shared elsewhere (a stated difference from the design, in the spec's Assumptions).
- **Roll-up** (FR-023). 004's `BatchRollup`, called in the same transaction as each final change
  and on a late success; a REFUSED batch is never reached past intake.
- **Logging** (FR-025). SLF4J lines with MDC fields spelt as 007's telemetry contract names them
  (no 007 type imported): event id and name, bulkId or `batchRef`,
  hearing id, attempt, step, 004's command reference (`CommandRef`), statuses, failure code,
  hearing's error type and code only for a mapped pair (an unmapped pair is logged as
  UNRECOGNISED_HEARING_ERROR). Never the correlation id as received.
- **Measurement seam with 007** (the seam model of 004's and 007's plans). This feature owns one
  hook port, `OutcomeEventObserver`, with a no-op default (`@ConditionalOnMissingBean`), and
  imports no 007 type. It has every method 007's
  [hook-calls.md](../007-observability/contracts/hook-calls.md) lists, each a no-op default, so 007
  adds none: `messageReceived(eventName, kept, lag)` per message (lag absent when `createdAt` is
  absent or unreadable); `writeLost()` per lost compare-and-set; `finalChange(StatusChange)` in
  each final change's transaction, with hearing's mapped error type and code; `lateSuccess(
  StatusChange)` in the transaction, with the status it replaced; `parked(StatusChange)` in the
  transaction of every move to UNCONFIRMED; `confirmationApplied(step, sinceSent)` in the
  transaction of every confirmation, `sinceSent` from the row's `step_started_at` read before the
  change. 007's bean turns these into its measurements and the `late_success` operational event,
  and reads the listener container's consumer count (`bulk.event.consumers`) itself. Roll-ups go
  through 004's `BatchRollup`, which makes 004's `batchRolledUp` call. 005 lands and is tested with
  the default.
- **Health**. Boot's JMS health contributor is disabled (`management.health.jms.enabled: false`) so
  readiness never depends on the broker (007 FR-003). A broker outage delays events; the durable
  subscription keeps them.

## Clarifications resolved by default

The spec has no open `NEEDS CLARIFICATION` marker. Points it leaves to the plan, with the default
taken:

- **"No stored event … holds … a defendant id" (SC-007) against FR-008, which keeps the defendant
  id.** The kept event holds the attendance defendant id (in the correlation id and its parts, as
  FR-008 lists), because matching needs it. The SC-007 test asserts: no failure detail, log line or
  stored column holds any user's name or id, free-text reason, validator message or offence title;
  the defendant id appears only in `correlation_id`, `defendant_id` and `payload_defendant_id`, and
  in no failure detail or log line. The spec's SC-007 now says this.
- **A STATE "207" answering a save.** Hearing raises 207 only for a share; on a save it is an
  unrecognised pair: TECHNICAL_FAILURE, UNRECOGNISED_HEARING_ERROR.
- **"Shared at" from a STATE "207" read.** Hearing's shared-results answer gives a shared date, not a
  time: `shared_at` is the start of that day, Europe/London, for SHARED_ELSEWHERE (the latest of every
  shared line) and for SUCCESS (the latest of this batch's own lines).
- **"Shared by" and "shared at" for a share success.** The success names no sharer and no time bulk
  keeps: `shared_by` is the batch's `created_by` (bulk shares as the submitter) and `shared_at` the
  kept event's `received_at`. The envelope's `_metadata.createdAt` is read for the lag only and not
  stored, so keeping it would need a migration (Sachin, technical decision, 22 Dec 2026).
- **An answer whose command 004 rolled back as not sent.** APPLIED with no change
  (`COMMAND_NOT_SENT`); the re-sent command draws its own answer.
- **An unrecognised rejection with an unusual type or code.** Any type and code that are non-empty
  strings and not a mapped pair make the row TECHNICAL_FAILURE, UNRECOGNISED_HEARING_ERROR (FR-012); they
  are stored and put in the detail only when they fit the storable token pattern, otherwise the
  outcome is the same with the value left out. A type or code that is missing, empty or not a
  string is MALFORMED_PAYLOAD.
- **Where the sweep runs.** On every instance, with `SKIP LOCKED`; no ShedLock is needed.
- **The applier's limits.** 4 applications in parallel per instance, and the sweep takes 100 events
  per run; both are settings, tuned by performance testing with the sweep interval and the failure
  limit.

## Constitution Check

*Checked against constitution 1.1.6, before design and again after it.*

- **I. Contract First**: no endpoint, field or controller added; api 0.4.0 (pinned by 003) unchanged. The hearing
  events and the one query are read into records that model only the fields listed in
  [contracts/](contracts/). PASS
- **II. TDD**: every component starts from a failing test. The first test tasks land the
  compile-safe seams (the ports, the records, the `Decision` sealed type, an empty listener, and the
  embedded-broker support with its probe barrier), so each red run is a failing assertion. Broker
  tests wait with a bounded await that fails with an asserting message, never on a bare timeout or
  a lost message. PASS
- **III. Ports and adapters**: the rules (`OutcomeRules`) and the services depend only on ports
  (`IntakeLookup`, `KeptEventStore`, `OutcomeTransactions`, `OutcomeEventObserver` and 004's
  `HearingQueries`). JMS, Jackson, JDBC and transaction
  types stay in the `events.jms` and `events.persistence` adapters (Transaction boundary, above).
  PASS
- **IV. Explicit Failure**: no failure is swallowed. An unreadable message or an unstored event is
  rethrown to the broker; a failed application is counted and ends ERROR with its reason and a WARN
  line; a failed 207 read is recorded on the row and logged. On this path with no request to
  answer, each failure is recorded as a bounded status and code that reaches
  `GET /batches/{bulkId}`, as Principle IV (1.1.6) states for such paths. PASS
- **V. Acting as the User**: the one call carries the submitter's id stored on the batch at submit,
  unchanged, with no fallback and never a system user, as Principle V (1.1.6) states for a path
  with no inbound request. PASS
- **VI. Court Consistency**: not touched; no hearing is taken here. PASS
- **VII. Privacy in Telemetry**: kept events hold named fields only, each bounded in format and
  length; users' names and ids, reasons, validator messages and offence titles are never stored or
  logged; the correlation id is never logged. PASS
- **VIII. Estate Conventions**: Gradle, an additive Flyway V4 that widens nothing and drops nothing
  (the VALIDATION_FAILED widening and `bulk_draft_owner` are 004's V3); no wildcard imports. PASS
- **IX. Public Repository**: broker URL and credentials are environment placeholders; fixtures are
  synthetic. PASS
- **X. Scope**: only 005's behaviour. No command is sent; nothing of reconcile, observability or AEC
  slot booking (`results-validation-failed` is always VALIDATION_FAILED; the AEC session branch
  belongs to the deferred AEC slice). PASS

**Constitution follow-up when this feature lands** (PATCH, made in the constitution, not here):
Technology Stack names `bulk_event_inbox` among the service's tables and the shared durable
subscription to `public.event`.

## Project Structure

### Documentation (this feature)

```text
specs/005-outcome-events/
├── spec.md
├── plan.md                         # this file
├── data-model.md                   # V4, kept-event states, rule order, outcome table
├── quickstart.md
└── contracts/
    ├── hearing-public-events.md    # subscription, envelope, the six events, fields read
    └── consumed-apis.md            # hearing.get-share-result-v2 (the 207 read)
```

### Source Code

```text
src/main/java/uk/gov/hmcts/cp/bulkresulting/
├── events/                          new: the core, no JMS, Jackson, JDBC or transaction types
│   ├── OutcomeEventName             enum of the six, with the steps each answers
│   ├── ReceivedEvent                record: id, name, correlation id, the named payload fields
│   ├── KeptEvent, KeptEventState    the stored event and RECEIVED / APPLIED / ERROR
│   ├── EventIntake                  foreign → drop; bulk → one lookup → drop or keep (FR-004, FR-005, FR-007)
│   ├── OutcomeRules                 pure: (kept event, hearing row) → Decision, the rule order
│   ├── Decision                     sealed: Wait, NoChange, Error, Confirm, Park, Settle, LateSuccess, NeedsSharedRead
│   ├── RejectionMapping             (type, code, step) → outcome (FR-012)
│   ├── OutcomeEventApplier          judge, write, re-judge on a lost compare-and-set; the 207 read
│   ├── ApplicationFailureCounter    the separate counting transaction (FR-009)
│   ├── EventSweep                   @Scheduled, every sweep-interval, SKIP LOCKED, by next_apply_at
│   └── ports: IntakeLookup, KeptEventStore, OutcomeTransactions (+ ApplicationScope),
│              OutcomeEventObserver (+ NoOpOutcomeEventObserver default)
├── events/jms/                      new: the JMS adapter (the one outcome source adapter)
│   ├── SubscriptionOutcomeSource    implements 004's pipeline.port.OutcomeSource (active once the container started)
│   ├── PublicEventsConfig           listener container factory (shared, durable, no client id, transacted, error handler)
│   ├── HearingOutcomeListener       @JmsListener on public.event with the fixed subscription and selector
│   ├── EnvelopeReader               TextMessage → ReceivedEvent, or unreadable
│   └── RedeliveryPause              min(2^deliveryCount s, cap) before a rethrow
├── events/persistence/              new: JDBC adapters
│   ├── JdbcIntakeLookup             the one intake read
│   ├── JdbcKeptEventStore           insert ON CONFLICT DO NOTHING, count failures
│   └── JdbcOutcomeTransactions      lock the kept event; slot, row CAS, ownership upsert, roll-up; mark applied
├── config/
│   └── OutcomeEventsProperties      new: bulkresulting.events.*, validated at start-up
└── reused from 004, unchanged       pipeline: CorrelationId (this feature adds its parser), CommandRef,
                                     SharedDayRule, ResultLineIds, HearingQueries, HearingRowSnapshot;
                                     pipeline.port: HearingRows, InflightSlots, BatchRollup, DraftOwners
                                     (JDBC adapters in batch);
                                     cp: HearingReadClient on PipelineHttpClient (share result v2)
src/main/resources/
├── application.yaml                 spring.artemis.*, bulkresulting.events.*, management.health.jms.enabled: false
└── db/migration/V4__outcome_events.sql
src/test/java/uk/gov/hmcts/cp/bulkresulting/
├── events/                          unit tests: CorrelationIdParseTest, OutcomeRulesTest, RejectionMappingTest,
│                                    EventIntakeTest, OutcomeEventApplierTest, ApplicationFailureCounterTest,
│                                    EventSweepTest
├── events/jms/                      EnvelopeReaderTest, HearingOutcomeListenerTest, SubscriptionConstantsTest,
│                                    PublicEventsErrorHandlerTest
├── support/EmbeddedBroker           embedded Artemis over TCP, DLQ, maxDeliveryAttempts 5, probe barrier,
│                                    subscription queue pre-created as each environment provisions it
└── integration/                     OutcomeEventsIT, SharedReadIT, OutcomeResilienceIT, OutcomeConcurrencyIT,
                                     OutcomePrivacyIT, MigrationV4IT (see Test approach)
src/test/resources/events/           synthetic envelopes for the six events, in the shapes hearing sends
build.gradle                         spring-boot-starter-artemis; artemis-jakarta-server (test); javax.jms excluded
docker-compose.yml                   an Artemis broker for local runs (5 deliveries, dead-letter address)
```

**Structure decision**: a new `events` package beside `search` and 004's `pipeline` and `batch`
packages, with its adapters in sub-packages, following the ports-and-adapters split of the existing
code. The integration tests start the embedded broker with the subscription queue already created
and publish probe events until one is consumed before any assertion, so the "dropped" assertions
are meaningful.

## Test approach

Levels: **U** unit (no Spring), **W** WireMock for the 207 read, **B** Testcontainers PostgreSQL
plus the embedded broker, **J** joint with another slice's code. Integration tests use more than one
application context on one database and broker where they say "two instances". Each scenario is
seeded by writing the hearing row as 004 (and, where named, 006) writes it, per 004's row contract.

| Scenario | Class | Level |
|---|---|---|
| FR-012 table, every row (SC-001): status, failure code, slot freed, ownership record; correlation id on all six events | `RejectionMappingTest`, `OutcomeRulesTest`; `OutcomeEventsIT` | U, B |
| US1 sc 1: share success with an empty payload; SUCCESS, slot freed, in-flight count down; `shared_by` the batch's `created_by` and `shared_at` the kept event's `received_at`, unchanged by a second success | `OutcomeEventsIT` | B |
| US1 sc 1 and 4: after SUCCESS, and after SHARED_ELSEWHERE, 002's search does not list the hearing while the hearing stub still reports the day unshared (stale read model) | `OutcomeEventsIT` | B, J (002's search, after 002's rule, Open points) |
| US1 sc 2 and 4: hearing stub reports the day unshared; an older batch's row ends SUCCESS (late success) or SHARED_ELSEWHERE while a newer batch's row for the same hearing and day is a terminal failure (TECHNICAL_FAILURE, VALIDATION_FAILED) or NOT_TAKEN: 002's search does not list the hearing | `OutcomeEventsIT` | B, J (002's search, after 002's rule, Open points) |
| US1 sc 2: late success on UNCONFIRMED, parked, NOT_SHARED and each failure status, from an earlier attempt's kept share id; batch recomputed (COMPLETED, PARTIAL, FAILED); `shared_by` the batch's `created_by` and `shared_at` the kept event's `received_at`, replacing a SHARED_ELSEWHERE row's; a lost late success writes neither | `OutcomeRulesTest`; `JdbcOutcomeTransactionsIT`; `OutcomeEventsIT` | U, B |
| US1 sc 3: batch 1's late success after batch 2 took the hearing and reused the same slot number; batch 2's row, slot and count untouched | `OutcomeConcurrencyIT` | B |
| US1 sc 4 and 5: 207 read, this batch's lines only; this batch's mixed with another batch's (SUCCESS, `shared_by` the submitter, whatever sharer this batch's line names or none, and `shared_at` the start of the latest shared date of this batch's lines, Europe/London, also when another sharer's line is later, on a conflict-pending park and a re-recorded answer); another batch's or a clerk's only (SHARED_ELSEWHERE, sharer and date); 401, 403; 400, 404, 409, 415; timeout, reset, 408, 429, 5xx, unreadable 2xx; no shared line (lagging read): park; every `read_targets` offence but one shared, with this batch's lines (partly shared): park, never SUCCESS | `SharedReadIT` | W |
| Late success only for a share that may have been sent: a share rolled back as not sent (id removed by 004) and then a forged success with its id: APPLIED `COMMAND_NOT_SENT`, row unchanged; a share left possibly sent by a lost rollback, then the row given up: its success makes the row SUCCESS | `OutcomeRulesTest`; `OutcomeEventsIT` | U, B |
| Outcome source: `active()` false before the listener starts and with `BULK_EVENTS_ENABLED=false`, true once it has started; 004's dispatch gate claims nothing until then; a test adapter feeding `ReceivedEvent`s to the same intake gives the same rows as the JMS adapter | `SubscriptionOutcomeSourceTest`; `OutcomeEventsIT` | U, B, J (004's gate) |
| US1 sc 6: 207 on a resumed row and on a CONFLICT_PENDING park; 207 and VERSION "102" for one share in both orders; 207 on a final row: no read (WireMock journal empty) | `OutcomeRulesTest`; `SharedReadIT` | U, W |
| US1 sc 7, US3 sc 6: early event waits `AWAITING_COMMAND`, uncounted, then applies when the row records the command; APPLIED with no change when the row goes final first | `OutcomeEventsIT` | B |
| US2 sc 1: VALIDATION_FAILED, draft untouched (no hearing command in the WireMock journal) | `OutcomeEventsIT` | B |
| US2 sc 2 to 4: STATE "201", "202", "206", share-results-failed; VERSION "101", "102" park; unrecognised pair TECHNICAL_FAILURE with type and code; unstorable type or code TECHNICAL_FAILURE without them; non-string code MALFORMED_PAYLOAD | `RejectionMappingTest`; `OutcomeEventsIT` | U, B |
| US2 sc 5 and 6: the label as two users see it through 002's search after the outcome, then after a clerk's newer draft (draft read stubbed) | `OutcomeEventsIT` | B, J (002's search) |
| US3 sc 1 and 2: save confirmed, ownership record written; two defendants confirmed in turn, the second's attendance next | `OutcomeEventsIT` | B |
| US3 sc 3: late answer on an expired-wait UNCONFIRMED row with no slot: IN_PROGRESS, due, no slot, first UNCONFIRMED time kept | `OutcomeRulesTest`; `OutcomeEventsIT` | U, B |
| Confirmation of a save sent after one not-sent rollback (`attempts` 1), applied 20 minutes after (b) while UNCONFIRMED and before the give-up: `attempts` 0 and `step_started_at` NULL, and the next claim sends the first attendance (not TECHNICAL_FAILURE) | `OutcomeRulesTest`; `OutcomeConcurrencyIT` | U, J (004's worker) |
| US3 sc 4, SC-008: worker paused after its pre-send check, answer applied, worker resumed (the repeat goes out once, its call result loses); worker paused before the check (nothing sent) | `OutcomeConcurrencyIT` | J (004's worker, WireMock journal) |
| US1 sc 6, SC-008: a resumed attempt's worker paused after its pre-send check (attendance, then share); the earlier attempt's share success applied, and in a second run its STATE "207" parking the row; worker released inside the send window: exactly that one request in the WireMock journal, no further command, the worker's write loses, the row changes once, and the answer the request draws (stubbed 207 or attendance-updated) changes nothing | `OutcomeConcurrencyIT` | J (004's worker, 006's resume as written per the row contract, WireMock journal) |
| US3 sc 5: save answered draft-saved and VERSION "101" in both orders; NOT_SHARED plus late draft-saved writes the ownership record and leaves the row | `OutcomeRulesTest`; `OutcomeEventsIT` | U, B |
| US4 sc 1 to 3: redelivery, dead-letter replay, two successes for one share, subscriber stopped and restarted with events published meanwhile | `OutcomeResilienceIT` | B |
| US4 sc 4: final or parked row, every other answer: APPLIED, no change | `OutcomeRulesTest` | U |
| US4 sc 5: see below | `OutcomeConcurrencyIT` | B, J (006) |
| US4 sc 6 and 7, SC-003: the termination points below; failure count across a restart (ERROR exactly at the fifth, one WARN line); two instances | `OutcomeResilienceIT` | B |
| US5 sc 1 and 2, SC-005: no, ordinary and unknown-batch bulk correlation ids; REFUSED batch, other hearing, other day: nothing stored, no INFO line, statement counter 0 or 1 | `EventIntakeTest`; `OutcomeEventsIT` | U, B |
| US5 sc 3: unreadable message dead-lettered after 5 deliveries; captured log lines carry `CPPNAME` and class names only | `PublicEventsErrorHandlerTest`; `OutcomeResilienceIT` | U, B |
| US6 sc 1 to 3: PARTIAL counts (5 with 1 NOT_TAKEN); one UNCONFIRMED keeps IN_PROGRESS; FAILED to COMPLETED on a late success; REFUSED batch dropped at intake | `OutcomeEventsIT` | B |
| Edge: MALFORMED_PAYLOAD, PAYLOAD_MISMATCH (hearing id, day, defendant), NOT_AN_ANSWER | `OutcomeRulesTest`; `OutcomeEventsIT` | U, B |
| Sweep fairness: more than one run's worth of waiting events, then an applicable one: applied in the next run | `EventSweepTest`; `OutcomeResilienceIT` | U, B |
| 207 read claim: two instances, one event (one read in the WireMock journal); instance stopped during the read: the claim expires, the event is applied once | `OutcomeResilienceIT` | B, W |
| First rollout: subscription queue provisioned, every instance stopped, events published, instances started: the backlog drains and applies once | `OutcomeResilienceIT` | B |
| SC-007: fixtures with names, ids, reasons, validator messages, offence titles, a long or free-text `rulesEvaluated`; every stored column, failure detail and captured log line asserted (defendant id only in the three matching columns) | `OutcomePrivacyIT` | B |
| Migration: V4 over V3 with rows present; V1 to V4 from empty, then a VALIDATION_FAILED outcome and a confirmed-save ownership write; the previous release's queries run against V4 | `MigrationV4IT` | B |
| SC-002: three batches of 100 during the busy hour | performance test, outside the build | |

**Termination points** (named fault-injection cases in `OutcomeResilienceIT`, each by stopping the
application context at a hook): before the receipt commits (nothing stored, redelivered); after
the receipt commits and before acknowledgement (stored once, redelivery acknowledged with no
effect, applied once); during application before commit, and after the 207 read before the
recording commit (RECEIVED, nothing counted, row, slot, ownership record and batch unchanged, then
applied once); just after the application commits (no redelivery or sweep repeats an effect);
after a failed application rolls back and before the count is written (not counted, retried).

**Test 35** (`OutcomeConcurrencyIT`): 004's poller and workers run against WireMock while events
are delivered and the hearing rows are changed as 006 writes them (expired-wait UNCONFIRMED,
resume, give-up) per 004's row contract and in 006's lock order (give-up: batch, slot, row, roll-up;
UNCONFIRMED move: slot, row), on one batch, with two instances, plus one row whose give-up races its
share success with no hold-back (either may win; it ends SUCCESS); asserts no lost change,
no deadlock, counts equal to the rows, and an answer for defendant 1 judged while the row moved to
defendant 2 leaves the row unchanged. The same run with 006's own job is 006's joint test.

## As built

Decisions taken while building, and where the build differs from the wording above. Each is in
tasks.md against the task that made it.

- **Draft ownership** (user decision: decided 19 Dec 2026, confirmed 22 Dec 2026 with the activation condition). Recorded only once hearing's draft-saved confirms bulk's
  own save (rule 9). This feature is the only writer of `bulk_draft_owner`; 004's resume claim and
  006 read it. A save applied whose draft-saved never arrives records nothing: the row goes
  UNCONFIRMED (006) and stays hidden from bulk search while its draft is unrecorded (fail closed). No
  looser "version and line ids match" rule is added.
- **An earlier attempt's late draft-saved records ownership and confirms the resent save** (21 Dec
  2026, replacing the same day's "records no ownership"). That rule assumed a later attempt's read
  rewrites `version_read`; none does: a resumed attempt keeps `version_read` and `read_targets` and a
  save never confirmed is resent at the same version (006, decided 21 Dec 2026). So `version_read` + 1
  names the earlier save's draft, and recording nothing left a row whose resend hearing refused (VERSION
  101) parked and hidden although bulk wrote the draft. It is judged as the current attempt's
  draft-saved would be; a row still at its resent save, waiting or parked CONFLICT_PENDING by that
  resend's 101 or 102, is confirmed (step DRAFT_SAVED); any other park stays. Only attempt 1 counts as
  an earlier attempt (006 resumes at most once). Trade-off accepted: after a clerk's later save the
  unparked row may send attendance before its share is refused 102 and parks again; ownership stays
  correct and `first_unconfirmed_at` is kept. data-model rules 9 and 10, FR-014, FR-015 and US4 sc 4 say so.
- **A late success clears `shared_by` and `shared_at`** (decided 21 Dec 2026; superseded on 22 Dec
  2026, next entry). A late success on a SHARED_ELSEWHERE row makes it SUCCESS with no sharer and no
  shared time (data-model's row updated).
- **A SUCCESS records who shared the hearing and when** (Sachin, technical decision, 22 Dec 2026, superseding the 21 Dec 2026
  rule above). A share success, in time or late,
  writes the batch's `created_by` and the kept event's `received_at`; a late success over
  SHARED_ELSEWHERE replaces that row's sharer and time rather than clearing them. A SUCCESS from a
  STATE "207" read or 004's read step is settled by the next entry. Existing SUCCESS rows are not
  backfilled. A late success over SHARED_ELSEWHERE
  replaces the other sharer with the submitter, keeping no record of the earlier one. data-model's row
  and outcome tables say so.
- **A SUCCESS from a read records the submitter and this batch's own shared day** (Sachin, technical decision, 22 Dec 2026; settles
  the two points the entry above left open). On both read paths (STATE "207" through
  `SharedReadOutcome`, and 004's read step through `ReadDecision.Succeeded` and
  `HearingRows.finishSuccess`) `shared_by` is the batch's `created_by`, as for a share success: never
  the sharer a line names and never empty. It is read from the row's batch in the row's one
  compare-and-set (the settle's parameter from the row's batch; `finalMove`'s update by a subquery on
  `bulk_resulting`). `shared_at` is the start (Europe/London) of the latest shared date among this
  batch's own shared target lines, not a later date of another sharer's line. SHARED_ELSEWHERE keeps the
  first shared line's sharer and the latest date of every shared line. `SharedDayRule.Shared` no longer
  carries an own-line sharer; `successSharedOn()` returns the own-line latest date.
- **The public roll-up entry `OutcomeRollup`** (`batch`). 004's `BatchRollup` stays package-private
  and unchanged; `OutcomeRollup` locks the batch, then the row's slot (through `BatchLocks`, the same
  SQL and order as 004's `finalMove`), and after the caller's compare-and-set frees the slot and rolls
  the batch up by 004's rule, unbounded (the applying transaction has no claim deadline). 004's send
  path is untouched.
- **The observer default and `OTHER_EVENT`**. `OutcomeEventObserver` has every method of 007's
  hook-calls.md as a no-op default; `NoOpOutcomeEventObserver` is bound by
  `OutcomeEventsDefaultsAutoConfiguration` under `@ConditionalOnMissingBean`, so 007's bean replaces
  it. `messageReceived` is told a bounded name: one of the six, else `EventIntake.OTHER_EVENT`
  (`other`), as 007's tag expects.
- **The read claim is taken in its own short transaction, after judging** (a deviation from the
  wording of STATE "207" above, where the judging transaction takes it). `applyOnce` judges, writes
  nothing and returns `NEEDS_READ`; `claimForRead` then claims in a short transaction of its own, only
  while the event is RECEIVED and due (no live claim, back-off or wait). The effect the plan wants is kept: no
  transaction spans the read, one read per claim, and the recording re-judges the row as it then
  stands, only while the event still holds that claim's token. The claim also needs the row still to
  need the read (not final, not parked ALL_TARGETS_SHARED_PENDING); when the row settled after judging,
  no claim is taken and the applier judges the event again (`ROW_FINAL`), with no read and nothing counted.
- **The receipt is kept in its own short transaction** (it was an auto-committed insert), so the
  `BEFORE_RECEIPT_COMMIT` point exists; an event kept in ERROR has its row and batch read in that
  transaction for its log line, and only such an event.
- **The `TerminationPoints` port**, with a no-op default (`NoOpTerminationPoints`, bound under
  `@ConditionalOnMissingBean`), names six points: `BEFORE_RECEIPT_COMMIT`,
  `AFTER_RECEIPT_BEFORE_ACKNOWLEDGEMENT`, `DURING_APPLICATION`, `AFTER_SHARED_READ`,
  `AFTER_APPLICATION_COMMIT` and `BEFORE_FAILURE_COUNT`. Production binds the no-op; only
  `OutcomeResilienceIT` supplies a bean, which stops the instance at the named point. A seventh,
  `BEFORE_RECORDING_COMPARE_AND_SET` (a STATE "207" recording's row read, its compare-and-set not yet
  made), is a pause point for tests only: `SharedReadIT` pauses there to move the row and show the
  recording lose its compare-and-set and record again with the same answer.
- **The read-claim start-up check**. `OutcomeEventsConfiguration.requireReadClaim` refuses start-up
  unless `bulkresulting.events.read-claim` exceeds 004's connect plus read timeout, so a claim outlasts
  one read.
- **Logging** (FR-010, FR-025). Each outcome is logged once, after its transaction commits, by
  `OutcomeLogLine`: `Kept event applied` or `Kept event waiting` at INFO, `Kept event in ERROR` at WARN
  (at receipt, from the rules, or `FAILED_REPEATEDLY` at the limit). The MDC holds `eventName`,
  `eventId`, `bulkId` (or `batchRef` alone where it is withheld), `hearingId`, `step`, `attempt`,
  `commandRef`, `fromStatus`, `toStatus`, `failureCode`, and `hearingErrorType` and `hearingErrorCode`
  only for a mapped pair. `commandRef` (004 FR-043; 004 has not built a `CommandRef` type, so its form is
  built here) is written only where it differs from the correlation id as received: an attendance
  (the defendant replaced by its position among the defendants read) or any command of a withheld
  batch. For a save or share of a batch whose bulkId is shown it would be the correlation id as
  received, which FR-025 forbids, so that line carries its parts instead. The message interpolates the
  event's name and the kept event's bounded reason, as before; the in-ERROR text is one constant,
  `OutcomeLogLine.IN_ERROR`, for both stores. The applier's own `counted as failed` line stays WARN
  below the limit and is INFO once the count makes the event ERROR, so an event ending ERROR has one
  WARN line, the store's, which names it (FR-010). A count that finds the event no longer RECEIVED
  (`KeptEventStore.SETTLED`) is logged at INFO as `Kept event failure not counted, the event is already
  settled`, as one another application holds (`NOT_COUNTED`) is, never as counted. An event kept in ERROR at receipt has its row and
  batch read by a second statement in the receipt's transaction; if that read fails the receipt rolls
  back and the broker redelivers (fail closed, accepted). The logged `toStatus` of a confirmation is
  worked out in Java (UNCONFIRMED becomes IN_PROGRESS) beside the same rule in the confirmation's SQL;
  the confirmations do not return the status written. `JdbcOutcomeTransactionsIT` pins the two
  copies together: a save and an attendance confirmed on an UNCONFIRMED row log `toStatus`
  IN_PROGRESS, equal to the status stored, and the waiting, ownership, late-success and
  shared-elsewhere lines each have their level, message and statuses pinned. `Decision.Error` is built by no rule at
  application today (events reach ERROR at receipt or by the failure count), and its arm is kept for
  the exhaustive switch and pinned by `JdbcOutcomeTransactionsIT`.
- **The bounded applier** (21 Dec 2026, PR review). `EventIntake` hands a kept event with no receipt
  error to `ApplierWorkers` once its receipt has committed, and returns, so the listener thread
  acknowledges without waiting on the application or its STATE "207" read. The workers are
  `applier-parallelism` threads (default 4) over a bounded queue of `applier-queue-capacity`
  (`BULK_EVENTS_APPLIER_QUEUE_CAPACITY`, default 1000, ≥ 1). A hand-off they refuse (queue full, or
  stopping) leaves the event RECEIVED and due for the sweep, with one WARN a minute naming the event
  only (DEBUG between); an application that throws is logged at WARN with the event name and the
  exception's class name only. The sweep runs on its own one-thread scheduler beside the workers, so an
  instance runs up to `applier-parallelism` + 1 applications at once. Events for one row may now be
  applied in parallel and in any order; `FOR UPDATE SKIP LOCKED`, the row's compare-and-set and
  re-judging already cover that, and no ordering is added. On shutdown the workers, a `SmartLifecycle`
  one phase below the JMS listener registry, stop after the listener: they take no more, drop the
  applications still queued (logging how many at INFO, counts only) and wait only for those under way, for
  up to 004's connect plus read timeout plus 10 s, while the data source and the HTTP client are still
  there; anything not applied stays RECEIVED for the sweep. Application lag (publication to the application's
  commit) is now distinct from intake lag (publication to the receipt, what `messageReceived` is told):
  it adds the queue wait, and the sweep interval for an event the workers refused.
- **Final review fixes** (21 Dec 2026, PR review; tasks.md T025).
  - *The sweep's own scheduler.* With `spring.threads.virtual.enabled`, Boot's `SimpleAsyncTaskScheduler`
    runs every fixed-delay `@Scheduled` task on its one scheduler thread, one after another (checked
    against Spring Framework 7.1.0 and Boot 4.1.2), so a sweep held in STATE "207" reads held back 004's
    pipeline poller. The sweep is scheduled on `outcomeEventSweepScheduler`, a one-thread
    `ThreadPoolTaskScheduler` declared `defaultCandidate = false`, so Boot's scheduler stays in place
    and the poller's scheduling is unchanged. Its stop interrupts a sweep under way, which ends before its
    next event.
  - *A failing event does not end the sweep.* The sweep catches a `RuntimeException` per event and logs it
    at WARN with the event name and the exception's class name only, as the intake's hand-off does; the
    events after it are still applied. An `Error` is not caught.
  - *The failure count commits whatever its log line reads.* The count's statement returns the row's
    facts as stored; `read_targets` is parsed for the line only after the commit, and a value that cannot
    be read leaves the targets out of the line (WARN, class name only) instead of rolling the count back.
    The count is run again by `TransientLockRetry` like the other transactions.
  - *The tokenless count is fenced by due state.* With no claim token the count matches only an event
    still due (`next_apply_at <= now()`), as a tokenless application locks only a due event: it counts
    the caller's own rolled-back failure or an expired claim, never a live claim, nor a wait or back-off
    another application wrote since (no double count, no overwritten wait). The token branch is unchanged.
  - *The receipt is bounded.* The receipt's transaction sets the lock and idle bounds too; a receipt
    waiting on another's uncommitted receipt of the same key fails at `lock_timeout` and is thrown to the
    listener, so the message is redelivered. It is not retried.
  - *An interrupted 207 read is not an answer.* The applier checks the interrupt before the claim and
    straight after the read: interrupted, it takes no claim or does not record the read's answer (which the
    HTTP client gives as `Unavailable`); the event stays RECEIVED, the claim expires for the sweep, and
    nothing is counted. 004's `PipelineQueryHttp` still logs that read as a dependency failure; it is
    004's shared client and is left as it is.
  - *The connection pool* is set explicitly: `spring.datasource.hikari.maximum-pool-size`
    (`BULK_DB_MAX_POOL_SIZE`, default 20; Hikari's own default is 10), for 004's 10 pipeline workers,
    005's 4 applier workers, its sweep and listener, and the requests. `connection-timeout` stays at
    Hikari's 30 s.
- **Open question for 007**: `finalChange` is told in the applying transaction before the roll-up,
  which may still fail and roll that transaction back (the roll-up failure cases show it), so a bean
  that records on the call would count a change that never committed. 007's bean either defers its
  work to after commit (a transaction synchronisation) or the call moves after the roll-up; not
  decided here, and nothing of 007 is built.
- **`BulkJourneyIT` runs with `bulkresulting.pipeline.dispatch=unguarded`** until 006 supplies the
  expired-wait pair (`on` refuses start-up while 004's default pair is in place); it waits for this
  feature's outcome source to be active before the first poll, the half of `on`'s guard 005 owns. Once
  006 lands, switch it to `on`.
- **US2 sc 6 waits on 002's merge**. 002's T038 binds `JdbcBulkDraftVersions` in production and
  deletes `NoBulkDraftVersions`, on 002's branch (`dev/002-draft-ownership`, PR #39); until that
  merges, `main`'s search hides every draft. This branch's label checks use hearings with no draft.
  The scenario is asserted end to end by 002's `OwnershipSearchJourneyIT` (002 T045): this feature's
  listener applies hearing's correlated draft-saved for the save bulk sent and writes
  `bulk_draft_owner`, then the production search lists the hearing labelled for users A and B once
  its share failed, hides it after a clerk's newer draft, and keeps it hidden when the draft-saved is
  not correlated to bulk's save.
- **quickstart.md checked against the built behaviour** (T024): the local compose stack has no broker
  (run one of your own), the event body is given inline (there is no fixture file), the tests wait for
  the subscription to be active (there is no probe barrier), and the expected log line is named.

## Open points

- **Migration owner for the ownership table and VALIDATION_FAILED** (settled). Both are created by
  004's **V3**, their one owner, with the table as [data-model.md](data-model.md) shows it
  (`hearing_id`, `hearing_day`, `version_written >= 1`, `bulk_id`, and no foreign key to the
  batch, because the record outlives the batch detail it names). 003's V2 leaves them out and 002
  ships no migration. V4 widens nothing.
- **Search after a shared outcome** (settled in 002's plan, Hiding step 3). A hearing is hidden for
  a day when **any** retained bulk row for that hearing and day is SUCCESS or SHARED_ELSEWHERE,
  whichever batch it is in and whatever the newer rows say; the latest-attempt ordering of FR-013
  is kept for the failure label only. 005's joint tests (Test approach) assert it with the hearing
  stub reporting the day unshared, including an older row's late SUCCESS or SHARED_ELSEWHERE under
  a newer terminal failure or NOT_TAKEN row.
- **SC-008, US1 sc 6, US3 sc 4 and SC-007 wording** (settled): the spec now reads them against the
  send boundary (Decisions) and FR-008.
- **ALL_TARGETS_SHARED_PENDING end** (settled): a park this feature makes ends SUCCESS or
  SHARED_ELSEWHERE; 006 gives up on one whose lines it cannot attribute as SHARED_ELSEWHERE with
  reason UNATTRIBUTED (dashboard only, no alert, no label), never NOT_SHARED. A late success still
  turns it SUCCESS.
- **Partly shared day**: a 207 read that shows only some of `read_targets`' offences shared parks
  the row rather than settling it, on the reading that hearing refuses a 207 only when every
  offence of bulk's share is shared, so the read lags. To confirm against hearing's projection in
  the build (one share projected in one transaction or not).
- **Production broker access**: the service needs a broker user with the role that may create and
  consume a shared durable subscription on `public.event`, and its credentials in Key Vault for the
  CSI driver, in each environment. Platform work, not settled; required before the listener is
  enabled in an environment (`BULK_EVENTS_ENABLED` stays `false` until then).
- **Broker configuration in each environment**: the subscription queue provisioned with the selector
  (Decisions), 5 deliveries, then a dead-letter queue the service's runbook can replay from.
- **Design differences to raise** (already in the spec's Assumptions, apart from the last two): no
  `payload` column on kept events; the first and last UNCONFIRMED times on the hearing row; a
  lagging 207 read parks the row rather than settling it as SHARED_ELSEWHERE; the kept event keyed
  on event id and name rather than event id alone; an event waiting `AWAITING_COMMAND` has no limit
  of its own and waits until the row records the command or goes final (before 006 lands, a row
  whose answer never comes may never go final).
- **Access rule** on `hearing.get-share-result-v2` must admit the bulk submitter (cross-team).
- **Lock and idle bounds, no statement timeout** (decided 21 Dec 2026). Each of 005's transactions
  (the receipt included, from the final review fixes) sets `lock_timeout` (2 s) and `idle_in_transaction_session_timeout` (10 s) transaction-local,
  in one `set_config` statement run first; a value under 1 ms is refused at start-up, as PostgreSQL
  would read `0ms` as no timeout. Unlike 004's worker, 005 sets no `statement_timeout`: it has no
  claim deadline to keep, its statements are short single-row changes, and the 207 read runs outside
  any transaction. The idle bound frees the batch and slot locks a frozen instance would otherwise hold
  against 004 and 006. A transaction that loses a lock is run again whole (`TransientLockRetry`,
  classified by the SQLSTATE on the cause chain): 40P01 and 40001 up to 3 times, 55P03 at most once,
  after a short jittered pause; an interrupted pause stops with the last failure. Each try builds its
  answer and log line afresh, and the log line and `AFTER_APPLICATION_COMMIT` follow the committed
  try only. The observer calls stay inside the change's transaction, as 007's hook contract requires
  (its meters are buffered until commit and its rows written under a savepoint), so a rolled-back try
  leaves nothing of them. An interrupted application is left RECEIVED for the sweep, not counted.

## Complexity Tracking

| Item | Why needed | Simpler alternative rejected because |
|---|---|---|
| A message listener and an inbox table in a request/response service | Hearing answers commands only through public events; the inbox gives store-before-acknowledge, exactly-once application and a durable failure count without XA | Polling hearing for each step's outcome would multiply query load on hearing and still miss rejections, which exist only as events |
| A read claim on the kept event | The 207 read runs with no transaction open; without a durable, expiring claim a second instance or the sweep repeats the read and its failure log | Holding the row lock across the read would hold a database transaction over a CP call, which the constraints forbid |
