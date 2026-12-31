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

1. **reference data**: the bulk business types, the rota business types it flags `bulkResulting` (held 5 minutes, shared; none flagged is 502), then the court centre id and courtroom names for the OU code (one it does not know is 400 `INVALID_FILTER`). The user's court placements are not checked (constitution Principle VI); usersgroups is read only by the authorisation filter, for permissions.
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

### Pipeline, outcome event and reconcile settings

The per-hearing pipeline (004), the outcome events (005) and reconcile (006), all in
`application.yaml`. Start-up refuses an unsafe combination, naming the setting (004 `data-model.md`,
Settings; 005 `data-model.md`, Configuration; 006 `plan.md`, Settings). None is returned by
`GET /config`.

| Variable | Default | Purpose |
|---|---|---|
| `BULK_INFLIGHT_MAX_HEARINGS` | `10` | The instance's cap on hearings in flight: start-up inserts slots 1 to the cap (never deleting one) and the instance takes only slots at or below it; at most 32767 |
| `BULK_PIPELINE_DISPATCH` | `off` | `off` (the default in every environment: no row is claimed, nothing is sent), `on` (refused at start-up unless both 006's expired-wait beans, always bound when 006 is built, and 005's outcome source (`BULK_EVENTS_ENABLED=true`) are in place; with the default `BULK_EVENTS_ENABLED=false` the service does not start. Once started it opens only while that source is active) or `unguarded` (local runs and tests only; logs a WARN at start-up). The local compose stack leaves it unset; 004's quickstart sets it `unguarded` for `bootRun` |
| `BULK_PIPELINE_POLL_INTERVAL` | `2s` | Between polls for due rows; the first poll comes one interval after start |
| `BULK_PIPELINE_WORKERS` | `10` | Rows the instance claims and runs at once, one step each, per poll |
| `BULK_PIPELINE_CLAIM` | `2m` | How long a claim lasts; a row whose claim expires unreleased is claimed again |
| `BULK_PIPELINE_PROCESSING_DEADLINE` | `90s` | A run's deadline from its claim, the fence for its writes; less than the claim |
| `BULK_PIPELINE_SEND_WINDOW` | `5s` | Longest time between recording a command as sent and starting its send; a worker past it does not send, and the command is rolled back |
| `BULK_PIPELINE_WRITE_RESERVE` | `5s` | Time kept before the deadline to record a run's result |
| `BULK_PIPELINE_IDLE_LIMIT` | `1s` | `idle_in_transaction_session_timeout` of each transaction run under a claim; below the write reserve |
| `BULK_PIPELINE_EVENT_WAIT` | `60s` | How long a sent command waits for its outcome before the expired-wait rule decides |
| `BULK_PIPELINE_BACKOFF_STEPS` | `5s,10s,20s,40s` | The first delays before a step is tried again after a failure that may pass (FR-034, FR-035): for example a read answered 408, 429 or 5xx, a read timeout or reset, a failure to connect, or a command shown not sent (connection refused, connect timeout, failure before any byte was written). An uncertain command answer (408, 429, 5xx, read timeout, or any failure after a byte was written) does not back off: the command is not resent and the row waits for its outcome as if accepted |
| `BULK_PIPELINE_BACKOFF_REPEAT` | `2m` | The delay after those steps, repeated |
| `BULK_PIPELINE_BACKOFF_BUDGET` | `15m` | A step's retry budget; when spent the row ends TECHNICAL_FAILURE. Also how long a usable notepad answer is held for its batch |
| `BULK_PIPELINE_CONNECT_TIMEOUT`, `BULK_PIPELINE_READ_TIMEOUT` | `2s`, `15s` | The pipeline's Common Platform connect and read timeouts; a command's request timeout is also cut to the time its run has left. 3 × (connect + read) + write reserve + idle limit must stay below the processing deadline |
| `BULK_EVENTS_ENABLED` | `false` | Starts the listener on hearing's public events (the durable subscription); with `false` no broker connection is attempted. With `true`, `ARTEMIS_BROKER_URL` (and `ARTEMIS_USER`, `ARTEMIS_PASSWORD`) must be set |
| `BULK_EVENTS_SWEEP_INTERVAL` | `1m` | Between sweeps that apply kept events not yet applied, and how far a waiting event moves on |
| `BULK_EVENTS_SWEEP_BATCH_SIZE` | `100` | Kept events per sweep |
| `BULK_EVENTS_MAX_FAILED_APPLICATIONS` | `5` | Failed applications that make a kept event ERROR |
| `BULK_EVENTS_REDELIVERY_PAUSE_CAP` | `30s` | Longest pause before a message is thrown back for redelivery |
| `BULK_EVENTS_APPLIER_PARALLELISM` | `4` | The applier's worker threads per instance, each applying one kept event (the sweep applies on its own thread besides) |
| `BULK_EVENTS_APPLIER_QUEUE_CAPACITY` | `1000` | Kept events waiting for an applier worker; one handed over when the queue is full is left to the sweep |
| `BULK_EVENTS_READ_CLAIM` | `1m` | How long an event waiting on hearing's shared-results read is held for it; greater than the pipeline's connect plus read timeout |
| `BULK_EVENTS_LOCK_TIMEOUT` | `2s` | `lock_timeout` of each of 005's transactions (at least 1ms) |
| `BULK_EVENTS_IDLE_IN_TRANSACTION_TIMEOUT` | `10s` | `idle_in_transaction_session_timeout` of each of 005's transactions (at least 1ms) |
| `BULK_RECONCILE_INTERVAL` | `5m` | Between reconcile runs; longer than `BULK_RECONCILE_LOCK_AT_MOST_FOR` |
| `BULK_RECONCILE_GIVE_UP_BUDGET` | `30m` | From a hearing's first UNCONFIRMED to its give-up ("Failed to share"); longer than `BULK_PIPELINE_EVENT_WAIT`, which is reconcile's settle delay |
| `BULK_RECONCILE_LOCK_AT_MOST_FOR` | `255s` | A run's lease on the database clock (4 min 15 s); at least the run margin plus the worst-case run at the most give-up checks, each round of reads costing connect timeout + read timeout + 1 s |
| `BULK_RECONCILE_LOCK_AT_LEAST_FOR` | `30s` | The least a lease is held, counted from when it was taken: a run that ends sooner keeps the lease until then; shorter than the lease |
| `BULK_RECONCILE_RUN_MARGIN` | `30s` | How long before the lease ends a run stops committing changes (its cutoff) |
| `BULK_RECONCILE_CONNECT_TIMEOUT` | `2s` | Connect timeout of reconcile's reads of hearing |
| `BULK_RECONCILE_READ_TIMEOUT` | `10s` | Read timeout of reconcile's reads of hearing; one attempt, no retry |
| `BULK_RECONCILE_READS_IN_FLIGHT` | `10` | Reconcile's reads at once |
| `BULK_RECONCILE_GIVE_UP_CHECKS_PER_RUN` | `10` | The least give-up checks a run reserves; at most `BULK_RECONCILE_GIVE_UP_CHECKS_MAX_PER_RUN` |
| `BULK_RECONCILE_GIVE_UP_CHECKS_MAX_PER_RUN` | `50` | The most give-up checks a run reserves, sized from the give-ups not read yet and the runs left in their verification period |
| `BULK_RECONCILE_VERIFICATION_PERIOD` | `24h` | How long an unverified give-up is checked again; at least the interval plus the lease |

Reconcile runs on every instance whatever the dispatch setting, one run at a time across instances
under a lease held on the database clock (`bulk_job_lock`); it sends no command, and reads hearing's
share result and draft as each batch's submitter. A resumed hearing stays due until dispatch is `on`.
The local walk-through, row by row, is `specs/006-reconcile/quickstart.md` (`ReconcileQuickstartIT`).

`CP_PARALLELISM` also bounds the save's reads of reference data's notepad parse: the short codes of a
template not yet held are read in parallel, at most `CP_PARALLELISM` (10) at once across the instance
(one limit shared by every worker), and a run waits for them only until its answer-by time, after
which the save backs off and the read's usable answer is held for the next run.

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
