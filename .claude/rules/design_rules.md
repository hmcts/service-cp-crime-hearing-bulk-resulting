# Architecture & Domain Rules

This service is a **contract-first REST application**. Its surface is the API defined in
`hmcts/api-cp-crime-hearing-bulk-resulting` (context path `/bulkresulting`) plus Spring Boot
Actuator. Feature 001-hearing-search provides `GET /hearings` and `GET /config`. The later
features, each with its own spec, are listed in order in the constitution's Increments
(`002-search-alignment` to `007-observability`); AEC next-hearing slot booking is deferred until
its requirements are final. The authoritative design is the Confluence page "Bulk resulting for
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

## Hearing Search Rules (feature 001)

- **Identity first.** A request without `CJSCPPUID` is refused before any downstream call. Every CP
  call carries that value unchanged. There is no system-user fallback.
- **No placement check.** The user's court placements are not checked (constitution Principle VI).
  The OU code is resolved to its court centre id and courtroom names through reference data, as
  the user.
- **What is searched.** Allocated magistrates' enforcement hearings — business types `ENF` and
  `ENF_AUTO` — at the requested court on the requested hearing date, which must be from today to
  today plus the search window (`bulkresulting.search.search-window-days`, 28) inclusive,
  Europe/London (otherwise 400
  `HEARING_DATE_OUT_OF_RANGE`). Listing's range search is called with that date as both
  `startDate` and `endDate`.
- **Share state.** Checked through hearing `get.hearings` once per (hearing date, courtroom), not
  once per hearing.
- **Own batch state.** Hearings in flight in a bulk batch (`bulk_inflight`) are hidden; hearings
  whose last bulk share failed are flagged "failed to share" (from `bulk_resulting` /
  `bulk_resulting_hearing`).
- **Account number.** Added from progression only for the rows on the page being returned.
- **Shape.** Rows grouped by hearing date and courtroom, 100 per page. The defendant shown on a row
  is the **displayed defendant**: the first defendant of the first case, in the order listing
  returns them.
- **Config.** `GET /config` returns `maxBatchSize` (100) only, from static configuration. Contract
  0.2.0 dropped `searchWindowDays` from it; the search window is a server-side setting and is not
  published.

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
- AEC next-hearing slot booking, deferred until its requirements are final: session picking,
  courtscheduler reservations, slot release, a system user for them, and partial-versus-whole
  submit.
- A check of the user's court placements (constitution Principle VI).
- Any change to the CP context services themselves, or a redefinition of their APIs.
- Any route that acts as a system user on a user's request.
- The user interface: a bulk resulting component of the existing hearing user interface consumes
  this service and is not specified here.
