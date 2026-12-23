package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineRow;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ResultLineIds;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.scheduling.PipelinePoller;
import uk.gov.hmcts.cp.bulkresulting.support.DefaultRulePoller;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;

/**
 * 004 User Story 1 (scenarios 1 to 6), through the poller, the row store, reference data's notepad
 * definitions and hearing's commands (WireMock), with dispatch {@code unguarded} and a fixed clock: the
 * save from a row the read step has recorded at READ, the share from a row seeded with every
 * defendant's attendance recorded as confirmed, as 005 records it, and the whole journey from a PENDING
 * row, each outcome recorded on the row as 005 would. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = {"bulkresulting.pipeline.dispatch=unguarded", "bulkresulting.pipeline.poll-interval=1h"})
@Import(ControlledTicker.Configuration.class)
class SaveAndShareIT {

    private static final String COMMANDS = "/hearing-command-api/command/api/rest/hearing/hearings";
    private static final String SHARE_TYPE = "application/vnd.hearing.shared-results+json";
    private static final String SAVE_TYPE = "application/vnd.hearing.save-draft-result-v2+json";
    private static final String QUERY = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String BULK_PERMISSION = """
            {"groups": [], "permissions": [{"object": "Bulk resulting for Enforcement", "action": "Home page link"}]}""";
    private static final String PARENT_DEFINITION = "20000000-0000-4000-8000-000000000001";
    private static final String CHILD_DEFINITION = "20000000-0000-4000-8000-000000000002";
    /** Reference data's notepad answer for the parent's short code on the hearing date: the child optional. */
    private static final String PARENT_ANSWER = """
            {"originalText": "BWTD", "resultDefinitionId": "%s", "shortCode": "bwtd",
             "resultDefinitionGroup": "Synthetic warrants",
             "promptChoices": [{"code": "40000000-0000-4000-8000-000000000001", "promptRef": "dateToAttend",
                                "label": "Date to attend", "type": "DATE"}],
             "childResultDefinitions": [{"code": "%s", "shortCode": "bailc", "ruleType": "optional"}]}"""
            .formatted(PARENT_DEFINITION, CHILD_DEFINITION);
    /** Reference data's notepad answer for the child's short code. */
    private static final String CHILD_ANSWER = """
            {"originalText": "BAILC", "resultDefinitionId": "%s", "shortCode": "bailc",
             "resultDefinitionGroup": "Synthetic conditions", "promptChoices": []}""".formatted(CHILD_DEFINITION);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final UUID BULK = PipelineRows.BULK;
    private static final UUID USER = PipelineRows.USER;
    private static final UUID CLERK = UUID.fromString("70000000-0000-4000-8000-000000000001");
    private static final UUID C1 = UUID.fromString("c0000000-0000-4000-8000-000000000001");
    private static final UUID C2 = UUID.fromString("c0000000-0000-4000-8000-000000000002");
    private static final UUID D1 = PipelineRows.D1;
    private static final UUID D2 = PipelineRows.D2;
    private static final UUID M2 = UUID.fromString("d1000000-0000-4000-8000-000000000002");
    private static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000002");
    private static final UUID O3 = UUID.fromString("f0000000-0000-4000-8000-000000000003");
    private static final UUID PARITY_AUTO_POPULATE = UUID.fromString("20000000-0000-4000-8000-000000000009");
    /** 10:00 UTC on 2 December 2026: today in Europe/London is 2 December. */
    private static final Instant NOW = Instant.parse("2026-12-02T10:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);
    private static final LocalDate YESTERDAY = LocalDate.of(2026, 12, 1);
    private static final LocalDate NEXT_WEEK = LocalDate.of(2026, 12, 9);
    /** Two cases and three offences: D1 with O1 and O2 under C1, D2 (with a master defendant) with O3 under C2. */
    private static final String TARGETS = """
            [{"caseId": "%s", "defendants": [{"defendantId": "%s", "offenceIds": ["%s", "%s"]}]},
             {"caseId": "%s", "defendants": [{"defendantId": "%s", "masterDefendantId": "%s", "offenceIds": ["%s"]}]}]"""
            .formatted(C1, D1, O1, O2, C2, D2, M2, O3);
    /** Two results, the second a child of the first; the first is the parity line with its result definition id. */
    private static final String TEMPLATE = """
            [{"lineId": "10000000-0000-4000-8000-000000000001", "childLineIds": ["10000000-0000-4000-8000-000000000002"],
              "resultDefinitionId": "20000000-0000-4000-8000-000000000001", "shortCode": "BWTD",
              "resultLabel": "Synthetic warrant", "level": "DEFENDANT", "category": "I",
              "autoPopulateBooleanResult": "%s",
              "prompts": [{"id": "30000000-0000-4000-8000-000000000001", "promptRef": "dateToAttend",
                           "label": "Date to attend", "value": "2027-01-15"}]},
             {"lineId": "10000000-0000-4000-8000-000000000002", "childLineIds": [],
              "resultDefinitionId": "20000000-0000-4000-8000-000000000002", "shortCode": "BAILC",
              "resultLabel": "Synthetic condition", "level": "DEFENDANT", "category": "A",
              "nonStandaloneAncillaryResult": true, "prompts": []}]""".formatted(PARITY_AUTO_POPULATE);
    private static final String CLERK_PROFILE = """
            {"userId": "%s", "firstName": "Synthetic", "lastName": "Clerk"}""".formatted(CLERK);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PipelinePoller poller;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private HearingRows rows;

    @Autowired
    private ControlledTicker ticker;

    /** The share's date is read from this clock, in Europe/London. */
    @TestConfiguration
    static class FixedClock {

        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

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
        WIREMOCK.stubFor(post(urlPathMatching(COMMANDS + "(/.*)?")).willReturn(aResponse().withStatus(202)));
        notepad("BWTD", okJson(PARENT_ANSWER));
        notepad("BAILC", okJson(CHILD_ANSWER));
        // Each test's batch has the same id: the notepad answers held for the last test's batch are let go.
        ticker.advance(Duration.ofHours(1));
        PipelineRows.clear(jdbc);
    }

    private static void notepad(final String shortCode, final ResponseDefinitionBuilder answer) {
        WIREMOCK.stubFor(get(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH))
                .withQueryParam("originalText", equalTo(shortCode)).willReturn(answer));
    }

    private static int notepadReads(final String shortCode) {
        return WIREMOCK.findAll(getRequestedFor(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH))
                .withQueryParam("originalText", equalTo(shortCode))).size();
    }

    /** A row the read step has recorded at READ, at version read L, its re-check passed. */
    private void read(final UUID hearingId, final int versionRead) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                            version_read, recheck_passed_at, next_attempt_at)
                        VALUES (:b, :h, 'IN_PROGRESS', 'READ', 1, CAST(:t AS jsonb), :v, now(),
                                now() - interval '1 second')""")
                .param("b", BULK).param("h", hearingId).param("t", TARGETS).param("v", versionRead).update();
    }

    private OffsetDateTime stepStartedAt(final UUID hearingId) {
        return jdbc.sql("SELECT step_started_at FROM bulk_resulting_hearing WHERE hearing_id = :h")
                .param("h", hearingId).query(OffsetDateTime.class).single();
    }

    private static String saveId(final UUID hearingId, final LocalDate hearingDate) {
        return BULK + ":" + hearingId + ":" + hearingDate + ":1:save";
    }

    private void batch(final LocalDate hearingDate) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, attendance_type, court_clerk, status,
                                                    hearing_count, template_validation_mode)
                        VALUES (:b, :u, 'hash', '11111111-1111-4111-8111-111111111111', :d, :d, CAST(:t AS jsonb),
                                'NOT_PRESENT', CAST(:c AS jsonb), 'IN_PROGRESS', 1, 'enforce')""")
                .param("b", BULK).param("u", USER).param("d", hearingDate).param("t", TEMPLATE)
                .param("c", CLERK_PROFILE).update();
    }

    /** A row whose every defendant's attendance 005 has confirmed, at version read L. */
    private void attended(final UUID hearingId, final LocalDate hearingDate, final int versionRead,
                          final String extra) {
        jdbc.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, step, attempt, read_targets,
                                                            version_read, recheck_passed_at, confirmed_defendant_ids,
                                                            command_correlation_id, next_attempt_at)
                        VALUES (:b, :h, 'IN_PROGRESS', 'ATTENDANCE_SENT', 1, CAST(:t AS jsonb), :v, now(), :confirmed,
                                :id, now() - interval '1 second')""")
                .param("b", BULK).param("h", hearingId).param("t", TARGETS).param("v", versionRead)
                .param("confirmed", new UUID[] {D1, D2})
                .param("id", BULK + ":" + hearingId + ":" + hearingDate + ":1:att:" + D2)
                .update();
        if (!extra.isEmpty()) {
            jdbc.sql("UPDATE bulk_resulting_hearing SET " + extra + " WHERE hearing_id = :h").param("h", hearingId)
                    .update();
        }
    }

    private static String sharePath(final UUID hearingId, final LocalDate hearingDate) {
        return COMMANDS + "/" + hearingId + "/" + hearingDate;
    }

    private static String shareId(final UUID hearingId, final LocalDate hearingDate) {
        return BULK + ":" + hearingId + ":" + hearingDate + ":1:share";
    }

    private static List<LoggedRequest> commandsSent() {
        return WIREMOCK.findAll(postRequestedFor(urlPathMatching(COMMANDS + "(/.*)?")));
    }

    private static JsonNode body(final LoggedRequest request) {
        return MAPPER.readTree(request.getBodyAsString());
    }

    private Map<String, Object> stored(final UUID hearingId) {
        return PipelineRows.read(jdbc, hearingId);
    }

    private double secondsUntilDue(final UUID hearingId) {
        return jdbc.sql("SELECT EXTRACT(EPOCH FROM next_attempt_at - now()) FROM bulk_resulting_hearing "
                + "WHERE hearing_id = :h").param("h", hearingId).query(Double.class).single();
    }

    private static List<UUID> expectedLineIds(final UUID hearingId) {
        final List<UUID> ids = new ArrayList<>();
        for (final UUID offence : List.of(O1, O2, O3)) {
            ids.add(ResultLineIds.lineId(BULK, hearingId, offence, 0));
            ids.add(ResultLineIds.lineId(BULK, hearingId, offence, 1));
        }
        return ids;
    }

    @Nested
    @DisplayName("The save once the row is read (scenarios 1, 3, 4 and 6; FR-025, FR-027)")
    class Saved {

        @Test
        void the_save_should_be_sent_once_as_the_submitter_at_l_plus_1_with_six_lines_and_then_wait() {
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            read(hearing, 0);

            poller.poll();

            for (final String shortCode : List.of("BWTD", "BAILC")) {
                WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PipelineRows.DEFINITIONS_PATH))
                        .withQueryParam("originalText", equalTo(shortCode))
                        .withQueryParam("orderedDate", equalTo(YESTERDAY.toString()))
                        .withQueryParam("hearingJurisdiction", equalTo("MAGISTRATES"))
                        .withHeader("Accept", equalTo(PipelineRows.DEFINITIONS_TYPE))
                        .withHeader("CJSCPPUID", equalTo(USER.toString())));
            }
            assertThat(commandsSent()).hasSize(1);
            final LoggedRequest save = commandsSent().getFirst();
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(sharePath(hearing, YESTERDAY)))
                    .withHeader("Content-Type", equalTo(SAVE_TYPE))
                    .withHeader("CJSCPPUID", equalTo(USER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(saveId(hearing, YESTERDAY)))
                    .withHeader("Content-Length", equalTo(String.valueOf(save.getBody().length))));
            final JsonNode body = body(save);
            assertThat(body.path("version").asInt()).as("L + 1").isEqualTo(1);
            assertThat(body.path("hearingId").asString()).isEqualTo(hearing.toString());
            assertThat(body.path("hearingDay").asString()).isEqualTo(YESTERDAY.toString());
            assertThat(body.path("delegatedPowers").asBoolean()).isTrue();
            final List<UUID> lineIds = new ArrayList<>();
            body.path("resultLines").properties().forEach(entry -> lineIds.add(UUID.fromString(entry.getKey())));
            assertThat(lineIds).as("the share's line ids, the same on every replay")
                    .containsExactlyInAnyOrderElementsOf(expectedLineIds(hearing));
            body.path("resultLines").forEach(line -> {
                assertThat(line.path("orderedDate").asString()).isEqualTo(YESTERDAY.toString());
                assertThat(line.has("delegatedPowers")).as("never on a draft line").isFalse();
            });
            final JsonNode parent = body.path("resultLines").path(ResultLineIds.lineId(BULK, hearing, O1, 0).toString());
            assertThat(parent.path("resultDefinitionGroup").asString()).isEqualTo("Synthetic warrants");
            assertThat(parent.path("resultPrompts").get(0).path("type").asString()).isEqualTo("DATE");
            final List<String> ruleTypes = new ArrayList<>();
            body.path("relations").forEach(relation -> ruleTypes.add(relation.path("ruleType").asString()));
            assertThat(ruleTypes).as("one relation per line: each parent standalone, each child its rule")
                    .hasSize(6).containsOnly("standalone", "optional").filteredOn("optional"::equals).hasSize(3);

            final Map<String, Object> sent = stored(hearing);
            assertThat(sent).containsEntry("status", "IN_PROGRESS").containsEntry("step", "DRAFT_SENT")
                    .containsEntry("command_correlation_id", saveId(hearing, YESTERDAY)).containsEntry("attempts", 0)
                    .containsEntry("started", true).containsEntry("unclaimed", true).containsEntry("due", false)
                    .containsEntry("share_ids", "");
            assertThat(sent.get("inflight_slot")).as("the slot is kept while the save waits").isNotNull();
            assertThat(secondsUntilDue(hearing)).as("due at the save's deadline").isBetween(55.0, 60.5);

            poller.poll();
            assertThat(commandsSent()).as("nothing more is sent before the save's outcome").hasSize(1);
        }

        @Test
        void the_save_should_be_sent_at_the_version_after_the_version_read() {
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            read(hearing, 3);

            poller.poll();

            assertThat(commandsSent()).hasSize(1);
            assertThat(body(commandsSent().getFirst()).path("version").asInt()).isEqualTo(4);
        }

        @Test
        void a_save_recorded_as_sent_and_past_its_deadline_should_wait_again_with_no_call_under_004s_rule() {
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            read(hearing, 0);
            jdbc.sql("""
                            UPDATE bulk_resulting_hearing SET step = 'DRAFT_SENT', command_correlation_id = :id,
                                   step_started_at = now() - interval '61 seconds' WHERE hearing_id = :h""")
                    .param("id", saveId(hearing, YESTERDAY)).param("h", hearing).update();

            DefaultRulePoller.of(context).poll();

            assertThat(commandsSent()).isEmpty();
            final Map<String, Object> waiting = stored(hearing);
            assertThat(waiting).containsEntry("status", "IN_PROGRESS").containsEntry("step", "DRAFT_SENT")
                    .containsEntry("unclaimed", true).containsEntry("due", false);
            assertThat(waiting.get("inflight_slot")).as("claimed with a slot, and keeps it").isNotNull();
            assertThat(secondsUntilDue(hearing)).isBetween(55.0, 60.5);
        }

        @Test
        void a_template_line_with_no_definition_on_the_date_should_be_template_link_with_no_command() {
            notepad("BAILC", okJson("""
                    {"originalText": "BAILC", "parts": [{"value": "BAILC", "state": "UNRESOLVED", "type": "TXT"}],
                     "promptChoices": []}"""));
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            read(hearing, 0);

            poller.poll();

            assertThat(commandsSent()).isEmpty();
            final Map<String, Object> failed = stored(hearing);
            assertThat(failed).containsEntry("status", "TECHNICAL_FAILURE").containsEntry("failure_code", "TEMPLATE_LINK")
                    .containsEntry("failure_detail", "step=save;dependency=referencedata;failure=definition-missing")
                    .containsEntry("unclaimed", true).containsEntry("not_due", true);
            assertThat(failed.get("inflight_slot")).isNull();
        }

        @Test
        void reference_data_unavailable_should_back_off_at_read_with_no_command() {
            notepad("BWTD", aResponse().withStatus(503));
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            read(hearing, 0);

            poller.poll();

            assertThat(commandsSent()).isEmpty();
            assertThat(stored(hearing)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "READ")
                    .containsEntry("attempts", 1).containsEntry("started", true)
                    .containsEntry("failure_detail", "step=save;dependency=referencedata;status=503")
                    .containsEntry("unclaimed", true).containsEntry("due", false);
            assertThat(secondsUntilDue(hearing)).as("the first back-off").isBetween(3.0, 5.5);
        }

        @Test
        void a_save_after_a_reference_data_back_off_should_keep_the_budget_that_back_off_started() {
            notepad("BAILC", aResponse().withStatus(503));
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            read(hearing, 0);
            poller.poll();
            assertThat(stored(hearing)).as("the back-off started the save's budget").containsEntry("step", "READ")
                    .containsEntry("attempts", 1).containsEntry("started", true);
            jdbc.sql("UPDATE bulk_resulting_hearing SET next_attempt_at = now() - interval '1 second'"
                            + " WHERE hearing_id = :h")
                    .param("h", hearing).update();
            final OffsetDateTime started = stepStartedAt(hearing);
            notepad("BAILC", okJson(CHILD_ANSWER));

            poller.poll();

            assertThat(notepadReads("BWTD")).as("the answer the failed run read is held for the batch").isEqualTo(1);
            assertThat(notepadReads("BAILC")).as("a failed read is not held").isEqualTo(2);
            assertThat(commandsSent()).hasSize(1);
            assertThat(stored(hearing)).containsEntry("step", "DRAFT_SENT").containsEntry("attempts", 0);
            assertThat(stepStartedAt(hearing)).as("FR-035: one budget from the start of the step")
                    .isEqualTo(started);
        }
    }

    @Nested
    @DisplayName("Reference data read once per short code per batch on an instance while held (SC-002)")
    class NotepadReads {

        @Test
        void the_saves_of_a_batchs_hearings_should_read_each_short_code_once_until_the_hold_ends() {
            final List<UUID> hearings = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
            batch(YESTERDAY);
            hearings.forEach(hearing -> read(hearing, 0));

            poller.poll();
            poller.poll();

            assertThat(commandsSent()).hasSize(3);
            assertThat(hearings).allSatisfy(hearing -> assertThat(stored(hearing)).containsEntry("step", "DRAFT_SENT"));
            assertThat(notepadReads("BWTD")).isEqualTo(1);
            assertThat(notepadReads("BAILC")).isEqualTo(1);

            final UUID later = UUID.randomUUID();
            ticker.advance(Duration.ofMinutes(15).plusSeconds(1));
            read(later, 0);
            poller.poll();

            assertThat(stored(later)).containsEntry("step", "DRAFT_SENT");
            assertThat(List.of(notepadReads("BWTD"), notepadReads("BAILC"))).as("read again once the hold has ended")
                    .containsExactly(2, 2);
        }
    }

    @Nested
    @DisplayName("The whole journey from a PENDING row: read, save, attendance, share (scenarios 1 and 2)")
    class Journey {

        private void eligibleHearing(final String draft) {
            WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(okJson(BULK_PERMISSION)));
            WIREMOCK.stubFor(get(urlPathMatching(QUERY + "[0-9a-f-]{36}")).willReturn(okJson("""
                    {"hearing": {"id": "%s", "courtCentre": {"id": "11111111-1111-4111-8111-111111111111"},
                      "hasSharedResults": false,
                      "hearingDays": [{"sittingDay": "%sT10:00:00.000Z", "hasSharedResults": false}],
                      "courtApplications": [], "prosecutionCases": [
                        {"id": "%s", "defendants": [{"id": "%s", "offences": [{"id": "%s"}, {"id": "%s"}]}]},
                        {"id": "%s", "defendants": [{"id": "%s", "masterDefendantId": "%s", "offences": [{"id": "%s"}]}]}]}}"""
                    .formatted(UUID.randomUUID(), YESTERDAY, C1, D1, O1, O2, C2, D2, M2, O3))));
            WIREMOCK.stubFor(get(urlPathMatching(QUERY + "[0-9a-f-]{36}/" + YESTERDAY + "/draft-result"))
                    .willReturn(okJson(draft)));
        }

        private void pending(final UUID hearingId) {
            jdbc.sql("""
                            INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at)
                            VALUES (:b, :h, 'PENDING', now() - interval '1 second')""")
                    .param("b", BULK).param("h", hearingId).update();
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
            "{\"targets\": []}|1",
            "{\"version\": 4, \"resultLines\": {}}|5",
            "{\"version\": 4}|5"})
        void a_pending_row_should_be_read_saved_attended_and_shared_as_the_submitter_in_that_order(
                final String draft, final int expectedVersion) {
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            eligibleHearing(draft);
            pending(hearing);

            poller.poll();
            assertThat(stored(hearing)).as("read").containsEntry("step", "READ");
            assertThat(commandsSent()).isEmpty();

            poller.poll();
            assertThat(stored(hearing)).as("saved, waiting for its outcome").containsEntry("step", "DRAFT_SENT");
            PipelineRows.saved(jdbc, hearing);
            poller.poll();
            PipelineRows.confirm(jdbc, hearing, D1);
            poller.poll();
            PipelineRows.confirm(jdbc, hearing, D2);
            poller.poll();

            final List<LoggedRequest> sent = commandsSent();
            assertThat(sent).extracting(request -> request.getHeader("CPPCLIENTCORRELATIONID")).containsExactly(
                    saveId(hearing, YESTERDAY), BULK + ":" + hearing + ":" + YESTERDAY + ":1:att:" + D1,
                    BULK + ":" + hearing + ":" + YESTERDAY + ":1:att:" + D2, shareId(hearing, YESTERDAY));
            assertThat(sent).allSatisfy(request -> assertThat(request.getHeader("CJSCPPUID")).as("as the submitter")
                    .isEqualTo(USER.toString()));
            assertThat(body(sent.getFirst()).path("version").asInt()).as("the save at L + 1")
                    .isEqualTo(expectedVersion);
            assertThat(body(sent.getLast()).path("version").asInt()).as("the share at the saved version")
                    .isEqualTo(expectedVersion);
            assertThat(stored(hearing)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "SHARE_SENT");
            assertThat(WIREMOCK.findAll(getRequestedFor(urlPathMatching(QUERY + hearing + "(/.*)?"))))
                    .as("SC-002: at most 3 reads of the hearing").hasSizeLessThanOrEqualTo(3);
            assertThat(List.of(notepadReads("BWTD"), notepadReads("BAILC")))
                    .as("SC-002: one notepad read per distinct short code of the batch").containsExactly(1, 1);
        }
    }

    @Nested
    @DisplayName("The share once every attendance is confirmed (scenarios 2, 3, 4 and 6)")
    class Shared {

        @Test
        void the_share_should_be_sent_once_as_the_submitter_at_l_plus_1_with_six_lines_and_then_wait() {
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            attended(hearing, YESTERDAY, 0, "");

            poller.poll();

            assertThat(commandsSent()).hasSize(1);
            final LoggedRequest share = commandsSent().getFirst();
            WIREMOCK.verify(postRequestedFor(urlPathEqualTo(sharePath(hearing, YESTERDAY)))
                    .withHeader("Content-Type", equalTo(SHARE_TYPE))
                    .withHeader("CJSCPPUID", equalTo(USER.toString()))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(shareId(hearing, YESTERDAY)))
                    .withHeader("Content-Length", equalTo(String.valueOf(share.getBody().length))));
            final JsonNode body = body(share);
            assertThat(body.path("version").asInt()).as("L + 1").isEqualTo(1);
            assertThat(body.path("courtClerk")).isEqualTo(MAPPER.readTree(CLERK_PROFILE));
            assertThat(body.has("delegatedPowers")).as("on a line only, never at the top level").isFalse();
            final List<JsonNode> lines = new ArrayList<>();
            body.path("resultLines").forEach(lines::add);
            assertThat(lines).hasSize(6);
            assertThat(lines).extracting(line -> UUID.fromString(line.path("resultLineId").asString()))
                    .containsExactlyElementsOf(expectedLineIds(hearing));
            assertThat(lines).extracting(line -> line.path("offenceId").asString()).containsExactly(O1.toString(),
                    O1.toString(), O2.toString(), O2.toString(), O3.toString(), O3.toString());
            assertThat(lines).allSatisfy(line -> {
                assertThat(line.path("orderedDate").asString()).isEqualTo(YESTERDAY.toString());
                assertThat(line.path("sharedDate").asString()).isEqualTo(TODAY.toString());
                assertThat(line.path("delegatedPowers")).isEqualTo(MAPPER.readTree(CLERK_PROFILE));
            });
            assertThat(lines.getFirst().path("childResultLineIds").get(0).asString())
                    .isEqualTo(ResultLineIds.lineId(BULK, hearing, O1, 1).toString());
            assertThat(lines.getFirst().path("autoPopulateBooleanResult").asString()).as("the parity line, unchanged")
                    .isEqualTo(PARITY_AUTO_POPULATE.toString());
            assertThat(lines.get(4).path("masterDefendantId").asString()).isEqualTo(M2.toString());

            final Map<String, Object> sent = stored(hearing);
            assertThat(sent).containsEntry("status", "IN_PROGRESS").containsEntry("step", "SHARE_SENT")
                    .containsEntry("command_correlation_id", shareId(hearing, YESTERDAY))
                    .containsEntry("share_ids", shareId(hearing, YESTERDAY)).containsEntry("attempts", 0)
                    .containsEntry("started", true).containsEntry("unclaimed", true).containsEntry("due", false);
            assertThat(sent.get("inflight_slot")).as("the slot is kept while the share waits").isNotNull();
            assertThat(secondsUntilDue(hearing)).as("due at the share's deadline").isBetween(55.0, 60.5);

            poller.poll();
            assertThat(commandsSent()).as("nothing more is sent before the share's outcome").hasSize(1);
        }

        @Test
        void the_version_sent_should_be_the_one_after_the_version_read() {
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            attended(hearing, YESTERDAY, 3, "");

            poller.poll();

            assertThat(commandsSent()).hasSize(1);
            assertThat(body(commandsSent().getFirst()).path("version").asInt()).isEqualTo(4);
        }

        @Test
        void a_future_hearing_date_should_be_ordered_on_that_date_and_shared_today() {
            final UUID hearing = UUID.randomUUID();
            batch(NEXT_WEEK);
            attended(hearing, NEXT_WEEK, 0, "");

            poller.poll();

            WIREMOCK.verify(1, postRequestedFor(urlPathEqualTo(sharePath(hearing, NEXT_WEEK)))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(shareId(hearing, NEXT_WEEK))));
            body(commandsSent().getFirst()).path("resultLines").forEach(line -> {
                assertThat(line.path("orderedDate").asString()).isEqualTo(NEXT_WEEK.toString());
                assertThat(line.path("sharedDate").asString()).isEqualTo(TODAY.toString());
            });
        }

        @Test
        void a_share_recorded_as_sent_and_past_its_deadline_should_wait_again_with_no_call_under_004s_rule() {
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            attended(hearing, YESTERDAY, 0, "step = 'SHARE_SENT', command_correlation_id = '"
                    + shareId(hearing, YESTERDAY) + "', share_correlation_ids = ARRAY['" + shareId(hearing, YESTERDAY)
                    + "'], step_started_at = now() - interval '61 seconds'");

            DefaultRulePoller.of(context).poll();

            assertThat(commandsSent()).isEmpty();
            final Map<String, Object> waiting = stored(hearing);
            assertThat(waiting).containsEntry("status", "IN_PROGRESS").containsEntry("step", "SHARE_SENT")
                    .containsEntry("unclaimed", true).containsEntry("due", false);
            assertThat(waiting.get("inflight_slot")).as("claimed with a slot, and keeps it").isNotNull();
            assertThat(secondsUntilDue(hearing)).isBetween(55.0, 60.5);
        }
    }

    @Nested
    @DisplayName("Call results of the share (FR-034)")
    class CallResults {

        @Test
        void refused_should_be_not_eligible_free_the_slot_roll_up_and_keep_the_share_id() {
            WIREMOCK.stubFor(post(urlPathMatching(COMMANDS + "/.*")).willReturn(aResponse().withStatus(403)));
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            attended(hearing, YESTERDAY, 0, "");

            poller.poll();

            final Map<String, Object> refused = stored(hearing);
            assertThat(refused).containsEntry("status", "NOT_ELIGIBLE").containsEntry("failure_code", "NOT_PERMITTED")
                    .containsEntry("failure_detail", "step=share;dependency=hearing;status=403")
                    .containsEntry("not_due", true).containsEntry("unclaimed", true)
                    .containsEntry("share_ids", shareId(hearing, YESTERDAY));
            assertThat(refused.get("inflight_slot")).isNull();
            assertThat(jdbc.sql("SELECT count(*) FROM bulk_inflight WHERE hearing_id IS NOT NULL").query(Integer.class)
                    .single()).isZero();
            assertThat(jdbc.sql("SELECT status || ':' || failed_count || ':' || done_count FROM bulk_resulting "
                    + "WHERE bulk_id = :b").param("b", BULK).query(String.class).single()).isEqualTo("FAILED:1:0");
        }

        @Test
        void rejected_should_be_technical_failure_request_rejected() {
            WIREMOCK.stubFor(post(urlPathMatching(COMMANDS + "/.*")).willReturn(aResponse().withStatus(409)));
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            attended(hearing, YESTERDAY, 0, "");

            poller.poll();

            assertThat(stored(hearing)).containsEntry("status", "TECHNICAL_FAILURE")
                    .containsEntry("failure_code", "REQUEST_REJECTED");
        }

        @Test
        void a_5xx_should_be_uncertain_keep_the_id_and_never_be_sent_again() {
            WIREMOCK.stubFor(post(urlPathMatching(COMMANDS + "/.*")).willReturn(aResponse().withStatus(503)));
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            attended(hearing, YESTERDAY, 0, "");

            poller.poll();
            poller.poll();

            assertThat(commandsSent()).hasSize(1);
            assertThat(stored(hearing)).containsEntry("status", "IN_PROGRESS").containsEntry("step", "SHARE_SENT")
                    .containsEntry("share_ids", shareId(hearing, YESTERDAY)).containsEntry("unclaimed", true);
        }
    }

    @Nested
    @DisplayName("The share's id is remembered from (b), and dropped only when shown not sent (FR-017a)")
    class ShareIds {

        private PipelineRow claim() {
            return rows.claim("test", 1, Set.of()).getFirst();
        }

        @Test
        void b_should_append_the_id_once_and_a_not_sent_rollback_drop_it_keeping_the_others() {
            final UUID hearing = UUID.randomUUID();
            final String earlier = BULK + ":" + hearing + ":" + YESTERDAY + ":0:share";
            batch(YESTERDAY);
            attended(hearing, YESTERDAY, 0, "share_correlation_ids = ARRAY['" + earlier + "']");
            final PipelineRow claimed = claim();

            final int version = rows.recordShareSent(claimed, shareId(hearing, YESTERDAY), Duration.ofSeconds(60))
                    .orElseThrow();

            assertThat(stored(hearing)).containsEntry("step", "SHARE_SENT")
                    .containsEntry("share_ids", earlier + "," + shareId(hearing, YESTERDAY))
                    .containsEntry("command_correlation_id", shareId(hearing, YESTERDAY))
                    .containsEntry("attempts", 0).containsEntry("started", true).containsEntry("unclaimed", false);

            assertThat(rows.rollBackNotSent(claimed, version, Duration.ofSeconds(5), Duration.ofMinutes(15),
                    "step=share;dependency=hearing;failure=connection-refused")).isTrue();

            final Map<String, Object> rolledBack = stored(hearing);
            assertThat(rolledBack).containsEntry("step", "ATTENDANCE_SENT").containsEntry("share_ids", earlier)
                    .containsEntry("command_correlation_id", shareId(hearing, YESTERDAY)).containsEntry("attempts", 1)
                    .containsEntry("failure_detail", "step=share;dependency=hearing;failure=connection-refused")
                    .containsEntry("unclaimed", true).containsEntry("due", false);
            assertThat(rolledBack.get("inflight_slot")).isEqualTo(claimed.inflightSlot());
        }

        @Test
        void b_of_an_id_already_remembered_should_not_add_it_twice() {
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            attended(hearing, YESTERDAY, 0, "share_correlation_ids = ARRAY['" + shareId(hearing, YESTERDAY) + "']");
            final PipelineRow claimed = claim();

            assertThat(rows.recordShareSent(claimed, shareId(hearing, YESTERDAY), Duration.ofSeconds(60))).isPresent();

            assertThat(stored(hearing)).containsEntry("share_ids", shareId(hearing, YESTERDAY));
        }

        @Test
        void a_stale_version_should_write_nothing() {
            final UUID hearing = UUID.randomUUID();
            batch(YESTERDAY);
            attended(hearing, YESTERDAY, 0, "");
            final PipelineRow claimed = claim();
            jdbc.sql("UPDATE bulk_resulting_hearing SET row_version = row_version + 1 WHERE hearing_id = :h")
                    .param("h", hearing).update();

            assertThat(rows.recordShareSent(claimed, shareId(hearing, YESTERDAY), Duration.ofSeconds(60))).isEmpty();
            assertThat(stored(hearing)).containsEntry("step", "ATTENDANCE_SENT").containsEntry("share_ids", "");
        }
    }
}
