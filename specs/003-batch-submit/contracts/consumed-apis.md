# Consumed Common Platform APIs: Submit a batch

Every call is a `GET` query under `CP_BASE_URL`, made as the submitter (`CJSCPPUID` unchanged;
`CPPCLIENTCORRELATIONID` when the request carried one), through `CpHttpClient`: connect and read
timeouts on every attempt; connect and read failures, 408, 429, 500, 502, 503 and 504 retried, three
attempts in all, doubling from 200 ms to a 2 s cap and honouring a delta-seconds `Retry-After`. The
submit sends no command and consumes no event. The batch reads call nothing.

A Common Platform query whose handler returns no payload answers **404**; the reads below say where
that means "absent" rather than a failure. Reads 2 and 3 use `getJsonOrNotFound`: only a 404 is
absent, and a 2xx with no body, a blank body or a JSON `null` is a bad response (502
`DEPENDENCY_FAILED`), never absent.

## Reads, in the order the submit makes them

| # | Query (name) | Path | Accept | Fields read |
|---|---|---|---|---|
| 1 | `usersgroups.get-logged-in-user-details` | `/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user` | `application/vnd.usersgroups.logged-in-user-details+json` | `userId`, `firstName`, `lastName` |
| 2 | `referencedata.query.organisation-unit` | `/referencedata-query-api/query/api/rest/referencedata/organisation-units/{courtCentreId}` | `application/vnd.referencedata.query.organisation-unit+json` | `oucode` |
| 3 | `hearing.get.hearing` (once per hearing, at most 10 in flight) | `/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}` | `application/vnd.hearing.get.hearing+json` | `hearing.courtCentre.id`, `hearing.hearingDays[].sittingDay`, `hearing.prosecutionCases[].id`, `hearing.prosecutionCases[].defendants[].id` and `.masterDefendantId` (the telemetry decision only; never stored or logged) |
| 4 | `referencedata.query.rota-business-types` (002's reader and shared 5-minute cache) | `/referencedata-query-api/query/api/rest/referencedata/rota-business-types?bulkResulting=true` | `application/vnd.referencedata.query.rota-business-types+json` | `rotaBusinessTypes[].typeCode`, only entries flagged bulk resulting (002's contract) |
| 5 | `listing.range.search.hearings` (once per bulk business type; never from the search's cache) | `/listing-query-api/query/api/rest/listing/hearings/range-search` | `application/vnd.listing.search.hearings+json` | `results` (the full count), `pageCount`, `hearings[].id` |
| 6 | `referencedata.query-result-definitions-by-ids` (one call, every mode) | `/referencedata-query-api/query/api/rest/referencedata/result-definitions?on={hearingDate}&ids={id,id,…}` | `application/vnd.referencedata.query-result-definitions-by-ids+json` | `resultDefinitions[]`: `id`, `shortCode`, `label`, `level`, `category`, `financial`, `resultDefinitionGroup`, `excludedFromResults` |
| 7 | `referencedata.notepad.parse-result-definition` (`enforce` and `log-only` only; once per distinct short code with a definition on the date; at most 10 in flight) | `/referencedata-query-api/query/api/rest/referencedata/definition?originalText={shortCode}&orderedDate={hearingDate}&hearingJurisdiction=MAGISTRATES` | `application/vnd.referencedata.notepad.parse-result-definition+json` | `resultDefinitionId`, `nonStandaloneAncillaryResult`, `autoPopulateBooleanResult` (a result definition id), `excludedFromResults`, `promptChoices[]` (`code`, `promptRef`, `label`, `type`, `hidden`, `required`, `multipleAllowed`, `fixedList`, `minLength`, `maxLength`, `minValue`, `maxValue`, `futureDate`, `durationSequence` (read when present; not carried today), `children` (for a duration: each unit's `label`, `minValue`, `maxValue`, the bounds as numeric strings; the address part fields; for a one-of, each child's `code`, `promptRef`, `label`, `componentType` or else `type`, bounds, `fixedList`, `multipleAllowed`, `futureDate`, `durationSequence` and its own duration `children`)), `conditionalMandatory`, `childResultDefinitions[]` (`code`, `shortCode`, `ruleType`, `excludedFromResults`; `childResultCodes` is not read) |

### Parameters and matching

- **1**: the caller's own profile. A 404 (no such user) or a missing or blank field is a failure
  (502), not an absence.
- **2**: read with `getJsonOrNotFound`: 404 → `COURT_NOT_FOUND`; a 200 object without `oucode` (or
  with `oucode` null) is the same; a 2xx with no body, a blank body or a JSON `null` → 502
  `DEPENDENCY_FAILED`.
  The OU code is used only as listing's `ouCode`.
- **3**: read with `getJsonOrNotFound`. Hearing answers 200 with no `hearing` for an id it does not
  hold, and for a deputy district judge or recorder outside their accessible cases; that, or a 404,
  is `HEARING_NOT_FOUND`; a 2xx with no body, a blank body or a JSON `null` → 502
  `DEPENDENCY_FAILED`. Hearing refuses (403) a hearing with a court application whose type the
  user may not view; that refuses the whole submit (403). `sittingDay` is an ISO date-time; its
  first ten characters are compared with `hearingDate`. Case ids are kept in hearing's order.
- **4**: a pending dependency. The bulk filter and per-entry flag are proposed and not yet in
  reference data's published query, which today filters only by type code and jurisdiction; their
  names and the answer when no entry is flagged are confirmed in 002 before its User Story 5. Until
  then 002 binds its fixed adapter (`ENF`, `ENF_AUTO`) and this read is not made; from 002's User
  Story 5 the reference data adapter is bound everywhere (no per-environment switch), so reference
  data's change must be live in an environment before this service is deployed there. 002's adapter
  keeps only entries whose own flag is `true`: an answer without the flag yields no type, and the
  submit answers 502.
- **5**: `allocated=true`, `jurisdictionType=MAGISTRATES`, `ouCode` (from 2), `startDate` and
  `endDate` both `hearingDate`, `businessType`, `useMaxPageSize=true`; no `courtRoomId` or
  `courtSession` (listing needs `businessType` or `courtSession` with `ouCode`). Every
  `hearings[].id` counts, whether or not the entry has a hearing day. Listing pages at its own
  maximum page size (configured in listing, 4,000 by default, possibly lower than this service's
  `listing-max-results`) and computes `pageCount` from the page size it used, so the answer is
  truncated exactly when `pageCount` is above 1; this service's cap is not used to infer truncation
  at submit. Listing drops hearings whose court application type the user may not view after paging,
  so `results` may exceed the entries returned; that is not truncation (hearing's read refuses such
  a hearing first). No integer `results`, or a `pageCount` missing or not an integer → 502.
- **6**: `ids` is comma-separated, distinct; the other media types of `/result-definitions` ignore
  `ids`, so this one is required. Reference data returns the definitions valid on `on`; an id
  missing from the answer has no definition on that date (`NOT_BULK_RESULT`, naming it). `financial`
  is a one-character string, `Y` (case ignored) meaning financial. `resultDefinitionGroup` is a
  comma-separated string, split, trimmed and compared with `BulkResulting` ignoring case. `level` is
  C, D or O.
- **7**: called as the hearing UI calls it, with the definition's short code. The prompt `id` the UI
  sends is the prompt choice's `code`. `autoPopulateBooleanResult` is a result definition id (a UUID),
  not a boolean; it is compared as an optional UUID. An answer whose `resultDefinitionId` is not
  the line's, or a well-formed answer with no `resultDefinitionId` (reference data answers 200 with
  the id and prompt choices absent when it cannot resolve the short code), is a `LINE_FIELD`
  difference on `resultDefinitionId`, and that line's prompt and structure checks are skipped.
  `conditionalMandatory` relaxes the parent's `mandatory` child rule, as the hearing UI applies it.

