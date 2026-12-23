# service-cp-crime-hearing-bulk-resulting

Bulk resulting for enforcement on the Crime Common Platform. The service lets a court user find the
enforcement hearings at their court that can be resulted together, and (in later features) result
them in one batch through the existing hearing commands, acting as that user.

The REST contract lives in [api-cp-crime-hearing-bulk-resulting](https://github.com/hmcts/api-cp-crime-hearing-bulk-resulting).
The service implements the interfaces generated from it (`uk.gov.hmcts.cp.bulkresulting.openapi.api`).

## Endpoints

The context path is `/bulkresulting`. Through the gateway the UI calls `/api/bulkresulting/...`.

| Method | Path | Purpose |
|---|---|---|
| GET | `/hearings` | Allocated magistrates' enforcement hearings of the bulk business types (the rota business types reference data flags for bulk resulting) at a court that are eligible for bulk resulting: hearings that failed to share first, by the defendant's surname, then the rest grouped by courtroom, 100 rows per page, with the caller's in-flight count and the "failed to share" flag |
| POST | `/batches` | By default a UI stub: returns 202 for valid, authorised submissions, and no hearings are saved, queued or shared. With `BULK_SUBMIT_ENABLED=true` it checks the request, the court consistency of every hearing and the template against reference data, reading each as the submitter, then takes and stores the hearings (202, or a problem detail naming the refusal). The checks are built; set it `true` in an environment only once 003 is on `main` and its final gate has passed |
| GET | `/batches/{bulkId}`, `/batches?court=&days=` | A batch and its hearing rows, or a court's recent batches, from the batch store only, with no Common Platform call; admitted by the "Bulk resulting for Enforcement" permission or membership of the usersgroups group "Second Line Support" |
| GET | `/config` | `maxBatchSize` |
| GET | `/actuator/health` | Liveness and readiness (no user needed) |

Every other call needs the `CJSCPPUID` header, which the gateway sets from the user's session; without
it the service answers 401. Errors are RFC 9457 problem details with a `code`.

### How the search works

The service calls each Common Platform API **as the user** (`CJSCPPUID` passed through):

1. **reference data**: the bulk business types, the rota business types it flags `bulkResulting` (held 5 minutes, shared; none flagged is 502), then the court centre id and courtroom names for the OU code. The user's court placements are not checked (constitution Principle VI); usersgroups is read only by the authorisation filter, for permissions.
2. **listing** range search, once per business type: the candidate hearing days. More than the configured maximum (4,000) is refused with 422. Multi-day hearings are dropped. Candidates are cached for 5 minutes per user, filter and business types searched.
3. **hearing** `get.hearings`, once per date and courtroom: hearings shared for the day, or with a court application, are dropped.
4. **batch store** (Postgres), first read: hearings in flight in a bulk batch, and hearings bulk shared for the date, are hidden.
5. **hearing** `get-draft-result-v2`, once per hearing left, at most 10 at once and never cached: a hearing whose draft is the version bulk recorded writing (the draft-ownership record, written when hearing confirms bulk's own save) is listed, with the "failed to share" flag if its latest attempt failed; any other draft hides the hearing from everyone. A failed read fails the search (403, 502 or 503).
6. **batch store**, one read-only snapshot: decides what is hidden, the "failed to share" flag (from the latest bulk attempt), bulk's own draft versions and the caller's in-flight count.
7. **progression**: the account number of each case on the page shown.

The hearing date may be any date, past or future: there is no date-range restriction. Only a missing or malformed date is refused (400 `INVALID_FILTER`).

## Configuration

| Variable | Default | Purpose |
|---|---|---|
| `CP_BASE_URL` | `http://localhost:8080` | Host of the internal gateway to the Common Platform context APIs |
| `SPRING_DATASOURCE_URL` / `_USERNAME` / `_PASSWORD` | local compose values | The batch store |
| `BULK_DB_MAX_POOL_SIZE` | `20` | Most database connections in the pool (Hikari's `maximum-pool-size`), shared by the pipeline workers, the outcome events' applier, sweep and listener, and the requests |
| `SERVER_PORT` | `4550` | HTTP port |
| `SERVER_SERVLET_CONTEXT_PATH` | `/bulkresulting` | Context path |
| `BULK_MAX_BATCH_SIZE` | `100` | Published by `GET /config` |
| `BULK_SUBMIT_ENABLED` | `false` | `true` or `false` only. `false`: the UI stub answers `POST /batches`; `true`: the submit checks and takes hearings. The local compose stack sets it `true` |
| `BULK_SUBMIT_TAKE_LOCK_TIMEOUT`, `BULK_SUBMIT_TAKE_STATEMENT_TIMEOUT`, `BULK_SUBMIT_TAKE_IDLE_TIMEOUT` | `2s`, `5s`, `5s` | The take's PostgreSQL `lock_timeout`, `statement_timeout` and `idle_in_transaction_session_timeout`; past one the submit answers 503 and writes nothing |
| `BULK_SUBMIT_READS_STATEMENT_TIMEOUT`, `BULK_SUBMIT_READS_IDLE_TIMEOUT` | `5s`, `5s` | The batch reads' (and the replay read's) `statement_timeout` and `idle_in_transaction_session_timeout`; past one the read answers 503 |
| `BULK_TEMPLATE_VALIDATION_MODE` | `enforce` | `enforce`, `log-only` or `off`: how the submit's template consistency checks act (any other value stops start-up); `AECB` and the bulk guards refuse in every mode |
| `BULK_LISTING_MAX_RESULTS` | `4000` | Listing result count that is refused as too broad |
| `CP_CONNECT_TIMEOUT`, `CP_READ_TIMEOUT`, `CP_MAX_ATTEMPTS`, `CP_PARALLELISM` | `2s`, `30s`, `3`, `10` | Common Platform client settings |

Every environment runs the template checks in `enforce` unless it says otherwise. An environment that
must accept templates the checks would refuse (for example while a false refusal is investigated) sets
`BULK_TEMPLATE_VALIDATION_MODE=log-only` (Spring property `bulkresulting.template-validation.mode`) in
its deployment configuration, where `BULK_SUBMIT_ENABLED` is set; no code change or rebuild is needed,
and the mode is logged at start-up and recorded on every batch. In `log-only` each difference is logged
without values and counted in `bulk_template_check_failures`; `AECB` and the bulk guards still refuse.

Authorisation uses `cp-auth-rules-filter` with the rules in `src/main/resources/acl/`. Search,
config and batch submission need the "Bulk resulting for Enforcement" permission, held through the
"Bulk resulting" role in usersgroups; the service root admits any identified caller.

## Build and run

Requires JDK 25 and Docker (for the Testcontainers tests).

```bash
./gradlew build                     # compile, tests, Checkstyle, PMD and the coverage gate
docker compose up -d                # Postgres, WireMock stubs of the Common Platform APIs, and the service
./scripts/container-smoke.sh        # build the image and check it starts and answers
./gradlew bootRun                   # run from source against `docker compose up -d postgres wiremock`
```

With the compose stack up:

```bash
curl -H 'CJSCPPUID: 77777777-7777-4777-8777-777777777777' \
  'http://localhost:4550/bulkresulting/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01'
```

The stubbed draft that hides hearing 11 answers for 2026-12-01 only; on another date hearing 11 has
no draft and is listed.

## Deployment

GitHub Actions builds and publishes the jar and image; ADO pipeline 460 pushes the image to ACR, and
the shared `springboot-app` Helm chart deploys it. Secrets come from Azure Key Vault through the
Secrets Store CSI driver.

## License

This project is licensed under the [MIT License](LICENSE).
