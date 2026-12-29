# Consumed Common Platform APIs (pipeline)

Under `CP_BASE_URL`. Every call carries `CJSCPPUID` = the submitter's id stored on the batch.
Commands also carry `CPPCLIENTCORRELATIONID` = `bulkId:hearingId:hearingDay:attempt:step[:defendantId]`
(`hearingDay` `yyyy-MM-dd`; `step` `save`, `att` or `share`; defendant on `att` only). Hearing's
framework maps that header to the command's client correlation id, which its events carry.
Queries send no correlation id. Connect 2 s, read 15 s; no in-process retry. A command's request is
also bounded by the time its run has left (`min(read timeout, time left)`). A query is bounded by the
fixed timeouts only: start-up refuses settings unless 3 × (connect + read) + the write reserve + the
idle limit is less than the processing deadline (data-model.md, Settings), and a write refused for lack of time leaves the
row for its claim to expire, to run again. Commands are sent over HTTP/1.1 with the body serialised
before the call and an exact `Content-Length`. Two changes to what this slice reads were made
by 006: `HearingReadClient.shareLines` reads a missing or null `resultLines` (006 tasks.md T013b), or a
`sharedDate` that is not exactly `yyyy-MM-dd` (T100e), as an unreadable answer, so the read step ends the
row TECHNICAL_FAILURE (UNREADABLE_RESPONSE), with no back-off, as any unreadable 2xx; an empty list still
means not shared.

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
`src/test/resources/draft/{WDN,NBWT,BWTD,BWTU,TEXT,ACNOTE,BWTD-HCROOM}.json`): `version` (L + 1), `hearingId`,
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

