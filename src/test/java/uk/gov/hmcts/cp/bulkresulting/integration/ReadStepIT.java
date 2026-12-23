package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.BULK;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D1;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.D2;
import static uk.gov.hmcts.cp.bulkresulting.support.PipelineRows.USER;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 User Story 3's read step through the poller, the row store and hearing's three queries
 * (WireMock), with dispatch {@code unguarded}: the first claim, READ recorded, each settled outcome
 * and the roll-up, and that nothing is ever written to hearing. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=unguarded", "bulkresulting.pipeline.poll-interval=1h"})
class ReadStepIT {

    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String ANY_HEARING = QUERY + "[0-9a-f-]{36}";
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String PERMISSIONS_TYPE = "application/vnd.usersgroups.get-logged-in-user-permissions+json";
    private static final String BULK_PERMISSION = """
            {"groups": [], "permissions": [{"object": "Bulk resulting for Enforcement", "action": "Home page link"}]}""";
    private static final String COURT = "11111111-1111-4111-8111-111111111111";
    private static final String CASE = "c0000000-0000-4000-8000-000000000001";
    private static final String O1 = "f0000000-0000-4000-8000-000000000001";
    private static final String O2 = "f0000000-0000-4000-8000-000000000002";
    private static final UUID CLERK = UUID.fromString("99999999-9999-4999-8999-999999999991");
    private static final String TEMPLATE = "[{\"shortCode\": \"WDN\"}, {\"shortCode\": \"NBWT\"}]";
    private static final String TODAY = "[{\"sittingDay\": \"2026-12-01T10:00:00.000Z\", \"hasSharedResults\": %s}]";
    private static final String PROSECUTION_CASES = """
            [{"id": "%s", "defendants": [
              {"id": "%s", "masterDefendantId": "%s", "offences": [{"id": "%s"}]},
              {"id": "%s", "offences": [{"id": "%s"}]}]}]""".formatted(CASE, D1, D1, O1, D2, O2);
    private static final String TARGETS = """
            [{"caseId": "%s", "defendants": [
              {"defendantId": "%s", "masterDefendantId": "%s", "offenceIds": ["%s"]},
              {"defendantId": "%s", "masterDefendantId": null, "offenceIds": ["%s"]}]}]"""
            .formatted(CASE, D1, D1, O1, D2, O2);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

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
    static void cpBaseUrl(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
        permissionsAnswer(okJson(BULK_PERMISSION));
        PipelineRows.clear(jdbc);
        jdbc.sql("DELETE FROM bulk_draft_owner").update();
        PipelineRows.batch(jdbc, "NOT_PRESENT");
        jdbc.sql("UPDATE bulk_resulting SET template = CAST(:t AS jsonb) WHERE bulk_id = :b")
                .param("t", TEMPLATE).param("b", BULK).update();
    }

