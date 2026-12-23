package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.cp.HearingReadClient;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004's quickstart ({@code specs/004-hearing-pipeline/quickstart.md}) against the committed WireMock
 * stubs in {@code docker/wiremock} alone, as {@code docker compose up -d postgres wiremock} and
 * {@code BULK_PIPELINE_DISPATCH=unguarded ./gradlew bootRun} run it: a batch of the two synthetic
 * hearings submitted as in 003's quickstart is read, saved, attended (each defendant) and shared, as the
 * submitter, with the outcomes written by hand by the quickstart's three statements (mirrored here, with
 * the batch's id in place of psql's {@code :'B'}), and ends with both rows SUCCESS and the batch
 * COMPLETED. The poll is driven by the test. No stub is added by the test; every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "bulkresulting.submit.enabled=true", "bulkresulting.pipeline.dispatch=unguarded",
    "bulkresulting.pipeline.poll-interval=1h", "bulkresulting.cp.initial-backoff=1ms"})
class PipelineQuickstartIT {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String COURT = "11111111-1111-4111-8111-111111111111";
    private static final String FIRST = "33333333-3333-4333-8333-000000000001";
    private static final String SECOND = "33333333-3333-4333-8333-000000000002";
    private static final String DAY = "2026-12-01";
    private static final String COMMANDS = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String SAVE_TYPE = "application/vnd.hearing.save-draft-result-v2+json";
    private static final String ATTENDANCE_TYPE =
            "application/vnd.hearing.update-defendant-attendance-on-hearing-day+json";
    private static final String SHARE_TYPE = "application/vnd.hearing.shared-results+json";
    private static final String STEP = "step";
    private static final String STATUS = "status";
    private static final int MOST_POLLS = 10;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** Quickstart step 1: the save confirmed and bulk's draft recorded, as 005 would. */
    private static final String SAVE_CONFIRMED = """
            insert into bulk_draft_owner (hearing_id, hearing_day, version_written, bulk_id)
            select h.hearing_id, b.hearing_date, h.version_read + 1, h.bulk_id
              from bulk_resulting_hearing h join bulk_resulting b using (bulk_id)
             where h.bulk_id = :b and h.step = 'DRAFT_SENT'
            on conflict (hearing_id, hearing_day) do update
               set version_written = excluded.version_written, bulk_id = excluded.bulk_id
             where bulk_draft_owner.version_written <= excluded.version_written;
            update bulk_resulting_hearing
               set step = 'DRAFT_SAVED', claim_owner = null, claim_token = null, claim_expires_at = null,
                   failure_code = null, failure_detail = null, next_attempt_at = now(),
                   row_version = row_version + 1
             where bulk_id = :b and step = 'DRAFT_SENT' and status = 'IN_PROGRESS'
               and command_correlation_id = concat_ws(':', bulk_id, hearing_id,
                   (select hearing_date from bulk_resulting where bulk_id = :b), attempt, 'save')""";

    /** Quickstart step 2: each attendance sent confirmed. */
    private static final String ATTENDANCE_CONFIRMED = """
            update bulk_resulting_hearing
               set confirmed_defendant_ids = confirmed_defendant_ids || pending_defendant_id,
                   pending_defendant_id = null, claim_owner = null, claim_token = null,
                   claim_expires_at = null, next_attempt_at = now(), row_version = row_version + 1
             where bulk_id = :b and step = 'ATTENDANCE_SENT' and status = 'IN_PROGRESS'
               and pending_defendant_id is not null
               and command_correlation_id = concat_ws(':', bulk_id, hearing_id,
                   (select hearing_date from bulk_resulting where bulk_id = :b), attempt, 'att',
                   pending_defendant_id)""";

    /** Quickstart step 3: the share succeeded, slot released both sides, batch rolled up, in one transaction. */
    private static final String SHARE_SUCCEEDED = """
            do $$
            declare
              b uuid := '%s'::uuid;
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
                raise exception 'slot sides disagree: %% slots freed, %% held, %% of %% rows moved',
                  slots_freed, held, rows_moved, cardinality(targets);
              end if;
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
            $$""";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    @LocalServerPort
    private int port;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private PipelinePoller poller;

    @BeforeAll
    static void startWireMock() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stopWireMock() {
        WIREMOCK.stop();
    }

