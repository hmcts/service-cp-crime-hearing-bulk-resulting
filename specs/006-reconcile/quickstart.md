# Quickstart: Reconcile

Reconcile has no endpoint. It is exercised through the batch tables and hearing's two queries.
Every id below is synthetic.

```bash
./gradlew build                          # unit and integration tests, V5 included
./gradlew test --tests '*Reconcile*' --tests '*ExpiredWait*' --tests '*OrphanedSlot*'

# Short run timings so a run can be watched locally (they pass the start-up rules, pinned in
# ReconcileSettingsRulesTest and ReconcileSettingsValidatorTest: at 10 give-up checks a run the
# worst case is 10 s + 20 s + ceil(110 / 10) = 11 rounds x (2 s connect + 3 s read + 1 s) = 96 s,
# inside 110 s - 5 s = 105 s).
# The waits that decide outcomes keep their defaults: event wait (settle delay) 60 s, give-up
# budget 30 min.
export BULK_RECONCILE_INTERVAL=2m BULK_RECONCILE_LOCK_AT_MOST_FOR=110s \
       BULK_RECONCILE_LOCK_AT_LEAST_FOR=5s BULK_RECONCILE_RUN_MARGIN=5s \
       BULK_RECONCILE_READ_TIMEOUT=3s BULK_RECONCILE_GIVE_UP_CHECKS_MAX_PER_RUN=10
docker compose up -d postgres wiremock
./gradlew bootRun                        # port 4550, migrates V1 to V5
```