**Draft prompts**: in template order, each template prompt matched by `promptRef` to a prompt
choice's `promptRef` in reference data's notepad answer for the line's short code (below), the answer
Manage Hearing builds its form from, and written `{type, label, value, welshValue, promptId,
promptRef}`: `type` `HIDDEN` when the choice is `hidden`, else its `componentType` when it has one,
else its `type` (as Manage Hearing's prompt choice patch types its form: a courtroom is `HCROOM`, not
`INT`, and `hidden` is applied after the component type, so it wins), `label`, `value`, `welshValue` (only when the
template prompt has one) and `promptId` (= the template prompt's `id`) as the template holds them. A
name and address choice (`type` `NAMEADDRESS` or `ADDRESS`, with `children`) arrives as its parts
(a hidden one is refused, below):
template prompts matching its `children[].promptRef` are grouped, at the first part's place, under one
prompt `{type: the choice's type, label: the choice's label, value: [parts], promptId: the choice's
code, promptRef: the choice's promptRef}`, each part written `{type: "TXT", label, value, welshValue,
promptId, promptRef}`; nothing is inferred from `referenceDataKey`.
Values are strings as the template holds them (DATE `yyyy-MM-dd`, FIXL the list text). That holds for
the types the bulk results use (TXT, FIXL, INT, DATE, TIME and the name and address parts); the share's
flat prompts are never copied in as they are. Typed values (BOOLEAN, YESBOX, DURATION, FIXLM, FIXLOM),
the ONEOF wrapper and child lines come with AECB in 008, which specifies their draft form from the same
notepad answer; until then a template prompt of a one-of choice (`componentType` `ONEOF`, matched by
its own or a child's `promptRef`) makes the line undraftable (`failure=one-of-prompt`), and so does a
part of a hidden name and address choice (`failure=hidden-address-prompt`): Manage Hearing never builds a
hidden choice as an address group, and its share would write the parts as `[object Object]`. A template line
whose short code has no definition on the date (`failure=definition-missing`) or whose answer names
another definition than the line's `resultDefinitionId` (`failure=definition-mismatch`), or a prompt
with no prompt choice (`failure=definition-prompt-missing`), cannot be drafted: the row becomes
TECHNICAL_FAILURE (TEMPLATE_LINK) before the save is sent, as for FR-026a; nothing is guessed. Reference data unreachable or answering
a failure is a call result like any other (FR-034).

**Relations**: exactly one entry per line: `resultLineId`, `childResultLineIds` (remapped to this
hearing's line ids), `ruleType` `standalone` for a line with no parent, otherwise the `ruleType` of the
child (its `code` = the child line's `resultDefinitionId`) in the parent's notepad
`childResultDefinitions` (the hearing UI writes `mandatory` for NHMC under AECB, as AECB's notepad
answer gives it). The bulk screen sends no child lines today (`childLineIds` `[]`), and 003 refuses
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
| `hearing.get-share-result-v2` | `GET /hearings/{hearingId}/{hearingDay}/share-results` | `application/vnd.hearing.get-share-result-v2+json` | `resultLines[]` (`resultLineId`, `offenceId`, `sharedDate`, `delegatedPowers.userId`). `sharedDate`, where present, is exactly `yyyy-MM-dd`, the whole value: any other (a date with a time, a non-text value, an impossible date) is an unreadable answer; missing or null, the line is not shared. No day-level flag: a line with a `sharedDate` is a shared line; the day is shared only when every target offence has one, partly shared when some have ([row-contract.md](row-contract.md), Shared-day rule); an empty `resultLines` list means not shared; a missing or null `resultLines` is an unreadable answer, never "not shared" (dev team decision, 23 Dec 2026; 006 tasks.md T013b) |

## Reference data (`/referencedata-query-api/query/api/rest/referencedata`), for the save only

The notepad parse is the answer the hearing user interface builds its result form from, so the draft's
prompt types, name and address grouping and child rule types are the form's. It is read as the
submitter before the save, one call per distinct short code of the template per batch on each instance
while the answer is held: a usable answer (a definition or none) is held in memory by batch, short code
and date for the back-off budget (15 min) and shared by the batch's hearings, including those asking at
once; after the budget, a restart, an eviction (at most 10,000 answers are held) or on another instance
it is read again. A failed read is not held, nor is a read that ends in an unexpected error, which is
unreadable for every caller sharing it, nor an interrupted one (`failure=interrupted`, unavailable). The
short codes not yet held are read in parallel, at most `CP_PARALLELISM` at once across the instance (one
limit shared by every worker), so the save spends about one query's time on reference data and the
start-up rule on query timeouts (above) still holds. The run waits for the answers only until its
answer-by time, the monotonic processing deadline less the write reserve and the idle limit: an answer
not in by then is unavailable (`failure=deadline`, a back-off with time left to write it), while the read
goes on and a usable answer is held for the next run. A back-off write refused because a stall used up
the last of that time (the idle limit) leaves the row for its claim to expire, to run again, nothing
lost, as for any refused write. The first short code, in template order, whose
read fails gives the save's call result (FR-034); the run still waits, to the same time, for the reads
it started itself, and never cancels a shared read. An answer whose
`resultDefinitionId` is not the template line's, or no definition, → TECHNICAL_FAILURE (TEMPLATE_LINK).

| Query | Path | Accept | Fields read |
|---|---|---|---|
| `referencedata.notepad.parse-result-definition` (003's call 7; once per distinct short code of the template per batch on each instance while held) | `GET /definition?originalText={shortCode}&orderedDate={hearingDate}&hearingJurisdiction=MAGISTRATES` | `application/vnd.referencedata.notepad.parse-result-definition+json` | `resultDefinitionId` (absent or null: no definition for the short code on the date; otherwise a canonical 8-4-4-4-12 hexadecimal UUID, either case), `resultDefinitionGroup`, `promptChoices[]` (`code`, a canonical UUID, `promptRef`, `label`, `type`, `componentType`, `hidden`, `children[].promptRef`), `childResultDefinitions[]` (`code`, a canonical UUID likewise, `ruleType`). Not an object, a `resultDefinitionId`, prompt choice `code` or child definition `code` that is blank or not a canonical 8-4-4-4-12 hexadecimal UUID, a list that is not an array of objects, a prompt choice with no `code` or `type`, a choice's child with no `promptRef`, or a child definition with no `code` or `ruleType` is an unreadable answer |

## Not called

usersgroups (the submit's authorisation filter reads the submitter's permissions once, 003 FR-036a;
the pipeline makes no permission check of its own, FR-018, dev team decision, 23 Dec 2026), the results
validator (hearing's share calls it), listing, progression, courtscheduler.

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
