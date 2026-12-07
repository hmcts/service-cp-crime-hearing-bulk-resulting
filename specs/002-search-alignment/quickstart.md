# Quickstart: Hearing search alignment

All identifiers below are synthetic; `B99ZZ99` is the contract's example OU code, which the
committed stubs use once this feature has edited them. `BASE_URL` is the service's base URL and `STUB_URL` the WireMock stub's (a local run: the service on
port 4550 and WireMock on port 8080 of the local machine).

```bash
./gradlew build
docker compose up -d
# compose waits only for the database; wait for the service itself
until curl -sf $BASE_URL/bulkresulting/actuator/health >/dev/null; do sleep 2; done
curl -H 'CJSCPPUID: 77777777-7777-4777-8777-777777777777' \
  "$BASE_URL/bulkresulting/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01"
curl -H 'CJSCPPUID: 77777777-7777-4777-8777-777777777777' $BASE_URL/bulkresulting/config
```

Expected with the committed stubs (1 December 2026, now a past date, accepted): the hearings
grouped by courtroom, each courtroom ordered by the displayed defendant's surname; the hearing whose
draft stub answers a `version` is absent and the drafted count is logged; the other draft stubs
answer `{"targets": []}`. `GET /config` returns `{"maxBatchSize": 100}` and nothing else.

Refusals to try:
- tomorrow's date: 400 `HEARING_DATE_OUT_OF_RANGE`, with no reference data, listing, hearing or
  progression stub called. Clear WireMock's request journal first, then look at it:

  ```bash
  curl -s -X DELETE $STUB_URL/__admin/requests
  curl -s -H 'CJSCPPUID: 77777777-7777-4777-8777-777777777777' \
    "$BASE_URL/bulkresulting/hearings?ouCode=B99ZZ99&hearingDate=<tomorrow>"
  curl -s $STUB_URL/__admin/requests \
    | grep -cE '(referencedata|listing|hearing|progression)-query-api/'   # 0
  ```
  (the authorisation filter's own usersgroups lookup may appear; it is not counted);
- `businessType=REM`: 400 `BUSINESS_TYPE_NOT_ALLOWED` (once User Story 5 is built, against the rota
  business type stub with the flag);
- `businessType=` (empty) or `page=0`: 400 `INVALID_FILTER`;
- a `CJSCPPUID` that is not a UUID, with `page=0`: 401 (identity is checked first);
- `page=2147483647`: 200 with no rows and the same totals as page 1.

Labels need batch rows. With the service running, seed two batches for the first stubbed `ENF`
hearing (`33333333-3333-4333-8333-000000000001`, court centre
`11111111-1111-4111-8111-111111111111`, 1 December 2026), as `HearingSearchIT` does. The insert
below is V1's shape; once 003's V2 is applied, add `hearing_date` (the same date as `hearing_day`)
and `template_validation_mode` (`'enforce'`) to it, as both are then required:

```bash
docker compose exec -T postgres psql -U bulkresulting -d bulkresulting <<'SQL'
INSERT INTO bulk_resulting (bulk_id, created_by, created_at, request_hash, court_centre_id,
                            hearing_day, template, status)
VALUES ('00000000-0000-4000-8000-000000000001', '77777777-7777-4777-8777-777777777777',
        now() - interval '1 hour', 'hash', '11111111-1111-4111-8111-111111111111',
        DATE '2026-12-01', '[]'::jsonb, 'FAILED'),
       ('00000000-0000-4000-8000-000000000002', '77777777-7777-4777-8777-777777777777',
        now(), 'hash', '11111111-1111-4111-8111-111111111111',
        DATE '2026-12-01', '[]'::jsonb, 'FAILED');
INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status)
VALUES ('00000000-0000-4000-8000-000000000001', '33333333-3333-4333-8333-000000000001', 'TECHNICAL_FAILURE'),
       ('00000000-0000-4000-8000-000000000002', '33333333-3333-4333-8333-000000000001', 'NOT_TAKEN');
SQL
```

Search again: the hearing is first, labelled. Change the newer row to NOT_ELIGIBLE and the label
goes; change either row to SUCCESS and the hearing is hidden:

```bash
docker compose exec -T postgres psql -U bulkresulting -d bulkresulting -c \
  "UPDATE bulk_resulting_hearing SET status = 'NOT_ELIGIBLE'
    WHERE bulk_id = '00000000-0000-4000-8000-000000000002'"
```

Batch rows are read fresh on every search. Finish with `docker compose down -v`.