    private void pending(final UUID hearing) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at)
                        VALUES (:b, :h, 'PENDING', now() - interval '1 second')""")
                .param("b", BULK).param("h", hearing).update();
    }

    private static void permissionsAnswer(final ResponseDefinitionBuilder answer) {
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(answer));
    }

    private static String hearingBody(final String days, final boolean hearingShared, final String court,
                                      final String applications, final String cases) {
        return """
                {"hearing": {"id": "%s", "courtCentre": {"id": "%s"}, "hasSharedResults": %s, "hearingDays": %s,
                  "courtApplications": %s, "prosecutionCases": %s}}"""
                .formatted(UUID.randomUUID(), court, hearingShared, days, applications, cases);
    }

    private static String eligible() {
        return hearingBody(TODAY.formatted(false), false, COURT, "[]", PROSECUTION_CASES);
    }

    private static void hearingAnswers(final String body) {
        WIREMOCK.stubFor(get(urlPathMatching(ANY_HEARING)).willReturn(okJson(body)));
    }

    private static void draftAnswers(final String body) {
        WIREMOCK.stubFor(get(urlPathMatching(ANY_HEARING + "/2026-12-01/draft-result")).willReturn(okJson(body)));
    }

    private static void shareResultAnswers(final String body) {
        WIREMOCK.stubFor(get(urlPathMatching(ANY_HEARING + "/2026-12-01/share-results")).willReturn(okJson(body)));
    }

    private static String shareLine(final UUID lineId, final String offence, final UUID sharer) {
        return """
                {"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-12-01",
                 "delegatedPowers": {"userId": "%s"}}""".formatted(lineId, offence, sharer);
    }

    private Map<String, Object> row(final UUID hearing) {
        return jdbc.sql("""
                        SELECT status, step, failure_code, failure_detail, version_read, attempt, attempts,
                               read_targets::text AS read_targets, inflight_slot, claim_token IS NULL AS unclaimed,
                               next_attempt_at <= now() AS due, next_attempt_at IS NULL AS not_due,
                               step_started_at IS NOT NULL AS started, shared_by,
                               recheck_passed_at IS NOT NULL AS rechecked,
                               shared_at = timestamp '2026-12-01 00:00' AT TIME ZONE 'Europe/London' AS shared_at_day
                        FROM bulk_resulting_hearing WHERE hearing_id = :h""")
                .param("h", hearing).query().singleRow();
    }

    private String batch() {
        return jdbc.sql("""
                        SELECT status || ':' || hearing_count || ':' || done_count || ':' || failed_count || ':'
                               || not_taken_count FROM bulk_resulting WHERE bulk_id = :b""")
                .param("b", BULK).query(String.class).single();
    }

    private int slotsHeld() {
        return jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class).single();
    }

    private static void nothingWrittenToHearing() {
        assertThat(WIREMOCK.findAll(postRequestedFor(anyUrl()))).as("no command sent").isEmpty();
    }

    @Nested
    @DisplayName("First claim and READ recorded (FR-019, FR-022)")
    class Recorded {

        @Test
        void a_pending_row_should_be_claimed_read_as_the_submitter_and_left_at_read_with_the_ids() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(eligible());
            draftAnswers("{\"targets\": []}");

            poller.poll();

            final Map<String, Object> read = row(hearing);
            assertThat(read).containsEntry("status", "IN_PROGRESS").containsEntry("step", "READ")
                    .containsEntry("version_read", 0).containsEntry("attempt", 1).containsEntry("attempts", 0)
                    .containsEntry("unclaimed", true).containsEntry("due", true).containsEntry("started", false)
                    .containsEntry("failure_code", null).containsEntry("failure_detail", null);
            assertThat(read.get("inflight_slot")).as("slot kept for the save").isNotNull();
            assertThat(jdbc.sql("SELECT read_targets = CAST(:t AS jsonb) FROM bulk_resulting_hearing "
                    + "WHERE hearing_id = :h").param("t", TARGETS).param("h", hearing).query(Boolean.class).single())
                    .as("ids only, in hearing's order").isTrue();
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(QUERY + hearing))
                    .withHeader("CJSCPPUID", equalTo(USER.toString())));
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(QUERY + hearing + "/2026-12-01/draft-result"))
                    .withHeader("CJSCPPUID", equalTo(USER.toString())));
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching(".*/share-results")));
            assertThat(WIREMOCK.findAll(anyRequestedFor(anyUrl()))).as("the re-check, the hearing and the draft only")
                    .hasSize(3);
            nothingWrittenToHearing();
        }

        @Test
        void bulks_own_leftover_draft_should_be_read_at_its_version() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            jdbc.sql("INSERT INTO bulk_draft_owner VALUES (:h, DATE '2026-12-01', 3, :b)")
                    .param("h", hearing).param("b", UUID.randomUUID()).update();
            hearingAnswers(eligible());
            draftAnswers("{\"version\": 3, \"resultLines\": {\"99999999-9999-4999-8999-000000000001\": {}}}");

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "READ")
                    .containsEntry("version_read", 3);
        }

        @Test
        void an_empty_draft_should_be_read_as_no_draft_at_its_version() {
            // A clerk deleted bulk's results in Manage Hearing: hearing keeps the draft, empty, at version 4.
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(eligible());
            draftAnswers("{\"version\": 4, \"resultLines\": {}}");

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "READ")
                    .containsEntry("version_read", 4);
        }
    }

    @Nested
    @DisplayName("Settled at the read, nothing written to hearing (US3 scenarios 1, 2, 3, 6)")
    class Settled {

        @Test
        void someone_elses_draft_should_be_draft_in_progress_free_the_slot_and_roll_the_batch_up() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(eligible());
            draftAnswers("{\"version\": 1, \"resultLines\": {\"99999999-9999-4999-8999-000000000001\": {}}}");

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "DRAFT_IN_PROGRESS").containsEntry("step", null)
                    .containsEntry("failure_detail", null)
                    .containsEntry("inflight_slot", null).containsEntry("not_due", true)
                    .containsEntry("unclaimed", true);
            assertThat(slotsHeld()).isZero();
            assertThat(batch()).isEqualTo("FAILED:1:0:1:0");
            nothingWrittenToHearing();
        }

        @Test
        void a_day_shared_with_one_of_this_batchs_lines_should_be_success() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(hearingBody(TODAY.formatted(true), true, COURT, "[]", PROSECUTION_CASES));
            shareResultAnswers("{\"resultLines\": [%s, %s]}".formatted(shareLine(UUID.randomUUID(), O2,
                    UUID.randomUUID()), shareLine(ResultLineIds.lineId(BULK, hearing, UUID.fromString(O1), 1), O1, CLERK)));

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "SUCCESS").containsEntry("failure_code", null)
                    .containsEntry("failure_detail", null).containsEntry("inflight_slot", null)
                    .containsEntry("unclaimed", true).containsEntry("not_due", true)
                    .as("who shared it: the submitter, whoever this batch's line names; and the start of the shared day")
                    .containsEntry("shared_by", USER).containsEntry("shared_at_day", true);
            assertThat(batch()).isEqualTo("COMPLETED:1:1:0:0");
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching(".*/draft-result")));
            nothingWrittenToHearing();
        }

        @Test
        void a_day_shared_with_this_batchs_line_dated_before_another_sharers_should_record_this_batchs_day() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(hearingBody(TODAY.formatted(true), true, COURT, "[]", PROSECUTION_CASES));
            shareResultAnswers("""
                    {"resultLines": [{"resultLineId": "%s", "offenceId": "%s", "sharedDate": "2026-11-30",
                                      "delegatedPowers": {"userId": "%s"}}, %s]}""".formatted(
                    ResultLineIds.lineId(BULK, hearing, UUID.fromString(O1), 1), O1, CLERK,
                    shareLine(UUID.randomUUID(), O2, UUID.randomUUID())));

            poller.poll();

            assertThat(jdbc.sql("""
                            SELECT status, shared_by,
                                   shared_at = TIMESTAMP '2026-11-30 00:00' AT TIME ZONE 'Europe/London' AS own_day
                            FROM bulk_resulting_hearing WHERE hearing_id = :h""").param("h", hearing).query()
                    .singleRow()).as("the start of this batch's own latest shared day, not another sharer's later one")
                    .containsEntry("status", "SUCCESS").containsEntry("shared_by", USER).containsEntry("own_day", true);
        }

        @Test
        void a_day_shared_by_others_should_be_shared_elsewhere_with_the_sharer_and_the_date() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(hearingBody(TODAY.formatted(true), true, COURT, "[]", PROSECUTION_CASES));
            shareResultAnswers("{\"resultLines\": [%s, %s]}".formatted(shareLine(UUID.randomUUID(), O1, CLERK),
                    shareLine(UUID.randomUUID(), O2, UUID.randomUUID())));

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "SHARED_ELSEWHERE").containsEntry("shared_by", CLERK)
                    .containsEntry("shared_at_day", true).containsEntry("inflight_slot", null)
                    .containsEntry("failure_code", null).containsEntry("failure_detail", null);
            assertThat(batch()).isEqualTo("COMPLETED:1:1:0:0");
        }

        @Test
        void a_day_shared_on_only_some_offences_should_be_not_eligible_partly_shared() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(hearingBody(TODAY.formatted(true), true, COURT, "[]", PROSECUTION_CASES));
            shareResultAnswers("{\"resultLines\": [%s]}".formatted(shareLine(UUID.randomUUID(), O1, CLERK)));

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "NOT_ELIGIBLE")
                    .containsEntry("failure_code", "PARTLY_SHARED").containsEntry("inflight_slot", null)
                    .containsEntry("unclaimed", true).containsEntry("not_due", true);
            assertThat(slotsHeld()).isZero();
            nothingWrittenToHearing();
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
            "[{\"sittingDay\": \"2026-12-01\"}, {\"sittingDay\": \"2026-12-02\"}]|" + COURT + "|[]|MULTI_DAY",
            "[{\"sittingDay\": \"2026-12-02\"}]|" + COURT + "|[]|WRONG_DATE",
            "[{\"sittingDay\": \"2026-12-01\"}]|22222222-2222-4222-8222-222222222222|[]|WRONG_COURT",
            "[{\"sittingDay\": \"2026-12-01\"}]|" + COURT + "|[{\"id\": \"" + CASE + "\"}]|HAS_APPLICATION"
        })
        void an_ineligible_hearing_should_be_not_eligible_with_its_code(final String days, final String court,
                                                                       final String applications, final String code) {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(hearingBody(days, false, court, applications, PROSECUTION_CASES));

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "NOT_ELIGIBLE").containsEntry("failure_code", code)
                    .containsEntry("failure_detail", "step=read").containsEntry("inflight_slot", null);
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching(".*/draft-result")));
            nothingWrittenToHearing();
        }

        @Test
        void a_hearing_with_no_offence_should_be_not_eligible_no_offences() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(hearingBody(TODAY.formatted(false), false, COURT, "[]",
                    "[{\"id\": \"%s\", \"defendants\": [{\"id\": \"%s\", \"offences\": []}]}]".formatted(CASE, D1)));

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "NOT_ELIGIBLE")
                    .containsEntry("failure_code", "NO_OFFENCES");
        }

        @Test
        void a_hearing_refused_to_the_submitter_should_be_not_permitted_and_change_no_other_row() {
            final UUID refused = UUID.randomUUID();
            final UUID other = UUID.randomUUID();
            pending(refused);
            pending(other);
            hearingAnswers(eligible());
            draftAnswers("{\"targets\": []}");
            WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + refused)).willReturn(aResponse().withStatus(403)));

            poller.poll();

            assertThat(row(refused)).containsEntry("status", "NOT_ELIGIBLE")
                    .containsEntry("failure_code", "NOT_PERMITTED")
                    .containsEntry("failure_detail", "step=read;dependency=hearing;status=403")
                    .containsEntry("inflight_slot", null).containsEntry("unclaimed", true);
            assertThat(slotsHeld()).as("only the other hearing holds a slot").isEqualTo(1);
            assertThat(row(other)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "READ");
            nothingWrittenToHearing();
        }
    }

    @Nested
    @DisplayName("Unreadable answers and privacy (edge cases; FR-043; SC-009)")
    class Unreadable {

        private static final String MARKER = "Zebedee Quarrington";

        @Test
        void an_unreadable_2xx_should_be_technical_failure_with_no_retry() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers("{\"hearing\": {\"courtCentre\": {}}}");

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "UNREADABLE_RESPONSE")
                    .containsEntry("failure_detail", "step=read;dependency=hearing;failure=unreadable")
                    .containsEntry("inflight_slot", null);
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(QUERY + hearing)));
        }

        // 006 T013a/T013b (user decision, 23 Dec 2026, F1): a share answer with a missing or null resultLines
        // is unreadable, never "not shared"; by FR-034's query column and 004's edge case for a 2xx that
        // lacks what the step needs, the read step settles it TECHNICAL_FAILURE (UNREADABLE_RESPONSE).
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"{}", "{\"resultLines\": null}"})
        void a_share_answer_with_no_result_lines_should_be_technical_failure_unreadable(final String body) {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(hearingBody(TODAY.formatted(true), true, COURT, "[]", PROSECUTION_CASES));
            shareResultAnswers(body);

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "UNREADABLE_RESPONSE")
                    .containsEntry("failure_detail", "step=read;dependency=hearing;failure=unreadable")
                    .containsEntry("inflight_slot", null);
            WIREMOCK.verify(1, getRequestedFor(urlPathMatching(".*/share-results")));
            nothingWrittenToHearing();
        }

        @Test
        void no_body_name_or_user_id_should_reach_a_log_line_or_the_row() {
            final UUID refused = UUID.randomUUID();
            final UUID unreadable = UUID.randomUUID();
            final UUID shared = UUID.randomUUID();
            pending(refused);
            pending(unreadable);
            pending(shared);
            WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + refused)).willReturn(aResponse().withStatus(403)
                    .withBody("{\"error\": \"" + MARKER + " may not see this hearing\"}")));
            WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + unreadable)).willReturn(okJson(
                    "{\"hearing\": {\"defendantName\": \"" + MARKER + "\"}}")));
            WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + shared)).willReturn(okJson(
                    hearingBody(TODAY.formatted(true), true, COURT, "[]", PROSECUTION_CASES)
                            .replace("\"prosecutionCases\"", "\"name\": \"" + MARKER + "\", \"prosecutionCases\""))));
            shareResultAnswers("{\"resultLines\": [%s, %s]}".formatted(shareLine(UUID.randomUUID(), O1, CLERK),
                    shareLine(UUID.randomUUID(), O2, CLERK)));

            final List<String> lines = CapturedLogs.during(() -> {
                poller.poll();
                return null;
            });

            assertThat(row(shared)).containsEntry("status", "SHARED_ELSEWHERE");
            assertThat(lines).isNotEmpty().noneMatch(line -> line.contains(MARKER))
                    .noneMatch(line -> line.contains(CLERK.toString()))
                    .noneMatch(line -> line.contains(USER.toString()))
                    .noneMatch(line -> line.contains(D1.toString()) || line.contains(D2.toString()));
            assertThat(jdbc.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE failure_detail LIKE :m "
                    + "OR read_targets::text LIKE :m").param("m", "%" + MARKER + "%").query(Integer.class).single())
                    .isZero();
        }
    }

    @Nested
    @DisplayName("Roll-up (US3 scenario 8; FR-014)")
    class Rollup {

        @Test
        void one_done_one_not_done_and_one_not_taken_should_be_partial() {
            final UUID shared = UUID.randomUUID();
            final UUID ineligible = UUID.randomUUID();
            pending(shared);
            pending(ineligible);
            jdbc.sql("""
                            INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, taken_by_bulk_id)
                            VALUES (:b, :h, 'NOT_TAKEN', :other)""")
                    .param("b", BULK).param("h", UUID.randomUUID()).param("other", UUID.randomUUID()).update();
            WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + shared)).willReturn(okJson(
                    hearingBody(TODAY.formatted(true), true, COURT, "[]", PROSECUTION_CASES))));
            shareResultAnswers("{\"resultLines\": [%s, %s]}".formatted(shareLine(UUID.randomUUID(), O1, CLERK),
                    shareLine(UUID.randomUUID(), O2, CLERK)));
            WIREMOCK.stubFor(get(urlPathEqualTo(QUERY + ineligible)).willReturn(okJson(
                    hearingBody(TODAY.formatted(false), false, "22222222-2222-4222-8222-222222222222", "[]",
                            PROSECUTION_CASES))));

            poller.poll();

            assertThat(batch()).isEqualTo("PARTIAL:3:1:1:1");
            assertThat(slotsHeld()).isZero();
        }

        @Test
        void every_taken_hearing_not_eligible_should_be_failed() {
            final UUID first = UUID.randomUUID();
            final UUID second = UUID.randomUUID();
            pending(first);
            pending(second);
            hearingAnswers(hearingBody("[{\"sittingDay\": \"2026-12-02\"}]", false, COURT, "[]", PROSECUTION_CASES));

            poller.poll();

            assertThat(batch()).isEqualTo("FAILED:2:0:2:0");
        }
    }

    @Nested
    @DisplayName("Back-off and the budget (FR-035)")
    class Backoff {

        @Test
        void a_day_flagged_shared_with_no_shared_line_should_back_off_then_fail_at_the_budgets_end() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(hearingBody(TODAY.formatted(true), false, COURT, "[]", PROSECUTION_CASES));
            shareResultAnswers("{\"resultLines\": []}");

            poller.poll();

            final Map<String, Object> backedOff = row(hearing);
            assertThat(backedOff).containsEntry("status", "IN_PROGRESS").containsEntry("step", null)
                    .containsEntry("attempts", 1).containsEntry("due", false).containsEntry("unclaimed", true)
                    .containsEntry("failure_detail", "step=read;dependency=hearing;failure=shared-flag-without-lines");
            assertThat(backedOff.get("inflight_slot")).as("slot kept through the back-off").isNotNull();

            jdbc.sql("""
                            UPDATE bulk_resulting_hearing SET step_started_at = now() - interval '16 minutes',
                                   next_attempt_at = now() - interval '1 second' WHERE hearing_id = :h""")
                    .param("h", hearing).update();
            WIREMOCK.resetRequests();

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "DEPENDENCY_UNAVAILABLE")
                    .containsEntry("failure_detail", "step=read;dependency=hearing;failure=shared-flag-without-lines")
                    .containsEntry("inflight_slot", null);
            assertThat(WIREMOCK.findAll(anyRequestedFor(anyUrl()))).as("no read once the budget is spent").isEmpty();
        }

        @Test
        void a_hearing_unavailable_should_back_off_and_be_read_again() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            WIREMOCK.stubFor(get(urlPathMatching(ANY_HEARING)).willReturn(aResponse().withStatus(503)));

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "IN_PROGRESS").containsEntry("attempts", 1)
                    .containsEntry("failure_detail", "step=read;dependency=hearing;status=503")
                    .containsEntry("due", false).containsEntry("started", true);
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(QUERY + hearing)));

            jdbc.sql("UPDATE bulk_resulting_hearing SET next_attempt_at = now() - interval '1 second' "
                    + "WHERE hearing_id = :h").param("h", hearing).update();
            hearingAnswers(eligible());
            draftAnswers("{\"targets\": []}");

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "READ")
                    .containsEntry("attempts", 0).containsEntry("failure_detail", null).containsEntry("attempt", 1);
        }
    }

    @Test
    void a_due_row_holding_a_slot_should_be_claimed_before_rows_without_one() {
        final List<UUID> waiting = IntStream.range(0, 10).mapToObj(i -> UUID.randomUUID()).toList();
        waiting.forEach(hearing -> jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at)
                        VALUES (:b, :h, 'PENDING', now() - interval '1 minute')""")
                .param("b", BULK).param("h", hearing).update());
        final UUID holder = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, attempt, attempts,
                                                            step_started_at, next_attempt_at)
                        VALUES (:b, :h, 'IN_PROGRESS', 1, 1, now(), now() - interval '1 second')""")
                .param("b", BULK).param("h", holder).update();
        jdbc.sql("UPDATE bulk_inflight SET bulk_id = :b, hearing_id = :h, taken_at = now() WHERE token_id = 1")
                .param("b", BULK).param("h", holder).update();
        jdbc.sql("UPDATE bulk_resulting_hearing SET inflight_slot = 1 WHERE hearing_id = :h").param("h", holder)
                .update();
        hearingAnswers(eligible());
        draftAnswers("{\"targets\": []}");

        poller.poll();

        assertThat(row(holder)).containsEntry("step", "READ").containsEntry("inflight_slot", 1);
        assertThat(slotsHeld()).isEqualTo(10);
        assertThat(jdbc.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE status = 'PENDING'")
                .query(Integer.class).single()).as("one waits for a slot").isEqualTo(1);
    }

    @Nested
    @DisplayName("The access re-check before the read (FR-018, FR-018a; US3 scenarios 4 and 5)")
    class Recheck {

        @Test
        void the_recheck_should_read_the_permissions_as_the_submitter_and_record_the_pass_with_the_read() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            hearingAnswers(eligible());
            draftAnswers("{\"targets\": []}");

            poller.poll();

            assertThat(row(hearing)).containsEntry("step", "READ").containsEntry("rechecked", true);
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PERMISSIONS))
                    .withHeader("Accept", equalTo(PERMISSIONS_TYPE))
                    .withHeader("CJSCPPUID", equalTo(USER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", absent()));
        }

        @Test
        void a_pass_should_be_recorded_with_a_back_off_and_not_rechecked_on_the_retry() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            WIREMOCK.stubFor(get(urlPathMatching(ANY_HEARING)).willReturn(aResponse().withStatus(503)));

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "IN_PROGRESS").containsEntry("attempts", 1)
                    .containsEntry("failure_detail", "step=read;dependency=hearing;status=503")
                    .containsEntry("rechecked", true);

            jdbc.sql("UPDATE bulk_resulting_hearing SET next_attempt_at = now() - interval '1 second' "
                    + "WHERE hearing_id = :h").param("h", hearing).update();
            hearingAnswers(eligible());
            draftAnswers("{\"targets\": []}");

            poller.poll();

            assertThat(row(hearing)).containsEntry("step", "READ").containsEntry("rechecked", true);
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PERMISSIONS)));
        }

        @Test
        void usersgroups_unavailable_should_back_off_neither_refused_nor_passed() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            permissionsAnswer(aResponse().withStatus(503));

            poller.poll();

            final Map<String, Object> backedOff = row(hearing);
            assertThat(backedOff).containsEntry("status", "IN_PROGRESS").containsEntry("step", null)
                    .containsEntry("attempts", 1).containsEntry("due", false).containsEntry("unclaimed", true)
                    .containsEntry("rechecked", false)
                    .containsEntry("failure_detail", "step=read;dependency=usersgroups;status=503");
            assertThat(backedOff.get("inflight_slot")).as("slot kept through the back-off").isNotNull();
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching(ANY_HEARING + ".*")));
            nothingWrittenToHearing();
        }

        @Test
        void usersgroups_refusing_the_submitter_should_be_not_permitted() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            permissionsAnswer(aResponse().withStatus(403));

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "NOT_ELIGIBLE")
                    .containsEntry("failure_code", "NOT_PERMITTED")
                    .containsEntry("failure_detail", "step=read;dependency=usersgroups;status=403")
                    .containsEntry("inflight_slot", null).containsEntry("rechecked", false);
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching(ANY_HEARING + ".*")));
        }

        @Test
        void the_permission_gone_should_make_the_row_not_eligible_permission_withdrawn_with_no_hearing_read() {
            final UUID hearing = UUID.randomUUID();
            pending(hearing);
            permissionsAnswer(okJson("{\"groups\": [{\"groupName\": \"Court Clerks\"}], \"permissions\": []}"));

            poller.poll();

            assertThat(row(hearing)).containsEntry("status", "NOT_ELIGIBLE")
                    .containsEntry("failure_code", "PERMISSION_WITHDRAWN")
                    .containsEntry("failure_detail", "step=read;dependency=usersgroups;failure=permission-withdrawn")
                    .containsEntry("inflight_slot", null).containsEntry("unclaimed", true)
                    .containsEntry("not_due", true).containsEntry("rechecked", false);
            assertThat(slotsHeld()).isZero();
            assertThat(batch()).isEqualTo("FAILED:1:0:1:0");
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching(ANY_HEARING + ".*")));
            nothingWrittenToHearing();
        }
    }
}
