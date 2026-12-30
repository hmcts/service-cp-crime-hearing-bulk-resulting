# service-cp-crime-hearing-bulk-resulting

Bulk resulting for enforcement. Lets a court user find the allocated magistrates' enforcement
hearings (business types `ENF` / `ENF_AUTO`) at their court and, in later features, result a batch
of them in one action. Every call it makes to the Common Platform (CP) context APIs is made **as
the user**: the `CJSCPPUID` header set by the IDAM gateway is passed through unchanged.

Feature 001-hearing-search is built and on `main`; `002-search-alignment` phases 1 to 9 (User
Story 5 and the ownership reader included) change it and are on `main` (PR #39, `c361563`). `GET /hearings` takes a court's OU code and one hearing date, any date past or
future with no range restriction (only a missing or malformed date is 400 `INVALID_FILTER`), with an optional
courtroom, session and business type (a code outside the bulk business types, the rota business
types reference data flags `bulkResulting`, read as the user and held 5 minutes, is 400
`BUSINESS_TYPE_NOT_ALLOWED`; reference data flagging none is 502). A missing or non-UUID `CJSCPPUID` is 401 before any other check. It
does not check the user's court placements. It resolves the OU code to the court centre id and
courtroom names through reference data, searches listing's range search for allocated hearings of
each bulk business type with that date as both `startDate` and `endDate`, drops multi-day hearings,
checks share state through hearing `get.hearings` once per courtroom, hides hearings in flight in a
bulk batch or already shared by bulk for that date, reads each remaining hearing's draft fresh
(`get-draft-result-v2`), lists a hearing whose draft is the version bulk recorded writing
(`bulk_draft_owner`, written only by 005 on hearing's correlated draft-saved; labelled if its latest
attempt failed) and hides every other draft, then decides from one read-only batch snapshot what is hidden, the
"failed to share" label (the latest batch's attempt, five failure statuses) and the caller's
in-flight count. Rows carry their business type; labelled rows come first by the displayed
defendant's surname, then courtroom groups by surname; 100 per page (fixed). Account numbers come
from progression for the page shown. `GET /config` returns `maxBatchSize` (100) only.

Not built yet, each a separate feature specified and planned before any of its code lands, in
order: the rest of `002-search-alignment` (User Story 5's gate and the SC-003 run, T042), the rest of
`004-hearing-pipeline` (save draft, attendance and share through the existing hearing commands, as the
submitter, are on `main` through PR #32; the resumed-attempt ownership check, the cap and fairness
tests and polish are on its branch, PR #40; dispatch `off` by default; `on` needs both 006's expired-wait
pair and 005's outcome source (`BULK_EVENTS_ENABLED=true`), or start-up refuses it, and then opens only while
that source is active) and `007-observability`
(readiness, privacy-safe telemetry, alerts that page only when an engineer must act at once, and a
runbook). `006-reconcile` (waits, give-ups and unconfirmed hearings) is built, T001 to T057: on `main`
through PRs #43, #44, #46, #49, #52 and #54, with Phase 9 on `dev/006-polish` (PR #55). Batch reads also admit the existing usersgroups group
"Second Line Support" for support. `003-batch-submit` (`POST /batches`, the batch reads, the
REFUSED batch status and the template check mode setting; open: T057, an informational run) and
`005-outcome-events` (outcomes from the shared durable event subscription, behind one outcome
source port) are on `main`. AEC
next-hearing slot booking, with the recovery of a submit that died while reserving, is
`008-aec-slot-booking`, being specified.
The purge of old batch data is a later increment, once the batch data retention period is
decided. The user
interface is a bulk resulting component of the
existing hearing user interface; it consumes this service and is not specified here.

## Programme
Crime Common Platform (CPP) — Modern by Default (MbD)
Organisation: HMCTS / Ministry of Justice — Team: resulting-domain-team (CODEOWNERS)
Jira: epic CHD-2035 / CRA-390; each feature's stories are named in its spec and in the
constitution's Increments

## Stack
- Spring Boot 4.1, Java 25, **Gradle — never Maven**
- Package: `uk.gov.hmcts.cp.bulkresulting`
- Context path `/bulkresulting`; port 4550
- Postgres + Flyway; Caffeine; Spring `RestClient` for the CP context APIs
- Tests: JUnit 5, Testcontainers (Postgres), WireMock (CP context APIs)
- Auth: `cp-auth-rules-filter` 1.0.7 (Drools rules under `acl/*.drl`) plus an `ActionHeaderFilter`
  that sets `CPP-ACTION` from the request path; `CJSCPPUID` is required on every business request
- Provenance: derived from the `hmcts/service-hmcts-crime-springboot-template` crime Spring Boot
  template. **Never scaffold from scratch and never use Spring Initializr** — the estate
  conventions are inherited from the template.

## Key Documentation
| Document | Location |
|---|---|
| **Design (authoritative)** | Confluence: [Bulk resulting for enforcement: solution design](https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203). This repo carries **no** design narrative: link the page, do not copy or summarise it |
| Constitution | `.specify/memory/constitution.md` |
| Feature 001 | `specs/001-hearing-search/` — spec, plan, data model, contracts, quickstart, tasks and checklist |
| Features 002 to 008 | `specs/<NNN>-<slug>/` — spec, plan, data model, contracts, quickstart and tasks for 002 to 006; 007 specified and planned, tasks next on its own branch; 008 being specified (spec only) |
| REST contract | `hmcts/api-cp-crime-hearing-bulk-resulting` — the OpenAPI document and the generated Spring interfaces (`uk.gov.hmcts.cp.bulkresulting.openapi.api` / `.model`) |

## Contract Rule
The REST contract is owned by `hmcts/api-cp-crime-hearing-bulk-resulting`. This service consumes
the published artefact through the `apiSpec` Gradle configuration and **implements the generated
interfaces**; it never hand-writes a controller signature or a model that the contract defines. A
contract change is made in the api repo first, released, and then picked up here. Release builds
reject draft `X.Y.Z-<sha>` api versions (`./gradlew validateApiSpecVersions`).

The CP context APIs it calls (usersgroups, listing, hearing, progression) are **consumed, never
redefined**: their request and response shapes are modelled only as far as this service reads
them, and a change to them is a cross-team event. Compliance with these contracts is
checked against the spec after implementation.

## Scope Rule
Constitution Principle X. Built: `001-hearing-search`, on `main`; `002-search-alignment` phases 1
to 9, on `main` (PR #39, `c361563`); `003-batch-submit` T001 to T087 except T057 (open), on `main`
(PR #37, `35705e2`); `005-outcome-events` T001 to T026, on `main` (PR #35 and #38);
`004-hearing-pipeline` T001 to T047: T001 to T036 and T041 to T043 on `main` through PR #32, T037 to
T040 and T044 to T047 on `dev/004-remaining` (PR #40) (dispatch `off` by default; `on` needs 006's
expired-wait pair and 005's outcome source enabled, or start-up refuses it); `006-reconcile` T001 to T057,
on `main` through PRs #43, #44, #46, #49, #52 and #54, with Phase 9 on `dev/006-polish` (PR #55).
Still open on built features: 002's User Story 5 gate and T042, 003's T057, 004's PR #40. Next, in order, each a separate feature with its own `specs/<NNN>-<slug>/` folder:
`007-observability`, `008-aec-slot-booking`. None of their
behaviour is built ahead of its spec. The batch tables are read only until `003-batch-submit`; from
then on each feature writes only what its spec names. AEC next-hearing slot booking is feature
`008-aec-slot-booking` (constitution 1.2.0); its courtscheduler calls are the one system-user
exception in Principle V. Specs 002 to 007 keep their "deferred to a later AEC slice" lines; 008
states what of them it supersedes.

Court consistency is checked server-side at submit (Principle VI): every hearing must be at the
batch's court centre, on the batch's hearing date and in a session of a bulk business type, as the
CP context APIs report it. The user's own court placements are not checked. Out of scope
throughout: any change to the CP context services themselves, any route that acts as a system user
on a user's request, and the user interface.

## Public Repository
This repository is **public** (constitution Principle IX). Never commit internal hostnames, keys,
connection strings, tokens, credentials, people's names or email addresses, personal data or
production hearing data. Jira issues may be cited by key or link and Confluence pages by title or
link; those links are the only hostnames allowed. Never cite a local file or private note outside
this repo. Environment-specific values are environment-variable placeholders (for example
`CP_BASE_URL`). Test fixtures are synthetic.

People are never named in committed files. Credit a decision by role: high-level architecture
(service boundaries, the choice of mechanism, such as acting as the submitter through hearing
commands, the draft-ownership model and its writer, the batch store as source of truth, the
in-flight cap and slots, reconcile on one instance, contract and API versioning) as `TA decision,
<date>`; a detailed technical decision (timeouts, defaults, retries, wording, test approach,
specific limits) as `dev team decision, <date>`; a business decision of the product owner
(retention, scope, what users see) as `PO decision, <date>`; analysis from the business analyst
as `BA`. Never write `user decision`.

## Deployment
- **CI/CD**: GitHub Actions → **ADO Pipeline 460** → ACR → deployed with the shared
  **`springboot-app`** Helm chart.
- **Secrets** come from **Azure Key Vault via the CSI driver, with workload identity** — the
  datasource credentials and the App Insights connection string. No static key, no committed
  connection string, no secret in a Helm value or an environment default.
- The CP context APIs are reached at `CP_BASE_URL`, always with the caller's `CJSCPPUID`.
- The deployment wiring (Helm values, identity, network policy) lives in the sibling
  infrastructure repos, not here.

## Build & Test
```bash
./gradlew build              # Compile + the full test suite + PMD + Checkstyle (main and test
                             # sources for both) + the JaCoCo coverage gate
./gradlew test               # The whole suite: unit and *IT alike; the Testcontainers suites
                             # need Docker only when those tests are in the selection
./gradlew checkstyleMain checkstyleTest   # Checkstyle alone (google_checks, maxWarnings 0)
./gradlew pmdMain pmdTest    # PMD alone; src/test uses .github/pmd-test-ruleset.xml
./gradlew jacocoTestReport check          # The order CI uses: the report is written before the
                             # coverage gate reads it (0.88 line / 0.85 branch)
./gradlew bootRun            # Run locally
```

The toolchain is JDK 25. `docker compose up -d` starts the local stack (Postgres and WireMock
standing in for the CP context APIs).

## Repository Conventions
- Conventional Commits; no tool or assistant attribution in commits, PRs, comments or docs.
- TDD red-run convention per `specs/*/tasks.md`: a test task lands its compile-safe seams so the
  recorded red run is a failing assertion, never a compile error; the paired implementation task
  quotes the green run.
- No wildcard imports. British English in docs, comments and log messages.
- A defendant shown on a search row is the **displayed defendant**: the first defendant of the
  first case, in the order listing returns them.
- Never run two concurrent committers in this repo.

## Setup

<!-- SPECKIT START -->
Features, in order (constitution 1.2.0, Increments):
1. `001-hearing-search` — specified and implemented, on `main` (`specs/001-hearing-search/`:
   `spec.md`, `plan.md`, `data-model.md`, `contracts/`, `quickstart.md`, `tasks.md`,
   `checklists/`).
2. `002-search-alignment` — align hearing search with the design: any hearing date, past or
   future, with no range restriction, hide drafted hearings other than bulk's own, failed hearings first. Tasked; phases 1 to 9 built and
   on `main` (PR #39, `c361563`): the ownership reader is bound in production
   (ownership evidence: hearing's correlated draft-saved, applied by 005; TA decision: decided
   19 Dec 2026, confirmed 22 Dec 2026. Bound once 005, the only writer, was on `main`: dev team decision,
   23 Dec 2026; `OwnershipSearchJourneyIT` runs 005's writer into the production search).
   Open: User Story 5's gate (reference data's bulk flag released and set in every environment), T042 (the SC-003 run).
3. `003-batch-submit` — submit a batch: validate, take the hearings, hand over. Tasked; T001 to
   T087 done and on `main` (PR #37, `35705e2`), except T057: `POST /batches` with the request, court
   consistency (FR-007 to FR-011) and template (FR-012 to FR-018) checks and their reads as the
   submitter, the take, the batch reads and one summary per submit. `BULK_SUBMIT_ENABLED` may be set
   true in an environment now that it is on `main` (T037's final gate is done); its default stays
   false. Built against api 0.4.0 (T058, FR-035 and SC-006 closed). Open: T057 (the informational
   p95 run on STE-42, once #37 is deployed there).
4. `004-hearing-pipeline` — per-hearing pipeline: save draft, attendance, share, as the submitter.
   Tasked; T001 to T047 built: T001 to T036 and T041 to T043 on `main` through PR #32
   (`dev/CRA-477`), T037 to T040 and T044 to T047 on `dev/004-remaining` (PR #40), on Flyway V3. Every 2 s an instance's poller claims due rows from the batch store
   (`FOR UPDATE SKIP LOCKED`, up to 10 workers, at most `BULK_INFLIGHT_MAX_HEARINGS` hearings in
   flight through numbered slots, rows already holding a slot first) and each run does one step,
   as the submitter: the read (`get.hearing`, the shared day through
   `get-share-result-v2`, eligibility, `get-draft-result-v2`), the save
   (`save-draft-result-v2` at the day's last version + 1, the lines built from the stored template
   and reference data's notepad parse), one attendance per defendant, then the share. A command is
   committed on the row as sent before it is sent, fenced by compare-and-set and a processing
   deadline, and its outcome comes from 005; failures that may pass back off (5, 10, 20, 40 s,
   then 2 min, within 15 min), the rest end the row in a final status with its slot released and
   the batch rolled up. A template pass fails batches with broken links before they take a slot.
   Dispatch is `off` by default; with 006 built its expired-wait beans are always in place, so `on`
   starts, and opens only while 005's outcome source is active (without 006's pair `on` is refused at
   start-up); `unguarded` is for local runs and tests only. Settings: README, "Pipeline, outcome event and reconcile settings";
   local run: `specs/004-hearing-pipeline/quickstart.md` against the `docker/wiremock` stubs
   (`PipelineQuickstartIT`).
5. `005-outcome-events` — learn each step's outcome from hearing's public events. Tasked; T001 to
   T026 built and on `main` (PR #35 and #38); US2 sc 6 is asserted by 002's
   `OwnershipSearchJourneyIT`, on `main` with PR #39. Its one open item, `BulkJourneyIT` on dispatch `on`,
   is closed by 006 (T054).
6. `006-reconcile` — reconcile: waits, give-up and unconfirmed hearings. Tasked; T001 to T057 built
   on `main` through PRs #43, #44, #46, #49, #52 and #54, with Phase 9 on `dev/006-polish` (PR #55): 004's
   expired-wait pair replaced (repeat or move to UNCONFIRMED), runs one at a time under a lease on the database clock that settle,
   resume or give up UNCONFIRMED hearings and check unverified give-ups, and the orphaned-slot free
   (the slot taken `FOR UPDATE SKIP LOCKED`, so a slot whose lock is held is carried forward to the
   next run); a failed run's `job run finished` line carries its `sqlState` (the SQLSTATE, `unknown`
   or `none`).
   Settings: README, "Pipeline, outcome event and reconcile settings"; local run:
   `specs/006-reconcile/quickstart.md` (`ReconcileQuickstartIT`).
7. `007-observability` — observability, alerting and operability. Specified and planned; next:
   `/speckit-tasks`.
8. `008-aec-slot-booking` — AEC next-hearing slot booking: AECB submit with its session, the
   batch's bulk reservation (LPT-2770) in a background reserve step, and release. Being specified.

Flyway: V1 on `main`; V2 = 003 (with the REFUSED batch status and the template check mode), V3 = 004
(also the draft-ownership record and the VALIDATION_FAILED row status), V4 = 005, V5 = 006,
V6 = 007 (`V6__operational_telemetry.sql`); 002 ships no migration and depends on V3.
Telemetry seam: each slice owns hook ports with defaults and imports no 007 type; 007 supplies
the beans.

AEC next-hearing slot booking is `008-aec-slot-booking`. The purge of old batch data is a later increment, after
007, once the batch data retention period is decided. Each feature is specified under `specs/<NNN>-<slug>/` before any of its code lands; `/speckit-plan` and
`/speckit-tasks` follow on the feature's own branch. The Spec Kit scripts resolve the active
feature from `SPECIFY_FEATURE_DIRECTORY` if set, then from `.specify/feature.json` (rewritten by
`/speckit-specify` for each new feature), and only then from the branch name's numeric prefix.
Specs are written against the Confluence page "Bulk resulting for enforcement: solution design";
the design wins where they differ.
<!-- SPECKIT END -->
