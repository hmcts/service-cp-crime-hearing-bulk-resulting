# Implementation Plan: Submit a batch for bulk resulting

**Branch**: `003-batch-submit` | **Date**: 2026-12-03 | **Spec**: [spec.md](spec.md)

## Summary

Adds `POST /batches`, `GET /batches/{bulkId}` and `GET /batches`, implementing the generated
`BatchesApi` of `api-cp-crime-hearing-bulk-resulting` **0.4.0** (the release that removes
`HEARING_DATE_OUT_OF_RANGE` from `POST /batches` and adds `BATCH_DATA_CORRUPTED` to the batch reads;
the batch endpoints first came in 0.2.0; released 22 Dec 2026 and built against since T058). The submit checks the request, answers a replay, reads the submitter's profile, the
court centre, every hearing, listing and the template's reference data as the submitter, takes the
hearings in one transaction under the in-flight unique index and answers 202 (or 409
`NO_HEARINGS_TAKEN`) without processing anything. The batch reads use the batch store only. Flyway
**V2** adds what the submit writes. User Story 7 (the permission rule) is a rule-file change made
once CRA-394 delivers the role and permission.

**Depends on**: 001 (on `main`); 002 (the `BulkBusinessTypes` port with its 5-minute shared cache,
the listing total rule, `CallerIdentityInterceptor`, and the 0.2.0 move). This feature starts from
`main` once 002's phases 1 to 5 have merged (the port extraction, the 0.2.0 move, the interceptor,
the listing total rule and `BulkBusinessTypes` on its fixed adapter); it does not start from 001
alone, and it does not wait for 002's User Story 5 or phase 7. **Consumed by**: 004 (due
rows, template, clerk profile, attendance, hearing date, `batch_ref`, the template link check), 005
and 006 (columns of V2), 007 (the `TemplateCheckRecorder` and `SubmitObserver` hooks and
`batch_ref`). Nothing of 004 to 007 is needed to build or test this feature.

**FR-010 and User Story 2 scenario 6** are met only once 002's User Story 5 has replaced
`FixedBulkBusinessTypes` with `ReferenceDataBulkBusinessTypes`. Until then the submit inherits 002's
fixed adapter (`ENF`, `ENF_AUTO`); scenario 6 is tested here against the `BulkBusinessTypes` port
with a stubbed set that changes, and the shared 5-minute cache test stays in 002. Promotion beyond
the development test environments needs the reference data adapter (and reference data's filter
live there), as well as User Story 7 and the parity gate below.

## Technical Context

