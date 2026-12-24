# Consumed interfaces: Observability, alerting and operability

This feature makes **no new Common Platform call**, sends no command and adds no endpoint. It times
and counts the calls 001 to 006 make, reads four metadata fields of the hearing events 005 receives,
and relies on the authorisation library the service already uses. Every CP call stays as the user
(`CJSCPPUID`), unchanged.

## Authorisation library (`cp-auth-rules-filter` 1.0.7)

What readiness (FR-001, FR-002) and the privacy filter rely on, as the library behaves at 1.0.7:

| Item | Fact | Used for |
|---|---|---|
| `HttpAuthzProperties.getDroolsClasspathPattern()` | `authz.http.drools-classpath-pattern`, here `classpath:/acl/**/*.drl`, resolved with Spring's `PathMatchingResourcePatternResolver` | Finding the rule files at start-up by the same pattern |
| `DroolsAuthzEngine` | A bean of the library's auto-configuration (`@ConditionalOnMissingBean`) | Injected into the warm-up runner |
| `DroolsAuthzEngine.evaluate(Object userAndGroupProvider, Action action)` | Public. Reads the rule files on its first call and keeps them (`reload-on-each-request: false`); builds a new Drools session from them on **every** call; returns `false` on any exception or verification error, logging it | Called once at start-up with the probe provider and probe action |
| `Action(String name, Map<String,Object> attributes)` | Record; name required. The filter sets attributes `method` and `path` | Probe action `bulkresulting.root`, `method=GET`, `path=/` |
| `UserAndGroupProvider` | One method, `isMemberOfAnyOfTheSuppliedGroups(Action, String...)`; the rules' global `userAndGroupProvider` | Probe provider: no user, no group, answers `false` |
| `HttpAuthzFilter` | Registered at `HIGHEST_PRECEDENCE + 30` unless `authz.http.filter-order` is set; skips `exclude-path-prefixes` (`/actuator`, `/error`); 401 without `CJSCPPUID`; fetches the identity per request, then evaluates | `RequestContextFilter` and `ActionHeaderFilter` are ordered before it |
| `IdentityClient` | Calls usersgroups `GET /usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions` (`usersgroups.get-logged-in-user-permissions`, Accept `application/vnd.usersgroups.get-logged-in-user-permissions+json`) per request with the request's `CJSCPPUID`; on failure returns an empty identity. Its debug, warn and error lines carry the user id | Never called at start-up. Its lines are dropped and replaced (contracts/telemetry.md, "Library log lines") |
| `DroolsAuthzEngine` loggers | `Drools evaluation failed; denying access` with the exception; `Drools verification errors: …`; `Loaded {} DRL resource(s): …` | Evaluation failure replaced by a line with the exception class only; the other two carry rule-file facts only and are kept |
| `AuthzAutoConfiguration` | Logs the identity URL template and settings at start-up | Dropped; covered by the settings line |