## Response checks

`CpHttpClient` accepts any parsed JSON; each adapter then checks the 2xx body it reads, field by
field, before anything is judged. A body that fails its check is malformed: 502 `DEPENDENCY_FAILED`,
never a user validation error and never a logged difference followed by acceptance. Fields not
listed are not read.

| Read | Required on a 2xx (otherwise 502) | Absent, as listed under Parameters |
|---|---|---|
| 1 | an object; `userId` a UUID equal to the caller's id; `firstName`, `lastName` non-blank strings | none (a 404 is 502) |
| 2 | an object; `oucode`, when present, a non-blank string | 404, or no `oucode` → `COURT_NOT_FOUND` |
| 3 | an object; when `hearing` is present: an object with `courtCentre.id` a UUID, `hearingDays` an array whose `sittingDay` values are strings of at least ten characters starting with an ISO date, `prosecutionCases` absent or an array whose `id` and each `defendants[].id` are UUIDs (`masterDefendantId` a UUID when present); a 2xx with no body, a blank body or a JSON `null` is unreadable (502 `DEPENDENCY_FAILED`), never read as no hearing | 404, or no `hearing` → `HEARING_NOT_FOUND` |
| 4 | as 002's adapter checks it | none |
| 5 | an object; `results` and `pageCount` integers; `hearings` absent or an array whose entries each have a UUID `id` | none |
| 6 | an object; `resultDefinitions` an array (possibly empty); each entry an object with a UUID `id`, non-blank `shortCode`, `label` a string, `level` one of C, D, O, `category` a string, `financial` and `resultDefinitionGroup` strings when present, `excludedFromResults` a boolean when present | an id missing from the array → `NOT_BULK_RESULT` |
| 7 | an object; `resultDefinitionId` a UUID when present; `nonStandaloneAncillaryResult`, `excludedFromResults`, `conditionalMandatory` booleans when present; `autoPopulateBooleanResult` a UUID when present; `promptChoices` an array when present, each entry an object whose `code` is a non-blank string (no `ruleType` is read or required on a prompt; reference data does not send one), its `fixedList` an array of strings when present, its `minLength`, `maxLength`, `minValue` and `maxValue` strings or numbers when present, its `durationSequence` a whole number or a string of one to nine digits when present, its `children`, when present, an array of objects whose `minLength` and `maxLength` are strings or numbers and whose duration `minValue` and `maxValue` are numeric strings (reference data sends them as strings) or numbers when present (blank sets no bound); `childResultDefinitions` an array when present, each entry an object whose `code` is a non-blank string, `ruleType` one of `mandatory`, `optional`, `oneOf`, `atleastOneOf` (`childResultCodes` is not read, so not checked); a one-of's child, when present, with its `fixedList`, its `minLength`, `maxLength`, `minValue` and `maxValue` (strings or numbers, read as sent, not as a duration unit's numeric bound), `durationSequence` and duration `children` checked as a prompt choice's are (the top-level `shortCode` is not read: the line's short code is compared against read 6) | no `resultDefinitionId` → a `LINE_FIELD` difference (above) |