**Language/Version**: Java 25
**Primary Dependencies**: Spring Boot 4.1 (web, validation, JDBC, Flyway, actuator, Micrometer), RestClient on the JDK HTTP client, Caffeine (002's business type cache only), cp-auth-rules-filter 1.0.7
**Storage**: PostgreSQL 15; Flyway `V2__batch_submit.sql` ([data-model.md](data-model.md))
**Testing**: JUnit 5, AssertJ, Mockito; WireMock for the CP APIs; Testcontainers PostgreSQL for the store, the migration and the concurrency suites
**Target Platform**: AKS via the shared `springboot-app` chart; development test environments only until User Story 7 (release restriction)
**Project Type**: web service
**Performance Goals**: SC-001 (100 hearings answered within 10 s at p95): hearing reads at most 10 in flight; one listing call per bulk business type; one result definition call; one notepad call per distinct short code, at most 10 in flight; one transaction for the take; CI bounds one 100-hearing submit at 5 s (`SubmitTimingIT`), the p95 is measured in NFT
**Constraints**: every CP call as the submitter; no hearing taken before every check passes; nothing stored on a refusal; no personal data, user id or prompt value in logs
**Scale/Scope**: up to `maxBatchSize` (100) hearings and one template per submit

## Decisions

### Order of work in `POST /batches` (FR-019; the first refusal decides the answer)

1. **Caller**: 002's `CallerIdentityInterceptor` also covers `/batches`: a `CJSCPPUID` that is not
   a UUID gives 401 `UNAUTHENTICATED` before the body is read. A request without the header is the
   authorisation filter's own 401.
2. **Request** (FR-001, FR-002): the generated `BatchSubmission` is bound and validated; unreadable
   JSON, a property the contract does not declare (inbound reads fail on unknown properties:
   `spring.jackson.deserialization.fail-on-unknown-properties: true`; the CP clients keep their own
   lenient mapper), a missing or malformed field, an empty `hearingIds` or `template`, then a repeated
   hearing id → 400 `INVALID_REQUEST`. The controller maps the generated model to the core
   `Submission` (absent `attendanceType` → `NOT_PRESENT`).
3. **Replay** (FR-003): fingerprint, then look up `bulk_id`. Found with the same `created_by` and
   `request_hash` → the recorded answer; found otherwise → 409 `BULK_ID_REUSED`. No CP call, no
   further check (so a replay is answered even if `maxBatchSize` has been lowered since).
4. **Size** (FR-004): more ids than `bulkresulting.search.max-batch-size` (the value `GET /config`
   publishes) → 400 `BATCH_SIZE_EXCEEDED`.
   No date-range check follows (FR-005): any hearing date, past or future, is accepted.
5. **Submitter profile** (FR-006): usersgroups logged-in user details.
6. **Court** (FR-007): reference data organisation unit by `courtCentreId` → its OU code.
7. **Hearings** (FR-008): every hearing's `hearing.get.hearing`, at most 10 in flight
   (`bulkresulting.cp.parallelism`). All reads complete before any check is judged; if any read
   fails, the failure of the first failing hearing in request order decides the answer and no
   further read is started. Then, in order: not found, at another court centre, no hearing day on
   the date; the first check any hearing fails decides the code and names every hearing failing it.
8. **Telemetry reference** (FR-033a): decided once, here (see below).
9. **Business type** (FR-009, FR-010): 002's `BulkBusinessTypes`, then one fresh listing range
    search per bulk business type (the search's candidate cache is not used). A requested hearing is
    confirmed when its id is in any answer's `hearings[]`. Unconfirmed hearings → 400
    `HEARING_NOT_BULK_BUSINESS_TYPE` naming each, unless any answer has further pages
    (`pageCount` above 1), then 422 `TOO_MANY_RESULTS`.
10. **Template** (FR-012 to FR-018): result definitions for the date (every mode; should the read
    fail, the next-hearing check on the sent short codes alone decides `AECB_NOT_SUPPORTED`, else the
    failure refuses) → the next-hearing check on the sent and the read short codes → notepad definitions (`enforce`, `log-only`) → bulk guards and the
    consistency checks, collected into one `TEMPLATE_INVALID`. Log-only differences go to the
    `TemplateCheckRecorder` before step 11, whether the submit is then accepted or refused.
11. **Take and hand over** (FR-020 to FR-025): one transaction; 202 or 409 `NO_HEARINGS_TAKEN`.

Steps 5 to 10 are reads: the submit sends no command, reads no draft or shared result and takes no
in-flight slot. Each CP read goes through `CpHttpClient` with its timeouts and bounded retries, and
its adapter's response checks (contracts/consumed-apis.md). Whatever step decides the answer, from
step 2 on, `SubmitObserver.submitFinished` is called once with it (Logging, below).
A refusal decided before the service is entered (the body reader, Bean Validation or
`BatchModelMapper`) is reported through `BatchSubmissionService.requestRefused(Integer)`: by
`BatchesController` for a mapper refusal, and by `ProblemDetailsHandler.unreadableBody` and
`badParameter` for `POST /batches` only, its path read as `ActionHeaderFilter` reads it
(`UrlPathHelper.getPathWithinApplication`: no context path, path parameters removed,
percent-encoding decoded, repeated slashes merged). It is reported once, as `INVALID_REQUEST` with no
court, date or reference, the requested count (0 when the body could not be read, or when the refusal
does not expose the bound body; unknown, logged `requested=unknown`, for a `badParameter` refusal,
which comes before any body is bound: dev team decision, 22 Dec 2026), no calls and zero elapsed time. A refusal from `checkRequest` (empty lists, a
repeated id) is reported by the submit itself, never again by the handler.

### Fingerprint and replay (FR-003)

- `request_hash` = SHA-256 (lowercase hex) of a canonical JSON of the core `Submission` without its
  `bulkId`: keys sorted, no whitespace, absent and `null` alike, UUIDs lowercase, dates ISO,
  `attendanceType` after its default, `hearingIds` sorted, template lines, their prompts and
  `childLineIds` in the order sent. Prompt values and labels are hashed exactly as sent.
- The recorded answer is rebuilt from the store, not kept as a body: an IN_PROGRESS (or later)
  batch → 202 with `bulkId`, `hearing_count - not_taken_count` and the NOT_TAKEN rows' hearing ids
  (neither changes after submit); a REFUSED batch → 409 `NO_HEARINGS_TAKEN` with every row's id.
  The same request answered concurrently gives the same body.
- A refusal by any check kept nothing, so a resend is checked afresh.

### Submitter profile (FR-006)

`userId`, `firstName` and `lastName` from usersgroups, kept as `court_clerk`
`{"userId","firstName","lastName"}` (004 sends it as `courtClerk` and `delegatedPowers`). No answer →
503 `AUTHORISATION_UNAVAILABLE`; refused (401/403), 404 (no such user), any other error, an
unreadable body or a missing or blank field → 502 `DEPENDENCY_FAILED`. Never 401 or 403.

### Court and hearing checks (FR-007, FR-008, FR-011)

- Organisation unit 404, or a 200 without `oucode` → 400 `COURT_NOT_FOUND`. The OU code is used
  only for listing.
- Hearing 404, or a 200 without `hearing` → not found. Court: `hearing.courtCentre.id` equals
  `courtCentreId`. Date: some `hearing.hearingDays[].sittingDay` whose first ten characters equal
  `hearingDate`, as the search compares hearing days. Case ids are taken from
  `hearing.prosecutionCases[].id` in hearing's order and stored on the row.
- No other eligibility rule: an already-shared, multi-day, court-application or someone-else's-draft
  hearing that passes is taken; 004 settles it. Placements are never read.

### Business type (FR-009, FR-010)

- 002's port answers the bulk types. The submit uses whichever adapter 002 has bound: the fixed
  `ENF`, `ENF_AUTO` adapter until 002's User Story 5, then `ReferenceDataBulkBusinessTypes` in every
  environment (002 has no per-environment switch). Reference data's bulk filter and per-entry flag
  are a pending dependency, proposed and not yet in reference data's published query; their names
  and the answer when no entry is flagged are confirmed in 002 before User Story 5 lands. 002's
  adapter keeps only entries whose own flag is `true`, so an answer without the flag yields no type
  and the submit answers 502 (002's rule). With the reference data adapter, a newly marked type is
  accepted within 5 minutes, with no release.
- Listing is called with `allocated=true`, `jurisdictionType=MAGISTRATES`, the OU code, `startDate`
  = `endDate` = `hearingDate`, the type and `useMaxPageSize=true`; no courtroom or session.
  `ListingClient` gains a read of every `hearings[].id` in the answer (the search's candidate mapping
  drops entries without a hearing day, which must not hide a requested hearing here).
- **Truncation**: listing pages its answer at its own maximum page size, configured in listing and
  possibly lower than this service's `bulkresulting.search.listing-max-results`, and computes
  `pageCount` from the page size it used. So at submit an answer is truncated exactly when
  `pageCount` is above 1; this service's cap is not used to infer truncation here (a complete page
  of exactly 4,000 entries is not truncated). Truncation refuses (422) only when a requested hearing
  is missing. As in 002, no integer `results`, or a `pageCount` that is not an integer, is 502;
  unlike the search, which also has its `results` cap, the submit decides on `pageCount` alone, so a
  missing `pageCount` is 502 here too.
- Listing filters out hearings whose court application type the user may not view after paging, so
  `results` can exceed the entries returned on a single page; that alone is not truncation. Such a
  hearing is refused earlier anyway: hearing's own read refuses it (403) for the same user.
- Listing is read fresh at every submit (FR-009); the search's candidate cache is never used, so a
  session whose business type changed since the search is caught (User Story 2 scenario 3).

### Template checks (FR-012 to FR-018)

- **Read 1, every mode**: one `result-definitions?on=<hearingDate>&ids=<distinct template ids>`.
  An id absent from the answer has no definition on the date.
- **Next-hearing check, every mode, decided first**: a line whose sent `shortCode`, or whose
  definition's `shortCode`, is `AECB`, `NEXH`, `NHMC` or `NHCCS` (case ignored) →
  400 `AECB_NOT_SUPPORTED`, one `NEXT_HEARING_RESULT` problem per such line and no other problem.
  Amendment (review of PR #37, dev team decision, 22 Dec 2026; order corrected at the second review):
  read 1 is made first, in every mode. When it answers, the check is decided with read 1's
  definitions and lists every line whose sent short code, or whose definition on the date, is a
  next-hearing result (FR-017). Only when read 1 fails are the sent short codes judged alone: a
  template sent with an AECB or next-hearing short code is then answered `AECB_NOT_SUPPORTED`, naming
  those lines with no expected value, so a read 1 failure never answers it; with no such line the
  read 1 failure refuses the submit (FR-030).
- **Read 2, `enforce` and `log-only` only**: the notepad definition once per distinct short code
  among lines that have a definition on the date, with `originalText` = the definition's short
  code, `orderedDate` = `hearingDate`, `hearingJurisdiction=MAGISTRATES`. A failure of read 1 or
  read 2 refuses the submit as FR-030 maps it, even when a guard would also refuse.
- **Bulk guards, every mode**: `NOT_BULK_RESULT` (no definition on the date, or `BulkResulting` not
  among the comma-separated, trimmed, case-ignored values of `resultDefinitionGroup`; never a
  substring match; the problem names the date); `FINANCIAL_RESULT` (`financial` = `Y`, case
  ignored).
- **Consistency checks, `enforce` and `log-only`** (FR-015):
  - `LINE_FIELD`: `shortCode`, `resultLabel` (definition `label`), `level` (C, D, O ↔ `CASE`,
    `DEFENDANT`, `OFFENCE`) and `category` against read 1. Against read 2:
    `nonStandaloneAncillaryResult` as a boolean, absent and `false` alike;
    `autoPopulateBooleanResult` as an optional result definition id (UUID), equal when both are
    absent or both name the same id (never read as a boolean). A notepad answer for another
    definition, or a well-formed notepad answer with no `resultDefinitionId` (reference data could
    not resolve the short code), is a `LINE_FIELD` difference on `resultDefinitionId`; that line's
    `PROMPT`, `PROMPT_VALUE` and `STRUCTURE` checks are then skipped, having nothing to compare.
  - `PROMPT`: each prompt `id` is the `code` of a prompt choice of the definition, or of a part or
    child of one, as the hearing UI's share-line builder sends it: an address or name-and-address
    prompt never arrives whole, only its parts, each as its own prompt; a one-of prompt never
    arrives, only the chosen child, as its own prompt. Each has the same `promptRef` and `label` as
    that choice. No repeat unless `multipleAllowed`; every `required` top-level prompt present (for
    an address, every required part; for a one-of, exactly one child); a hidden prompt accepted.
    Amendment (T026, the parity captures): reference data gives every part of a name and address
    the address's own `code`, and the hearing UI sends each part under that code with the part's
    own `promptRef` and label; a part is therefore the one of the prompt's code with the prompt's
    `promptRef` (the first of that code when none has it), and a part repeats only when a prompt
    resolves to a part already sent (its code and `promptRef` sent again, or a reference no part has
    falling back to a part already sent).
    Amendment (review round 2 on T024 to T026, the hearing UI's one-of patch): when a one-of's first
    two children share a `promptRef`, the hearing UI renames every child with its 1-based index
    (`ref1`, `ref2`, …) and sends those names; the submit's notepad parse renames them the same way,
    so the `promptRef` a child must carry is the renamed one. A hidden one-of is typed `HIDDEN` by
    the hearing UI first and is not renamed. No STE-42 capture has a one-of; two boundary cases pin it.
  - `PROMPT_VALUE`, one validator per hearing UI prompt type, matching how the UI serialises it:
    | Type | Value accepted |
    |---|---|
    | `TXT`, `HCROOM` | any non-empty text, length within `minLength`/`maxLength` when set |
    | `INT`, `INTM` | an integer, within `minValue`/`maxValue` when set |
    | `CURR` | a decimal number with two places, within `minValue`/`maxValue` when set |
    | `DATE` | an ISO date; when `futureDate`, after `hearingDate` |
    | `TIME` | `H:mm` or `HH:mm`: hours 0 to 23, one or two digits (a single-digit hour is accepted and kept as sent, never padded), minutes `00` to `59` |
    | `BOOLEAN`, `YESBOX` | `true` or `false` |
    | `DURATION` | pairs `<integer> <unit>` separated by spaces, each unit a label of the prompt's duration parts (its `children`); exactly one pair unless the prompt's `multipleAllowed`, then one or more; each integer not negative and within that unit's own `minValue`/`maxValue` when set (read as numbers; an unset bound does not limit); when the prompt's `durationSequence` is 2, every integer below 1000 (reference data's notepad answer does not carry `durationSequence` today, so this limit is inert, as it is in the hearing UI) |
    | `FIXL` | one value of the prompt's fixed list |
    | `FIXLO` | any non-empty text: a fixed-list value or the user's own text |
    | `FIXLM` | one or more fixed-list values joined by `###`, none repeated |
    | `FIXLOM` | one or more non-empty texts joined by `###` (fixed-list values or the user's own) |
    | `HIDDEN` | as sent |
    | address and name-and-address parts | text, as `TXT` |
    A prompt type not in this table is not value-checked and fails the parity suite if a fixture uses
    it. `welshValue` only where the prompt has one.
    Amendment (T026, the BWTD courtroom capture): a prompt choice's type is its `componentType` when
    reference data sends one, else its `type`, as the hearing UI types it (and as 004's draft does);
    reference data sends the courtroom as `type: INT` with `componentType: HCROOM`, judged as `HCROOM`.
    Amendment (review of PR #37, dev team decision, 22 Dec 2026; T026 carried note 1): a one-of's chosen
    child is judged by its own type (its `componentType` when sent, else its `type`), bounds,
    `fixedList`, `multipleAllowed`, `futureDate`, `durationSequence` and duration units, as the
    notepad answer gives them for that child; a prompt of a hidden choice, a name-and-address part or
    one-of child of one included, is taken as sent. Only the choice's `hidden` is honoured; a one-of
    child's own `hidden` is not read.
  - `TEMPLATE_LINK`: `lineId`s unique; every `childLineIds` entry names a line; at most one parent
    per line; no cycle. A pure function over the stored template, reused by 004.
  - `STRUCTURE`, following the hearing UI's own draft validation. A line's rule type is the
    `ruleType` of its definition among its parent's `childResultDefinitions`; a line with no parent
    has none.
    - Allowed child: a child line is allowed under its parent only when its definition is among the
      parent's `childResultDefinitions` (`code`, `ruleType`). No line's definition is
      `excludedFromResults`: not by read 1's definition on the date (judged whether or not the line's
      notepad definition is its own), not by its own notepad definition, not by its parent's entry
      for it (dev team decision, 22 Dec 2026). Reference data's `childResultCodes` is not read: a `oneOf`
      or `atleastOneOf` rule is met only by a listed child's own `code`, and the CRA-435 patch's rules
      carry none.
    - Child requirements, grouped by level: the hearing UI checks a line's child requirements
      against the definitions of every line grouped with it on its target (lines on the same
      offence, defendant-level lines of the same defendant, case-level lines of the same defendant
      and case), not against its direct children alone. 004 writes every template line on every
      offence target, so on each target that set is the definitions of all the template's lines.
      The check therefore uses the template's set of `resultDefinitionId`s: for `oneOf` and
      `atleastOneOf` at least one listed child `code` is in the set; for `mandatory` every listed
      child `code` is in the set unless the line's notepad definition is `conditionalMandatory`;
      `optional` children are never required.
    - Optional branch, recursive: a line's subtree is pristine when every child has a rule type
      other than `oneOf` and `atleastOneOf`, has no prompts and has a pristine subtree. A line is in
      an optional branch when either its own rule type is `optional`, it has no prompts and its
      subtree is pristine; or its nearest ancestor whose rule type is `optional` is not
      `conditionalMandatory`, has no prompts and has a pristine subtree. A line in an optional
      branch has no child requirements checked and is exempt from the required-prompt rule of
      `PROMPT`; the allowed-child and `excludedFromResults` rules still apply. The hearing UI never
      shares a line in an optional branch, so its own templates hold none; the rule keeps a template
      built otherwise judged as the UI judges a draft.
  - **Parity gate**: all five checks are built from the rules above. The parity suite
    (`TemplateParitySuiteIT`) runs the hearing UI's own lines for each bulk result other than AECB
    through `POST /batches` in `enforce` and expects 202, and each boundary case below gives the
    hearing UI's outcome; it is the gate for User Story 3 scenario 8
    and SC-005. Until it passes for every bulk result, User Story 3 (and so the User Stories 1 to 4
    increment) is not complete, and `enforce` is not relied on beyond the development test
    environments: promotion needs the suite green, as it needs User Story 7. Meanwhile a development
    test environment that meets a false refusal may set `log-only` (FR-016). A fixture that
    contradicts a rule above changes the rule, recorded as an amendment to this plan.
  - **Fixtures**: `src/test/resources/parity/<shortCode>.json`, one per bulk result other than
    AECB, synthetic values only. Each holds `template` (the lines exactly as `POST /batches` takes
    them, as the hearing UI's share-line builder produced them), `resultDefinitions` (the stubbed
    read 1 answer) and `notepad` (the stubbed read 2 answer per short code). Between them they cover
    every prompt type in the table, a fixed-list value of the user's own text, a multiple selection,
    a conditionally mandatory child, a flattened address and an unwrapped one-of prompt, a
    single-digit-hour time, a multi-pair duration, a child requirement met by a line that is not a
    direct child, and a populated `autoPopulateBooleanResult`.
    [NEEDS CLARIFICATION: who supplies the hearing user interface's share lines for each bulk result?
    Default: captured once from the hearing user interface in a development test environment and
    made synthetic before they are committed.]
  - **Boundary cases**, also part of the gate: `src/test/resources/parity/boundaries.json`, each case
    a template, its stubbed answers and the outcome the hearing UI's own validators give for the
    same input (202, or the expected problem): `TIME` `0:00`, `9:30` and `23:59` accepted, `24:00`,
    `9:5` and `09:60` refused; `DURATION` with two pairs refused without `multipleAllowed` and
    accepted with it, and with `durationSequence` 2, 999 accepted and 1000 refused; with `durationSequence` absent and a unit whose `minValue` is 1 and `maxValue` is 12, 1 and 12 accepted, 0 and 13 refused, and a unit with no bounds accepting any non-negative integer; a `mandatory`
    child present elsewhere in the template accepted, absent from the template refused; a nested
    optional branch accepted (an `optional` child with no prompts, whose own child has no prompts
    and whose definition has a `mandatory` child absent from the template), and the same branch
    refused once that inner child carries a prompt.
- **Problems** (FR-017): `lineIndex` (zero-based), `check`, `field` (for example `resultLabel`,
  `prompts[2].value`, `childLineIds[0]`), `expected` and `sent` where they apply, `hearingDate`; in
  line order, then check order as above. `TEMPLATE_INVALID` lists the guards' problems in every mode
  and the consistency problems in `enforce`.
- **Mode** (FR-016): `bulkresulting.template-validation.mode` (`BULK_TEMPLATE_VALIDATION_MODE`),
  bound as a string that must be exactly `enforce`, `log-only` or `off` (default `enforce`), so any
  other spelling fails start-up; stored on every batch; not in `GET /config`. A batch keeps its
  submit-time mode.
- **`TemplateCheckRecorder`** (`template/port`), two methods, so 003 and 007 agree:
  - `modeInForce(TemplateValidationMode mode)`: called once at start-up, after the mode is bound.
  - `difference(TemplateDifference d)`: called once per `log-only` difference, before the submit is
    answered, whether it is then accepted or refused. `TemplateDifference` carries the line index,
    check, field, hearing date and the telemetry reference (the `bulkId`, or `batch_ref` when
    withheld); never an expected or sent value.
  The default bean `TemplateCheckMetrics` (in the `telemetry` adapter package, wired in
  `SubmitDefaultsAutoConfiguration` with `@ConditionalOnMissingBean`) logs the mode at INFO at
  start-up, and per difference writes one WARN line (reference, `templateLineIndex`, `check`, `field`, `hearingDate`)
  and increments `bulk.template.check.failures{check}` (`bulk_template_check_failures_total`). 007
  replaces the bean; 003 imports no 007 type.
- No business rule on combining results is applied (FR-018); TEXT alone is accepted.

### Telemetry reference (FR-033, FR-033a)

After the hearing reads, the `bulkId` is withheld when it equals the submitter's id or a
`defendants[].id` or `masterDefendantId` in the hearings read. A withheld batch gets `batch_ref`, a
random UUID kept on the batch, used in place of the `bulkId` in every log line, here and in 004 to
007. Before that decision no line carries the `bulkId`; a refusal after it writes
its reference on its own lines only; a replay or reuse takes the decision kept with the batch.

Server request observations (metrics and OTLP spans) record the route template as `http.url`
(`web/RouteTemplateObservationConvention`), never the raw URI, so the `bulkId` of
`GET /batches/{bulkId}` never reaches trace or metric data. A request no route matched records
`UNKNOWN`.

### Taking the hearings (FR-020 to FR-025)

One transaction, READ COMMITTED, bounded at the start with `SET LOCAL lock_timeout = '2s'`,
`statement_timeout = '5s'` and `idle_in_transaction_session_timeout = '5s'`
(`bulkresulting.submit.take.lock-timeout`, `statement-timeout` and `idle-timeout`). A lock wait on a
conflicting insert by a stalled holder, a slow statement or a stalled session therefore ends the
transaction: rolled back, nothing written, 503 `DEPENDENCY_UNAVAILABLE`.

1. `INSERT` the batch as IN_PROGRESS with every column of data-model.md, `ON CONFLICT (bulk_id) DO
   NOTHING`. Nothing inserted (a concurrent submit with that `bulkId` committed first) → roll back,
   re-read, then replay or 409 `BULK_ID_REUSED`.
2. Insert the hearing rows in **ascending hearing id order**, so overlapping submits wait on each
   other in one order and cannot deadlock: PENDING, `next_attempt_at = now()`, `ON CONFLICT
   (hearing_id) WHERE status IN ('PENDING','IN_PROGRESS','UNCONFIRMED') DO NOTHING RETURNING
   hearing_id`.
3. For each hearing not inserted, read the in-flight row's `bulk_id` and insert a NOT_TAKEN row
   with `taken_by_bulk_id`. If the holder finished in between (no in-flight row), take it again from
   step 2 for that hearing; at most 5 passes per submit. Each pass either takes the hearing or finds
   the new holder, so the loop ends; on exhaustion, or a deadlock reported anyway, the transaction
   rolls back and the answer is 503 `DEPENDENCY_UNAVAILABLE`.
4. Set `hearing_count` (every requested hearing) and `not_taken_count`. None taken → status REFUSED
   and 409 `NO_HEARINGS_TAKEN` with every requested id; otherwise 202 `BatchSubmitted`.

**Uncertain commit**: when the connection fails after `COMMIT` is sent and before it is
acknowledged, the service cannot tell whether the take committed. It then reads the batch by the same
`bulkId` on a fresh connection: found with the same `created_by` and `request_hash` → the recorded
answer (202 or 409 `NO_HEARINGS_TAKEN`), exactly as a replay; found with another `created_by` or
`request_hash` (another submit with that `bulkId` committed in between) → 409 `BULK_ID_REUSED`, as
a replay would answer; not found → 503 `DEPENDENCY_UNAVAILABLE`, and the batch may still be recorded:
a read that finds nothing cannot prove the original `COMMIT` will not complete after it, so the
user's resend with the same `bulkId` settles it as a replay (it finds the batch once that commit has
landed, or waits on the `bulk_id` key until it has); that read failing too → 503, settled the same
way. So the blanket "503 wrote nothing" holds for every store failure except these last two, where
the batch may still be recorded (second review of PR #37: the earlier "not found, nothing was
written" was wrong). Consequences: the 0.4.0 text of `POST
/batches` ("a refused request (400, 403, 422, 502 or 503) records nothing") gains this exception
(Contract points, below), and the hearing UI keeps the `bulkId` of a submit answered 503 and resends
with the same `bulkId`, never a new one, so the replay rule settles it (Release restriction,
below).
Built: `JdbcBatchStore.take` reads back after a store failure once its `COMMIT` is sent; a batch kept
under the `bulkId` by this take (same `created_by`, `request_hash` and `batch_ref`) gives its recorded
answer, one kept by another submit gives the lost-take answer, which the service replays
(`BULK_ID_REUSED` for another user or content). The read back runs under the batch reads' bounds.

No RESERVING, `reserve_until` or REFUSED row is written. NOT_TAKEN rows lie outside the in-flight
index and the label index, so they never hide a hearing, count in a banner or decide "Failed to
share" (V1 already excludes them; 001's queries filter by in-flight status).

### Batch reads (FR-026 to FR-028)

- `GET /batches/{bulkId}`: the batch and its rows, ordered by hearing id; `takenCount` =
  `hearing_count - not_taken_count`, computed by `BatchModelMapper` from the raw counts the store
  reads (no arithmetic in SQL, on either read, so a count that would overflow is judged, never a
  store failure); `resultShortCodes` from the stored template in order. Every row
  carries `hearingId`, `status`, `caseIds` (empty array when none) and `updatedAt`; a taken row is a
  `TakenBatchHearing` adding `step` and `failureCode` when set, a NOT_TAKEN row a
  `NotTakenBatchHearing` adding `takenByBulkId`. A null `attendance_type` reads as `NOT_PRESENT`.
  Unknown → 404 `BATCH_NOT_FOUND`; a `bulkId` that is not a UUID → 400 `INVALID_REQUEST`.
- Stored data the 0.4.0 contract does not define is never mapped to other data or left out: a batch
  or row status, step, attendance or template check mode that is unknown (V1's row check still admits
  `SLOTS_UNAVAILABLE`, which nothing in 003 to 006 writes), a missing batch or row status or template
  check mode, a template that is not an array or a line with no `shortCode` string, a null case id or
  a `case_ids` array that is not one-dimensional, a NOT_TAKEN row with no holder, a negative hearing
  or not-taken count, or a not-taken count above the hearing count. A missing step is not corrupted:
  it means no step is recorded yet (the row has no `step`); a missing attendance reads as
  `NOT_PRESENT`. The store passes such data on as stored (null entries kept), except a `case_ids`
  array of the wrong shape, which it cannot pass on as a list and refuses itself; `BatchModelMapper`
  throws `BatchDataCorruptedException` and both reads answer 503 `BATCH_DATA_CORRUPTED`, detail "The
  stored batch is corrupted and cannot be read: <reason>. Contact support with batch reference
  <reference>" (`COALESCE(batch_ref, bulk_id)`, so a withheld `bulkId` is never shown), and an ERROR
  line names the same reference and the column, never a stored value (dev team decision, 22 Dec 2026).
  `DEPENDENCY_UNAVAILABLE` stays for a store that cannot be read or times out.
- Decision: the corrupted-batch detail's reference is the batch's `batch_ref`, or its `bulkId` when
  no `batch_ref` was generated, as the caller's own key: a `bulkId` with no `batch_ref` is not
  withheld (FR-033a), so it is the one reference support and the caller share (dev team decision, 22 Dec
  2026).
- `GET /batches?court&days`: batches with `court_centre_id = court` and `created_at >= now() -
  days × 24 h` (database clock), newest first, then `bulk_id`; `days` default 30, 1 to 90. A
  missing or malformed `court` or a `days` outside 1 to 90 → 400 `INVALID_FILTER`.
- The problem handler tells a path variable (`INVALID_REQUEST`) from a query parameter
  (`INVALID_FILTER`). No CP call; no defendant data, clerk name or prompt value.
- Every batch read (the batch with its rows, the batches at a court), the replay read and the
  uncertain commit's read back is bounded at the start of its read-only transaction with
  `statement_timeout` and `idle_in_transaction_session_timeout`, 5 s each
  (`bulkresulting.submit.reads.statement-timeout` and `idle-timeout`), as the take is bounded; a read
  past a bound answers 503 `DEPENDENCY_UNAVAILABLE` (dev team decision, 22 Dec 2026).
- `resultShortCodes` gives one entry per stored line, in order; a line with no `shortCode` string
  (absent, null, not a string, or the line not an object), which the submit never stores, makes the
  batch corrupted (above), not a line left out and never a 500 (dev team decision, 22 Dec 2026; replaces
  the earlier decision to leave the line out).

### Authorisation (FR-031, FR-031a, FR-036, FR-036a, FR-037)

- `ActionHeaderFilter` already maps by method and path, delivered ahead of this feature: its route
  list pairs methods with a whole-path pattern (GET (and HEAD) for a read), other methods on a
  mapped path get no action and a caller's action header is removed, so the authorisation filter
  names the request `"<METHOD> <path>"` and no rule admits it. The header is the one the
  authorisation filter reads, `authz.http.action-header` (`CPP-ACTION`); a null or blank value stops
  the service at start-up. OPTIONS requests and paths under `authz.http.exclude-path-prefixes`
  (`/actuator` and `/error` today) are passed through without an action and without the media-type
  check. This feature adds only three routes: `POST /batches` → `bulkresulting.submit-batch`, GET
  (and HEAD) `/batches` → `bulkresulting.list-batches`, and GET (and HEAD) `/batches/{any one
  segment}` (pattern `/batches/[^/]+`) → `bulkresulting.get-batch`. Each mapping is pinned by a
  test.
- FR-031a is also delivered ahead of this feature: `ActionHeaderFilter` refuses an
  `application/vnd.` media type in `Content-Type` with 415 and in any `Accept` header with 406
  before authorisation, as the shared filter ranks a vendor media type above `CPP-ACTION`; these
  answers carry no `code` (FR-032). The guard relies on running before the authorisation filter:
  `authz.http.filter-order` must not be set at or below `HIGHEST_PRECEDENCE`. No change here; the
  batch endpoints consume and produce plain JSON.
- The interim rule is removed. One active rule, "Allow - bulk resulting for enforcement", admits
  search, config and `bulkresulting.submit-batch` with object "Bulk resulting for Enforcement" and
  action "Home page link" (`PermissionRuleConstants`, FR-036a). The filter matches a permission on
  `<object>_<action>`, case ignored. No rule admits the batch reads; they join it when they are built.
- `bulkresulting.submit.enabled` (default false) selects the `BatchSubmissionService` bean:
  `StubBatchSubmissionService` (202, nothing taken or stored) or `StoredBatchSubmissionService`. Its
  default stays false. FR-007 to FR-018 and every read they need are built, so
  `BULK_SUBMIT_ENABLED` may be set true in an environment once this feature is on `main` and its
  final gate (T037) has passed; the release restriction below still governs who can submit there.
  The local compose stack sets it true so the quickstart runs against the committed stubs.
- Under the permission rule every action needs "Bulk resulting for Enforcement" (FR-036, User
  Story 7 scenario 1, SC-008). A second rule, added with the batch reads, admits
  `bulkresulting.get-batch` and `bulkresulting.list-batches` for members of the existing
  usersgroups group "Second Line Support" (`userAndGroupProvider.isMemberOfAnyOfTheSuppliedGroups`,
  as the estate's other services admit that group); no new role, no court scope, and no other
  action admits the group (User Story 7 scenario 2; the 0.4.0 text of `getBatch` and
  `listBatches`).
- FR-037: `cp-auth-rules-filter` 1.0.7 answers any failure of its permissions read with an empty
  identity (no groups, no permissions), so under the permission rule the answer on every endpoint
  is the filter's own 403, before the endpoint runs; the plan adds no check of its own. The 503
  `AUTHORISATION_UNAVAILABLE` stays the submit's answer when the filter admitted the caller and the
  profile read then gets no answer (a transient outage between the two reads). `AuthorisationIT`
  pins the 403 per endpoint; `BatchSubmitIT` pins the submit's 403 without the permission and when
  the permissions read fails.

### Refusal mapping (0.4.0 variants; problem type `about:blank`, `code` always set)

| Cause | Status, code | Body |
|---|---|---|
| Unreadable body, undeclared property, missing or malformed field, empty list, repeated hearing id | 400 `INVALID_REQUEST` | `SubmitRequestProblem` |
| More hearings than `maxBatchSize` | 400 `BATCH_SIZE_EXCEEDED` | `SubmitRequestProblem` |
| Organisation unit 404 or without `oucode` | 400 `COURT_NOT_FOUND` | `SubmitRequestProblem` |
| Hearing 404 or without `hearing` | 400 `HEARING_NOT_FOUND` | `HearingCheckProblem` |
| `hearing.courtCentre.id` is another court centre | 400 `HEARING_NOT_AT_COURT` | `HearingCheckProblem` |
| No hearing day on the date | 400 `HEARING_NOT_ON_DATE` | `HearingCheckProblem` |
| Not in any bulk business type's listing answer | 400 `HEARING_NOT_BULK_BUSINESS_TYPE` | `HearingCheckProblem` |
| AECB or next-hearing line, any mode | 400 `AECB_NOT_SUPPORTED` | `TemplateRefusalProblem` |
| Guard failure (any mode); consistency failure (`enforce`) | 400 `TEMPLATE_INVALID` | `TemplateRefusalProblem` |
| `CJSCPPUID` not a UUID | 401 `UNAUTHENTICATED` | `CodedProblem` |
| Organisation unit, hearing, rota business types, listing, result definitions or notepad refuses the submitter (401/403), even for one hearing | 403 `DEPENDENCY_ACCESS_DENIED` | `CodedProblem` |
| Every requested hearing in flight elsewhere | 409 `NO_HEARINGS_TAKEN` | `NoHearingsTakenProblem` |
| `bulkId` kept for another user or other content | 409 `BULK_ID_REUSED` | `BulkIdReusedProblem` |
| Listing truncated and a requested hearing unconfirmed | 422 `TOO_MANY_RESULTS` | `CodedProblem` |
| Profile refused, 404, error, unreadable or incomplete | 502 `DEPENDENCY_FAILED` | `CodedProblem` |
| Other CP error; an unreadable or malformed body (consumed-apis.md, response checks), a hearing answer with no body, a blank body or a JSON `null` included; no bulk business type; listing without integer `results` or `pageCount` | 502 `DEPENDENCY_FAILED` | `CodedProblem` |
| Profile read gets no answer | 503 `AUTHORISATION_UNAVAILABLE` | `CodedProblem` |
| Other CP read gets no answer; batch store failure (lock, statement or idle timeout included, a batch read past its statement or idle timeout too); take loop exhausted; uncertain commit with no batch found | 503 `DEPENDENCY_UNAVAILABLE` | `CodedProblem` |
| `GET /batches/{bulkId}` unknown | 404 `BATCH_NOT_FOUND` | `CodedProblem` |
| Batch reads: the stored batch holds data the contract does not define (Batch reads, above) | 503 `BATCH_DATA_CORRUPTED` | `CodedProblem` |

### Logging

`SubmitObserver` (`submit/port`) has one method, `submitFinished(SubmitSummary s)`, called exactly
once per submit, accepted or refused, after the answer is decided and before it is written, and
never changing it. `SubmitSummary` carries: outcome (`accepted` or the problem code), court centre
id and hearing date where they were checked, the reference once decided (`bulkId`, or `batch_ref`
when withheld), requested (unknown, written `requested=unknown`, for a request-step refusal made
before any body was bound: dev team decision, 22 Dec 2026), taken and not-taken counts, calls per
dependency and elapsed time.
`StoredBatchSubmissionService` writes no summary line itself: the default bean `LoggingSubmitObserver`
(in `telemetry`, wired `@ConditionalOnMissingBean` in `SubmitDefaultsAutoConfiguration`) writes the
one INFO summary line with field names from 007's telemetry contract, and 007's bean replaces it,
so there is never a second line. Never logged: the submitter's id, the clerk's name, a prompt value,
a body, a defendant field. An observer must not throw; should one throw on a refusal, its failure is
attached to the refusal, which is passed on unchanged; should one throw after an accepted take or on a
request-step refusal, it is caught and logged at WARN naming its exception class only, and the stored
202 (or the refusal) is answered unchanged (dev team decision, 22 Dec 2026; the contract's resend guidance
covers 503 only). A replay, and a `BULK_ID_REUSED` found before any hearing read, read no hearing, so their
summaries carry no court or date. A replay of the same submitter's same content carries the
reference its take decided (the `batch_ref` kept with the batch, else the `bulkId`). A
`BULK_ID_REUSED` found before any hearing read never carries the `bulkId`, since with no hearing read
it cannot be told apart from the submitter's id or a requested defendant's id (FR-033a): it carries
the `batch_ref` kept with the batch found, or no reference. A `BULK_ID_REUSED` found after a lost
take (another request committed the same `bulkId` first, and its batch is another user's or other
content) carries the reference decided for this request, its `bulkId` or its own `batch_ref`, never
the found batch's, with the court and date its hearing reads showed: this request's hearings were
read, so that decision is FR-033a-safe. A lost take whose found batch is the same submitter's same
content is replayed, and its summary carries the reference kept with that batch (as any replay does),
set only once the replay succeeds, never this request's own reference, which was never stored. It
keeps the court and date its hearing reads showed. A summary carries one reference: deciding one
replaces the other. The summary's outcome is the problem code the answer carries,
or `INTERNAL_ERROR` for an unhandled failure: a telemetry-only outcome, for a failure the service
answers as an HTTP 500 with no problem code. No response carries `INTERNAL_ERROR`, and no catch-all
handler maps a failure to it.

### Spec NEEDS CLARIFICATION and assumptions, as built

- Decisions taken by the task list (tasks.md header), as built:
  - Reference data, no new client class (dev team decision, 21 Dec 2026): the organisation unit read
    (consumed read 2) and the result definitions by ids read (consumed read 6) are methods on the
    existing `cp/ReferenceDataClient`; the notepad read (consumed read 7) is the existing
    `cp/NotepadDefinitionsClient`'s parse, extended with 003's fields and sent through `CpHttpClient`
    (FR-029's retries and correlation id) by a submit-side method on that class. The pipeline's cached
    `definitions` path and its `read` are unchanged.
  - Contract: built against the released api **0.4.0** (released 22 Dec 2026, resolved from the same
    artefact feed as 0.3.0; T058). Until then it was built against 0.3.0, where
    `HEARING_DATE_OUT_OF_RANGE` was never produced.
  - Parity fixtures (Template checks, NEEDS CLARIFICATION on their source): the default is taken.
    The hearing user interface's lines captured once in a development test environment
    (`src/test/resources/draft/*.json`, already synthetic) are reused as the parity fixtures under
    `src/test/resources/parity/`. Read 1 of each capture is reference data's by-ids answer for the
    definition in the CRA-435 reference data patch of 22 Dec 2026 (HCROOM is not in the patch: the
    `BWTD-HCROOM` capture takes BWTD's); it was cross-checked against STE-42 the same day: every read 1
    field the checks read agrees (T038 lists the differences no check reads).

- FR-016, template check mode per environment: decided (dev team decision, 22 Dec 2026): `enforce`
  everywhere (the code default); an environment that meets a false refusal may set `log-only` through
  `BULK_TEMPLATE_VALIDATION_MODE` (property `bulkresulting.template-validation.mode`) in its deployment
  configuration, without a code change.
- Batch reads' bounds: 5 s `statement_timeout` and idle-in-transaction bound, configurable (dev team
  decision, 22 Dec 2026). The 5 s statement limit also applies to the replay read and the uncertain
  commit's read back, and is kept there (dev team decision, 22 Dec 2026).
- An observer that throws after an accepted take: the stored 202 is answered and the failure logged
  at WARN naming its exception class only; kept (dev team decision, 22 Dec 2026).
- A `POST /batches` parameter-level refusal (`badParameter`, before any body is bound) is reported
  with its requested count unknown and logged `requested=unknown`; built (dev team decision,
  22 Dec 2026).
- A stored batch holding data the contract does not define, a template line with no short code
  included, answers 503 `BATCH_DATA_CORRUPTED` on both batch reads (dev team decision, 22 Dec 2026;
  replaces leaving the line out of `resultShortCodes`).
- FR-005, hearing dates: no range check (business-confirmed, 8 Dec 2026); any past or future date
  is accepted, as in 002's search. `RequestChecks` reads no clock and `HEARING_DATE_OUT_OF_RANGE` is
  never produced.
- Batch reads: the permission or "Second Line Support" (above). `days` up to 90 and SC-001's 10 seconds are starting values. No business-rule
  validation of results.
- The request carries no search filter; `filter` is left null.
- A submitter holding only the bulk permission gets 403 `DEPENDENCY_ACCESS_DENIED` until hearing's and
  listing's rules admit it; test users hold an existing resulting group. Listing's range search
  and hearing's reads and its draft save, attendance and share commands admit only existing
  groups today; admitting the bulk permission there (a permission check), is work for the
  listing, hearing and usersgroups owners, raised with them under CRA-394. This service cannot
  grant it.
- **Release restriction and rollout control.** A taken hearing stays PENDING until 004 is
  deployed. The control that keeps the feature from users is the permission: no user outside the
  development test environments is given "Bulk resulting for Enforcement" until
  every gate below has passed there. Gates, each owned as
  named: (1) a user holding only the bulk permission, with one `CJSCPPUID`, completes every read and
  write the flow needs (this feature's reads and listing search; 004's draft save, attendance and
  share; 006's reads), checked by the release owner once the upstream rules are in; (2) 004's
  command dispatch gate, 005's durable subscription and listener, and 006's wait rules are active
  and verified there, as their plans state, so PENDING rows already present are not dispatched
  before them; (3) the hearing UI's new component, including the retry with the same `bulkId`
  after a 503, is delivered and tested by the hearing UI's delivery owner. Rows a test submitted
  before then stay PENDING; this feature dispatches nothing.

### Contract 0.4.0 points this plan relies on

All are in 0.4.0 of `api-cp-crime-hearing-bulk-resulting` (api PR #15), released 22 Dec 2026; this
service builds against it (T058).

- `TemplateResultLine.autoPopulateBooleanResult` is an optional string (`format: uuid`). The
  hearing UI's share line, reference data's notepad definition and hearing's share command all
  carry a result definition id there and the UI passes it through unchanged. The core
  `TemplateLine` holds it as an optional `UUID`; the template is stored with it as sent, and 004
  copies it to the share line unchanged. The parity fixtures (above) pin a line built by the
  hearing UI's share-line builder with the id populated through `POST /batches` and storage, and
  004's tests carry the same fixture through the share.
- `BatchSubmission`, `TemplateResultLine` and `TemplatePrompt` all declare
  `additionalProperties: false`, matching FR-002's refusal of an undeclared property at every
  level.
- `getBatch` and `listBatches` admit the permission holders and "Second Line Support" under the
  permission rule (Authorisation, above), and answer 503 `DEPENDENCY_UNAVAILABLE` on a batch store
  that cannot be read or times out, and 503 `BATCH_DATA_CORRUPTED` on stored data the contract does
  not define (Batch reads, above).
- The `submitBatch` 503 covers the batch store (timeouts and an exhausted take loop included), and
  its "a refused request records nothing" carries the uncertain-commit exception (Taking the
  hearings): a 503 may follow a recorded batch, and the client resends with the same `bulkId`.
- 0.4.0 carries no AEC-only status or code (no RESERVING, SLOTS_UNAVAILABLE or slot refusal); the
  AEC slice adds them in its own release. 003 to 006 write no row status outside the contract enum;
  if one is read, the mapper fails explicitly (Batch reads, above).
- The document's `info.version` stays the `0.0.0` placeholder by the api repository's convention;
  the release build sets `0.4.0` from the tag. This feature builds against the released `0.4.0`
  (T058).

### Seams with later slices

- **004**: reads the batch (`created_by`, `template`, `court_clerk`, `attendance_type`,
  `hearing_date`, `batch_ref`) and claims rows that are PENDING with `next_attempt_at <= now()`;
  reuses `TemplateLinkCheck` on the stored template, and `HearingClient`'s path, media type and
  answer mapping. 004's V3 owns the draft-ownership record and the VALIDATION_FAILED row status.
  Each row's `updatedAt` in the batch reads is its `updated_at`: this feature writes it when the
  row is inserted, and every later write that changes a row's status, step or failure code is
  expected to set it to the database's `now()` in the same statement (004 to 006 to confirm in
  their row contracts).
- **005, 006**: use V2's `hearing_date`, `batch_ref` and `next_attempt_at` as data-model.md names
  them.
- **007**: supplies beans for the two 003 ports, both in their own packages with defaults here:
  `template/port/TemplateCheckRecorder` (`modeInForce` at start-up, `difference` once per
  difference) and `submit/port/SubmitObserver` (`submitFinished` once per submit). 007's
  `SubmitObserver` bean replaces `LoggingSubmitObserver`, so the summary line is 007's, not a second
  one.

## Constitution Check

*Constitution 1.1.6.*

- I Contract first: `BatchesController implements BatchesApi` (0.4.0); generated models mapped to
  core records at the controller; CP answers read into records of the fields used. PASS
- II TDD: test tasks precede implementation; the compile-safe seams listed under Test approach land
  with the first test task of each story, so every red run is a failing assertion. PASS
- III Ports and adapters: `submit` and `template` own their ports; CP clients and `JdbcBatchStore`
  are adapters; the core imports no HTTP, JDBC, Spring Web or generated type. PASS
- IV Explicit failure: every CP and store failure is 403, 502 or 503 as tabled; nothing stored on a
  refusal (an uncertain commit answers what the store holds); never a 500. PASS with the stated
  exception: the profile read's refusal (401/403) is 502, not 403 (Complexity Tracking).
- V Acting as the user: `CallerContext` on every read; no system user; the profile is the caller's
  own. PASS
- VI Court consistency: court centre, date and bulk business type read from hearing, listing and
  reference data at submit (listing fresh), before any take; any failure refuses the whole submit;
  placements never read. PASS
- VII Privacy: log fields as above; `batch_ref` replaces a withheld `bulkId`; values only in the
  answer to the submitter; only the clerk profile is stored as personal data. PASS
- VIII Estate conventions: V2 additive and forward-only; its one drop replaces V1's batch status
  check with a widening. PASS
- IX Public repository: synthetic stubs and ids; no internal names or links. PASS
- X Scope: no AEC behaviour (AECB refused); nothing of 004 onwards (no due-row index, claims, slots,
  commands or events); the template link check is only the function 004 reuses. PASS

**Follow-ups outside this plan's files**: constitution Technology Stack (PATCH) to name the template
check mode setting and the batch status REFUSED when this lands; constitution Principle IV (PATCH),
proposed wording: "The one exception is the read of the caller's own profile from usersgroups: a
refusal there is 502 `DEPENDENCY_FAILED`, since the user interface reads 401 and 403 as signed out
or unauthorised and a caller may always read their own profile."; the same Principle IV PATCH that
002's plan proposes (408, 429, 503 and 504 after the retries → 503; 500, 502 and any other error
→ 502), which this plan's dependency mapping also follows; and the `CLAUDE.md` feature summary.

## Test approach

Kinds: **unit** (plain mocks, fixed clocks), **WireMock** (an adapter against stubbed CP APIs),
**Testcontainers** (PostgreSQL only), **IT** (the service through `POST /batches` and the two reads,
with WireMock and Testcontainers PostgreSQL). Every IT asserts the answer body against its 0.4.0
variant and, for each refusal, that no batch, row or template was stored.

| Spec | Test | Kind |
|---|---|---|
| US1 1, FR-024 | `BatchSubmitIT`: three hearings, `IN_PERSON` and no attendance (stored `NOT_PRESENT`); 202 body; batch columns and rows as data-model.md, rows PENDING with `next_attempt_at` set | IT |
| US1 2 | `BatchSubmitIT`: after a 202, `GET /hearings` for that court and date lists none of the hearings and the submitter's `inFlightCount` includes them | IT |
| US1 3, SC-004, FR-003 | `RequestFingerprintTest` (hearing order ignored, template order kept, absent and null alike, attendance default); `BatchSubmitIT`: five sequential replays, identical bodies, one batch, no CP stub called on a replay; replay after `maxBatchSize` is lowered | unit, IT |
| US1 4, FR-005 | `BatchSubmitIT`, parameterised over a past (yesterday, a year ago), today's and a future (tomorrow, a year ahead) hearing date on a fixed Europe/London clock, with the stubs set for that date: each answered 202 when every check passes; no answer carries `HEARING_DATE_OUT_OF_RANGE` | IT |
| US1 5, FR-025, FR-029 | `BatchSubmitIT`: WireMock journal shows only `GET` queries; every request carries the submitter's `CJSCPPUID` unchanged and `CPPCLIENTCORRELATIONID` when sent; no command path called | IT |
| US2 1–2, 7, FR-008 | `CourtConsistencyCheckTest` (check order, every failing hearing named, first failing read in request order decides); `BatchSubmitIT` per code | unit, IT |
| US2 3, FR-009 | `BatchSubmitIT`: hearing in a non-bulk session only → 400; the search's candidate cache primed beforehand is not used | IT |
| US2 4 | `BatchSubmitIT`: a future date on which a requested hearing has no hearing day → 400 `HEARING_NOT_ON_DATE` naming it (the normal check decides, not the date); unknown court → `COURT_NOT_FOUND` | IT |
| US2 5 | `BatchSubmitIT`: no placement stub exists; accepted | IT |
| US2 6, FR-010 | `BatchSubmitIT` with a stubbed `BulkBusinessTypes` bean whose set gains a type: a hearing in that type's session accepted on the next submit (the 5-minute shared cache is tested in 002) | IT |
| Listing truncation, FR-009 | `ListingClientTest`: `pageCount` 2 with a page below this service's cap → truncated; `results` 4,000 with `pageCount` 1 → not truncated; `results` above the entries returned with `pageCount` 1 (application filtering) → not truncated; missing `pageCount` → 502; `BatchSubmitIT`: each through the submit (422, 400, 400) | WireMock, IT |
| US3 1, 2, FR-013, FR-014 | `NextHearingCheckTest` (sent or reference data short code, case ignored, only those lines named, decided before guards); `BulkGuardsTest` (group split and trimmed, never a substring; no definition on the date; `financial` `Y`/`y`) | unit |
| US3 3, 4 | `LineFieldCheckTest` (each field; `autoPopulateBooleanResult` as UUID: absent/absent, same, different, one absent; `nonStandaloneAncillaryResult` absent equals false; notepad for another definition and with no `resultDefinitionId`); `PromptCheckTest` (flattened address parts, unwrapped one-of child, repeat, required missing, hidden accepted); `PromptValueCheckTest` (one case per row of the type table, valid and invalid, `FIXLO` own text, `FIXLM`/`FIXLOM` multiple selections); `TemplateLinkCheckTest`; `StructureCheckTest` (`oneOf`, `atleastOneOf`, mandatory, conditionally mandatory, requirement met by a non-child line, optional branch at one and two levels, a conditionally mandatory optional ancestor, a `oneOf` child breaking pristineness, excluded); `PromptValueCheckTest` also covers `TIME` single-digit hours and the `DURATION` multiplicity and sequence limit | unit |
| US3 3–7, FR-016, FR-017 | `TemplateChecksIT`: each fault in `enforce` (400 with every problem, ordered), `log-only` (202, mode stored, one `difference` call each, WARN lines without values, counter), `off` (202, no notepad call); AECB in every mode; TEXT alone accepted | IT |
| US3 8, SC-005 | `TemplateParitySuiteIT`: every fixture under `parity/` through `POST /batches` in `enforce` → 202, every case in `parity/boundaries.json` → its expected outcome, the stored template equal to the fixture's (populated `autoPopulateBooleanResult` included, as 004 will read it) | IT |
| US3 9 | `TemplateChecksIT`: notepad gives no answer in `enforce` and in `log-only`, with another line failing a guard → 503 `DEPENDENCY_UNAVAILABLE`; in `off` the notepad stub is down and the submit is 202 | IT |
| US4 1–2, FR-020–FR-022 | `BatchSubmitIT`: one of five held elsewhere → 202, NOT_TAKEN row naming the holder; all held → 409, REFUSED batch, every row NOT_TAKEN with `caseIds` and `updatedAt`; replay → same 409 | IT |
| US4 3, SC-003 | `BatchTakeConcurrencyIT`: three simultaneous submits of the same 100 hearings, each hearing taken once, taken + not taken = 100 per batch; concurrent same `bulkId` → one batch; holder finishing mid-submit (taken or NOT_TAKEN, never both); take loop exhausted after 5 passes (store test hook) → 503 and nothing written | Testcontainers |
| Take bounds | `BatchTakeConcurrencyIT`: a holder transaction kept open on a conflicting insert beyond `lock_timeout` → 503, nothing written; a lost commit acknowledgement (store test hook fails the connection after `COMMIT`) → the recorded 202 read on a fresh connection; the same hook with another user's batch found under that `bulkId` → 409 `BULK_ID_REUSED`; the same hook with the verification read failing too → 503, then a resend with the same `bulkId` → the recorded 202; the same hook before `COMMIT` → 503, nothing written; a failure inside the take → 503, nothing written, no read back; the same hook with a batch that took nothing → the recorded 409 `NO_HEARINGS_TAKEN` | Testcontainers |
| Batch read bounds, bug E | `BatchReadBoundsIT`: a stored line with no `shortCode` string (absent, null, a number, not an object) or a template that is not an array → 503 `BATCH_DATA_CORRUPTED` with its detail and an ERROR line; both reads held up by a lock past `statement_timeout` → 503 within the bound; a read idle in its transaction past the bound → store failure | Testcontainers |
| US4 4, FR-023 | `BatchReadsIT` plus 001's queries on a seeded NOT_TAKEN row: hearing still listed by `GET /hearings`, not in `inFlightCount`, no "Failed to share" label | IT |
| US4 5 | `BatchSubmitIT`: the holder's row moved to a final status; a new `bulkId` takes the hearing | IT |
| US5 1, FR-004 | `BatchSubmitIT`: 101 → 400 with no stub called, 100 accepted; with `max-batch-size` 50 set at start-up, 51 → 400 and `GET /config` publishes 50 | IT |
| US5 2, FR-002 | `BatchSubmitIT`: each `INVALID_REQUEST` cause (undeclared property at line and prompt level included); no `CJSCPPUID` → the filter's 401; a non-UUID `CJSCPPUID` → 401 `UNAUTHENTICATED` | IT |
| US5 3 | `BatchSubmitIT`: other user, and same user with a hearing removed → 409 `BULK_ID_REUSED`, nothing changed | IT |
| US5 4–5, FR-006, FR-030 | `UsersGroupsProfileClientTest`, `OrganisationUnitClientTest`, `HearingClientTest`, `ResultDefinitionClientTest`, `NotepadClientTest`: 401, 403, 404, 408, 429, 500, 503, 504, connection reset, and each malformed body of the response checks → the mapped code; `NotepadClientTest` also reads a CP-shaped answer whose `promptChoices` entries carry no `ruleType` (as reference data sends them) and whose duration `children` carry string `minValue`/`maxValue` → accepted, while a `childResultDefinitions` entry without a valid `ruleType` → 502; `BatchSubmitIT`: one row per dependency through the submit | WireMock, IT |
| US6 1–2, FR-026–FR-028 | `BatchReadsIT`: detail of a mixed and a wholly refused batch (common row fields on both variants), order, 404, malformed `bulkId` → `INVALID_REQUEST`; list over 40 days with `days` 7, default 30, 0 and 91 and a bad `court` → `INVALID_FILTER`; no CP stub called; each stored value the contract does not define, on both reads → 503 `BATCH_DATA_CORRUPTED` (group Corrupted) | IT |
| US7 1–3, SC-008, FR-031, FR-031a, FR-036, FR-037 | `ActionHeaderFilterTest` (the three new mappings, other methods on the batch paths unmapped, `/batches/{id}/more` unmapped; the vendor media type guard is pinned by the tests delivered with it); `BatchSubmitIT`: the submit without the permission, or with the permissions read failing → 403, nothing called or stored (FR-036a); `AuthorisationIT`: a caller without the permission → 403 from every endpoint (the two reads included) with no stub called and nothing stored; a "Second Line Support" member without the permission → 200 from both reads, 403 from the submit, search and config; usersgroups permissions read failing → the filter's 403 from every endpoint, nothing called or stored | unit, IT |
| FR-016 start-up | `TemplateValidationModeBindingTest`: `Enforce`, `log_only` and an empty value stop the context; `modeInForce` called once | unit |
| FR-033, FR-033a, SC-007 | `TelemetryReferenceTest` (withheld for submitter id, defendant id, master defendant id; `batch_ref` random); `TemplateCheckMetricsTest` and `LoggingSubmitObserverTest` (the fields written, no expected or sent value); `SubmitLogPrivacyIT`: log capture over the suites with marker values in every personal data field listed in the spec and in prompt values, none found; a withheld `bulkId` never logged, and no line carries the `bulkId` before the decision; `RouteTemplateObservationConventionTest` and `BatchSubmitIT$TraceData` (the observation's key values captured in the running service): `http.url` is the route template, never the raw `bulkId` | unit, IT |
| FR-034 | `MigrationV2IT`: V1 rows in each status kept, `hearing_date` filled and equal to `hearing_day` (a write that makes them differ refused), REFUSED admitted, no other check widened | Testcontainers |
| Fixtures after V2 | The batch-store seed helpers of 001's and 002's suites (`HearingSearchIT`, `SearchLabelIT`, `BatchStateRepositoryIT` and the others that insert into `bulk_resulting`) and 002's quickstart seed write `hearing_date` (equal to `hearing_day`) and `template_validation_mode`, in the same task as V2, so those suites stay green once V2 is on `main` | Testcontainers, IT |
| FR-035, SC-006 | `ProblemDetailsHandlerTest` and every IT: each refusal's body validated against its 0.4.0 variant; the 0.4.0 `SubmitRequestProblem` codes pinned, with no `HEARING_DATE_OUT_OF_RANGE` (T058, T075) | unit, IT |
| No RESERVING | `MigrationV2IT` and `BatchSubmitIT`: no RESERVING value, `reserve_until` or REFUSED row written by any suite | IT |
| SC-001 | `SubmitTimingIT`: 100 hearings with WireMock fixed delays (hearing and notepad reads 100 ms, other reads 20 ms, parallelism 10, so reading hearings one at a time would take 10 s or more); asserts the call counts (one listing call per type, one result definition call, one notepad call per short code), at most 10 hearing and notepad reads in flight, and that `POST /batches` alone answers in under 5 s (`MAX_SUBMIT_MILLIS`, calibrated to the GitHub ubuntu runner: PR #37 CI run 51110066170, 1.5 s, dev team decision, 22 Dec 2026; revisit from the CI value after the push). After #37 is deployed to STE-42, an informational p95 run: about 20 submits of the same 100 hearings; all but the first are answered 409 `NO_HEARINGS_TAKEN` after the full read path, so they time the reads and checks, not the take (T057). The real SC-001 test (95% of valid 100-hearing submits under 10 s) is done in the NFT environment | IT, STE-42 (informational), NFT |

**Seams for the red run**, landed with the first test task of each story so each test compiles and
fails on an assertion: the ports (`SubmitterProfiles`, `CourtCentres`, `Hearings`, `BulkListings`,
`BatchStore`, `BatchRecords`, `SubmitObserver`, `ResultDefinitions`, `NotepadDefinitions`,
`TemplateCheckRecorder`) as interfaces; the records of data-model.md; the exceptions; the check
classes as stubs returning no problem; and `BatchesController` returning 501 problem details. In
order: User Story 5's request checks and fingerprint, then User Story 2's reads, User Story 3's
checks, User Story 4's take, User Story 1's end-to-end suite, User Story 6, then User Story 7.

## Project Structure

### Documentation (this feature)

```text
specs/003-batch-submit/
├── spec.md
├── plan.md
├── data-model.md
├── quickstart.md
└── contracts/
    └── consumed-apis.md
```

### Source Code

```text
src/main/java/uk/gov/hmcts/cp/bulkresulting/
├── submit/        StoredBatchSubmissionService (steps 3 to 11), RequestChecks (repeats, size),
│                  CourtConsistencyCheck, RequestFingerprint, TelemetryReference, BatchReads;
│                  records Submission, TemplateLine, TemplatePrompt, AttendanceType,
│                  SubmitterProfile, HearingFacts, SubmitResult, BatchView, BatchSummaryView;
│                  exceptions SubmitRequestRefused, HearingCheckRefused, TemplateRefused,
│                  NoHearingsTaken, BulkIdReused, SubmitterProfileUnavailable, BatchNotFound
│   └── port/      SubmitterProfiles, CourtCentres, Hearings, BulkListings, BatchStore,
│                  BatchRecords, SubmitObserver (default LoggingSubmitObserver)
│                  (002's search.port.BulkBusinessTypes reused)
├── template/      TemplateChecker (FR-019 order), NextHearingCheck, BulkGuards, LineFieldCheck,
│                  TemplateLinkCheck, PromptCheck, PromptValueCheck (one validator per prompt
│                  type), StructureCheck, TemplateProblem, TemplateDifference, TemplateCheck,
│                  TemplateValidationMode, ResultDefinitionFacts, NotepadDefinition
│   └── port/      ResultDefinitions, NotepadDefinitions, TemplateCheckRecorder
├── telemetry/     TemplateCheckMetrics (default TemplateCheckRecorder), LoggingSubmitObserver
│                  (default SubmitObserver): adapters of core ports, inside the coverage gate
├── batch/         JdbcBatchStore (take with its timeouts, uncertain-commit read, replay read,
│                  batch reads); BatchStateRepository unchanged
├── cp/            CpHttpClient (+ getJsonOrNotFound for reads 2 and 3: only a 404 is absent),
│                  UsersGroupsProfileClient,
│                  OrganisationUnitClient, HearingClient (get.hearing), ResultDefinitionClient,
│                  NotepadClient; ListingClient (+ listed hearing ids, pageCount); each with its
│                  response checks
├── filters/       ActionHeaderFilter (three new routes; already method-aware)
├── config/        BulkResultingProperties (+ templateValidation.mode, submit.take timeouts),
│                  SubmitDefaultsAutoConfiguration (@ConditionalOnMissingBean wiring of the two
│                  defaults only, TemplateCheckRecorder and SubmitObserver: an auto-configuration,
│                  so a replacement bean always wins)
└── web/           BatchesController, BatchModelMapper, CallerIdentityInterceptor (+ /batches),
                   ProblemDetailsHandler (new codes and variants, store failures, path vs query)
src/main/resources/
├── acl/bulkresulting-rules.drl       permission rule (search, config, submit); the two reads join when built
├── application.yaml                  template-validation.mode, take timeouts,
│                                     fail-on-unknown-properties
└── db/migration/V2__batch_submit.sql
docker/wiremock/mappings/             profile, organisation unit, get.hearing, result definitions,
                                      notepad stubs (synthetic)
src/test/resources/parity/<shortCode>.json   parity fixtures (synthetic; Template checks)
src/test/java/uk/gov/hmcts/cp/bulkresulting/
├── submit/, template/, telemetry/, cp/, filters/, web/   unit and WireMock tests (Test approach)
└── integration/   the IT suites named under Test approach
```

**Structure Decision**: one Spring Boot service, as 001. The submit and template rules sit in
`submit` and `template` behind ports; CP and store adapters stay in `cp` and `batch`; the
controller maps generated models only.

## Complexity Tracking

| Deviation | Why | Simpler alternative rejected |
|---|---|---|
| Principle IV: the profile read's refusal (401/403) answers 502 `DEPENDENCY_FAILED`, not 403 `DEPENDENCY_ACCESS_DENIED` (spec FR-006, User Story 5 scenario 4) | The user interface treats a 401 or 403 as signed out or unauthorised, and a caller can always read their own profile, so a refusal there is a dependency fault, not the user's lack of access | 403 `DEPENDENCY_ACCESS_DENIED`: would send a signed-in user to the unauthorised page for a usersgroups fault |
| `FixedBulkBusinessTypes` inherited until 002's User Story 5 (FR-010) | Reference data's filter is not yet live; 002 owns the adapter | Waiting for 002's User Story 5 to build the submit: blocks the slice on another team's change |

The bounded take loop and the handler's path-versus-query distinction are within the principles.
