# Consumed Common Platform APIs: Reconcile

Reconcile sends **no command** and consumes **no event**. It makes two `GET` reads of hearing, under
`CP_BASE_URL`, both as the batch's submitter.

| Header | Value |
|---|---|
| `CJSCPPUID` | `bulk_resulting.created_by` of the row's batch; no system user, no fallback |
| `Accept` | the query's media type below |
| `CPPCLIENTCORRELATIONID` | not sent (no inbound request) |

Both reads go through 004's `HearingReadClient` on a `PipelineHttpClient` of reconcile's own,
built with reconcile's connect timeout (2 s) and read timeout (10 s). **One attempt**: the client
has no in-process retry, and the next run reads again. At most 10 reads in flight. The client
returns a `CallResult` and logs nothing; `ReconcileHearingReader` decodes the 2xx body itself by the
rules below and writes the one line for a failed or refused read.

## `hearing.get-share-result-v2`

| | |
|---|---|
| Path | `/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}/{hearingDay}/share-results` |
| `hearingDay` | the batch's `hearing_date`, ISO `yyyy-MM-dd` |
| Accept | `application/vnd.hearing.get-share-result-v2+json` |
| Read | `resultLines[]`: `resultLineId`, `offenceId`, `sharedDate` (`yyyy-MM-dd`), `delegatedPowers.userId` |
| Used for | every UNCONFIRMED row read in a run and every give-up check |

- A readable answer is a JSON object whose `resultLines` is an array (empty allowed), each line
  with a UUID `resultLineId`, `offenceId`, where present, a UUID, and `sharedDate`, where present,
  an ISO date. A blank or non-JSON
  body, a missing or non-array `resultLines`, or a line breaking these rules is a **failed read**.
- There is **no day-level shared flag**: a line with a `sharedDate` is a shared line. Lines
  without a `sharedDate` can exist from the older draft path and are ignored.
- The day is judged by 004's `SharedDayRule` over the target offences (the offence ids in the
  row's `read_targets`): **SHARED** when every target offence has a shared line, **PARTLY_SHARED**
  when some shared line exists but some target offence has none, **NOT_SHARED** with no shared line
  (an empty `resultLines`, which is also the answer for an unknown hearing or day). A shared line
  for an offence outside the target set, or with no `offenceId`, counts for neither side.
- This batch's lines are recognised by `resultLineId` against 004's `ResultLineIds` built from the
  batch, the hearing, the line's own `offenceId` and a template line index; a line with no
  `offenceId` is never this batch's. SHARED with one or more of this batch's lines → SUCCESS;
  SHARED with none → SHARED_ELSEWHERE; PARTLY_SHARED settles nothing (data-model.md, Settling).
- For SHARED_ELSEWHERE, 004's `SharedDayRule` records `shared_by` = the first shared line's
  `delegatedPowers.userId` and `shared_at` = the latest `sharedDate` at the start of that day,
  Europe/London, as a `TIMESTAMPTZ`; each null when absent. Hearing gives no other sharer field.
  Neither is ever logged.
- For SUCCESS, `shared_by` = the batch's `created_by` (the submitter, never a line's sharer) and `shared_at` = the latest `sharedDate` of this batch's shared lines at the start of that day, Europe/London (Sachin, technical decision, 22 Dec 2026).
- The query's schema declares `minItems: 1`; hearing does not enforce it on the answer, so an
  empty list is handled as above.

## `hearing.get-draft-result-v2`

| | |
|---|---|
| Path | `/hearing-query-api/query/api/rest/hearing/hearings/{hearingId}/{hearingDay}/draft-result` |
| `hearingDay` | the batch's `hearing_date`, ISO `yyyy-MM-dd` |
| Accept | `application/vnd.hearing.get-draft-result-v2+json` |
| Read | top-level `version`; the keys (line ids) of `resultLines` |
| Used for | a resume candidate, a save-resend candidate (step DRAFT_SENT) included; under the FR-028 alternative only, also a give-up at step DRAFT_SENT and its later checks (data-model.md, "When each read is made") |

Hearing answers the stored payload of the last `save-draft-result-v2` for that day as saved, or,
with no draft, the older `{ "targets": [ … ] }` shape. A stored payload has one of two forms: the
uncompressed draft (`version` and `resultLines` keyed by line id), which bulk writes, or the
hearing UI's compressed draft (a string `body` holding the compressed draft, plus `__metadata__`,
no top-level `version`), which bulk never writes. The query's published example shows a
`draftResults[]` wrapper that hearing does not return.

The answer is classified by the shared `cp/hearing/DraftAnswerParser` (moved by 004 from 002's
`HearingDraftClient`) and judged by 004's `DraftRule`; reconcile has no parser of its own, so the
search, the pipeline and reconcile cannot drift:

| Parser result | Outcome here |
|---|---|
| a draft with its `version` | past the save, resume only when `DraftRule` finds it bulk's own at `version_read + 1` (default: `bulk_draft_owner` names this batch at that version; alternative: every line-id key is this batch's, the parser then also returning the keys); otherwise another writer's draft, no resume. At the save step: at `version_read`, save resend (bulk's save never landed); at `version_read + 1` with no confirmation, no resume (given up at the deadline); any other version, no resume |
| a draft that is not bulk's (the UI's compressed form; not decompressed or decoded) | another writer's draft: no resume, never a failed read |
| no draft (`targets`, no `version`; or an empty draft: integer `version`, no result lines, decided 18 Dec 2026) | **no draft**: no resume past the save; at the save step, save resend when its version (0 for `targets`) is `version_read`, otherwise no resume |
| unreadable (what `DraftRule` maps to UNREADABLE_RESPONSE) | **failed read** |

## Outcomes of a read

| Answer | Either read on an UNCONFIRMED row | Either read in a give-up check |
|---|---|---|
| 2xx, readable by the rules above | judged as above | judged as above |
| 401, 403 | NOT_ELIGIBLE (NOT_PERMITTED); a failed read on a row parked ALL_TARGETS_SHARED_PENDING | failed read |
| Timeout, connect failure, reset, 408, 429, 5xx | failed read | failed read |
| Any other status (400, 404, 409 …), 2xx not readable by the rules above | failed read | failed read |

A failed read is never "not shared" or "no draft": the row is unchanged, except at its give-up
deadline, when it is given up unverified (NOT_SHARED) or as SHARED_ELSEWHERE (UNATTRIBUTED) for a
row parked ALL_TARGETS_SHARED_PENDING; a give-up check records only its check time. Each failed
or refused read is logged once by `ReconcileHearingReader` (operation, HTTP status or failure kind,
elapsed) and counted in the run line; never the body.

## Access

Hearing authorises each query independently, by the stored submitter's groups at the time of the
read; bulk's own submit rule (which requires "Bulk resulting for Enforcement", 003 FR-036a) guarantees
neither. The share-result query admits a narrower set of groups than the draft query (it does not
admit System Users, which reconcile never uses). Either query may therefore answer 403 for a
submitter who could submit, or whose groups were later removed; that is a refused read, handled as
above.
