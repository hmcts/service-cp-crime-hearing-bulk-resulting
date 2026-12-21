# Quickstart: Hearing outcome events for bulk resulting

```bash
./gradlew build                                  # includes the embedded-broker integration tests
./gradlew test --tests '*OutcomeEventsIT'        # the FR-012 table, foreign events, the outcomes, logging
./gradlew test --tests '*SharedReadIT'           # the STATE "207" read and its claim
./gradlew test --tests '*OutcomeResilienceIT'    # redelivery, replay, termination points, sweep order
./gradlew test --tests '*OutcomePrivacyIT'       # nothing identifying stored or logged (SC-007)
./gradlew test --tests '*BulkJourneyIT'          # submit to roll-up, end to end
```

The integration tests are the deterministic way to see every outcome: each seeds its rows as 004
writes them, runs an embedded Artemis broker (in the context, or over TCP outside every instance in
`OutcomeResilienceIT`), and waits until the outcome source reports the subscription active before it
relies on a published event being kept.

## Manual outcome check

Local only. The listener is off by default (`BULK_EVENTS_ENABLED=false`), so start it explicitly.
`docker-compose.yml` has no broker (only Postgres and WireMock), so run a local Apache Artemis broker
of your own, set as the tests' embedded broker is: 5 deliveries, then a dead-letter address, and
development credentials of your choosing (never real ones).

1. Start the dependencies and the service with the listener on (dispatch stays off):

   ```bash
   docker compose up -d postgres wiremock
   BULK_EVENTS_ENABLED=true \
   ARTEMIS_BROKER_URL="$BROKER_URL" ARTEMIS_USER="$BROKER_USER" ARTEMIS_PASSWORD="$BROKER_PASSWORD" \
   ./gradlew bootRun
   ```

   (`BROKER_URL`, `BROKER_USER` and `BROKER_PASSWORD`: your local broker's address and its
   development credentials. With the listener on and no `ARTEMIS_BROKER_URL`, start-up is refused.)

2. Check the subscription is registered before publishing anything: the broker console's queue
   list (or `artemis queue stat` inside the broker container) shows the queue of the shared
   durable subscription `bulkresulting-service.hearing-outcomes` on `public.event` with 1 consumer.
   A message published before then is not kept.

3. Seed a batch and a row waiting on its save. 004's dispatch is `off` by default
   (`BULK_PIPELINE_DISPATCH` unset), so its poller takes no row and the check below reads the row
   exactly as this feature left it:

   ```sql
   INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                               hearing_date, template, template_validation_mode, status, hearing_count)
   VALUES ('11111111-1111-4111-8111-111111111111', '22222222-2222-4222-8222-222222222222', 'local',
           '33333333-3333-4333-8333-333333333333', DATE '2026-12-01', DATE '2026-12-01', '[]',
           'enforce', 'IN_PROGRESS', 1);

   INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, version_read, attempt,
                                       command_correlation_id, step_started_at, next_attempt_at)
   VALUES ('11111111-1111-4111-8111-111111111111', '44444444-4444-4444-8444-444444444444',
           'IN_PROGRESS', 'DRAFT_SENT', 3, 1,
           '11111111-1111-4111-8111-111111111111:44444444-4444-4444-8444-444444444444:2026-12-01:1:save',
           now(), now() + interval '1 hour');
   ```

4. From the broker console, send one text message to the topic `public.event` with the string
   property `CPPNAME` = `public.hearing.draft-result-saved` and this body (the envelope as the service
   reads it: `_metadata.id`, `name` and `correlation.client`, here the row's `command_correlation_id`):

   ```json
   {"_metadata": {"id": "55555555-5555-4555-8555-555555555555",
                  "name": "public.hearing.draft-result-saved",
                  "correlation": {"client": "11111111-1111-4111-8111-111111111111:44444444-4444-4444-8444-444444444444:2026-12-01:1:save"}},
    "hearingId": "44444444-4444-4444-8444-444444444444"}
   ```

Expected:

```sql
SELECT state, reason FROM bulk_event_inbox;                                   -- APPLIED, CHANGED
SELECT status, step, next_attempt_at <= now(), claim_token FROM bulk_resulting_hearing
 WHERE hearing_id = '44444444-4444-4444-8444-444444444444';
                                                                              -- IN_PROGRESS, DRAFT_SAVED, true, null
SELECT hearing_id, hearing_day, version_written, bulk_id FROM bulk_draft_owner;
                                                                              -- 4444…, 2026-12-01, 4, 1111…
```

The service logs one INFO line `Kept event applied: event=public.hearing.draft-result-saved,
reason=CHANGED` with `eventName`, `eventId`, `bulkId`, `hearingId`, `step` (`save`), `attempt`,
`fromStatus` and `toStatus` (both `IN_PROGRESS`) in its MDC, and never the correlation id as received.

Try also: the same message again (no change: the duplicate is acknowledged); the correlation id
`not-bulk` (nothing stored, nothing logged at INFO); a `public.hearing.manage-results-failed` with
`error` `{"type":"VERSION","code":"101"}` on a freshly seeded row (UNCONFIRMED, CONFLICT_PENDING,
`inflight_slot` null, its line carrying `hearingErrorType` VERSION and `hearingErrorCode` 101); and a
body that is not JSON (redelivered five times, then on the dead-letter address, each attempt logged
with its `CPPNAME` and exception class names only).

Deployed environments take the broker URL and credentials from Key Vault and set `BULK_EVENTS_ENABLED`
only once the broker user and the provisioned subscription queue exist there.

```bash
docker compose down -v
```