## Failure mapping

| Read | No answer | Refused (401/403) | Other error, unreadable | Not found / empty |
|---|---|---|---|---|
| 1 | 503 `AUTHORISATION_UNAVAILABLE` | 502 `DEPENDENCY_FAILED` | 502 `DEPENDENCY_FAILED` | 404 or a missing field: 502 `DEPENDENCY_FAILED` |
| 2 | 503 `DEPENDENCY_UNAVAILABLE` | 403 `DEPENDENCY_ACCESS_DENIED` | 502 `DEPENDENCY_FAILED` | 400 `COURT_NOT_FOUND` |
| 3 | 503 | 403 (even for one hearing) | 502 (a 2xx with no body, a blank body or a JSON `null` included) | 400 `HEARING_NOT_FOUND` (a 404, or no `hearing`) |
| 4 | 503 | 403 | 502 | no bulk type: 502 |
| 5 | 503 | 403 | 502 | hearing absent: 400 `HEARING_NOT_BULK_BUSINESS_TYPE`, or 422 `TOO_MANY_RESULTS` when an answer was truncated |
| 6 | 503 | 403 | 502 | id absent: a `NOT_BULK_RESULT` problem |
| 7 | 503 | 403 | 502 | (a failure refuses even when a guard would also refuse) |

"No answer" is a connect or read failure, a timeout, or 408, 429, 503 or 504 on the last attempt.
A 500 or 502 on the last attempt is "other error". Where several parallel reads fail, the failure of
the first in request order decides.

## Access rules on the Common Platform side

| Read | Rule |
|---|---|
| 1 | any caller |
| 2, 4, 6, 7 | any identified user |
| 3 | listed groups only; a user holding only the bulk resulting role is refused (403) until hearing's rule admits the role or permission |
| 5 | listed groups only; the same applies until listing's rule admits it |

## Inbound authorisation (this service)

The authorisation filter reads `/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions`
(`application/vnd.usersgroups.get-logged-in-user-permissions+json`) as the caller before the
endpoint runs. On any failure it carries on with no groups or permissions, so
every permission rule refuses with the filter's own 403 (spec FR-037).

| Endpoint | Action (`CPP-ACTION`) | Permission rule (the reads join when built) |
|---|---|---|
| `POST /batches` | `bulkresulting.submit-batch` | "Bulk resulting for Enforcement" |
| `GET /batches/{bulkId}` | `bulkresulting.get-batch` | "Bulk resulting for Enforcement", or a member of the group "Second Line Support" |
| `GET /batches` | `bulkresulting.list-batches` | "Bulk resulting for Enforcement", or a member of the group "Second Line Support" |

"Second Line Support" is an existing usersgroups group, read from the same permissions answer
(`groups[]`); no new role. It admits only the two batch reads (spec FR-036).
