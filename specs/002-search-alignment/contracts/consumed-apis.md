# Consumed Common Platform APIs (search alignment)

All calls are `GET` queries, made as the user (`CJSCPPUID` unchanged; `CPPCLIENTCORRELATIONID` when
the user interface sent one), under `CP_BASE_URL`, through 001's `CpHttpClient`: its connect and
read timeouts, its retries (connect and read failures, 408, 429, 500, 502, 503 and 504; 3 attempts,
200 ms doubling to 2 s, honouring a delta-seconds `Retry-After`) and its mapping, unchanged:

| Received (after the retries where retried) | Answer |
|---|---|
| 401 or 403 | 403 `DEPENDENCY_ACCESS_DENIED` |
| connect or read failure, 408, 429, 503, 504 | 503 `DEPENDENCY_UNAVAILABLE` |
| 500, 502, any other status, or an unreadable body | 502 `DEPENDENCY_FAILED` |

No placement is read (FR-005). No event is consumed.

| API | Query name | Path | Accept | Fields read |
|---|---|---|---|---|
| reference data (new) | `referencedata.query.rota-business-types` | `/referencedata-query-api/query/api/rest/referencedata/rota-business-types?bulkResulting=true` | `application/vnd.referencedata.query.rota-business-types+json` | `rotaBusinessTypes[]`: `typeCode`, `bulkResulting`; only entries with `bulkResulting` `true` count |
| reference data | `referencedata.query.courtrooms` (001) | `/referencedata-query-api/query/api/rest/referencedata/courtrooms?oucode=` | `application/vnd.referencedata.ou-courtrooms+json` | `organisationunits[].id` (court centre), `courtrooms[].id` / `courtroomName` |
| listing | `listing.range.search.hearings` (001) | `/listing-query-api/query/api/rest/listing/hearings/range-search` | `application/vnd.listing.search.hearings+json` | `results` (unpaged total), `pageCount`, `hearings[]` (`id`, `type.description`, `hearingDays[0].hearingDate` / `courtRoomId`, `hearingDayCount`, `listedCases[]`) |
| hearing | `hearing.get.hearings` (001) | `/hearing-query-api/query/api/rest/hearing/hearings?date&courtCentreId&roomId` | `application/vnd.hearing.get.hearings+json` | `hearingSummaries[].hasSharedResults`, `hearingDays[].hasSharedResults` for the date, `courtApplicationSummaries` |
| hearing (new) | `hearing.get-draft-result-v2` | `/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}/{hearingDay}/draft-result` | `application/vnd.hearing.get-draft-result-v2+json` | Top-level `version`; `body` and `__metadata__`; `targets` (presence only) |
| progression | `progression.query.prosecutioncase-v2` (001) | `/progression-query-api/query/api/rest/progression/prosecutioncases/{caseId}` | `application/vnd.progression.query.prosecutioncase-v2+json` | `prosecutionCase.relatedUrn`; a 200 with no body means none |

## Rota business types (new)

- The endpoint exists today with the query parameters `typeCode` and `jurisdiction` and the entry
  fields `id`, `seqNum`, `typeCode`, `typeDescription`, `slot`, `duration`, `validFrom`, `validTo`
  and `jurisdiction`. With no `jurisdiction`, reference data answers for the magistrates'
  jurisdiction; it returns only entries valid at the time of the read, so the adapter does not
  apply validity dates again. With neither parameter and no entry, the answer is an empty
  `rotaBusinessTypes`; with a `typeCode` or `jurisdiction` that matches nothing, it is 404 (→ 502).