Because `evaluate` swallows failures, the start-up check (plan.md, Decision 1) compiles each rule
file on its own with the library's Drools (`KieHelper.addResource(…, ResourceType.DRL)` then
`verify()`), then every file together with a session created and disposed (the engine's own build),
then primes `evaluate` while capturing the engine's `Drools verification errors` and `Drools
evaluation failed` lines on the warm-up thread. `DroolsAuthzEngine` is a `final` class and keeps no
compiled rule base, so the per-request build cannot be removed from the service side. The
engine bean is always present: `authz.http.enabled` cannot be false (004 FR-018, the service refuses to
start).

## Common Platform calls timed and counted (FR-010, FR-018)

The `operation` tag takes only these values (`CpOperation`), each the CP action name as the context's
RAML names it. Paths are under `CP_BASE_URL`. Each call's details (media types, headers, the
correlation header on commands, timeouts and retry rules) are authoritative in the consuming
feature's own `contracts/consumed-apis.md` (004's for every pipeline command and read); this table
only names what is timed. "Status" says whether the interface is shipped as used or depends on
upstream work.

| `dependency` | `operation` | Path (under the context's API root) | Made by | `origin` | Status |
|---|---|---|---|---|---|
| `referencedata` | `referencedata.query.courtrooms` | `GET /courtrooms?oucode` | 001 | `search` | shipped |
| `referencedata` | `referencedata.query.rota-business-types` | `GET /rota-business-types?bulkResulting=true` | 002, 003 | `search`, `submit` | depends on upstream: the `bulkResulting` filter and flag are reference data work that 002 depends on; today's action reads only `typeCode` and `jurisdiction` |
| `referencedata` | `referencedata.query.organisation-unit` | `GET /organisation-units/{id}` | 003 | `submit` | shipped |
| `referencedata` | `referencedata.query-result-definitions-by-ids` | `GET /result-definitions?on&ids` | 003 | `submit` | shipped |
| `referencedata` | `referencedata.notepad.parse-result-definition` | `GET /definition?…` | 003 | `submit` | shipped |
| `listing` | `listing.range.search.hearings` | `GET /hearings/range-search` | 001, 003 | `search`, `submit` | shipped |
| `hearing` | `hearing.get.hearings` | `GET /hearings?date&courtCentreId&roomId` | 001 | `search` | shipped |
| `hearing` | `hearing.get.hearing` | `GET /hearings/{hearingId}` | 003, 004 | `submit`, `pipeline` | shipped |
| `hearing` | `hearing.get-draft-result-v2` | `GET /hearings/{hearingId}/{hearingDay}/draft-result` | 002, 004, 006 | `search`, `pipeline`, `reconcile` | shipped for users in existing groups; depends on upstream for a bulk-only user: hearing's rules must admit the bulk permission (a permission check) (a prerequisite of 002 and 004) |
| `hearing` | `hearing.get-share-result-v2` | `GET /hearings/{hearingId}/{hearingDay}/share-results` | 004, 005, 006 | `pipeline`, `events`, `reconcile` | as the draft read: depends on upstream for a bulk-only user |
| `hearing` | `hearing.save-draft-result-v2` (command) | `POST /hearings/{hearingId}/{hearingDay}` | 004 | `pipeline` | as the draft read: depends on upstream for a bulk-only user |
| `hearing` | `hearing.update-defendant-attendance-on-hearing-day` (command) | `POST /hearings` | 004 | `pipeline` | as the draft read: depends on upstream for a bulk-only user |
| `hearing` | `hearing.share-days-results` (command) | `POST /hearings/{hearingId}/{hearingDay}` | 004 | `pipeline` | as the draft read: depends on upstream for a bulk-only user |
| `progression` | `progression.query.prosecutioncase-v2` | `GET /prosecutioncases/{caseId}` | 001 | `search` | shipped for users in existing groups; depends on upstream for a bulk-only user: progression's v2 rule must admit the bulk permission (hmcts/cpp-context-progression#796) |
| `usersgroups` | `usersgroups.get-logged-in-user-details` | `GET /users/logged-in-user` | 003 | `submit` | shipped |

Interfaces marked as depending on upstream work are verified before go-live in each environment with
the stored submitter's `CJSCPPUID` and with a user who holds only the bulk resulting role.

The authorisation filter's own usersgroups call does not go through the service's client and is not in
this table; its effect shows in the inbound request meter (403 by route) and the replacement line. The
pipeline makes no usersgroups call: its access re-check, which read
`usersgroups.get-logged-in-user-permissions` as the submitter, was removed (004 FR-018, dev team
decision, 23 Dec 2026); the identity client above is unchanged.

The CP `RestClient` is built without an observation registry: its URIs are expanded, so an observed
`uri` would carry path and query values. The service times each attempt itself with the tags above.
The agent's dependency telemetry for the same calls is masked to the route (contracts/telemetry.md,
"Telemetry agent").

## Hearing public events (received by 005; fields used here)

The six event names of the shared subscription `bulkresulting-service.hearing-outcomes`:
`public.hearing.draft-result-saved`, `public.hearing.defendant-attendance-updated`,
`public.events.hearing.hearing-resulted-success`, `public.hearing.manage-results-failed`,
`public.hearing.share-results-failed`, `public.hearing.results-validation-failed`.

| Field | Where | Used for |
|---|---|---|
| `CPPNAME` | JMS string property, set by the framework's envelope converter | The `event` tag of `bulk.events.received` and `bulk.event.lag`; any other value counts as `other` |
| `_metadata.id` | envelope | `eventId` on kept-event lines (005 writes them) |
| `_metadata.createdAt` | envelope, ISO-8601 | Lag: the receiving instance's clock minus this time, tagged by event. What the time means differs by event (below). Absent or unreadable: no lag observation, not a failure |
| `_metadata.correlation.client` | envelope | Whether the event is kept (005's rule): `kept=true` or `false`. Never written to telemetry as received |

No payload field is read by this feature.

Clock behind `createdAt`, per event, as hearing's event processor builds them:

| Event | `createdAt` is | Lag therefore covers |
|---|---|---|
| `public.hearing.draft-result-saved`, `public.events.hearing.hearing-resulted-success`, `public.hearing.share-results-failed`, `public.hearing.results-validation-failed` | copied from the private event's metadata: when hearing recorded the change | hearing's own event processing, the broker and this service |
| `public.hearing.defendant-attendance-updated`, `public.hearing.manage-results-failed` | set fresh by the framework's enveloper when hearing's processor publishes the public event | the broker and this service only |

The dashboard shows lag per event with this meaning; A5 tests all six together against one
threshold.

## Platform signals (read by alert rules; not emitted by the service)

| Signal | Source | Read by |
|---|---|---|
| Dead-letter depth of the service's subscription | messaging platform, in Log Analytics | A6 |
| Age of the oldest message waiting on the subscription | messaging platform, in Log Analytics | A5 |
| Instances running and ready | container platform | missing-data handling, scale-down windows |

## Service endpoints (unchanged contract; operational only)

| Path (under `/bulkresulting`) | Answer | Exposed |
|---|---|---|
| `/actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness` | status only | always |
| `/actuator/info`, `/actuator/prometheus` | build version; measurements | only where `MANAGEMENT_ENDPOINTS_EXPOSURE` names them (local runs, or a separate management port set by `MANAGEMENT_SERVER_PORT`); never on the users' route, which forwards `/bulkresulting/actuator/**`, so no deployment's values add them on that port; checked through the route before go-live |

The support view is `GET /batches?court&days` and `GET /batches/{bulkId}` of api 0.4.0, the release 003 pins (003), unchanged;
003's rules also admit the existing usersgroups group "Second Line Support" to them.