Command dispatch stays `off` (004's default), so no command is sent; reconcile runs whether dispatch
is on or off. A resumed row stays due until dispatch is switched on.

## Seed one UNCONFIRMED hearing

One batch (submitter `77777777-7777-4777-8777-777777777777`, hearing date 1 December 2026) with one
hearing at SHARE_SENT, one case, one defendant and **two offences**, and a one-line template. The
row's age and park are explicit, measured against the defaults: `age=5` is past the 60 s settle
delay and inside the 30-minute budget; `age=31` is past the give-up deadline. `park` is empty (an
expired wait), `CONFLICT_PENDING` or `ALL_TARGETS_SHARED_PENDING`.

This batch's line ids, from 004's `ResultLineIds` (`bulkresulting:{bulkId}:{hearingId}:{offenceId}:0`):

| Offence | This batch's line id |
|---|---|
| `99999999-9999-4999-8999-000000000001` | `05927c31-b43d-3e4e-ac5b-5a3b4ed3f9aa` |
| `99999999-9999-4999-8999-000000000002` | `b994a5fa-d901-3a38-b4aa-5d52854f42f2` |

```bash
seed() {  # $1 = age in minutes, $2 = park ('' for none)
docker compose exec -T postgres psql -U bulkresulting -d bulkresulting \
  -v age="$1" -v park="$2" <<'SQL'
UPDATE bulk_inflight SET hearing_id = NULL, bulk_id = NULL, taken_at = NULL;
DELETE FROM bulk_draft_owner; DELETE FROM bulk_resulting_hearing; DELETE FROM bulk_resulting;
INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                            hearing_date, template, template_validation_mode, status, hearing_count)
VALUES ('66666666-6666-4666-8666-000000000001', '77777777-7777-4777-8777-777777777777', 'seed',
        '11111111-1111-4111-8111-111111111111', DATE '2026-12-01', DATE '2026-12-01',
        '[{"lineId": "88888888-8888-4888-8888-000000000001", "shortCode": "FO"}]', 'enforce',
        'IN_PROGRESS', 1);
INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, case_ids, status, step, version_read,
                                    attempt, failure_code, read_targets,
                                    first_unconfirmed_at, last_unconfirmed_at)
VALUES ('66666666-6666-4666-8666-000000000001', '33333333-3333-4333-8333-000000000001',
        '{44444444-4444-4444-8444-000000000001}', 'UNCONFIRMED', 'SHARE_SENT', 3, 1,
        NULLIF(:'park', ''),
        '[{"caseId": "44444444-4444-4444-8444-000000000001", "defendants": [{
           "defendantId": "55555555-5555-4555-8555-000000000001",
           "masterDefendantId": "55555555-5555-4555-8555-000000000001",
           "offenceIds": ["99999999-9999-4999-8999-000000000001",
                          "99999999-9999-4999-8999-000000000002"]}]}]',
        now() - make_interval(mins => :age), now() - make_interval(mins => :age));
SQL
}
```

## Stub hearing's reads

`STUB_URL` is the WireMock stub's base URL (a local run: port 8080 of the local machine).

Each stub matches only the stored submitter's `CJSCPPUID`:

```bash
H=/hearing-query-api/query/api/rest/hearing/hearings/33333333-3333-4333-8333-000000000001/2026-12-01
stub() {  # $1 = share-results or draft-result, $2 = media type suffix, $3 = HTTP status, $4 = JSON body
  curl -s -X POST $STUB_URL/__admin/mappings -d @- <<EOF
{"priority": 1,
 "request": {"method": "GET", "urlPath": "$H/$1",
   "headers": {"Accept": {"equalTo": "application/vnd.hearing.$2+json"},
               "CJSCPPUID": {"equalTo": "77777777-7777-4777-8777-777777777777"}}},
 "response": {"status": $3, "headers": {"Content-Type": "application/json"}, "jsonBody": $4}}
EOF
}
share() { stub share-results get-share-result-v2 "$@"; }

# Share-result bodies. Every line carries its offenceId; the completeness rule needs it.
OURS1='{"resultLineId": "05927c31-b43d-3e4e-ac5b-5a3b4ed3f9aa", "offenceId": "99999999-9999-4999-8999-000000000001", "sharedDate": "2026-12-01"}'
CLERK1='{"resultLineId": "aaaaaaaa-aaaa-4aaa-8aaa-000000000001", "offenceId": "99999999-9999-4999-8999-000000000001", "sharedDate": "2026-12-01", "delegatedPowers": {"userId": "bbbbbbbb-bbbb-4bbb-8bbb-000000000001"}}'
CLERK2='{"resultLineId": "aaaaaaaa-aaaa-4aaa-8aaa-000000000002", "offenceId": "99999999-9999-4999-8999-000000000002", "sharedDate": "2026-12-01", "delegatedPowers": {"userId": "bbbbbbbb-bbbb-4bbb-8bbb-000000000001"}}'

seed 31 ''; share 200 "{\"resultLines\": [$OURS1, $CLERK2]}"   # first case below
```

Before each case: `curl -s -X POST $STUB_URL/__admin/mappings/reset`, then the case's
`seed` and stubs. After the next run (at most 2 min), check with `SELECT status, step, attempt,
failure_code, give_up_check, shared_by, shared_at, resumed_at FROM bulk_resulting_hearing;` and
`SELECT status, done_count, failed_count FROM bulk_resulting;`.

| `seed` | Share-result stub | Expected after the next run |
|---|---|---|
| `31 ''` | `200`, `[$OURS1, $CLERK2]`: every offence shared, one line this batch's | SUCCESS, `shared_by` = the batch's `created_by`, `shared_at` = `$OURS1`'s `sharedDate` (1 December 2026) 00:00 Europe/London; batch COMPLETED |
| `31 ''` | `200`, `[$CLERK1, $CLERK2]`: every offence shared, none this batch's | SHARED_ELSEWHERE, `shared_by` = `bbbbbbbb-…-000000000001`, `shared_at` = 1 December 2026 00:00 Europe/London |
| `31 ''` | `200`, `[]` | NOT_SHARED (OUTCOME_NOT_CONFIRMED), `give_up_check` = VERIFIED; batch FAILED |
| `31 ''` | `200`, `[$OURS1]`: partly shared, no 207 from hearing (another clerk's partial share, say) | NOT_SHARED (OUTCOME_NOT_CONFIRMED), `give_up_check` = UNVERIFIED; checked again on later runs; never UNATTRIBUTED |
| `5 ''` | `200`, `[$OURS1]`: partly shared | unchanged (UNCONFIRMED): not settled, not given up, never resumed |
| `5 CONFLICT_PENDING` | `200`, `[$OURS1]`: partly shared | CONFLICT |
| `5 ALL_TARGETS_SHARED_PENDING` | `200`, `[$OURS1]`: partly shared | unchanged: read lag, waited out until the deadline |
| `31 ALL_TARGETS_SHARED_PENDING` | `200`, `[]` (or `[$OURS1]`, or `503`): hearing's 207 already showed every target shared; the read lags | SHARED_ELSEWHERE, `failure_code` = UNATTRIBUTED, `give_up_check` NULL; batch COMPLETED |
| `31 ''` | `503`, `{}` | NOT_SHARED, `give_up_check` = UNVERIFIED; checked again on later runs |
| `5 ''` | `403`, `{}` | NOT_ELIGIBLE (NOT_PERMITTED) |

**Resume** (on the decided ownership evidence: the save was confirmed, so 005's record names this
batch at version 4). After `seed 5 ''`, add the record and the draft, and report the day not
shared:

```bash
docker compose exec -T postgres psql -U bulkresulting -d bulkresulting -c \
  "INSERT INTO bulk_draft_owner VALUES ('33333333-3333-4333-8333-000000000001', DATE '2026-12-01', 4,
   '66666666-6666-4666-8666-000000000001');"
stub draft-result get-draft-result-v2 200 '{"version": 4, "resultLines": {
  "05927c31-b43d-3e4e-ac5b-5a3b4ed3f9aa": {}, "b994a5fa-d901-3a38-b4aa-5d52854f42f2": {}}}'
share 200 '{"resultLines": []}'
```

Expected: IN_PROGRESS, `attempt` 2, `resumed_at` set, due now, holding slot 1 if free (`SELECT
token_id, hearing_id, bulk_id FROM bulk_inflight;` and the row's `inflight_slot` agree), and
`version_read` 3 and `read_targets` unchanged. The seeded row has no confirmed defendant, so its step
is DRAFT_SAVED and 004 would send the defendant's attendance; with the defendant confirmed (`UPDATE
bulk_resulting_hearing SET confirmed_defendant_ids = '{55555555-5555-4555-8555-000000000001}';`
before the run) the step is ATTENDANCE_SENT with no defendant awaited, and 004 would send only the
share.
With `share 200 "{\"resultLines\": [$OURS1]}"` instead (partly shared) the row is not resumed.
Without the `bulk_draft_owner` row it is not resumed either.

**Save resend**: after `seed 5 ''`, set the row to its save step (`UPDATE bulk_resulting_hearing SET
step = 'DRAFT_SENT';`), add no `bulk_draft_owner` row, report the day not shared and hearing's draft
still at the version read:

```bash
stub draft-result get-draft-result-v2 200 '{"version": 3, "resultLines": {"aaaaaaaa-aaaa-4aaa-8aaa-000000000009": {}}}'
share 200 '{"resultLines": []}'
```

Expected: IN_PROGRESS, step READ, `attempt` 2, `version_read` 3, `resumed_at` set, due now; once
dispatch is on, 004 sends the save at version 4. With the draft stub at `"version": 4` instead (bulk's save may
have landed, but no confirmation proves it), the row is not resumed and stays UNCONFIRMED until it
is given up NOT_SHARED at its deadline.

Each run ends with one `job run finished` line giving its outcome and counts; each give-up adds one
`hearing given up` warning with the resulting status and failure code.

## Restart path

- **Reconcile runner**: run a second instance against the same database with
  `SERVER_PORT=4551 ./gradlew bootRun` in another shell. Only one runs at a time, as `SELECT
  locked_by, lock_until FROM bulk_job_lock;` shows. Stop the instance named there mid-run (Ctrl-C);
  the other acquires once `lock_until` has passed (at most `lock-at-most-for`, 110 s here, plus one
  interval) and no change is half-applied.
- **Joint journey across 003 to 006**: `./gradlew test --tests '*MixedOutcomeRestartIT'` (the
  joint suite 004's plan names) runs three hearings through the real `POST /batches`, 005's listener
and 006's writers, with 002's ownership reader bound: A saves, attends and shares, its worker is
stopped after the share is sent and before its result is recorded, and hearing's share success
arrives after the row has gone UNCONFIRMED (late success, SUCCESS); B's save is confirmed and its
share answered results-validation-failed (VALIDATION_FAILED, labelled "Failed to share" in 002's
search through the recorded draft version); C's share is answered STATE "207" while the stubbed
share result shows no line (park, then at the deadline SHARED_ELSEWHERE with UNATTRIBUTED, no
label, and, with 007's beans, no `hearing_not_shared`). The batch ends PARTIAL with two done and
one failed, every slot released and no row in flight. Repeated with C's day showing only another
clerk's partial share and no 207: C is given up NOT_SHARED (with 007's beans, one
`hearing_not_shared`), the batch still PARTIAL.

```bash
docker compose down -v
```