- The bulk filter parameter and the per-entry flag are both `bulkResulting` (T031, recorded
  9 Dec 2026 from reference data's `team/CRA-395` branch, PR hmcts/cpp-context-reference-data#464,
  not yet on reference data's `main` or released). Reference data adds the boolean column
  `rota_business_type.is_bulk_resulting_enabled` (not null, default `false`), the optional query
  parameter `bulkResulting` and the entry field `bulkResulting` on every entry. With
  `bulkResulting=true` the query keeps its jurisdiction default (none sent: the magistrates'
  jurisdiction) and its validity dates and adds the flag. This service sends `bulkResulting=true`
  and nothing else. When no entry is flagged and neither `typeCode` nor `jurisdiction` is sent, the
  answer is 200 with an empty `rotaBusinessTypes` (→ 502 here); a 404 is also treated as 502. The
  names are constants in one adapter.
- Rollout prerequisite of User Story 5, still open: reference data's change released in a test
  environment and, before merge, in every environment this service is deployed to; and the flag
  set to `true` for the bulk business types by a reference data load (the change itself sets none,
  so until the load every search answers 502).
- Reference data ignores query parameters it does not declare, so an environment without the change
  returns every type with no flag: no entry counts, and the search answers 502.
- Admitted for any request with a user id.
- Cached for at most 5 minutes in one shared entry; a failure is never cached.

## Draft read (new)

- `hearingDay` is the searched date as ISO `yyyy-MM-dd`. One call per hearing left after the share
  state, the in-flight rule and the shared-by-bulk rule; at most 10 in flight per search; never
  cached. Hearing has no query that returns drafts for several hearings.
- Hearing returns the stored draft as it was saved, or, with no draft for that hearing and day, the
  hearing's targets as `{"targets": [...]}` (the array always present, possibly empty, also for an
  unknown hearing id). A stored draft row with no day matches every day.
- The parser is defined by the answers it accepts, in the table below, not by what hearing's
  save path enforces. Hearing's save command schema declares a top-level integer `version`, and
  bulk always sends one. The hearing user interface can be configured to send a compressed form,
  a string `body` plus `__metadata__` with no top-level `version`; whether hearing stores it is not
  relied on. If such an answer is ever read, it is a draft that is not bulk's, so it is never
  mistaken for "no draft"; if it never is, the branch costs nothing.

| Answer | Meaning |
|---|---|
| Top-level `version` that is a whole number and `resultLines` absent or an empty object | No draft (an empty draft, e.g. after a clerk deleted every result; decided 18 Dec 2026). Its version is kept for 004's next save |
| Top-level `version` that is a whole number, with result lines | A draft with that version; bulk's own only when `bulk_draft_owner` holds that version for the hearing and date |
| No `version`; `body` a string and `__metadata__` an object | A draft that is not bulk's; not decoded |
| No `version`; `targets` an array | No draft |
| Anything else: empty body, `{}`, a non-integer `version`, any other shape | Unusable → 502 `DEPENDENCY_FAILED` |
| 401 or 403 | 403 `DEPENDENCY_ACCESS_DENIED` |
| Connect or read failure, 408, 429, 503 or 504 after retries | 503 `DEPENDENCY_UNAVAILABLE` |
| 500 or 502 after retries, any other status | 502 `DEPENDENCY_FAILED` |

- Access: hearing's rule for this query admits listing officers, court clerks, legal advisers,
  judiciary, court associates, court administrators, operational delivery admin and system users. A
  user holding only the bulk permission needs that rule widened; until then the search answers 403.

## Changed handling of 001's reads

| Read | Change |
|---|---|
| listing range search | `businessType` is each bulk business type in turn (every one when none is given), merged by hearing id. An empty body, or a body whose `results` is missing or not an integer, is 502 (was: the number of hearings returned); a `pageCount` present and not an integer is 502. A `results` at or above the configured cap, or a `pageCount` above 1, for any type is 422 `TOO_MANY_RESULTS` |
| reference data courtrooms | A courtroom whose name is missing or blank has no name: absent from its group and sorted last |

Listing pages its answer at `listing.query.rangeSearch.maxPageSize` (4,000 by default), set
separately from this service's `BULK_LISTING_MAX_RESULTS`. Deployment rule: ours is no higher than
listing's; `pageCount` above 1 means listing returned only part of the list, and is refused rather
than shown as complete.

Listing parameters are otherwise 001's: `allocated=true`, `jurisdictionType=MAGISTRATES`, `ouCode`,
`startDate` = `endDate` = the hearing date, `courtRoomId` and `courtSession` (AM, PM or AD; left out
for any) when given, `useMaxPageSize=true`.
