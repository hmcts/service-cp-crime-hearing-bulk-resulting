# Quickstart: Per-hearing pipeline

Dependencies in containers, the service from Gradle (one launch mode; do not also start the `app`
container, which takes the same port):

```bash
./gradlew build
docker compose up -d postgres wiremock
BULK_PIPELINE_DISPATCH=unguarded ./gradlew bootRun
```

Dispatch is `off` by default, so nothing is sent. `unguarded` opens it without 005's outcome
source and 006's expired-wait beans, for this local run only; once 005 and 006 are built, use `on`
with the listener enabled (005's quickstart). No deployed environment sets `unguarded`.

WireMock mappings this feature adds under `docker/wiremock/` (synthetic): the save, attendance and
share commands answering 202 (`hearing-command-*.json`, each matched on its media type with
`CJSCPPUID` and `CPPCLIENTCORRELATIONID` present) and `get-share-result-v2` answering no shared line
(`hearing-share-result-none.json`), for the two synthetic hearings 003's stubs hold. The other reads
are the stubs already there: `get.hearing` is 003's (the day not shared), with an offence added to
each defendant so the read step has targets; `get-draft-result-v2` is the search's no-draft answer
(`hearing-draft-none.json`, the targets shape, so L = 0); reference data's notepad parse of `WDN` on
the day is 003's (`referencedata-notepad-wdn.json`). `PipelineQuickstartIT` runs this quickstart
against those stubs alone.

Submit a batch as in [003's quickstart](../003-batch-submit/quickstart.md) (`POST
/bulkresulting/batches`, two hearings, `IN_PERSON`), keeping its `bulkId` in `B`. Outcomes are
written by hand until 005 is built; each statement below is scoped to the batch and to the row
state and correlation id the pipeline recorded, as 005 would match them.

```bash
Q() { docker compose exec -T postgres psql -U bulkresulting bulkresulting -v B="$B" "$@"; }

# watch the rows (psql interpolates :'B' in scripts read from stdin, not in -c)
Q <<'SQL'
select hearing_id, status, step, attempt, pending_defendant_id, command_correlation_id,
       inflight_slot, next_attempt_at from bulk_resulting_hearing where bulk_id = :'B';
SQL

# 1. save confirmed (and bulk's draft recorded), as 005 would
Q <<'SQL'
insert into bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
select h.hearing_id, b.hearing_date, h.version_read + 1, h.bulk_id
  from bulk_resulting_hearing h join bulk_resulting b using (bulk_id)
 where h.bulk_id = :'B' and h.step = 'DRAFT_SENT'
on conflict (hearing_id, hearing_day) do update
   set version_written = excluded.version_written, bulk_id = excluded.bulk_id
 where bulk_draft_owner.version_written <= excluded.version_written;
update bulk_resulting_hearing
   set step = 'DRAFT_SAVED', claim_owner = null, claim_token = null, claim_expires_at = null,
       failure_code = null, failure_detail = null, next_attempt_at = now(),
       row_version = row_version + 1
 where bulk_id = :'B' and step = 'DRAFT_SENT' and status = 'IN_PROGRESS'
   and command_correlation_id = concat_ws(':', bulk_id, hearing_id,
       (select hearing_date from bulk_resulting where bulk_id = :'B'), attempt, 'save');
SQL

# 2. each attendance confirmed (repeat once per defendant, after the row shows ATTENDANCE_SENT)
Q <<'SQL'
update bulk_resulting_hearing
   set confirmed_defendant_ids = confirmed_defendant_ids || pending_defendant_id,
       pending_defendant_id = null, claim_owner = null, claim_token = null,
       claim_expires_at = null, next_attempt_at = now(), row_version = row_version + 1
 where bulk_id = :'B' and step = 'ATTENDANCE_SENT' and status = 'IN_PROGRESS'
   and pending_defendant_id is not null
   and command_correlation_id = concat_ws(':', bulk_id, hearing_id,
       (select hearing_date from bulk_resulting where bulk_id = :'B'), attempt, 'att',
       pending_defendant_id);
SQL

# 3. share succeeded: row SUCCESS, slot released both sides, batch rolled up. One transaction
#    over one locked, correlation-matched target set (lock order batch, slot, row); both sides
#    must change the same rows or the whole transaction rolls back
Q <<'SQL'
\set ON_ERROR_STOP on
begin;
select set_config('quickstart.bulk_id', :'B', true);
do $$
declare
  b uuid := current_setting('quickstart.bulk_id')::uuid;
  targets uuid[];
  held int;
  slots_freed int;
  rows_moved int;
begin
  perform 1 from bulk_resulting where bulk_id = b for update;
  perform 1 from bulk_inflight s
    join bulk_resulting_hearing h
      on s.token_id = h.inflight_slot and s.bulk_id = h.bulk_id and s.hearing_id = h.hearing_id
   where h.bulk_id = b
   order by s.token_id
     for update of s;
  select coalesce(array_agg(t.hearing_id), '{}'), count(t.inflight_slot) into targets, held
    from (select hearing_id, inflight_slot from bulk_resulting_hearing
           where bulk_id = b and step = 'SHARE_SENT' and status = 'IN_PROGRESS'
             and command_correlation_id = any (share_correlation_ids)
           order by hearing_id
             for update) t;
  update bulk_inflight s set hearing_id = null, bulk_id = null, taken_at = null
    from bulk_resulting_hearing h
   where h.bulk_id = b and h.hearing_id = any (targets)
     and s.token_id = h.inflight_slot and s.bulk_id = h.bulk_id and s.hearing_id = h.hearing_id;
  get diagnostics slots_freed = row_count;
  update bulk_resulting_hearing
     set status = 'SUCCESS', inflight_slot = null, next_attempt_at = null, claim_owner = null,
         claim_token = null, claim_expires_at = null, updated_at = now(),
         row_version = row_version + 1
   where bulk_id = b and hearing_id = any (targets);
  get diagnostics rows_moved = row_count;
  if slots_freed <> held or rows_moved <> cardinality(targets) then
    raise exception 'slot sides disagree: % slots freed, % held, % of % rows moved',
      slots_freed, held, rows_moved, cardinality(targets);
  end if;
  -- 004's roll-up rule: NOT_TAKEN is neither done nor failed; the status is judged on taken rows
  update bulk_resulting r
     set hearing_count = c.total, not_taken_count = c.not_taken, done_count = c.done,
         failed_count = c.failed,
         status = case when c.active > 0 then 'IN_PROGRESS'
                       when c.done = c.total - c.not_taken then 'COMPLETED'
                       when c.done > 0 then 'PARTIAL' else 'FAILED' end
    from (select count(*) as total,
                 count(*) filter (where status = 'NOT_TAKEN') as not_taken,
                 count(*) filter (where status in ('SUCCESS', 'SHARED_ELSEWHERE')) as done,
                 count(*) filter (where status not in ('SUCCESS', 'SHARED_ELSEWHERE', 'NOT_TAKEN',
                                                       'PENDING', 'IN_PROGRESS', 'UNCONFIRMED')) as failed,
                 count(*) filter (where status in ('PENDING', 'IN_PROGRESS', 'UNCONFIRMED')) as active
            from bulk_resulting_hearing where bulk_id = b) c
   where r.bulk_id = b;
end
$$;
commit;
SQL
```

WireMock's request journal (`$STUB_URL/__admin/requests`, `STUB_URL` being the WireMock stub's base URL) shows each command with
`CJSCPPUID` and `CPPCLIENTCORRELATIONID`. Expected: one save per hearing; after step 1, one
attendance for the first defendant; after each step 2, the next, then one share once all are
confirmed; after step 3, `GET /bulkresulting/batches/$B` shows both rows SUCCESS and the batch
COMPLETED. No more than `BULK_INFLIGHT_MAX_HEARINGS` rows hold a slot at any time.

Fault checks: stop the service after a row shows DRAFT_SENT and restart it: the save is not sent
again (it is possibly sent and waits for its outcome). A mixed-result batch (one hearing SUCCESS,
one TECHNICAL_FAILURE, one NOT_TAKEN) ends PARTIAL with 1 done, 1 failed and 1 not taken; that is shown
end to end by the joint `MixedOutcomeRestartIT` once 005 and 006 are built, not by this script. Stop WireMock (`docker compose stop wiremock`) while a row is due for a command: it backs off
at 5, 10, 20, 40 s (`next_attempt_at`, `attempts`) and goes on once WireMock is started again.

```bash
docker compose down -v
```
