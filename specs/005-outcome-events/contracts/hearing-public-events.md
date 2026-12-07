# Consumed events: hearing's public events

Consumed, never redefined (Principle I). Only the fields below are read; everything else is ignored,
so additional or newer payload fields do not break intake.

## Subscription

| | |
|---|---|
| Broker | the Common Platform Artemis broker (`spring.artemis.broker-url`, user and password from Key Vault) |
| Destination | topic `public.event` (multicast) |
| Subscription | **shared durable**, name `bulkresulting-service.hearing-outcomes`, **no client id** |
| Selector | `CPPNAME IN ('public.hearing.draft-result-saved', 'public.hearing.defendant-attendance-updated', 'public.events.hearing.hearing-resulted-success', 'public.hearing.manage-results-failed', 'public.hearing.share-results-failed', 'public.hearing.results-validation-failed')` |
| Consumers | one per instance; every instance consumes the one subscription, so each message goes to one of them |
| Session | transacted; a message is acknowledged only when the listener returns, after the kept event is committed |
| Redelivery | broker setting for the subscription: up to 5 deliveries, then the dead-letter queue (platform configuration, each environment) |
| Provisioning | the subscription queue (the one Artemis uses for a shared durable subscription with no client id, on `public.event`, filtered by the selector) is created by the broker configuration and checked to exist before 004's dispatch is switched on in an environment; 004's dispatch gate also waits for this feature's outcome source to be active, so no answer is published before the queue exists |
| Outcome source | this subscription is the service's outcome source for now (spec FR-001); a subscription model offered by hearing would replace it and its adapter, not the rules below |
| Errors | the listener container's error handler logs a failure at WARN with `CPPNAME` and the class names of the cause chain only; never an exception message, a throwable or the body |

The subscription name and the selector are fixed. Renaming the subscription or changing the
selector creates a new subscription and abandons every message waiting on the old one.

`CPPNAME` is the only JMS property hearing's messages carry (the framework sets it from the envelope
name), so the broker can select by event name only; matching on the correlation id is done in code.

## Envelope

Each message is a JMS `TextMessage` whose text is a JSON object: the event's payload fields at the
top level, plus `_metadata`:

| Field | Use |
|---|---|
| `_metadata.id` | event id (UUID). With `_metadata.name`, the kept event's key |
| `_metadata.name` | event name; must be one of the six |
| `_metadata.correlation.client` | the client correlation id: hearing copies the command's `CPPCLIENTCORRELATIONID` onto each event it raises for that command, failure events included |
| `_metadata.createdAt` | read for the lag measurement only (007's `bulk.event.lag`); never stored; absent or unreadable means no lag is recorded, not a failure |
| `_metadata.context.user` | not read |

A message that is not text, not a JSON object, or has no valid `_metadata.id` or `_metadata.name`
cannot be read as an event: it is not acknowledged (redelivered, then dead-lettered) and logged at
WARN with its `CPPNAME` only, through the container's error handler.

## Bulk correlation id

`<bulkId>:<hearingId>:<hearingDay>:<attempt>:<step>[:<defendantId>]`, issued by 004 for each command:
`bulkId`, `hearingId`, `defendantId` UUIDs; `hearingDay` `yyyy-MM-dd`; `attempt` an integer from 1;
`step` one of `save`, `att`, `share`; `defendantId` present with `att` and only with `att`.
Anything else (absent, empty, another format) is foreign: acknowledged and dropped with no read of
stored state and no log line at INFO or above.

## The six events

| Event | Answers | Payload fields read | Notes |
|---|---|---|---|
| `public.hearing.draft-result-saved` | `save` | `hearingId` (required) | Raised from save-draft-result-v2 with `{hearingId}` only; the older save raises it with `defendantId`, `offenceId`, `targetId` as well, which are ignored. No version: the version written is the row's `version_read` + 1 |
| `public.hearing.defendant-attendance-updated` | `att` | `hearingId`, `defendantId` (required); `attendanceDay.day` | `attendanceDay.attendanceType` is not read |
| `public.events.hearing.hearing-resulted-success` | `share` | `hearingId` when present | Hearing raises it from two places for one share: one with an empty payload, one with `{hearingId}`, with different event ids. Both match by correlation id alone; the second changes nothing |
| `public.hearing.manage-results-failed` | `save`, `share` | `hearingId`, `error.type`, `error.code` (required); `info.hearingDay`, `info.lastUpdatedVersion` | `error.type` is `STATE` or `VERSION`; `error.code` is a **string** (below). Hearing sends the extra information as `info`; its published schema names that object `metaData`, so `metaData` is read when `info` is absent. `info` also carries `version` and users' names (`userName`, `lastUpdatedByUserName`): never read. `error.reason` and `hearingState` are not read |
| `public.hearing.share-results-failed` | `share` | `hearingId` (required) | `amendedByUserId` and `hearingState` are not read |
| `public.hearing.results-validation-failed` | `share` | `hearingId` (required); `hearingDay`; `rulesEvaluated` | `userId`, `errors`, `warnings` and the rest are not read |

### Hearing's rejection codes (`manage-results-failed`)

| `error.type` | `error.code` | Hearing's name | Outcome here |
|---|---|---|---|
| VERSION | "101" | VERSION_OFF_SEQUENCE | park CONFLICT_PENDING |
| VERSION | "102" | VERSION_MISMATCH | park CONFLICT_PENDING |
| STATE | "201" | SAVE_RESULTS_NOT_PERMITTED | NOT_ELIGIBLE |
| STATE | "202" | SHARE_NOT_PERMITTED | NOT_ELIGIBLE |
| STATE | "206" | HEARING_LOCKED | NOT_ELIGIBLE |
| STATE | "207" | SHARE_NOT_PERMITTED_ALL_TARGETS_SHARED | share: read the shared results ([consumed-apis.md](consumed-apis.md)); save: TECHNICAL_FAILURE |
| any other non-empty string | any other non-empty string | (203, 204, 205 exist for other commands) | TECHNICAL_FAILURE, UNRECOGNISED_HEARING_ERROR; type and code stored only when they match `^[A-Za-z0-9_-]{1,32}$` |
| missing, empty or not a string | missing, empty or not a string | | kept event ERROR, MALFORMED_PAYLOAD; row unchanged |

Attendance has no failure event: a refused or lost attendance shows only as a missing confirmation
(006).

## Fixtures

Test fixtures follow what hearing sends (above), not its published schemas where they differ
(`info` rather than `metaData`; a draft-saved with `hearingId` only). Every fixture is synthetic.
Fixtures for the privacy tests (SC-007) carry users' names and ids, `error.reason` text, validator
messages and offence titles, so the tests can show none of them is stored or logged.
