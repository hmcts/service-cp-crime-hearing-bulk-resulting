# Data Model: Hearing search alignment

The search reads the batch store and writes nothing (FR-022). This feature adds **no migration** and
depends on 004's `V3__hearing_pipeline.sql` being applied: the two things FR-023 asks for are created
there, by their one owner, before their first writer:

- `bulk_resulting_hearing_status_check` replaced by a widening that also admits VALIDATION_FAILED;
- `bulk_draft_owner (hearing_id UUID, hearing_day DATE, version_written INTEGER CHECK >= 1,
  bulk_id UUID, PRIMARY KEY (hearing_id, hearing_day))`, with no foreign key to `bulk_resulting`.

V3 is on `main`. `BulkDraftVersions` is bound in production to `JdbcBulkDraftVersions` (phase 7b),
which reads the ownership record inside the snapshot, and the tests seed VALIDATION_FAILED and
ownership rows directly (plan.md, Delivery and migration).

## Tables read

| Table | Columns | Use |
|---|---|---|
| `bulk_resulting` (V1) | `bulk_id`, `created_by`, `created_at` | `inFlightCount` for the caller's batches; the latest batch for the label |
| `bulk_resulting` (V1) | `hearing_day` (003 writes it equal to its `hearing_date`) | Shared-by-bulk rule for the searched date |
| `bulk_resulting_hearing` (V1) | `bulk_id`, `hearing_id`, `status` | In flight, label, shared by bulk |
| `bulk_draft_owner` (004's V3) | `hearing_id`, `hearing_day`, `version_written` | Bulk's own draft (FR-015) |

## Status groups (`bulk_resulting_hearing.status`)

| Group | Statuses | Effect on the search |
|---|---|---|
| In flight | PENDING, IN_PROGRESS, UNCONFIRMED | Hidden from everyone; counted in the submitter's `inFlightCount` |
| Shared by bulk | SUCCESS, SHARED_ELSEWHERE (whatever reason 006 records, `UNATTRIBUTED` included) | Hidden for the batch's hearing date, whichever batch holds the row; never labelled |
| Failed (labelled) | DRAFT_IN_PROGRESS, CONFLICT, VALIDATION_FAILED, TECHNICAL_FAILURE, NOT_SHARED | `failedToShare` when it is the latest attempt |
| Not labelled | NOT_ELIGIBLE, and SUCCESS or SHARED_ELSEWHERE as latest | No label |
| Ignored for the label | NOT_TAKEN | Never the latest attempt |
| Not written | SLOTS_UNAVAILABLE | Still admitted by V1's check; not a label; no slice from 002 to 007 writes it |

## Queries

**Latest attempt** (the label), for the hearing ids still listed:

```sql
SELECT latest.hearing_id
  FROM (SELECT DISTINCT ON (h.hearing_id) h.hearing_id, h.status
          FROM bulk_resulting_hearing h
          JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
         WHERE h.hearing_id IN (:hearingIds) AND h.status <> 'NOT_TAKEN'
         ORDER BY h.hearing_id, b.created_at DESC, b.bulk_id DESC) latest
 WHERE latest.status IN ('DRAFT_IN_PROGRESS', 'CONFLICT', 'VALIDATION_FAILED', 'TECHNICAL_FAILURE',
                         'NOT_SHARED');
```

`bulk_id DESC` uses PostgreSQL's `uuid` order (unsigned bytes), so tests pick ids whose order is
plain in that sense. Changed from `main`: ordered by batch creation, not by the row's `updated_at`;
VALIDATION_FAILED added; SLOTS_UNAVAILABLE removed.

**Shared by bulk**:

```sql
SELECT DISTINCT h.hearing_id
  FROM bulk_resulting_hearing h
  JOIN bulk_resulting b ON b.bulk_id = h.bulk_id
 WHERE h.hearing_id IN (:hearingIds) AND b.hearing_day = :hearingDate
   AND h.status IN ('SUCCESS', 'SHARED_ELSEWHERE');
```

**In flight** and **`inFlightCount`**: unchanged from 001.

**Snapshot.** In flight, shared by bulk, the latest attempt, the ownership versions and the caller's
`inFlightCount` are read again after the draft fan-out in one read-only transaction at
`REPEATABLE READ`, so they all see the same committed state; that snapshot decides what is
returned, labelled and counted (plan.md, Consistency point). The in-flight and shared-by-bulk
queries also run once before the fan-out, outside it, only to skip draft reads for hearings
already hidden.

**Bulk's draft versions** (after V3), for every hearing still left after the first read, the same
ids the rest of the snapshot reads (whatever its draft answer was); only the entry of a hearing whose
draft answer carried a version is used:

```sql
SELECT hearing_id, version_written FROM bulk_draft_owner
 WHERE hearing_day = :hearingDate AND hearing_id IN (:hearingIds);
```

A draft is bulk's own when its `version` equals `version_written` for its hearing. The search
trusts the record as written: 005 alone writes it, on hearing's correlated draft-saved for a save
bulk sent (user decision: decided 19 Dec 2026, confirmed 22 Dec 2026 with the activation condition; plan.md, Ownership record and its writers). The query is bound in
production since phase 7b (Activation of the ownership reader); before that a stand-in found no
record and every draft hid its hearing. Records are never deleted for this; if any are ever found
written on weaker evidence, an additive provenance value filters them out.

## Indexes used

V1's `bulk_resulting_hearing_in_flight_uidx` (in flight);
`bulk_resulting_hearing_latest_outcome_idx` (`(hearing_id, updated_at)` where status is not
NOT_TAKEN), used as a `hearing_id` lookup, the batch order coming from the primary-key join (a
hearing has few rows); the primary keys of `bulk_resulting` and `bulk_draft_owner`. No index is
added or replaced.

## In-memory records

| Record | Holds |
|---|---|
| `SearchFilter` | OU code, hearing date, courtroom id (optional), session code (absent for any), business type code (optional), page |
| `HearingDraft` | one of: no draft (carrying the version of an empty draft, else 0); a draft with its version; a draft that is not bulk's (compressed form) |
| `HiddenCounts` | hearings hidden as in flight, shared by bulk, or by a draft, each counted under the first reason that hides it; the carrier of these counts for 002's log line and for 007's summary line |
| `BatchSnapshot` | from one snapshot: in-flight ids, shared-by-bulk ids, labelled ids, ownership versions by hearing, the caller's `inFlightCount` |
| `HearingRow` | as in 001, with `failedToShare`, the business type code (FR-009a) and the courtroom name only when it is not blank |
| `SearchPage` | as in 001, page size fixed at 100, plus `HiddenCounts` (not part of the response) |
