# Consumed Common Platform APIs (pipeline)

Under `CP_BASE_URL`. Every call carries `CJSCPPUID` = the submitter's id stored on the batch.
Commands also carry `CPPCLIENTCORRELATIONID` = `bulkId:hearingId:hearingDay:attempt:step[:defendantId]`
(`hearingDay` `yyyy-MM-dd`; `step` `save`, `att` or `share`; defendant on `att` only). Hearing's
framework maps that header to the command's client correlation id, which its events carry.
Queries send no correlation id. Connect 2 s, read 15 s, each request also bounded by the run's
processing deadline; no in-process retry. Commands are sent over HTTP/1.1 with the body serialised
before the call and an exact `Content-Length`.

## Hearing commands (`/hearing-command-api/command/api/rest/hearing`), all answer 202

| Command | Method and path | Content-Type | Body |
|---|---|---|---|
| `hearing.save-draft-result-v2` | `POST /hearings/{hearingId}/{hearingDay}` | `application/vnd.hearing.save-draft-result-v2+json` | `hearingId`, `hearingDay`, `version` (L + 1), `resultLines` (object keyed by line id), `relations[]` (`resultLineId`, `childResultLineIds`, `ruleType`), `shadowListedOffenceIds` `[]`, `__metadata__` `{version: 1}`. Required by hearing: `hearingId`, `version`, `__metadata__` |
| `hearing.update-defendant-attendance-on-hearing-day` | `POST /hearings` | `application/vnd.hearing.update-defendant-attendance-on-hearing-day+json` | `hearingId`, `defendantId`, `attendanceDay` `{day, attendanceType}`; `attendanceType` IN_PERSON, BY_VIDEO or NOT_PRESENT; no other property allowed |
| `hearing.share-days-results` | `POST /hearings/{hearingId}/{hearingDay}` | `application/vnd.hearing.shared-results+json` | `courtClerk` `{userId, firstName, lastName}`, `version` (L + 1), `resultLines[]` (min 1) |

