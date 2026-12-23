# Architecture & Domain Rules

This service is a **contract-first REST application**. Its surface is the API defined in
`hmcts/api-cp-crime-hearing-bulk-resulting` (context path `/bulkresulting`) plus Spring Boot
Actuator. Feature 001-hearing-search provides `GET /hearings` and `GET /config`. The later
features, each with its own spec, are listed in order in the constitution's Increments
(`002-search-alignment` to `008-aec-slot-booking`); AEC next-hearing slot booking is
`008-aec-slot-booking`. The authoritative design is the Confluence page "Bulk resulting for
enforcement: solution design"
(https://hmcts.atlassian.net/wiki/spaces/CRA/pages/390956203); specs restate the rules they need.

## Request Architecture (ports and adapters)

```
HTTP request (CJSCPPUID set by the IDAM gateway)
   │
   ▼
cp-auth-rules-filter + ActionHeaderFilter   CPP-ACTION from the path; Drools rules in acl/*.drl
   ▼
Controller                                  implements the generated interface; maps generated
   │                                        models <-> application records ONLY
   ▼
HearingSearchService                        application core — the use case, no I/O of its own
   ├─▶ court centre           «port»       reference data: court centre id and courtroom names
   │                                        for the OU code, as the user
   ├─▶ listed hearings        «port»       listing range search, as the user
   ├─▶ share state            «port»       hearing get.hearings per (date, courtroom), as the user
   ├─▶ batch state            «port»       own tables: in-flight and failed-to-share hearings
   └─▶ account numbers        «port»       progression, for the page shown only, as the user
```

- **Controller:** implements the generated interface, validates nothing the contract already
  validates, maps to and from application records, and returns. NO business logic. NO downstream
  calls.
- **Application core:** orchestrates against **ports only**. It MUST NOT import HTTP client, JDBC,
  Spring Web or generated contract types. It is unit-testable with plain mocks and no Spring
  context.
- **Ports:** Java interfaces owned by the application package. Adapters implement them and live in
  their own packages. If swapping an adapter forces a service edit, the port is wrong — fix the
  port.
- **Adapters:** one per CP context API, each a `RestClient` with timeouts, passing the caller's
  `CJSCPPUID` through; one persistence adapter over the batch tables.

NEVER put business logic in a controller or a filter.
NEVER call a repository or an HTTP client from a controller.
NEVER let a generated contract type cross into the application core.

### Package structure

```
uk.gov.hmcts.cp.bulkresulting
├── api/           controllers implementing the generated interfaces; problem-detail advice
├── application/   use cases and port interfaces
├── domain/        records and enums
├── adapter/
│   ├── referencedata/ court centre id and courtroom names for an OU code
│   ├── listing/      hearing range search
│   ├── hearing/      get.hearings share state
│   └── progression/  account number
├── persistence/   repositories over bulk_resulting, bulk_resulting_hearing, bulk_inflight;
│                  Flyway in db/migration
├── security/      ActionHeaderFilter and identity helpers
└── config/        typed @ConfigurationProperties, RestClient and cache configuration
```

The plan for each feature fixes the real class names. Each package's `package-info.java` states its
responsibility and what it may depend on; keep them true as code lands.

## Hearing Search Rules (feature 001, as changed by 002-search-alignment)

- **Identity first.** A missing or non-UUID `CJSCPPUID` is 401 before any parameter check or
  downstream call (`CallerIdentityInterceptor`). Every CP call carries that value unchanged. There
  is no system-user fallback.
- **Order of checks** (FR-006): identity (401), parameters (400 `INVALID_FILTER`), hearing date,
  business type, courtroom at the court (400 `INVALID_FILTER`).
- **No placement check.** The user's court placements are not checked (constitution Principle VI).
  The OU code is resolved to its court centre id and courtroom names through reference data, as
  the user.
- **What is searched.** Allocated hearings of the bulk business types (the `BulkBusinessTypes`
  port: the rota business types reference data flags `bulkResulting`, read as the user with
  `bulkResulting=true`, held 5 minutes in one shared entry; none flagged is 502) at
  the requested court on the requested hearing date, which may be any date, past or future, with
  no range restriction (only a missing or malformed date is 400 `INVALID_FILTER`, before any CP
  call; `HEARING_DATE_OUT_OF_RANGE` is retired and no request produces it). A given business type outside the set is
  400 `BUSINESS_TYPE_NOT_ALLOWED`. Listing's range search is called once per type with that date
  as both `startDate` and `endDate`; a missing or non-integer total is 502, a total at the cap or
  a `pageCount` above 1 is 422 `TOO_MANY_RESULTS`.
- **Share state.** Checked through hearing `get.hearings` once per (hearing date, courtroom), not
  once per hearing.
- **Hiding**, each hearing counted under the first reason: 001's rules; in flight in any batch
  (PENDING, IN_PROGRESS, UNCONFIRMED); shared by bulk for the searched date (SUCCESS,
  SHARED_ELSEWHERE); a draft that is not bulk's own, read fresh through `get-draft-result-v2` for
  every hearing left, never cached. Bulk's own draft is the version `bulk_draft_owner` holds for
  (hearing, searched date), read inside the snapshot; that hearing is listed (labelled if its latest
  attempt failed) and every other draft hides its hearing. Only 005 writes the record, on hearing's
  correlated draft-saved for a save bulk sent (decided 23 Dec 2026). A failed draft read fails the whole search. The counts are logged, never the date or a user id.
- **Snapshot.** After the draft reads, one read-only `REPEATABLE READ` transaction decides what is
  hidden, labelled and counted, bulk's own draft versions and the caller's `inFlightCount`.
- **Label.** "Failed to share" when the latest attempt (latest batch by `created_at`, then the
  higher `bulk_id`, NOT_TAKEN ignored) is DRAFT_IN_PROGRESS, CONFLICT, VALIDATION_FAILED,
  TECHNICAL_FAILURE or NOT_SHARED.
- **Account number.** Added from progression only for the rows on the page being returned.
- **Shape.** Labelled rows first, by the displayed defendant's sort name (surname, or organisation
  name), then the rest by courtroom name and sort name; groups split by courtroom and where the
  labelled rows end; 100 rows per page, labelled rows counted in them. Every row carries its
  business type. The defendant shown on a row is the **displayed defendant**: the first defendant
  of the first case, in the order listing returns them.
