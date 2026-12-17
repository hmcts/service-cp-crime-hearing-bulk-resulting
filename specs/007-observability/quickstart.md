# Quickstart: Observability, alerting and operability

Part A, with 002 in place (its stubs answer for court `B99ZZ99` on 1 December 2026, a past date with
hearings, so the search is accepted; the summary line says `past`, never the date). The CP call meters
below need 004's `CallObserver` port too (plan.md, Delivery); without it that check is skipped.

`BASE_URL` is the service's base URL and `STUB_URL` the WireMock stub's (a local run: the service on
port 4550 and WireMock on port 8080 of the local machine).

```bash
./gradlew build
# Dependencies only: the compose file's `app` service would take port 4550 itself
docker compose up -d postgres wiremock
curl -s -X DELETE $STUB_URL/__admin/requests          # empty WireMock's journal

# Expose the measurement endpoint for this local run only (deployments expose health alone)
MANAGEMENT_ENDPOINTS_EXPOSURE=health,info,prometheus DEPLOYMENT_NAME=local ./gradlew bootRun &

# Readiness: DOWN until the authorisation rules are compiled and primed, then UP; status only
until curl -sf $BASE_URL/bulkresulting/actuator/health/readiness; do sleep 1; done
# No CP call was made before readiness: the journal is still empty
test "$(curl -s $STUB_URL/__admin/requests | jq '.requests | length')" = 0 && echo "no call before ready"
curl -s $BASE_URL/bulkresulting/actuator/health/liveness

# A search that must succeed, then its one summary line and the measurements
test "$(curl -s -o /dev/null -w '%{http_code}' \
  -H 'CJSCPPUID: 77777777-7777-4777-8777-777777777777' \
  -H 'CPPCLIENTCORRELATIONID: 11111111-1111-4111-8111-111111111111' \
  "$BASE_URL/bulkresulting/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01")" = 200 && echo "search 200"
curl -s $BASE_URL/bulkresulting/actuator/prometheus | grep -E '^bulk_|^http_server_requests'
```

Expected:

- The log shows one `settings in force` line, then readiness UP; the journal check prints
  `no call before ready`.
- The search prints `search 200` and writes one `search completed` line with `requestId`,
  `operation` (`bulkresulting.search-hearings`), `outcome`, `elapsedMs`, `courtCentreId`,
  `hearingDateRelative` (`past`), `page`, the stage counts and `calls`; no line contains
  `2026-12-01`, `11111111-1111-4111-8111-111111111111` or
  `77777777-7777-4777-8777-777777777777`.
- `bulk_cp_call_duration_seconds` has at least the series for `referencedata.query.courtrooms`,
  `listing.range.search.hearings`, `hearing.get.hearings`, `progression.query.prosecutioncase-v2` and
  `hearing.get-draft-result-v2` with `origin="search"` (and `referencedata.query.rota-business-types`
  once 002's User Story 5 is in), and a `_max`; `http_server_requests_seconds` has `uri` set to the route template.

Things to try:

- Restart without `MANAGEMENT_ENDPOINTS_EXPOSURE`: `/actuator/prometheus` and `/actuator/info` answer
  404; health still answers.
- Rename `src/main/resources/acl/bulkresulting-rules.drl`'s `then` to `than` and restart: one
  `authorisation rules failed to load` line naming the file; readiness stays DOWN; liveness stays UP.
- `docker compose stop postgres` once ready: readiness and liveness stay UP; the `bulk_*` deployment
  gauges report `NaN` within 90 seconds and `bulk_telemetry_failures_total{source="store_read"}` rises
  (with Part B, whose snapshot reads the store).
- Send `hearingDate=not-a-date`, then tomorrow's date, then today's: each writes one summary line
  with `outcome` and no date; `hearingDateRelative` is absent, then `future`, then `today`.
- Send the search with no `CJSCPPUID`: the authorisation filter answers 401 before MVC, and one
  `search completed` line is still written with `outcome` 401 and `elapsedMs`; `http_server_requests`
  tags it with the route template, and a path no route matches is tagged `unmatched`.

Part B (with 003 to 006 in place and its migration `V6__operational_telemetry.sql` applied after
006's V5: plan.md, "Migration"), runnable locally against Testcontainers:

```bash
./gradlew test --tests '*OperationalEventDeliveryIT' --tests '*SupportWalkIT' \
  --tests '*PipelineTelemetryIT' --tests '*DeploymentGaugesIT' --tests '*AlertRulesContractTest'
# Tasks this feature adds: composed queries, the Kusto emulator suite, the agent suite
./gradlew composeAlertQueries alertQueryTest agentTest
```

Environment checks before go-live (not runnable here): one export route on and its metric names
recorded; the agent version in the base image matches the one `agentTest` used, and the canary
markers are absent from that environment's Application Insights; each PAGE rule notifies within 15
minutes of its condition's commit, each injected in the environment and timed end to end through
the deployed export and alert route, and each DASHBOARD condition shows without notifying
(contracts/alerts.md), against the routing in force there (the team's Teams channel before
production; in production the route confirmed with application support and the platform team, a
go-live gate); before production go-live, A6 and A5's oldest-message part in force and each proved by
its drill (an event dead-lettered; delivery stalled while a consumer stays connected), owned with the
messaging platform's owner; 20 or more starts with no start-up refusal
and the first search within 15 seconds (SC-001); `/actuator/info` and `/actuator/prometheus`
unreachable (404) through the users' route; with the stored submitter's `CJSCPPUID` and a bulk-only user,
each interface marked as depending on upstream work (contracts/consumed-apis.md) answers; the
downstream checks of SC-008, SC-010 and SC-011, owned by the release owner.

```bash
docker compose down -v
```
