<!--
SYNC IMPACT REPORT
==================
Version change: 1.1.7 → 1.2.0 (MINOR) on 2026-12-14, after 1.1.6 → 1.1.7
(PATCH) on 2026-12-08, after 1.1.5 → 1.1.6
(PATCH) on 2026-12-03, 1.1.4 → 1.1.5,
1.1.3 → 1.1.4,
1.1.2 → 1.1.3 and 1.1.1 → 1.1.2 (all PATCH) the same day, 1.1.0 → 1.1.1
(PATCH) and 1.0.0 → 1.1.0 (MINOR), both on 2026-12-02.

1.2.0: AEC next-hearing slot booking is no longer deferred; it is feature
008-aec-slot-booking, which proposes this amendment. Principle V gains one
named exception: the service's own system user calls courtscheduler for
exactly three operations (the session read at submit, the bulk reservation
and release), because courtscheduler admits only system users to them. Every
other rule of Principle V stands: hearing commands still carry the user, or
on a path with no inbound request the stored submitter; the bulk role is
still checked at submit; and who asked for each reservation is traceable
from the batch store, not logged (Principle VII). Principle I adds courtscheduler to the consumed CP APIs. Principle X
replaces the deferral with feature 008 and narrows "out of scope
throughout" accordingly. Technology Stack (outbound HTTP) and Increments
updated. MINOR, not MAJOR: a narrow, named carve-out that invalidates no
existing practice; nothing on main or in specs 002 to 007 calls
courtscheduler. Follow-up (Governance step 3): /speckit-analyze re-run on
002 to 007. Templates: CLAUDE.md ✅ updated (version, scope, feature
list); .claude/rules/design_rules.md, workflow.md, technical-rules.md ✅
updated (scope, system-user exception); .claude/agents/code-reviewer.md,
spec-validator.md, software-engineer.md ✅ updated (same).

