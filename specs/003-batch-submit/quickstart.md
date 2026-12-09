# Quickstart: Submit a batch for bulk resulting

The committed WireMock stubs (synthetic ids, added by this feature) answer for one submitter's
profile, the court centre `11111111-1111-4111-8111-111111111111` (OU code `B99ZZ99`, the contract's example, which 002 moved the stubs to), two hearings
there on 2026-12-01 in `ENF` sessions, the bulk business types, and the WDN definition and its
notepad definition for that date.

```bash
./gradlew build
docker compose up -d
U='CJSCPPUID: 77777777-7777-4777-8777-777777777777'
BASE=$BASE_URL/bulkresulting   # BASE_URL: the service's base URL (a local run: port 4550)

submit() {   # $1 = bulkId, $2 = resultLabel, $3 = short code, $4 = hearing date (default 2026-12-01)
  curl -s -i -X POST -H "$U" -H 'Content-Type: application/json' "$BASE/batches" -d @- <<JSON
{
  "bulkId": "$1",
  "courtCentreId": "11111111-1111-4111-8111-111111111111",
  "hearingDate": "${4:-2026-12-01}",
  "hearingIds": ["33333333-3333-4333-8333-000000000001", "33333333-3333-4333-8333-000000000002"],
  "attendanceType": "IN_PERSON",
  "template": [{
    "lineId": "aaaaaaaa-aaaa-4aaa-8aaa-000000000001",
    "resultDefinitionId": "dddddddd-dddd-4ddd-8ddd-000000000001",
    "shortCode": "$3", "resultLabel": "$2",
    "level": "OFFENCE", "category": "F",
    "prompts": [{"id": "eeeeeeee-eeee-4eee-8eee-000000000001", "promptRef": "reasonForWithdrawal",
                 "label": "Reason for withdrawing warrant", "value": "Paid in full"}]
  }]
}
JSON
}

# Refusals first: none of them stores anything.
submit "$(uuidgen)" "Changed label" WDN          # 400 TEMPLATE_INVALID, LINE_FIELD on resultLabel
submit "$(uuidgen)" "Enforcement warrant withdrawn" AECB   # 400 AECB_NOT_SUPPORTED
# A future date is not refused as such: the stubbed hearings sit on 2026-12-01, so the hearing check decides.
submit "$(uuidgen)" "Enforcement warrant withdrawn" WDN 2027-01-15   # 400 HEARING_NOT_ON_DATE, both ids

# Accepted, then replayed.
B=$(uuidgen)
submit "$B" "Enforcement warrant withdrawn" WDN  # 202, takenCount 2, notTakenHearingIds []
submit "$B" "Enforcement warrant withdrawn" WDN  # the same 202 body

curl -s -H "$U" "$BASE/batches/$B"
curl -s -H "$U" "$BASE/batches?court=11111111-1111-4111-8111-111111111111&days=7"
curl -s -H "$U" "$BASE/hearings?ouCode=B99ZZ99&hearingDate=2026-12-01"

# Every hearing is now held by $B.
R=$(uuidgen)
submit "$R" "Enforcement warrant withdrawn" WDN  # 409 NO_HEARINGS_TAKEN, both ids
submit "$R" "Enforcement warrant withdrawn" WDN  # the same 409, replayed
curl -s -H "$U" "$BASE/batches/$R"               # REFUSED, two NOT_TAKEN rows naming $B

# The accepted request's bulkId with changed content (the label): 409 BULK_ID_REUSED, nothing changes.
submit "$B" "Changed label" WDN

docker compose down -v
```

Expected:

- The batch read shows `IN_PROGRESS`, `IN_PERSON`, `enforce`, `["WDN"]`, `takenCount` 2,
  `notTakenCount` 0 and two `PENDING` rows with their case ids and no `step`; no name or prompt
  value appears.
- The list shows the batch; the search on 2026-12-01 no longer lists the two hearings, and the
  caller's `inFlightCount` includes them.
- The submit under `$R` is recorded as a `REFUSED` batch with two `NOT_TAKEN` rows naming `$B`,
  each with its case ids and last change; sending it again under `$R` gives the same 409.
- Resending under `$B` with a changed label gives 409 `BULK_ID_REUSED`, and the batch read of `$B`
  is unchanged.

More refusals to try, on a fresh stack: no `CJSCPPUID` header (401);
101 hearing ids (400 `BATCH_SIZE_EXCEEDED`); a hearing id the stubs do not hold (400
`HEARING_NOT_FOUND`); an extra property in the body or a hearing id given twice (400
`INVALID_REQUEST`); a `CJSCPPUID` that is not a UUID (401 `UNAUTHENTICATED`); `days=91` on the list
(400 `INVALID_FILTER`); an unknown `bulkId` on the read (404 `BATCH_NOT_FOUND`).

Template check modes: set `BULK_TEMPLATE_VALIDATION_MODE: log-only` in the `app` service's
environment in `docker-compose.yml` and recreate it (`docker compose up -d app`). The changed label
is then accepted (202), one WARN line names line 0, `LINE_FIELD` and `resultLabel` without the value,
and `bulk_template_check_failures_total{check="LINE_FIELD"}` at `/actuator/prometheus` is 1. With
`off` it is accepted with no line and no notepad call. `AECB` is refused in every mode. Any other
value stops the service at start-up.