- **Config.** `GET /config` returns `maxBatchSize` (100) only, from static configuration.

## Court Consistency at Submit (constitution Principle VI; from 003-batch-submit)

- A batch is for one court centre and one hearing date.
- Before any hearing of a submit is taken, every hearing is read back as the submitter and must be
  at the batch's court centre and on the batch's hearing date (as hearing records them), and in a
  session of a bulk business type (as listing records it). Any failure refuses the whole submit,
  and no hearing is taken.
- These facts are never taken from the request, and the user's court placements are never checked.
- The court and date of an AEC next-hearing session are not covered here: AEC slot booking is
  deferred.

## Failure Handling

- **NO swallowed exceptions, ever.** No empty catch, no `catch (Exception e) { log.debug(...); }`,
  no returning an empty list or a "success" object from a catch block.
- A CP context API that refuses the user (401 or 403) → **403** `DEPENDENCY_ACCESS_DENIED`; one that
  cannot be reached, times out or answers 408, 429, 503 or 504 after the named retries → **503**; one
  that answers with any other error status or an unreadable body → **502** problem detail. A partial page is never returned as if complete.
- Problem details carry bounded codes; never exception text, stack traces or a downstream body.
- One `@ControllerAdvice` does the mapping.

## Persistence

- Flyway — never Liquibase. Migrations are additive and forward-only: nothing is dropped or renamed
  and no data deleted, apart from replacing a check or index with a wider one that admits every value
  the old one admitted, which the feature's spec states (constitution Principle VIII).
- The batch tables are this service's own. They are read only until `003-batch-submit`; from then
  on each feature writes only what its spec names.
- Hearing and defendant data from the CP APIs is **never persisted** beyond what a spec names.
- No database triggers, apart from 006's pre-commit run-cutoff check in `V5__reconcile.sql` (two
  deferred constraint triggers, FR-006), justified in `specs/006-reconcile/plan.md`, Complexity
  Tracking.

## Privacy and Logging

- Every log line of a request carries the service's own `requestId` (MDC). The caller's
  `CPPCLIENTCORRELATIONID` is forwarded on CP calls and never logged (constitution Principle VII).
- **Never** log defendant names, dates of birth, case URNs or account numbers, at any level, in any
  profile; never put them in a metric label or span attribute; never log a request or response
  body.
- A dependency failure is logged once with the dependency name, HTTP status and elapsed time.

## Out of Scope — do not build here

- Anything of a later feature before its spec exists: the features in the constitution's
  Increments (`002-search-alignment`, `003-batch-submit`, `004-hearing-pipeline`,
  `005-outcome-events`, `006-reconcile`, `007-observability`).
- AEC next-hearing slot booking in any feature other than `008-aec-slot-booking`.
- A check of the user's court placements (constitution Principle VI).
- Any change to the CP context services themselves, or a redefinition of their APIs.
- Any route that acts as a system user on a user's request, other than the three courtscheduler
  calls of constitution Principle V (008: session read, bulk reservation, release).
- The user interface: a bulk resulting component of the existing hearing user interface consumes
  this service and is not specified here.