**Share line**: required `orderedDate`, `resultLineId`, `isModified`, `isComplete`. Sent:
`resultLineId`, `childResultLineIds`, `offenceId`, `defendantId`, `masterDefendantId`, `caseId`,
`resultDefinitionId`, `shortCode`, `resultLabel`, `level` (CASE, DEFENDANT, OFFENCE), `category`,
`nonStandaloneAncillaryResult`, `autoPopulateBooleanResult`, `prompts[]` (`id`, `promptRef`,
`label`, `value`, `welshValue`; no other property allowed), `orderedDate` (batch hearing date),
`sharedDate` (today, Europe/London), `delegatedPowers` (= `courtClerk`), `isComplete` true,
`isModified` true, `draftResult` `"{}"`, `shadowListed` false. `delegatedPowers` is accepted only
on a line, never at the top level. `autoPopulateBooleanResult` is carried unchanged from the stored
template line: in the hearing UI's lines it is a result definition id (a UUID string), which
contract 0.4.0, the release 003 pins, types as such (003's contract point).

**Draft body** (FR-025, settled by the draft spike, STE-42, 18 Dec 2026; golden files
`src/test/resources/draft/{WDN,NBWT,BWTD,BWTU,TEXT,ACNOTE}.json`): `version` (L + 1), `hearingId`,
`hearingDay`, `delegatedPowers` `true` (the hearing UI keeps the "Delegated powers activity" choice as
this top-level boolean and, when a clerk shares the draft, adds `delegatedPowers` = the clerk to each
line only when it is true; bulk always shares with delegated powers, FR-023. Confirmed on STE-42: the UI writes only this
field for it, and a bulk-written draft carrying it loads as "Delegated powers in use" and shares with
`delegatedPowers` on the line; `draft-spike/README.md`), `relations[]`, `resultLines` (an object keyed by `resultLineId`),
`shadowListedOffenceIds` `[]`, `__metadata__` `{"version": 1}`. No `isResetResults`.

**Draft line** (one per template line per offence read, as for the share): `resultLineId` (the same
id as the share line, `ResultLineIds`), `label` (the template's `resultLabel`), `valid` `true`,
`caseId`, `defendantId`, `masterDefendantId`, `offenceId`, `category`, `shortCode` and
`originalText` (both the template line's `shortCode` as stored; the hearing UI writes what the clerk
typed, lower case, and the spike showed upper case loads and shares unchanged), `orderedDate` (batch
hearing date), `resultLevel` (C, D, O from CASE, DEFENDANT, OFFENCE), `unscheduled` `false`,
`isDeemedServed` `false`, `unresolvedParts` `[]`, `resultPrompts`, `resultDefinitionId`,
`resultDefinitionGroup` (the definition's, reference data), `nonStandaloneAncillaryResult` (absent
read as false), `autoPopulateBooleanResult` only when the template line has it. Never written:
`delegatedPowers` on a line, `conditionalMandatory`, `promptChoices`, `childResultDefinitions`,
`excludedFromResults`, `bailStatusCode`.

**Draft prompts**: in template order, each template prompt matched by `promptRef` to the result
definition's prompt `reference` (reference data, below) and written `{type, label, value, promptId,
promptRef}`: `type` the definition prompt's type, `label`, `value` and `promptId` (= the template
prompt's `id`) as the template holds them. A prompt whose definition type is `NAMEADDRESS` or
`ADDRESS` is a part: parts with the same `referenceDataKey` are grouped, at the first part's place,
under one prompt `{type, label: componentLabel, value: [parts], promptId: the definition prompt id,
promptRef: referenceDataKey}`, each part written `{type: "TXT", label, value, promptId, promptRef}`.
Values are strings as the template holds them (DATE `yyyy-MM-dd`, FIXL the list text). That holds for
the types the bulk results use (TXT, FIXL, INT, DATE, TIME and the name and address parts); the share's
flat prompts are never copied in as they are. Typed values (BOOLEAN, YESBOX, DURATION, FIXLM, FIXLOM),
the ONEOF wrapper and child lines come with AECB in 008, which specifies their draft form. A template line whose definition, or a prompt whose definition
prompt, is missing on the date cannot be drafted: the row becomes TECHNICAL_FAILURE (TEMPLATE_LINK)
before the save is sent, as for FR-026a; nothing is guessed. Reference data unreachable or answering
a failure is a call result like any other (FR-034).

**Relations**: exactly one entry per line: `resultLineId`, `childResultLineIds` (remapped to this
hearing's line ids), `ruleType` `standalone` for a line with no parent, otherwise the `ruleType` of the
child in its parent definition's `resultDefinitionRules` (the hearing UI writes `mandatory` for
NHMC under AECB). The bulk screen sends no child lines today (`childLineIds` `[]`), and 003 refuses
every next-hearing line (`AECB_NOT_SUPPORTED`) until 008.

**Draft form**: the uncompressed form only. The hearing UI can also save a compressed form (a
string `body` holding the compressed draft, plus `__metadata__`, with no top-level `version`);
bulk never writes it.

**Version rules in hearing** (per hearing day): a save is refused (VERSION_OFF_SEQUENCE) unless
`version` = last + 1; a share is refused (VERSION_MISMATCH) unless `version` = last, after an
"all targets already shared" check. Both are skipped while no version is recorded for the day,
so the service always sends a version. Only while the hearing is SHARED, both are refused when
every offence they carry is already shared for the day (a save as STATE "201", a share as STATE
"207"); a share of some offences sets the hearing SHARED, so a partly shared day accepts a share
of the rest. A save with no user id is dropped with no event. Attendance has no version or state
check; the last write wins. Hearing does not deduplicate commands by correlation id. The share
command checks the user's access to the hearing before queueing (403).

## Hearing queries (`/hearing-query-api/query/api/rest/hearing`)

| Query | Path | Accept | Fields read |
|---|---|---|---|
| `hearing.get.hearing` | `GET /hearings/{hearingId}` | `application/vnd.hearing.get.hearing+json` | `hearing.id`, `hearing.courtCentre.id`, `hearing.hasSharedResults`, `hearing.hearingDays[]` (`sittingDay`, first 10 characters as the day; `hasSharedResults`), `hearing.courtApplications` (non-empty = application), `hearing.prosecutionCases[].id`, `.defendants[]` (`id`, `masterDefendantId`), `.offences[].id` |
| `hearing.get-draft-result-v2` | `GET /hearings/{hearingId}/{hearingDay}/draft-result` | `application/vnd.hearing.get-draft-result-v2+json` | Hearing returns the stored payload as saved. Top-level `version` (integer → a draft; with `resultLines` absent or an empty object → no draft, L = that version, decided 18 Dec 2026). A string `body` with `__metadata__` and no `version` → the UI's compressed draft (a draft, never bulk's; not decoded). With no draft hearing returns its targets shape (`targets`, no `version`) → L = 0 |
| `hearing.get-share-result-v2` | `GET /hearings/{hearingId}/{hearingDay}/share-results` | `application/vnd.hearing.get-share-result-v2+json` | `resultLines[]` (`resultLineId`, `offenceId`, `sharedDate`, `delegatedPowers.userId`). No day-level flag: a line with a `sharedDate` is a shared line; the day is shared only when every target offence has one, partly shared when some have ([row-contract.md](row-contract.md), Shared-day rule); none, or an empty list, means not shared |

## Reference data (`/referencedata-query-api/query/api/rest/referencedata`), for the save only

| Query | Path | Accept | Fields read |
|---|---|---|---|
| `referencedata.query-result-definitions-by-ids` (003's call 6; the template's distinct definition ids on the hearing date) | `GET /result-definitions?on={hearingDate}&ids={id,id,…}` | `application/vnd.referencedata.query-result-definitions-by-ids+json` | `resultDefinitions[]`: `id`, `resultDefinitionGroup`, `prompts[]` (`id`, `reference`, `type`, `referenceDataKey`, `componentLabel`), `resultDefinitionRules[]` (`childResultDefinitionId`, `ruleType`; the children's rules. The by-ids response schema does not list this field, but the query returns the stored definition as it is, and `childResultDefinitions` is absent or null there (seen on SIT and STE-42). A rule with no id, or a prompt with no `type`, is an unreadable answer); read before the save (it may be cached per batch); a definition missing on the date → TECHNICAL_FAILURE (TEMPLATE_LINK) |

## usersgroups (always: the submit is behind the permission from the start, 003 FR-036a)

`GET /usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions`,
Accept `application/vnd.usersgroups.get-logged-in-user-permissions+json`, as the submitter.
Read: `groups[]`, `permissions[]` (`object`, `action`), given to the service's Drools rules for
`bulkresulting.submit-batch`.

## Not called

The results validator (hearing's share calls it), listing, progression,
courtscheduler.

## Call results (FR-034)

| Result | Query | Command |
|---|---|---|
| 2xx | Use; unreadable or incomplete → TECHNICAL_FAILURE UNREADABLE_RESPONSE | Accepted |
| 401, 403 | NOT_ELIGIBLE NOT_PERMITTED | NOT_ELIGIBLE NOT_PERMITTED |
| 408, 429, 5xx, read or request timeout, reset, any failure not shown to be one of the next row's | Back off | Uncertain: not resent, wait |
| Connection refused, connect timeout, the write guard's own exception (before any body byte) | Back off | Not sent: roll back, back off |
| Other status (3xx, 400, 404, 409, 415, …) | TECHNICAL_FAILURE REQUEST_REJECTED | TECHNICAL_FAILURE REQUEST_REJECTED |

This table is the pipeline's classification. `HearingCommandClient` returns a `CallResult` and
`HearingReadClient` a `QueryResult`, each sorted by this table's column for its kind and nothing
more: what an answer means (a settled row, a back-off) is the read step's. 005's STATE "207" read follows its own
data model; 006's reconcile reads, on their own client instance and timeouts (read 10 s), treat 400,
404, 409 and 415 as a failed read that leaves the row, never TECHNICAL_FAILURE (006 plan, to confirm with
the design owner).

## Events (matched by 005, listed for the seam)

`public.hearing.draft-result-saved`, `public.hearing.defendant-attendance-updated`,
`public.events.hearing.hearing-resulted-success`, `public.hearing.manage-results-failed`,
`public.hearing.share-results-failed`, `public.hearing.results-validation-failed`; each carries the
command's client correlation id, which is what 005 matches. `hearing-resulted-success` is raised
twice for one share, once with an empty payload and once with `{hearingId}`: both match by
correlation id alone and the second changes nothing (005's hearing-public-events.md). It is the
lightweight answer that advances the row, not the downstream full hearing-resulted event. Row
changes on each answer: [row-contract.md](row-contract.md).
