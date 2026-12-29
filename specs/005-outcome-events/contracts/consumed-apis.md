# Consumed Common Platform interfaces: 005-outcome-events

This feature sends **no hearing command** (FR-026). It consumes hearing's public events from the
Common Platform broker ([hearing-public-events.md](hearing-public-events.md)) and makes one query
call, below. The REST contract is unchanged: no endpoint or field is added (api 0.4.0, the release 003 pins).

## Query: the day's shared results (STATE "207" only)

| | |
|---|---|
| API | hearing query API |
| Name | `hearing.get-share-result-v2` |
| Method and path | `GET {CP_BASE_URL}/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}/{hearingDay}/share-results` |
| `hearingDay` | the batch's hearing date, `yyyy-MM-dd` |
| Accept | `application/vnd.hearing.get-share-result-v2+json` |
| `CJSCPPUID` | the submitter: `bulk_resulting.created_by` of the event's batch. Never a system user |
| `CPPCLIENTCORRELATIONID` | not sent (a query raises no event, and no inbound request is being served) |
| Timeouts | the pipeline's connect and read timeouts (004; 2 s and 15 s to start); no in-process retry |
| When | applying a `manage-results-failed` with STATE "207" for a share the row recorded as sent, while the row is neither final nor parked with ALL_TARGETS_SHARED_PENDING. One call per application; a later re-application reads again |

**Fields read** (only these; the response is not stored or logged):
`resultLines[].resultLineId`, `resultLines[].offenceId`, `resultLines[].sharedDate`,
`resultLines[].delegatedPowers.userId`.

- `sharedDate`, where present, is exactly `yyyy-MM-dd`, the whole value: any other (a date with a time, a
  non-text value, an impossible date) is an unreadable answer (below). Missing or null, the line is not
  shared.
- A line with a `sharedDate` is a shared line. No shared line (an empty list included) means the day
  is not yet shown shared: hearing's read model lags its aggregate.
- **This batch's lines**: a shared line whose `resultLineId` equals the deterministic id 004's
  `ResultLineIds` builds from this `bulkId`, the hearing id, the line's own `offenceId` and one of
  the batch's template line indexes (0 to the template line count less 1). A line with no
  `offenceId` is never this batch's. Once every offence in the row's `read_targets` has a shared
  line, one of this batch's is enough for SUCCESS, whatever other lines (a clerk's, or another
  batch's, whose ids are built from another `bulkId`) are shared with it. A day shared on only some
  of those offences is partly shared and settles nothing (004's shared-day rule).
- **SUCCESS**: `shared_by` = the batch's `created_by` (the submitter), never the
  `delegatedPowers.userId` a line names; `shared_at` = the latest `sharedDate` of this batch's shared
  lines (start of day, Europe/London), not a later one of another sharer's (dev team decision, 22 Dec 2026).
- **SHARED_ELSEWHERE**: `shared_by` = the first shared line's `delegatedPowers.userId`, `shared_at` = the
  latest `sharedDate` (start of day, Europe/London), each where hearing gives it. The user id is kept on
  the row for support and never logged.

The shared-day judgement (`SharedDayRule`) and the line-id recognition (`ResultLineIds`) are 004's,
called unchanged; the call itself goes through 004's `HearingQueries` port and its
`HearingReadClient`. Tests stub a response that mixes this batch's lines with another batch's
(SUCCESS) and one with only another batch's lines for the same hearing (SHARED_ELSEWHERE).

**Outcomes of the call**:

| Result | Hearing row |
|---|---|
| 200, every `read_targets` offence shared, a line of this batch's among them | SUCCESS |
| 200, every `read_targets` offence shared, none of this batch's | SHARED_ELSEWHERE |
| 200, nothing shared, or only some `read_targets` offences shared | UNCONFIRMED, ALL_TARGETS_SHARED_PENDING |
| 401, 403 | NOT_ELIGIBLE, NOT_PERMITTED |
| 400, 404, 409, 415, any other 4xx | TECHNICAL_FAILURE, REQUEST_REJECTED |
| 408, 429, 5xx, connect or read timeout, refused or reset connection, unreadable 2xx body | UNCONFIRMED, ALL_TARGETS_SHARED_PENDING |

A failed or refused call is logged once: dependency `hearing`, operation, HTTP status or failure
kind, elapsed time. Never the body.

**Access**: hearing's query access rule for `hearing.get-share-result-v2` admits members of named
groups (court clerks and legal advisers among them). It must admit the submitter of a bulk batch
(cross-team; listed under the spec's Dependencies).

## Not called

No hearing command, listing, progression, reference data, usersgroups or results validator call is
made by this feature. The hearing commands that produce the events below are sent by 004.