1.1.7: wording only. The business confirmed (2026-12-07,
hmcts/service-cp-crime-hearing-bulk-resulting#19) that a search accepts any
hearing date, past or future, with no range restriction; 400
HEARING_DATE_OUT_OF_RANGE is retired for search. Technology Stack
(Configuration) and Increments (002) reworded to match 002's FR-002; the
1.1.2 note below is superseded on future dates. No principle changed; 003's
submit date check is not affected by this bump. Templates: CLAUDE.md ✅
updated (version).

1.1.6: Principles IV and V worded for paths with no inbound request (the
pipeline, event handling, reconcile), as 004-hearing-pipeline proposed and
005 and 006 rely on: such a path acts as the batch's stored submitter and
records a failure on the hearing row. Principle IV names the status mapping
001's code and 002's and 003's plans apply (408, 429, 503 and 504 after the
retries, a connect failure or a timeout → 503; 500, 502 and every other
error status, or an unreadable body → 502) and RFC 9457. Technology Stack:
V6 (007) holds `bulk_operational_event`, `bulk_job_status` and the nullable
`bulk_resulting.first_started_at`, as granted. Increments: the purge
increment also covers recorded operational events. No practice on main is
invalidated. Templates: .claude/agents/*.md ✅ updated (403
DEPENDENCY_ACCESS_DENIED, RFC 9457); CLAUDE.md ✅ updated (version).

1.1.5: Technology Stack only, recording what the planned increments add:
the Flyway migrations V2 (003), V3 (004), V4 (005), V5 (006) and V6 (007;
002 adds none and reads 004's V3), the REFUSED batch status (003) and the
template check mode setting (003). No principle changed; Principle VII
unchanged in meaning (007 logs no date a user typed into a search, which
the principle already allows). Templates: CLAUDE.md ✅ updated (feature
summary, Key Documentation, SPECKIT block).

1.1.4: Principle IX allows Jira keys and links and Confluence page links (still no
other internal hostnames, credentials, names, personal or production data); the
preamble and Governance name the Confluence design page; references to design
section and open-question numbers replaced by self-contained wording. No rule changed.

1.1.3: Technology Stack: `GET /config` returns `maxBatchSize` only; no search window.

1.1.2 bump rationale: PATCH, wording only. The design dropped the search
look-back (any past hearing date may be searched; no setting replaces
`searchWindowDays`). Increments (002) and the Technology Stack follow-up
TODO reworded to match; no principle changed.

1.1.1 bump rationale: PATCH. Each change records practice the code on main
or the specified increments already follow, or clarifies wording; none
invalidates existing practice or adds a principle.

Modified principles (1.1.1):
  I    Contract First: the consumed Common Platform interfaces named in
       full (reference data, and hearing's public events, added).
  IV   Explicit Failure: a CP context API that refuses the user (401 or
       403) → 403 DEPENDENCY_ACCESS_DENIED, as 001 specified and main
       implements (proposed by 003-batch-submit, used by 002 to 006).
  VII  Privacy in Telemetry: log lines carry the service's own request id;
       the caller's correlation header is forwarded, never logged; one
       hearing date, not a date range (007-observability).
  VIII Estate Conventions: what "additive" allows (a widened check or
       index may replace the old one, as 002 and 003 state).
  X    Scope: the AEC deferral covers the RESERVING state and the recovery
       of a submit that died while reserving.

Modified sections (1.1.1):
  - Increments: each increment's stories; 006 retitled (the recovery of a
    dead submit moves to the AEC slice); the purge of old batch data named
    as a later increment, after 007, once the batch data retention period is
    decided.
  - Development Workflow & Quality Gates: the Principle IV reviewer check
    names 403/502/503.

Templates requiring updates (1.1.1):
  - CLAUDE.md                                 ✅ updated (stories, Key
                                                 Documentation, SPECKIT block).
  - .claude/rules/design_rules.md, technical-rules.md, workflow.md
                                              ✅ updated (the 403 mapping;
                                                 the log context; additive
                                                 migrations).
  - .claude/agents/*.md                       ✅ updated in 1.1.6 (403
                                                 DEPENDENCY_ACCESS_DENIED;
                                                 RFC 9457).
  - README.md, .claude/workflows/phase-gate.js
                                              ⚠ pending, as for 1.1.0 below;
                                                 to clear before
                                                 002-search-alignment is
                                                 implemented.

1.1.0 bump rationale: MINOR. Principle VI is replaced and Principle X is
materially expanded. The retired rule (a check of the user's court
placements) had already been removed from the code on main before this
amendment, so no existing practice is invalidated; the replacement governs
the submit, which is not yet built. By the MAJOR test in Governance
("invalidates existing practice") the change is therefore MINOR.

Modified principles (1.1.0):
  VI  Court Boundary Enforced Server-Side
      → Court Consistency of a Batch (retired and replaced)
  X   Scope — Search Now, Later Slices as Separate Features
      → Scope — Specified Increments, AEC Slot Booking Deferred

Modified sections (1.1.0):
  - Preamble: the increments after 001 named; AEC slot booking deferred;
    the user interface named as the consumer.
  - Technology Stack & Deployment › Increments: 001 on main; 002 to 007
    listed in order; AEC slot booking deferred.
  - Development Workflow & Quality Gates: the reviewer check for
    Principle VI is now court consistency at submit; the Principle X check
    names AEC slot-booking code.

Added sections: none.
Removed sections: none.

Templates requiring updates (1.1.0):
  - .specify/templates/*.md                   ✅ compatible - no change (no
                                                 principle is named in them).
  - CLAUDE.md                                 ✅ updated (feature summary,
                                                 Scope Rule, SPECKIT block).
  - .claude/rules/workflow.md, design_rules.md, technical-rules.md
                                              ✅ updated (court-consistency
                                                 gate; scope).
  - .claude/agents/*.md                       ✅ updated where they named the
                                                 court boundary or search-only
                                                 scope.
  - README.md                                 ⚠ pending: "How the search
                                                 works" step 1 still describes
                                                 the retired placement check.
  - .claude/workflows/phase-gate.js           ⚠ pending: two review prompts
                                                 still ask for court-boundary
                                                 checks.

Follow-up TODOs:
  - specs/001-hearing-search/spec.md FR-001 and User Story 3 scenario 1
    describe the retired placement check; left unchanged as the record of
    what 001 specified. Specs 002 to 007 are written against 1.1.0, and
    1.1.1 records what they rely on.
  - Technology Stack names main's three batch tables and, since 1.1.5,
    the planned migrations V2 to V6; a feature whose migration changes
    from its plan amends that line (PATCH) as it lands.
  - Done in 1.2.0: Principles V and X amended for the AEC slice's
    courtscheduler calls as the service's own system user.
-->

# service-cp-crime-hearing-bulk-resulting Constitution

This service provides **bulk resulting for enforcement**. It lets a court user
find the allocated magistrates' enforcement hearings (business types `ENF` and
`ENF_AUTO`) at their court and, in later features, result a batch of them in
one action. It owns no hearing, case or defendant data: everything it shows
comes from the Common Platform (CP) context APIs, which it calls **as the
user**. It keeps only its own batch state.

Feature 001-hearing-search was the first increment: `GET /hearings` and
`GET /config`, now on `main`. The next increments are separate features,
listed in order under Increments: search alignment, batch submit
(`POST /batches`), the per-hearing pipeline (save draft, attendance and
share through the existing hearing commands, as the submitter), outcome
events, reconcile, and observability, then AEC next-hearing slot booking
(feature 008). The user interface is a bulk
resulting component of the existing hearing user interface; it consumes
this service's contract and is not specified here. The authoritative design
is the Confluence page "Bulk resulting for enforcement: solution design"
(https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203).

## Core Principles

### I. Contract First (NON-NEGOTIABLE)

The REST contract is owned by `hmcts/api-cp-crime-hearing-bulk-resulting`. Its
OpenAPI document generates the Spring interfaces and models
(`uk.gov.hmcts.cp.bulkresulting.openapi.api` / `.model`) that this service
consumes through the `apiSpec` Gradle configuration.

- Controllers **implement the generated interfaces**. A hand-written
  controller signature, request or response model that duplicates the
  contract is forbidden; generated code is never edited.
- A contract change is made in the api repo first, reviewed and released
  there, and then picked up here by a version bump.
- Release builds reject draft `X.Y.Z-<sha>` api versions
  (`./gradlew validateApiSpecVersions`).
- The CP context APIs this service calls (usersgroups, reference data,
  listing, hearing, progression and, from feature 008, courtscheduler) and the hearing public events it
  consumes are **consumed, never redefined**. Their responses and payloads
  are read into records that model only the fields this service reads; a
  change to them is a cross-team event, not a spec.
- Generated models stay at the boundary: the controller maps them to and from
  application records.

**Rationale**: the user interface and this service are built against the same
published contract. A model duplicated here drifts silently; a generated
interface fails the build when the contract moves.

### II. Test-Driven Development (NON-NEGOTIABLE)

Red → Green → Refactor for every behaviour change, without exception.

1. Write the failing test first. It MUST run and fail for the *correct* reason
   — the assertion, not a missing class or a compile error.
2. Write the minimum production code to make it pass.
3. Refactor with the test still green.

Because "it really did fail first" cannot be proved from a commit graph, the
evidence is a convention that a reviewer can audit:

- Test tasks precede implementation tasks in every task list, and each test
  task is closed before the implementation task it guards is opened. A test
  task lands its compile-safe seams so that the recorded red run is a failing
  assertion, never a compile error.
- Each task's commit narrative records the observed red run before the green
  run — the failing assertion, quoted.
- Reviewers reject implementation commits whose tests could not have failed
  first: assertions that are tautologically true, tests that assert only that
  no exception was thrown, coverage added in the same breath as the code with
  no red run recorded.
- Test naming: `{ClassName}Test` for unit tests, `{ClassName}IT` for
  integration tests; methods `{action}_{scenario}_should_{expectation}`.
- **Coverage ratchet**: the JaCoCo gate is LINE ≥ 0.88 / BRANCH ≥ 0.85, with
  `Application` and `config/**` excluded. Thresholds only go up; they are
  never lowered to make a build pass.

The `qa` reviewer agent gates on that convention. Production code arriving
without an accompanying failing-then-passing test is a FAIL, not a style
comment.

Exempt: pure mechanical refactors (rename, move, extract with no behaviour
change), formatting, and comment-only edits.

**Rationale**: a test written after the code encodes what the code does; a
test written from the spec encodes what it should do. Only the second
protects the behaviour.

### III. SOLID with Ports and Adapters (NON-NEGOTIABLE)

- The application core orchestrates against **port interfaces** it owns. It
  MUST NOT import HTTP-client, JDBC, Spring Web or generated contract types,
  and it is unit-testable with plain mocks and no Spring context.
- Each CP context API is an adapter behind a port; the batch tables are a
  persistence adapter behind a port. If swapping an adapter forces a change to
  the core, the port is wrong — fix the port.
- Controllers and filters hold no business logic and call no repository or
  HTTP client directly.
- Constructor injection only, `private final` fields; Java records for values;
  enums for bounded value sets; switch expressions for exhaustive routing.
- Single responsibility per class; methods do one thing (target ≤ 20 lines,
  hard limit 40).

**Rationale**: later features add a pipeline that writes through the same CP
APIs. Clean ports let that pipeline reuse the adapters and let every rule be
tested without the network.

### IV. Explicit Failure — Nothing Is Ever Swallowed (NON-NEGOTIABLE)

- No empty catch, no catch-log-and-continue, no `return null` or empty
  collection from a catch block, no success value returned on failure. Catch
  only to classify and rethrow.
- A **CP dependency failure becomes a problem detail**: a CP context API
  that refuses the user (401 or 403) → **403** `DEPENDENCY_ACCESS_DENIED`;
  408, 429, 503 or 504 still received after the retries a spec names, a
  connect failure or a timeout → **503**; 500, 502 and any other error
  status, or an unreadable body → **502**. Never a 500, never an empty
  result, never a partial page presented as complete.
- On a path with no request to answer (the pipeline, event handling,
  reconcile), a failure is recorded on the batch's hearing row as a bounded
  status and code, or as a later due time within a bounded retry budget, and
  logged; it is never dropped. The 403/502/503 mapping applies to request
  paths.
- An empty, successful answer from a dependency (no hearings listed) is
  distinct from a failure and is returned as such.
- One `@ControllerAdvice` maps exceptions to RFC 9457 problem details with
  bounded codes. Exception text, stack traces and downstream bodies never
  reach a response.
- Every `RestClient` has connect and read timeouts. Retries only where a spec
  names them, bounded, and never on a non-idempotent call.

**Rationale**: a court user who sees an empty list because a dependency
failed will conclude there is nothing to result. Failure must be visible to
the caller and to support.

### V. Acting as the User (NON-NEGOTIABLE)

- The `CJSCPPUID` header is set by the IDAM gateway and is **required** on
  every business request. A request without it is refused before any
  downstream call.
- Every call to a CP context API carries the inbound `CJSCPPUID` **unchanged**.
  There is **no system-user fallback** on a user request, and no
  service-held credential substitutes for the user.
- A path with no inbound request (the pipeline, event handling, reconcile)
  acts as the batch's submitter: every CP call carries the submitter's id
  stored on the batch at submit, unchanged; there is no system user.
- Authorisation is by `cp-auth-rules-filter` (Drools rules in `acl/*.drl`),
  with `ActionHeaderFilter` setting `CPP-ACTION` from the request path. Each
  endpoint's action mapping is pinned by a test.
- Later features that write (save draft, attendance, share) do so through the
  existing hearing commands, as the user, under the same rule.
- **The one exception: courtscheduler slot calls (feature 008).** The
  service's own system user, a member of courtscheduler's `SYSTEM_USERS`,
  makes exactly three courtscheduler calls: the session read at submit, the
  bulk reservation of a batch's next-hearing slots, and the release of a
  booking id. Courtscheduler admits only system users to them. Nothing else
  uses that identity: no hearing, listing, progression, reference data or
  usersgroups call, and no fallback when a user call fails. The person's
  bulk role is checked at submit before any of these calls, and who asked
  for each reservation and release is traceable from the batch store (its
  stored submitter), never by a user id in a log line (Principle VII). A
  refusal of the system user (401 or 403) is the service's own fault: 502
  at submit, a technical failure in the background, never 403 to the user.
  The share-time slot check is made by hearing, not by this service.

**Rationale**: CP context services apply their own permissions to the user.
Acting as the user keeps those checks in force and the audit trail truthful.

### VI. Court Consistency of a Batch (NON-NEGOTIABLE)

A batch is for one court centre and one hearing date. Every hearing in it
MUST belong to that court centre and date, and the service proves it on the
server; the user's own court placements are not checked.

- Before any hearing of a submit is taken, the service MUST check, as the
  submitter, that every hearing in the request is:
  - at the batch's court centre, as hearing records it;
  - on the batch's hearing date, as hearing records it; and
  - in a session of a bulk business type: listed by listing for that court
    and date under one of the bulk business types (`ENF` and `ENF_AUTO`
    today; the list comes from reference data).
- These facts are read from the CP context APIs, never taken from the
  request or from the search that produced the selection. A cached value is
  used only where a spec names the cache, and within its bounded expiry.
- If any hearing fails a check, the whole submit is refused and no hearing
  is taken. A failure to read the facts is a dependency failure under
  Principle IV, never a pass.
- The user's court placements are **not** checked, at search or at submit:
  there is no placement lookup and no refusal because the user is not placed
  at the court. Who may use the service is decided by authorisation
  (Principle V), and each CP context service applies its own permissions to
  the user. The court boundary of 1.0.0 was retired on 28 Nov 2026; a placement check returns only by amending this principle.
- The court and date of an AEC next-hearing session are outside this
  principle; they belong to the deferred AEC slice (Principle X).

**Rationale**: a batch is resulted with one set of results chosen for one
court's hearings on one date. A hearing from another court, another date or
another kind of session would be resulted with results nobody chose for it,
and a request can name any hearing whatever the user interface shows.
Single-hearing resulting does not check placements on the server, so bulk
resulting does not add a check the rest of the platform lacks.

### VII. Privacy in Telemetry (NON-NEGOTIABLE)

- **No defendant names, dates of birth, case URNs or account numbers** in log
  lines at any level, in any profile, in metric labels or in span attributes.
- No request or response body — this service's or a CP API's — is logged.
- Log lines carry the service's own `requestId` and non-identifying fields
  (court centre id, hearing date, page number, counts, dependency name, HTTP
  status, elapsed time, and the batch, hearing and command references a spec
  names). The caller's `CPPCLIENTCORRELATIONID` is forwarded on CP calls and
  never logged. `CJSCPPUID` appears only in the estate audit trail, never in
  an application log line.
- JSON logging to stdout, unconditionally (`logback.xml`); SLF4J only — no
  `System.out`, `System.err` or `printStackTrace()`.
- Personal data from the CP APIs is never persisted beyond what a spec names.

**Rationale**: logs and traces reach a wider audience than the data's
owners. Identifiers are enough to support the service.

### VIII. Estate Conventions (NON-NEGOTIABLE)

- Derived from `hmcts/service-hmcts-crime-springboot-template`: never
  scaffolded from scratch and never from Spring Initializr. The template's
  `build.gradle` includes, `Dockerfile`, `logback.xml` and workflows are kept
  in its shape.
- **Gradle, never Maven.** Flyway, never Liquibase; migrations forward-only
  and additive: no column or table is dropped or renamed and no data is
  deleted, and a check constraint or index is replaced only by one that
  admits every value the old one admitted (a widening), which the feature's
  spec states.
- No wildcard imports; explicit access modifiers; Checkstyle (`google_checks`,
  `maxWarnings = 0`) and PMD clean on main and test sources.
- Conventional Commits. No tool or assistant attribution in commits, pull
  requests, comments or documentation.
- British English in documentation, comments and log messages.
- A defendant shown on a search row is the **displayed defendant**: the first
  defendant of the first case, in the order listing returns them.

**Rationale**: the estate is supported by teams who move between services.
Shared conventions are what make that possible.

### IX. Public Repository (NON-NEGOTIABLE)

This repository is public. Never commit internal hostnames, keys, tokens,
credentials, connection strings, people's names or email addresses, personal
data or production data. Environment-specific values are environment-variable
placeholders (for example `CP_BASE_URL`). Test fixtures are synthetic. Jira
issues may be cited by key or link, and Confluence pages by title or link
(the design is the page "Bulk resulting for enforcement: solution design");
those links are the only hostnames allowed. The design is referred to, not
copied or summarised here, and nothing cites a local file or private note
outside this repository.

**Rationale**: everything committed is published, permanently.

### X. Scope — Specified Increments

- Feature 001-hearing-search is built: `GET /hearings` and `GET /config`.
- The next increments are separate features, listed in order under
  Increments: `002-search-alignment`, `003-batch-submit`,
  `004-hearing-pipeline`, `005-outcome-events`, `006-reconcile` and
  `007-observability`. Each is specified under `specs/<NNN>-<slug>/` before
  any of its code lands.
- **Nothing is built ahead of its spec.** A change builds only what its own
  feature's spec, and the specs before it, name: no endpoint, table,
  column, migration, listener, scheduled job or CP call of a later feature,
  and no stub that pretends to succeed. The batch tables stay read only
  until `003-batch-submit`; from then on each feature writes only what its
  spec names.
- **AEC next-hearing slot booking is feature `008-aec-slot-booking`.** It
  specifies the AECB submit, the session read, the batch's bulk reservation
  in a background reserve step, slot release, and its system user
  (Principle V). Specs 002 to 007 keep their "deferred to a later AEC slice"
  lines as the record of what they specified; 008 states what of them it
  supersedes. Nothing of 008 is built before its spec, and no AEC behaviour
  lands in an earlier feature.
- The user interface is not specified here. Its consumer is a bulk resulting
  component of the existing hearing user interface, built against the
  published contract (Principle I).
- Out of scope throughout: changes to the CP context services themselves,
  and any route that acts as a system user on a user's request, other than
  the three courtscheduler calls Principle V names.

**Rationale**: small, specified increments keep each change reviewable and
keep unfinished behaviour out of production. Slot booking was held back
until its requirements were final, so that it would not encode guesses that
are costly to undo.

## Technology Stack & Deployment

- **Java**: 25. **Framework**: Spring Boot 4.1. **Build**: Gradle.
- **Package**: `uk.gov.hmcts.cp.bulkresulting`. **Context path**:
  `/bulkresulting`. **Port**: 4550.
- **Contract**: `hmcts/api-cp-crime-hearing-bulk-resulting`, consumed via the
  `apiSpec` Gradle configuration; draft api versions rejected on release.
- **Persistence**: PostgreSQL with Flyway, forward-only and additive
  (Principle VIII). On `main`, V1: `bulk_resulting`, `bulk_resulting_hearing`,
  `bulk_inflight`. Planned, in delivery order: `V2__batch_submit.sql` (003:
  the batch's hearing date, template check mode and `batch_ref`, the REFUSED
  batch status for a submit that took no hearing, the row's
  `next_attempt_at`); `V3__hearing_pipeline.sql` (004: claims and slots,
  `bulk_draft_owner`, the VALIDATION_FAILED row status); `V4__outcome_events.sql`
  (005: `bulk_event_inbox`, unconfirmed times); `V5__reconcile.sql` (006:
  give-up columns, `bulk_job_lock`); `V6__operational_telemetry.sql` (007:
  `bulk_operational_event`, `bulk_job_status`, the nullable
  `bulk_resulting.first_started_at`).
  002 adds no migration and depends on V3. Each feature's `data-model.md`
  holds its DDL.
- **Outbound HTTP**: Spring `RestClient` to the CP context APIs at
  `CP_BASE_URL`, as the user, with connect and read timeouts on every client.
  From feature 008, one separate courtscheduler client acts as the service's
  system user, for the three calls Principle V names only.
- **Caching**: Caffeine, only where a spec names it, bounded in size and
  expiry.
- **Auth**: `cp-auth-rules-filter` 1.0.7 (Drools, `acl/*.drl`) plus
  `ActionHeaderFilter`; `CJSCPPUID` required.
- **Configuration**: `maxBatchSize` 100, typed `@ConfigurationProperties`;
  `GET /config` returns `maxBatchSize` only. There is no search window: one
  hearing date per search, any date, past or future, with no range
  restriction. The template check
  mode, `bulkresulting.template-validation.mode` (`enforce` by default,
  `log-only` or `off`), is recorded on each batch (003).
- **Tests**: JUnit 5, Mockito, AssertJ; Testcontainers (PostgreSQL); WireMock
  for the CP context APIs. `docker compose up -d` starts PostgreSQL and
  WireMock locally.
- **Observability**: JSON logs to stdout; Application Insights by the Java
  agent; OpenTelemetry and Micrometer in process. Readiness does not depend on
  a CP context API.
- **CI/CD**: GitHub Actions → ADO pipeline 460 → ACR → the shared
  `springboot-app` Helm chart. Deployment wiring lives in sibling
  infrastructure repositories.
- **Secrets**: Azure Key Vault via the Secrets Store CSI driver with workload
  identity. No static key, no committed connection string, no secret in a Helm
  value or an environment default.
- **Ownership**: resulting-domain-team (CODEOWNERS).

### Increments

Listed in order. Each feature's spec names its stories and the Confluence
design page it implements.

All under epic CHD-2035 / CRA-390.

- `001-hearing-search` — hearing search: `GET /hearings` and `GET /config`.
  Specified and implemented, on `main` (`specs/001-hearing-search/`).
  Stories CRA-395 and CRA-394 (access). Since its spec, the check of the
  user's court placements has been removed from `main` (Principle VI).
- `002-search-alignment` — align hearing search with the design: any hearing
  date, past or future, with no range restriction, hide drafted hearings,
  failed hearings first. Stories
  CRA-395 and CRA-396.
- `003-batch-submit` — submit a batch: validate, take the hearings, hand
  over; and enable the bulk resulting permission rule once the role exists.
  Stories CRA-397, CRA-398 (submit part) and CRA-394 (the permission rule).
- `004-hearing-pipeline` — the per-hearing pipeline: save draft, attendance,
  share, as the submitter. Stories CRA-398 and CRA-401.
- `005-outcome-events` — learn each step's outcome from hearing's public
  events. Stories CRA-399 and CRA-395 (AC2, the label).
- `006-reconcile` — reconcile: waits, give-up and unconfirmed hearings.
  Story CRA-401.
- `007-observability` — observability, alerting and operability. No story
  (non-functional).
- `008-aec-slot-booking` — AEC next-hearing slot booking: the AECB submit
  with its session, the batch's bulk reservation (Jira LPT-2770, CRA-468)
  in a background reserve step, and release. Story CRA-416 and the AEC parts
  of CRA-397 and CRA-398.
- Retention and purge of old batch data, kept events, draft-ownership
  records and recorded operational events — not in 002 to 007; specified as its own feature, after 007, once
  the batch data retention period is decided. Until it lands, nothing is purged.

## Development Workflow & Quality Gates

- The REST contract MUST be changed in the api repo **before** any code
  change here that depends on it (Principle I).
- Every feature built via Spec Kit lives under `specs/NNN-slug/` containing at
  least `spec.md`, `plan.md` and `tasks.md`. Flow:
  `/speckit-specify → /speckit-plan → /speckit-tasks → /speckit-implement
  → /speckit-analyze`.
- Non-trivial changes flow through `Spec → Write → Code Review → QA →
  Spec-Validate → Fix → Ship`. The reviewer agents (`code-reviewer`, `qa`,
  `spec-validator`) report findings only; they MUST NOT modify code. The
  primary agent or a human applies fixes and re-runs until all three return
  PASS / COMPLIANT. Exempt: markdown-only edits, whitespace/import-only edits,
  and `.claude/rules/*` or `CLAUDE.md` updates.
- Required to run cleanly before merge:
  - `./gradlew build` — compilation, the full test suite, **PMD** (main and
    test), **Checkstyle** (main and test) and the **JaCoCo coverage
    verification**. Every analysis runs in `check`.
  - `./gradlew test` — the whole suite; the Testcontainers suites need Docker
    only when those tests are in the selection.
  - `./gradlew jacocoTestReport check` — the order CI uses, so the coverage
    report exists to be read whichever way the gate goes.
- Pull requests: the description MUST state which principle(s) the change
  touches. Any deviation requires explicit written justification in the PR
  description and MUST be flagged in the plan's "Complexity Tracking" section.
- Reviewers MUST specifically look for: a hand-written model or controller
  duplicating the contract (Principle I); production code with no preceding
  failing test (Principle II); an infrastructure type in the core (Principle
  III); a swallowed exception or a dependency failure not mapped to
  403/502/503 (Principle IV); a CP call without the inbound `CJSCPPUID` or a system-user
  fallback (Principle V); a submit that takes a hearing before the CP context
  APIs show it at the batch's court centre, on its hearing date and in a
  session of a bulk business type, a consistency check that trusts the
  request, or a check of the user's court placements (Principle VI);
  personal data or a body in telemetry (Principle VII); anything internal or
  personal committed (Principle IX); and later-feature code without a spec,
  or AEC slot-booking code while it is deferred (Principle X).

## Governance

This constitution supersedes the informal conventions in `.claude/rules/` and
the template-derived guidance in `CLAUDE.md`. Where this document and those
files disagree, this document wins; they are retained as quick-reference
material and MUST be kept in sync.

The Confluence page "Bulk resulting for enforcement: solution design"
(https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203) is the source of truth for names and behaviour. Specs restate the rules they
need; where a spec and the design differ, the design wins and the difference
is raised with the design owner. This constitution states the principles the
design implies; it does not take decisions the design leaves open. A later
design revision that changes a principle here is adopted by amendment.

**Amendment procedure**:

1. Propose the change in a feature spec under `specs/`.
2. Bump `Version` per semantic versioning:
   - **MAJOR** — a breaking principle change, removal, or redefinition that
     invalidates existing practice.
   - **MINOR** — a new principle, new section, or materially expanded
     guidance.
   - **PATCH** — clarifications, wording, typo fixes, or non-semantic
     refinements.
3. Re-run `/speckit-analyze` on every in-flight feature spec to verify it still
   aligns with the amended principles; update or waive as required.

**Compliance expectations**:

- All PRs MUST honour these principles.
- Deviations MUST be explicitly justified in the PR description and, where
  relevant, in the plan's "Complexity Tracking" table.
- Reviewers MUST block merges that silently violate a NON-NEGOTIABLE principle
  without a written waiver.

**Version**: 1.2.0 | **Ratified**: 2026-11-27 | **Last Amended**: 2026-12-14