    @DynamicPropertySource
    static void properties(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK)
                + "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions");
    }

    @BeforeEach
    void clear() {
        WIREMOCK.resetRequests();
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
    }

    @Test
    @DisplayName("The quickstart's batch is read, saved, attended and shared against the local stubs alone")
    void quickstart_batch_should_be_saved_attended_and_shared_against_the_local_stubs() throws Exception {
        final UUID bulkId = UUID.randomUUID();
        final HttpResponse<String> accepted = submit(bulkId);
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
        assertThat(MAPPER.readTree(accepted.body()).get("takenCount").asInt()).isEqualTo(2);

        poller.poll();
        assertThat(rows(bulkId)).as("both hearings read").containsOnlyKeys(FIRST, SECOND)
                .allSatisfy((hearing, row) -> assertThat(row).containsEntry(STATUS, "IN_PROGRESS")
                        .containsEntry(STEP, "READ"));
        poller.poll();
        assertThat(rows(bulkId)).as("both saves sent")
                .allSatisfy((hearing, row) -> assertThat(row).containsEntry(STEP, "DRAFT_SENT"));
        jdbc.sql(SAVE_CONFIRMED).param("b", bulkId).update();

        for (int poll = 0; poll < MOST_POLLS && !allAt(bulkId, "SHARE_SENT"); poll++) {
            poller.poll();
            jdbc.sql(ATTENDANCE_CONFIRMED).param("b", bulkId).update();
        }
        assertThat(rows(bulkId)).as("both shares sent")
                .allSatisfy((hearing, row) -> assertThat(row).containsEntry(STEP, "SHARE_SENT"));
        jdbc.sql(SHARE_SUCCEEDED.formatted(bulkId)).update();

        final JsonNode batch = MAPPER.readTree(get("/batches/" + bulkId).body());
        assertThat(batch.get(STATUS).asString()).isEqualTo("COMPLETED");
        assertThat(batch.get("hearings").valueStream().map(row -> row.get(STATUS).asString()))
                .containsExactly("SUCCESS", "SUCCESS");
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                .single()).as("no slot held").isZero();

        final List<String> sent = commandsSent().stream()
                .map(request -> request.getHeader("Content-Type") + " " + request.getHeader("CJSCPPUID")).toList();
        assertThat(sent).as("one save and one share per hearing, one attendance per defendant, as the submitter")
                .containsExactlyInAnyOrder(SAVE_TYPE + " " + USER, SAVE_TYPE + " " + USER,
                        ATTENDANCE_TYPE + " " + USER, ATTENDANCE_TYPE + " " + USER, ATTENDANCE_TYPE + " " + USER,
                        SHARE_TYPE + " " + USER, SHARE_TYPE + " " + USER);
        assertThat(commandsSent()).allSatisfy(request -> assertThat(request.getHeader("CPPCLIENTCORRELATIONID"))
                .startsWith(bulkId + ":"));
    }

    @Test
    @DisplayName("Hearing's share result for each local hearing holds no shared line")
    void share_result_read_should_answer_no_shared_line_for_each_local_hearing() {
        final HearingReadClient client = new HearingReadClient(baseUrl(WIREMOCK), Duration.ofSeconds(2),
                Duration.ofSeconds(5));
        final QueryResult<?> noLine = new QueryResult.Ok<>(List.of());
        assertThat(List.of(FIRST, SECOND)).allSatisfy(hearing -> assertThat(client.shareResult(
                UUID.fromString(hearing), LocalDate.parse(DAY), UUID.fromString(USER))).as(hearing).isEqualTo(noLine));
    }

    private boolean allAt(final UUID bulkId, final String step) {
        return rows(bulkId).values().stream().allMatch(row -> step.equals(row.get(STEP)));
    }

    private Map<String, Map<String, Object>> rows(final UUID bulkId) {
        return jdbc.sql("""
                        SELECT hearing_id::text AS hearing, status, coalesce(step, '') AS step
                        FROM bulk_resulting_hearing WHERE bulk_id = :b""")
                .param("b", bulkId).query().listOfRows().stream()
                .collect(Collectors.toMap(row -> (String) row.get("hearing"), row -> row, (first, second) -> first,
                        TreeMap::new));
    }

    private static List<LoggedRequest> commandsSent() {
        final List<LoggedRequest> sent = new ArrayList<>(
                WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMANDS + "(/.*)?"))));
        sent.sort(Comparator.comparing(LoggedRequest::getLoggedDate));
        return sent;
    }

    /** 003's quickstart submit: the two local hearings, {@code IN_PERSON}, the WDN line with its prompt. */
    private HttpResponse<String> submit(final UUID bulkId) throws IOException, InterruptedException {
        final String body = """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": ["%s", "%s"],
                 "attendanceType": "IN_PERSON",
                 "template": [{"lineId": "aaaaaaaa-aaaa-4aaa-8aaa-000000000001",
                   "resultDefinitionId": "dddddddd-dddd-4ddd-8ddd-000000000001",
                   "shortCode": "WDN", "resultLabel": "Enforcement warrant withdrawn", "level": "OFFENCE",
                   "category": "F",
                   "prompts": [{"id": "eeeeeeee-eeee-4eee-8eee-000000000001", "promptRef": "reasonForWithdrawal",
                     "label": "Reason for withdrawing warrant", "value": "Paid in full"}]}]}"""
                .formatted(bulkId, COURT, DAY, FIRST, SECOND);
        return HTTP.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", USER).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(final String path) throws IOException, InterruptedException {
        return HTTP.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting" + path))
                .header("CJSCPPUID", USER).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
