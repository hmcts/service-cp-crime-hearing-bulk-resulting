package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.cp.CpHttpClient;
import uk.gov.hmcts.cp.bulkresulting.cp.ReferenceDataBulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitSummary;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitObserver;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.hmcts.cp.bulkresulting.telemetry.LoggingSubmitObserver;

/**
 * {@code POST /batches} through the service (003 FR-001 to FR-011, FR-024, with the request checks,
 * replay, court consistency checks and take), against a real, Flyway-migrated Postgres and stubbed
 * usersgroups, reference data, hearing and listing. Every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.cp.initial-backoff=1ms", "bulkresulting.submit.enabled=true",
            "bulkresulting.search.max-batch-size=5", "bulkresulting.template-validation.mode=log-only"})
@Import({ControlledTicker.Configuration.class, BatchSubmitIT.GainedTypes.class, BatchSubmitIT.BreakableObservers.class,
    BatchSubmitIT.CapturedRequestObservations.class})
class BatchSubmitIT {

    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final String OTHER_USER = "88888888-8888-4888-8888-888888888888";
    private static final String COURT = "11111111-1111-4111-8111-111111111111";
    private static final String DAY = "2026-12-01";
    private static final int ACCEPTED = 202;
    private static final String CORRELATION = "ui-session-1";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String PROFILE = "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user";
    private static final String HEARING_PATH = "/hearing-query-api/query/api/rest/hearing/hearings/";
    private static final String UNIT_PATH = "/referencedata-query-api/query/api/rest/referencedata/organisation-units/";
    private static final String ROTA_PATH = "/referencedata-query-api/query/api/rest/referencedata/rota-business-types";
    private static final String LISTING_PATH = "/listing-query-api/query/api/rest/listing/hearings/range-search";
    private static final String OU_CODE = "B01ZZ00";
    private static final String DEFINITIONS_PATH =
            "/referencedata-query-api/query/api/rest/referencedata/result-definitions";
    private static final String NOTEPAD_PATH = "/referencedata-query-api/query/api/rest/referencedata/definition";
    private static final String OTHER_COURT = "11111111-1111-4111-8111-999999999999";
    private static final String CODE = "code";
    private static final String HEARING_IDS = "hearingIds";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions()
            .usingFilesUnderDirectory("docker/wiremock"));

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private ControlledTicker ticker;

    @Autowired
    private GainingBusinessTypes gained;

    @Autowired
    private BreakableObserver observer;

    @Autowired
    private CapturedRequests requests;

    private final HttpClient http = HttpClient.newHttpClient();

    /**
     * 002's bulk business types (the reference data adapter, on the controlled ticker) as the bean the
     * submit and search use, with types a test may add as if reference data had newly marked them
     * (US2 sc 6; the 5-minute shared hold itself is tested in 002).
     */
    static final class GainingBusinessTypes implements BulkBusinessTypes {

        private final BulkBusinessTypes referenceData;
        private final Set<String> added = ConcurrentHashMap.newKeySet();

        GainingBusinessTypes(final BulkBusinessTypes referenceData) {
            this.referenceData = referenceData;
        }

        @Override
        public Set<String> current(final CallerContext caller) {
            return Stream.concat(referenceData.current(caller).stream(), added.stream())
                    .collect(Collectors.toUnmodifiableSet());
        }

        void gain(final String type) {
            added.add(type);
        }

        void reset() {
            added.clear();
        }
    }

    /** Binds {@link GainingBusinessTypes} in place of the configured bulk business types. */
    @TestConfiguration(proxyBeanMethods = false)
    static class GainedTypes {

        @Bean
        @Primary
        GainingBusinessTypes gainingBusinessTypes(final CpHttpClient cpHttp, final ControlledTicker ticker) {
            return new GainingBusinessTypes(new ReferenceDataBulkBusinessTypes(cpHttp, ticker));
        }
    }

    /**
     * 003's default submit observer, which a test may break so that it throws after it is told, as an
     * observer breaking the port's contract would (plan, Logging).
     */
    static final class BreakableObserver implements SubmitObserver {

        private final SubmitObserver logging = new LoggingSubmitObserver();
        private final AtomicBoolean broken = new AtomicBoolean();
        private final List<SubmitSummary> summaries = new CopyOnWriteArrayList<>();

        @Override
        public void submitFinished(final SubmitSummary summary) {
            summaries.add(summary);
            logging.submitFinished(summary);
            if (broken.get()) {
                throw new IllegalStateException("synthetic observer failure");
            }
        }

        void breakIt() {
            broken.set(true);
        }

        void mend() {
            broken.set(false);
        }

        void forget() {
            summaries.clear();
        }

        List<SubmitSummary> told() {
            return List.copyOf(summaries);
        }
    }

    /**
     * One server request observation as it stopped: its method, contextual name and key values, low and
     * high cardinality, as a trace or metric handler receives them.
     */
    record StoppedRequest(String method, String contextualName, Map<String, String> keyValues) {
    }

    /** Every server request observation stopped, as a trace or metric handler would receive it. */
    static final class CapturedRequests implements ObservationHandler<ServerRequestObservationContext> {

        private final List<StoppedRequest> stopped = new CopyOnWriteArrayList<>();

        @Override
        public void onStop(final ServerRequestObservationContext context) {
            // Read now: the request is recycled once the exchange ends.
            stopped.add(new StoppedRequest(context.getCarrier().getMethod(), context.getContextualName(),
                    context.getAllKeyValues().stream().collect(Collectors.toMap(KeyValue::getKey,
                            KeyValue::getValue))));
        }

        @Override
        public boolean supportsContext(final Observation.Context context) {
            return context instanceof ServerRequestObservationContext;
        }

        void forget() {
            stopped.clear();
        }

        /** Waits for the one request observation stopped since {@link #forget()} with the given method. */
        StoppedRequest awaitOne(final String method) {
            return Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> stopped.stream()
                    .filter(request -> method.equals(request.method())).toList(),
                    found -> found.size() == 1).getFirst();
        }
    }

    /** Binds {@link CapturedRequests} as an observation handler. */
    @TestConfiguration(proxyBeanMethods = false)
    static class CapturedRequestObservations {

        @Bean
        CapturedRequests capturedRequests() {
            return new CapturedRequests();
        }
    }

    /** Binds {@link BreakableObserver} in place of 003's default submit observer. */
    @TestConfiguration(proxyBeanMethods = false)
    static class BreakableObservers {

        @Bean
        BreakableObserver breakableObserver() {
            return new BreakableObserver();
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
        registry.add("authz.http.identity-url-template", () -> baseUrl(WIREMOCK)
                + "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions");
    }

    @BeforeEach
    void resetState() {
        WIREMOCK.resetToDefaultMappings();
        WIREMOCK.resetRequests();
        jdbcClient.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbcClient.sql("DELETE FROM bulk_resulting").update();
        grantSubmitPermission(true);
        WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(okJson("""
                {"userId": "%s", "firstName": "Ada", "lastName": "Clerk", "email": "not-read@example.invalid"}"""
                .formatted(USER))));
        // The bulk business types are read afresh (the hold has passed) and gain nothing.
        ticker.advance(ReferenceDataBulkBusinessTypes.HOLD.plus(Duration.ofMinutes(1)));
        gained.reset();
        observer.mend();
        observer.forget();
        stubCourt(COURT, OU_CODE);
        stubListing(OU_CODE, DAY, "ENF", 1, List.of(hearing(1), hearing(2), hearing(3), hearing(4), hearing(5),
                hearing(6)));
        stubListing(OU_CODE, DAY, "ENF_AUTO", 1, List.of());
        stubTemplateReferenceData();
    }

    /**
     * Reference data's result definition and notepad definition for the submitted WDN line, matching
     * it, so the template step (FR-012 to FR-018) passes and this suite judges the rest of the submit.
     */
    private static void stubTemplateReferenceData() {
        WIREMOCK.stubFor(get(urlPathEqualTo(DEFINITIONS_PATH)).atPriority(1).willReturn(okJson("""
                {"resultDefinitions": [{"id": "22222222-2222-4222-8222-222222222222", "shortCode": "WDN",
                  "label": "Withdrawn", "level": "O", "category": "F", "financial": "N",
                  "resultDefinitionGroup": "Enforcement,BulkResulting"}]}""")));
        WIREMOCK.stubFor(get(urlPathEqualTo(NOTEPAD_PATH)).atPriority(1)
                .withQueryParam("originalText", equalTo("WDN")).willReturn(okJson("""
                {"resultDefinitionId": "22222222-2222-4222-8222-222222222222",
                 "autoPopulateBooleanResult": "33333333-3333-4333-8333-333333333333",
                 "promptChoices": [{"code": "55555555-5555-4555-8555-555555555555", "promptRef": "reason",
                   "label": "Reason", "type": "TXT"}],
                 "childResultDefinitions": []}""")));
    }

    private static void stubCourt(final String courtCentreId, final String ouCode) {
        WIREMOCK.stubFor(get(urlPathEqualTo(UNIT_PATH + courtCentreId)).atPriority(1).willReturn(okJson("""
                {"id": "%s", "oucode": "%s", "oucodeL3Name": "Synthetic Magistrates' Court"}"""
                .formatted(courtCentreId, ouCode))));
    }

    /** Listing's range search for one bulk business type, with {@code results} the entries returned. */
    private static void stubListing(final String ouCode, final String day, final String businessType,
                                    final int pageCount, final List<UUID> hearingIds) {
        stubListing(ouCode, day, businessType, pageCount, hearingIds.size(), hearingIds);
    }

    private static void stubListing(final String ouCode, final String day, final String businessType,
                                    final int pageCount, final int results, final List<UUID> hearingIds) {
        final String hearings = String.join(",", hearingIds.stream()
                .map(id -> "{\"id\": \"" + id + "\", \"hearingDays\": []}").toList());
        WIREMOCK.stubFor(get(urlPathEqualTo(LISTING_PATH)).atPriority(1)
                .withQueryParam("ouCode", equalTo(ouCode))
                .withQueryParam("businessType", equalTo(businessType))
                .withQueryParam("startDate", equalTo(day))
                .withQueryParam("endDate", equalTo(day))
                .willReturn(okJson("{\"results\": %d, \"pageCount\": %d, \"hearings\": [%s]}"
                        .formatted(results, pageCount, hearings))));
    }

    /**
     * Stubs the authorisation filter's permissions read. The strings are those of
     * PermissionRuleConstants (CRA-394).
     */
    private static void grantSubmitPermission(final boolean granted) {
        final String permission = granted
                ? "{\"permissionId\": \"" + UUID.randomUUID() + "\", \"object\": \"Bulk resulting for Enforcement\","
                        + " \"action\": \"Home page link\"}"
                : "{\"permissionId\": \"" + UUID.randomUUID() + "\", \"object\": \"Some Other Object\","
                        + " \"action\": \"Home page link\"}";
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"groups\": [], \"switchableRoles\": [], \"permissions\": [" + permission + "]}")));
    }

    private static UUID hearing(final int n) {
        return UUID.fromString("aaaaaaaa-0000-4000-8000-%012d".formatted(n));
    }

    private static UUID caseOf(final int n, final int c) {
        return UUID.fromString("cccccccc-%04d-4000-8000-%012d".formatted(c, n));
    }

    private static void stubHearing(final int n) {
        stubHearing(n, COURT, DAY);
    }

    private static void stubHearing(final int n, final String courtCentreId, final String day) {
        WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(n))).willReturn(okJson("""
                {"hearing": {"id": "%s", "courtCentre": {"id": "%s"},
                  "hearingDays": [{"sittingDay": "%sT10:00:00.000Z"}],
                  "prosecutionCases": [
                    {"id": "%s", "defendants": [{"id": "%s", "masterDefendantId": "%s",
                      "personDefendant": {"personDetails": {"firstName": "Not", "lastName": "Logged"}},
                      "offences": [{"id": "%s"}]}]},
                    {"id": "%s", "defendants": [{"id": "%s", "offences": [{"id": "%s"}]}]}]}}"""
                .formatted(hearing(n), courtCentreId, day, caseOf(n, 1), UUID.randomUUID(), UUID.randomUUID(),
                        UUID.randomUUID(), caseOf(n, 2), UUID.randomUUID(), UUID.randomUUID()))));
    }

    /**
     * A hearing with an attendance already recorded for its defendant on the day and no draft
     * (synthetic). The attendance field's shape is illustrative, not taken from hearing's contract;
     * the submit reads only the fields 003 names, so it must not change the outcome.
     */
    private static void stubHearingWithAttendance(final int n, final String attendance) {
        final UUID defendant = UUID.randomUUID();
        WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(n))).willReturn(okJson("""
                {"hearing": {"id": "%s", "courtCentre": {"id": "%s"},
                  "hearingDays": [{"sittingDay": "%sT10:00:00.000Z"}],
                  "prosecutionCases": [
                    {"id": "%s", "defendants": [{"id": "%s", "offences": [{"id": "%s"}]}]}],
                  "defendantAttendance": [{"defendantId": "%s",
                    "attendanceDays": [{"day": "%s", "attendanceType": "%s"}]}]}}"""
                .formatted(hearing(n), COURT, DAY, caseOf(n, 1), defendant, UUID.randomUUID(), defendant, DAY,
                        attendance))));
    }

    private static String body(final UUID bulkId, final List<UUID> hearingIds, final String attendance) {
        return body(bulkId, hearingIds, attendance, DAY);
    }

    private static String body(final UUID bulkId, final List<UUID> hearingIds, final String attendance,
                               final String hearingDate) {
        final String ids = String.join(",", hearingIds.stream().map(id -> "\"" + id + "\"").toList());
        final String attendanceField = attendance == null ? "" : ", \"attendanceType\": \"" + attendance + "\"";
        return """
                {"bulkId": "%s", "courtCentreId": "%s", "hearingDate": "%s", "hearingIds": [%s],
                 "template": [{"lineId": "44444444-4444-4444-8444-444444444441", "childLineIds": [],
                   "resultDefinitionId": "22222222-2222-4222-8222-222222222222", "shortCode": "WDN",
                   "resultLabel": "Withdrawn", "level": "OFFENCE", "category": "F",
                   "autoPopulateBooleanResult": "33333333-3333-4333-8333-333333333333",
                   "prompts": [{"id": "55555555-5555-4555-8555-555555555555", "promptRef": "reason",
                     "label": "Reason", "value": "synthetic value"}]}]%s}"""
                .formatted(bulkId, COURT, hearingDate, ids, attendanceField);
    }

    private HttpResponse<String> submit(final String user, final String json) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting/batches"))
                .header("CJSCPPUID", user)
                .header("CPPCLIENTCORRELATIONID", CORRELATION)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(final HttpResponse<String> response) {
        return MAPPER.readTree(response.body());
    }

    private int batchCount() {
        return jdbcClient.sql("SELECT count(*) FROM bulk_resulting").query(Integer.class).single();
    }

    private void seedInFlight(final UUID holder, final UUID hearingId) {
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, status, template_validation_mode)
                        VALUES (:b, :u, 'hash', CAST(:c AS uuid), DATE '2026-12-01', DATE '2026-12-01', '[]'::jsonb,
                                'IN_PROGRESS', 'enforce')""")
                .param("b", holder).param("u", UUID.fromString(OTHER_USER)).param("c", COURT).update();
        jdbcClient.sql("INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status, next_attempt_at) "
                        + "VALUES (:b, :h, 'PENDING', now())")
                .param("b", holder).param("h", hearingId).update();
    }

    @Nested
    @DisplayName("Accepted (User Story 1, FR-024)")
    class Accepted {

        @Test
        void submit_of_three_hearings_should_record_the_batch_and_rows_and_answer_202() throws Exception {
            stubHearing(1);
            stubHearing(2);
            stubHearing(3);
            final UUID bulkId = UUID.randomUUID();

            final HttpResponse<String> response = submit(USER, body(bulkId, List.of(hearing(3), hearing(1),
                    hearing(2)), "IN_PERSON"));

            assertThat(response.statusCode()).isEqualTo(202);
            final JsonNode answer = json(response);
            assertThat(answer.get("bulkId").asString()).isEqualTo(bulkId.toString());
            assertThat(answer.get("takenCount").asInt()).isEqualTo(3);
            assertThat(answer.get("notTakenHearingIds")).isEmpty();

            final Map<String, Object> batch = jdbcClient.sql("""
                            SELECT created_by::text AS created_by, court_centre_id::text AS court, hearing_date::text AS
                                   hearing_date, hearing_day::text AS hearing_day, template::text AS template,
                                   attendance_type, court_clerk::text AS clerk, template_validation_mode, status,
                                   hearing_count, not_taken_count, done_count, failed_count, batch_ref, filter,
                                   aec_session, length(request_hash) AS hash_length, created_at IS NOT NULL AS created
                            FROM bulk_resulting WHERE bulk_id = :b""")
                    .param("b", bulkId).query().singleRow();
            assertThat(batch).containsEntry("created_by", USER).containsEntry("court", COURT)
                    .containsEntry("hearing_date", DAY).containsEntry("hearing_day", DAY)
                    .containsEntry("attendance_type", "IN_PERSON").containsEntry("template_validation_mode", "log-only")
                    .containsEntry("status", "IN_PROGRESS").containsEntry("hearing_count", 3)
                    .containsEntry("not_taken_count", 0).containsEntry("done_count", 0).containsEntry("failed_count", 0)
                    .containsEntry("hash_length", 64).containsEntry("created", true);
            assertThat(batch.get("batch_ref")).isNull();
            assertThat(batch.get("filter")).isNull();
            assertThat(batch.get("aec_session")).isNull();
            assertThat(MAPPER.readTree((String) batch.get("clerk")))
                    .isEqualTo(MAPPER.readTree("{\"userId\":\"" + USER + "\",\"firstName\":\"Ada\",\"lastName\":\"Clerk\"}"));
            final JsonNode template = MAPPER.readTree((String) batch.get("template"));
            assertThat(template).hasSize(1);
            assertThat(template.get(0).get("shortCode").asString()).isEqualTo("WDN");
            assertThat(template.get(0).get("autoPopulateBooleanResult").asString())
                    .isEqualTo("33333333-3333-4333-8333-333333333333");
            assertThat(template.get(0).get("prompts").get(0).get("value").asString()).isEqualTo("synthetic value");
            assertThat(template.get(0).has("nonStandaloneAncillaryResult")).isFalse();

            final List<Map<String, Object>> rows = jdbcClient.sql("""
                            SELECT hearing_id::text AS hearing_id, status, array_to_string(case_ids, ',') AS case_ids,
                                   next_attempt_at IS NOT NULL AS due, next_attempt_at <= now() AS due_now, step,
                                   attempt, row_version, taken_by_bulk_id
                            FROM bulk_resulting_hearing WHERE bulk_id = :b ORDER BY hearing_id""")
                    .param("b", bulkId).query().listOfRows();
            assertThat(rows).hasSize(3).allSatisfy(row -> assertThat(row)
                    .containsEntry("status", "PENDING").containsEntry("due", true).containsEntry("due_now", true)
                    .containsEntry("attempt", 0).containsEntry("row_version", 0));
            assertThat(rows.get(0)).containsEntry("hearing_id", hearing(1).toString())
                    .containsEntry("case_ids", caseOf(1, 1) + "," + caseOf(1, 2));
            assertThat(rows.get(0).get("step")).isNull();
            assertThat(rows.get(0).get("taken_by_bulk_id")).isNull();
        }

        @Test
        void submit_should_store_the_template_exactly_as_sent_and_each_row_with_its_last_change() throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();
            final String sent = body(bulkId, List.of(hearing(2), hearing(1)), "BY_VIDEO");

            assertThat(submit(USER, sent).statusCode()).isEqualTo(ACCEPTED);

            assertThat(MAPPER.readTree(jdbcClient.sql("SELECT template::text FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(String.class).single()))
                    .as("the template as sent, in order, absent optional fields left out")
                    .isEqualTo(MAPPER.readTree(sent).get("template"));
            final List<Map<String, Object>> rows = jdbcClient.sql("""
                            SELECT hearing_id::text AS hearing_id, updated_at IS NOT NULL AS changed,
                                   updated_at <= now() AS changed_by_now, failure_code, lease_owner, shared_by
                            FROM bulk_resulting_hearing WHERE bulk_id = :b ORDER BY hearing_id""")
                    .param("b", bulkId).query().listOfRows();
            assertThat(rows).extracting(row -> row.get("hearing_id"))
                    .containsExactly(hearing(1).toString(), hearing(2).toString());
            assertThat(rows).allSatisfy(row -> {
                assertThat(row).containsEntry("changed", true).containsEntry("changed_by_now", true);
                assertThat(row.get("failure_code")).isNull();
                assertThat(row.get("lease_owner")).isNull();
                assertThat(row.get("shared_by")).isNull();
            });
        }

        /**
         * US1 sc 4, FR-005: any hearing date, past or future, is accepted. The dates are taken from a fixed
         * Europe/London clock, so every run submits the same dates; the stubs are set for each date.
         */
        @ParameterizedTest(name = "{0}")
        @CsvSource({"yesterday, -1, 0", "a year ago, 0, -1", "today, 0, 0", "tomorrow, 1, 0", "a year ahead, 0, 1"})
        void any_hearing_date_past_or_future_should_be_accepted(final String when, final int days, final int years)
                throws Exception {
            final Clock london = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneId.of("Europe/London"));
            final String day = LocalDate.now(london).plusYears(years).plusDays(days).toString();
            stubListing(OU_CODE, day, "ENF", 1, List.of(hearing(1)));
            stubListing(OU_CODE, day, "ENF_AUTO", 1, List.of());
            stubHearing(1, COURT, day);
            final UUID bulkId = UUID.randomUUID();

            final HttpResponse<String> response = submit(USER, body(bulkId, List.of(hearing(1)), null, day));

            assertThat(response.statusCode()).as(when + ": " + response.body()).isEqualTo(ACCEPTED);
            assertThat(response.body()).doesNotContain("HEARING_DATE_OUT_OF_RANGE");
            assertThat(json(response).get("takenCount").asInt()).isOne();
            assertThat(jdbcClient.sql("SELECT hearing_date::text FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(String.class).single()).isEqualTo(day);
        }

        /**
         * US1 sc 5, FR-025, FR-029: the journal holds only reads, each of the seven made as the submitter
         * with the correlation id sent, and no command.
         */
        @Test
        void submit_should_make_each_of_the_seven_reads_as_the_submitter_and_send_no_command() throws Exception {
            stubHearing(1);

            assertThat(submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null)).statusCode())
                    .isEqualTo(ACCEPTED);

            final List<LoggedRequest> calls = WIREMOCK.findAll(anyRequestedFor(anyUrl()));
            assertThat(calls).isNotEmpty().allSatisfy(call -> {
                assertThat(call.getMethod().getName()).as(call.getUrl()).isEqualTo("GET");
                assertThat(call.getHeader("CJSCPPUID")).as(call.getUrl()).isEqualTo(USER);
                assertThat(call.getUrl()).doesNotContain("command");
            });
            for (final String read : List.of(PROFILE, UNIT_PATH + COURT, ROTA_PATH, HEARING_PATH + hearing(1),
                    LISTING_PATH, DEFINITIONS_PATH, NOTEPAD_PATH)) {
                assertThat(calls).as(read).filteredOn(call -> read.equals(call.getUrl().split("\\?")[0])).isNotEmpty()
                        .allSatisfy(call -> assertThat(call.getHeader("CPPCLIENTCORRELATIONID"))
                                .isEqualTo(CORRELATION));
            }
        }

        @Test
        void submit_without_attendance_should_record_not_present() throws Exception {
            stubHearing(1);
            final UUID bulkId = UUID.randomUUID();

            assertThat(submit(USER, body(bulkId, List.of(hearing(1)), null)).statusCode()).isEqualTo(202);

            assertThat(jdbcClient.sql("SELECT attendance_type FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(String.class).single()).isEqualTo("NOT_PRESENT");
        }

        @Test
        void a_mixed_batch_with_and_without_existing_attendance_should_take_every_hearing() throws Exception {
            stubHearingWithAttendance(1, "IN_PERSON");
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();

            final HttpResponse<String> response = submit(USER, body(bulkId, List.of(hearing(1), hearing(2)),
                    "BY_VIDEO"));

            assertThat(response.statusCode()).isEqualTo(ACCEPTED);
            final JsonNode answer = json(response);
            assertThat(answer.get("takenCount").asInt()).isEqualTo(2);
            assertThat(answer.get("notTakenHearingIds")).isEmpty();
            assertThat(jdbcClient.sql("SELECT attendance_type FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(String.class).single()).isEqualTo("BY_VIDEO");
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE bulk_id = :b"
                    + " AND status = 'PENDING'").param("b", bulkId).query(Integer.class).single()).isEqualTo(2);
        }

        @Test
        void submit_should_make_only_reads_each_as_the_submitter_with_the_correlation_id() throws Exception {
            stubHearing(1);

            assertThat(submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null)).statusCode()).isEqualTo(202);

            final List<LoggedRequest> calls = WIREMOCK.findAll(anyRequestedFor(anyUrl()));
            assertThat(calls).isNotEmpty().allSatisfy(call -> {
                assertThat(call.getMethod().getName()).isEqualTo("GET");
                assertThat(call.getHeader("CJSCPPUID")).isEqualTo(USER);
            });
            WIREMOCK.verify(getRequestedFor(urlPathEqualTo(PROFILE))
                    .withHeader("Accept", equalTo("application/vnd.usersgroups.logged-in-user-details+json"))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(CORRELATION)));
            WIREMOCK.verify(getRequestedFor(urlPathEqualTo(HEARING_PATH + hearing(1)))
                    .withHeader("Accept", equalTo("application/vnd.hearing.get.hearing+json"))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(CORRELATION)));
            WIREMOCK.verify(getRequestedFor(urlPathEqualTo(UNIT_PATH + COURT))
                    .withHeader("Accept", equalTo("application/vnd.referencedata.query.organisation-unit+json"))
                    .withHeader("CPPCLIENTCORRELATIONID", equalTo(CORRELATION)));
            WIREMOCK.verify(getRequestedFor(urlPathEqualTo(ROTA_PATH))
                    .withQueryParam("bulkResulting", equalTo("true"))
                    .withHeader("Accept", equalTo("application/vnd.referencedata.query.rota-business-types+json")));
            for (final String businessType : List.of("ENF", "ENF_AUTO")) {
                WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING_PATH))
                        .withQueryParam("ouCode", equalTo(OU_CODE))
                        .withQueryParam("businessType", equalTo(businessType))
                        .withQueryParam("startDate", equalTo(DAY)).withQueryParam("endDate", equalTo(DAY))
                        .withQueryParam("allocated", equalTo("true"))
                        .withQueryParam("jurisdictionType", equalTo("MAGISTRATES"))
                        .withQueryParam("useMaxPageSize", equalTo("true"))
                        .withHeader("Accept", equalTo("application/vnd.listing.search.hearings+json"))
                        .withHeader("CPPCLIENTCORRELATIONID", equalTo(CORRELATION)));
            }
        }
    }

    @Nested
    @DisplayName("Replay (FR-003)")
    class Replay {

        @Test
        void five_replays_should_give_one_batch_and_identical_answers_with_no_call() throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();
            final String first = submit(USER, body(bulkId, List.of(hearing(1), hearing(2)), null)).body();
            WIREMOCK.resetRequests();

            for (int i = 0; i < 5; i++) {
                final HttpResponse<String> replay = submit(USER, body(bulkId, List.of(hearing(2), hearing(1)), null));
                assertThat(replay.statusCode()).isEqualTo(202);
                assertThat(json(replay)).isEqualTo(MAPPER.readTree(first));
            }
            assertThat(batchCount()).isOne();
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/(usersgroups|hearing)-query-api/.*/(logged-in-user|hearings/.*)")));
        }

        @Test
        void another_user_or_other_content_should_be_refused_as_reused_and_change_nothing() throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();
            submit(USER, body(bulkId, List.of(hearing(1), hearing(2)), null));

            final HttpResponse<String> otherUser = submit(OTHER_USER, body(bulkId, List.of(hearing(1), hearing(2)), null));
            final HttpResponse<String> removed = submit(USER, body(bulkId, List.of(hearing(1)), null));

            for (final HttpResponse<String> refused : List.of(otherUser, removed)) {
                assertThat(refused.statusCode()).isEqualTo(409);
                assertThat(json(refused).get("code").asString()).isEqualTo("BULK_ID_REUSED");
            }
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing").query(Integer.class).single())
                    .isEqualTo(2);
        }

        @Test
        void an_observer_failing_after_the_take_should_answer_the_stored_202_and_a_resend_replay_it()
                throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();
            observer.breakIt();

            final HttpResponse<String> failed = submit(USER, body(bulkId, List.of(hearing(1), hearing(2)), null));

            assertThat(failed.statusCode()).isEqualTo(202);
            assertThat(json(failed).get("bulkId").asString()).isEqualTo(bulkId.toString());
            assertThat(failed.body()).as("no exception text in the answer")
                    .doesNotContain("synthetic observer failure", "IllegalStateException");
            assertThat(batchCount()).isOne();
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing").query(Integer.class).single())
                    .isEqualTo(2);
            observer.mend();
            WIREMOCK.resetRequests();

            final HttpResponse<String> resent = submit(USER, body(bulkId, List.of(hearing(2), hearing(1)), null));

            assertThat(resent.statusCode()).isEqualTo(202);
            assertThat(json(resent).get("bulkId").asString()).isEqualTo(bulkId.toString());
            assertThat(json(resent).get("takenCount").asInt()).isEqualTo(2);
            assertThat(batchCount()).isOne();
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/(usersgroups|hearing)-query-api/.*/(logged-in-user|hearings/.*)")));
        }
    }

    @Nested
    @DisplayName("A hearing is never in two running batches (User Story 4)")
    class NotTaken {

        @Test
        void a_hearing_in_flight_elsewhere_should_be_not_taken_and_name_its_holder() throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID holder = UUID.randomUUID();
            seedInFlight(holder, hearing(2));
            final UUID bulkId = UUID.randomUUID();

            final HttpResponse<String> response = submit(USER, body(bulkId, List.of(hearing(1), hearing(2)), null));

            assertThat(response.statusCode()).isEqualTo(202);
            assertThat(json(response).get("takenCount").asInt()).isEqualTo(1);
            assertThat(json(response).get("notTakenHearingIds").get(0).asString()).isEqualTo(hearing(2).toString());
            final Map<String, Object> row = jdbcClient.sql("""
                            SELECT status, taken_by_bulk_id::text AS holder, next_attempt_at IS NULL AS not_due,
                                   cardinality(case_ids) AS cases
                            FROM bulk_resulting_hearing WHERE bulk_id = :b AND hearing_id = :h""")
                    .param("b", bulkId).param("h", hearing(2)).query().singleRow();
            assertThat(row).containsEntry("status", "NOT_TAKEN").containsEntry("holder", holder.toString())
                    .containsEntry("not_due", true).containsEntry("cases", 2);
            assertThat(jdbcClient.sql("SELECT not_taken_count FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(Integer.class).single()).isOne();
        }

        @Test
        void every_hearing_in_flight_elsewhere_should_refuse_the_batch_and_replay_the_same_409() throws Exception {
            stubHearing(1);
            seedInFlight(UUID.randomUUID(), hearing(1));
            final UUID bulkId = UUID.randomUUID();

            final HttpResponse<String> refused = submit(USER, body(bulkId, List.of(hearing(1)), null));
            final HttpResponse<String> replay = submit(USER, body(bulkId, List.of(hearing(1)), null));

            assertThat(refused.statusCode()).isEqualTo(409);
            assertThat(json(refused).get("code").asString()).isEqualTo("NO_HEARINGS_TAKEN");
            assertThat(json(refused).get("hearingIds").get(0).asString()).isEqualTo(hearing(1).toString());
            assertThat(replay.statusCode()).isEqualTo(409);
            assertThat(json(replay).get("hearingIds")).isEqualTo(json(refused).get("hearingIds"));
            assertThat(jdbcClient.sql("SELECT status FROM bulk_resulting WHERE bulk_id = :b")
                    .param("b", bulkId).query(String.class).single()).isEqualTo("REFUSED");
        }
    }

    @Nested
    @DisplayName("Refused cleanly, nothing stored (User Story 5)")
    class Refused {

        @Test
        void an_undeclared_property_or_a_repeated_id_or_an_empty_template_should_be_an_invalid_request()
                throws Exception {
            final UUID bulkId = UUID.randomUUID();
            final String undeclared = body(bulkId, List.of(hearing(1)), null).replace("\"bulkId\"",
                    "\"unexpected\": 1, \"bulkId\"");
            final String undeclaredInPrompt = body(bulkId, List.of(hearing(1)), null).replace("\"promptRef\"",
                    "\"unexpected\": 1, \"promptRef\"");
            final String repeated = body(bulkId, List.of(hearing(1), hearing(1)), null);
            final String emptyTemplate = body(bulkId, List.of(hearing(1)), null)
                    .replaceAll("(?s)\"template\": \\[.*]}]", "\"template\": []");

            final String nullChild = body(bulkId, List.of(hearing(1)), null).replace("\"childLineIds\": []",
                    "\"childLineIds\": [null]");
            for (final String json : List.of(undeclared, undeclaredInPrompt, repeated, emptyTemplate, "not json",
                    nullChild)) {
                final HttpResponse<String> response = submit(USER, json);
                assertThat(response.statusCode()).as(json).isEqualTo(400);
                assertThat(json(response).get("code").asString()).isEqualTo("INVALID_REQUEST");
            }
            assertThat(batchCount()).isZero();
        }

        @Test
        void each_request_step_refusal_should_be_reported_once_as_an_invalid_request_with_no_reference()
                throws Exception {
            final UUID bulkId = UUID.randomUUID();
            final String valid = body(bulkId, List.of(hearing(1), hearing(2)), null);
            final List<String> refused = List.of(valid.replace("\"bulkId\"", "\"unexpected\": 1, \"bulkId\""),
                    "not json", valid.replace("\"childLineIds\": []", "\"childLineIds\": [null]"),
                    valid.replaceFirst("\"hearingDate\": \"[^\"]*\",", ""),
                    body(bulkId, List.of(hearing(1), hearing(1)), null));
            for (final String json : refused) {
                observer.forget();

                final HttpResponse<String> response = submit(USER, json);

                assertThat(response.statusCode()).as(json).isEqualTo(400);
                assertThat(observer.told()).as(json).singleElement().satisfies(summary -> {
                    assertThat(summary.outcome()).isEqualTo("INVALID_REQUEST");
                    assertThat(summary.bulkId()).isNull();
                    assertThat(summary.batchRef()).isNull();
                    assertThat(summary.courtCentreId()).isNull();
                });
            }
        }

        @Test
        void more_hearings_than_the_batch_size_should_be_refused_with_no_call() throws Exception {
            final List<UUID> six = List.of(hearing(1), hearing(2), hearing(3), hearing(4), hearing(5), hearing(6));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), six, null));

            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(json(response).get("code").asString()).isEqualTo("BATCH_SIZE_EXCEEDED");
            WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(PROFILE)));
            assertThat(batchCount()).isZero();
        }

        @Test
        void a_non_uuid_user_should_be_unauthenticated() throws Exception {
            final HttpResponse<String> response = submit("not-a-uuid", body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(json(response).get("code").asString()).isEqualTo("UNAUTHENTICATED");
        }

        @Test
        void a_hearing_not_returned_should_be_named_and_nothing_stored() throws Exception {
            stubHearing(1);
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(2))).willReturn(aResponse().withStatus(404)));
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(3))).willReturn(okJson("{}")));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(),
                    List.of(hearing(3), hearing(1), hearing(2)), null));

            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(json(response).get("code").asString()).isEqualTo("HEARING_NOT_FOUND");
            assertThat(json(response).get("hearingIds").valueStream().map(JsonNode::asString).toList())
                    .containsExactly(hearing(3).toString(), hearing(2).toString());
            assertThat(batchCount()).isZero();
        }

        @Test
        void usersgroups_with_no_answer_should_be_authorisation_unavailable_and_a_refusal_dependency_failed()
                throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(aResponse().withStatus(503)));
            final HttpResponse<String> unavailable = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));
            WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(aResponse().withStatus(403)));
            final HttpResponse<String> refused = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));
            WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(okJson("{\"userId\": \"" + USER + "\"}")));
            final HttpResponse<String> incomplete = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));
            WIREMOCK.stubFor(get(urlPathEqualTo(PROFILE)).willReturn(okJson("{\"userId\": \"" + OTHER_USER
                    + "\", \"firstName\": \"Other\", \"lastName\": \"Person\"}")));
            final HttpResponse<String> someoneElse = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(unavailable.statusCode()).isEqualTo(503);
            assertThat(json(unavailable).get("code").asString()).isEqualTo("AUTHORISATION_UNAVAILABLE");
            for (final HttpResponse<String> failed : List.of(refused, incomplete, someoneElse)) {
                assertThat(failed.statusCode()).isEqualTo(502);
                assertThat(json(failed).get("code").asString()).isEqualTo("DEPENDENCY_FAILED");
            }
            assertThat(batchCount()).isZero();
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "{\"hearing\": \"not an object\"}",
            "{\"hearing\": {\"prosecutionCases\": {\"id\": \"x\"}}}",
            "{\"hearing\": {\"prosecutionCases\": [{\"id\": \"cccccccc-0001-4000-8000-000000000001\","
                    + " \"defendants\": {}}]}}",
            "{\"hearing\": {\"prosecutionCases\": [{\"id\": \"cccccccc-0001-4000-8000-000000000001\","
                    + " \"defendants\": [{\"id\": \"dddddddd-0001-4000-8000-000000000001\","
                    + " \"masterDefendantId\": \"not-a-uuid\"}]}]}}"})
        void a_malformed_hearing_answer_should_be_dependency_failed_and_nothing_stored(final String answer)
                throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(1))).willReturn(okJson(answer)));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(response.statusCode()).isEqualTo(502);
            assertThat(json(response).get("code").asString()).isEqualTo("DEPENDENCY_FAILED");
            assertThat(batchCount()).isZero();
        }

        @Test
        void hearing_refusing_the_submitter_should_be_access_denied_and_nothing_stored() throws Exception {
            stubHearing(1);
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(2))).willReturn(aResponse().withStatus(403)));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1),
                    hearing(2)), null));

            assertThat(response.statusCode()).isEqualTo(403);
            assertThat(json(response).get("code").asString()).isEqualTo("DEPENDENCY_ACCESS_DENIED");
            assertThat(batchCount()).isZero();
        }
    }

    @Nested
    @DisplayName("Only hearings of this court, this date and a bulk session are taken (User Story 2)")
    class CourtConsistency {

        private List<String> named(final HttpResponse<String> response) {
            return json(response).get(HEARING_IDS).valueStream().map(JsonNode::asString).toList();
        }

        private void assertRefused(final HttpResponse<String> response, final int status, final String code) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
            assertThat(json(response).get(CODE).asString()).isEqualTo(code);
            assertThat(batchCount()).isZero();
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing").query(Integer.class).single())
                    .isZero();
        }

        @Test
        void a_hearing_at_another_court_should_be_named_and_nothing_stored() throws Exception {
            stubHearing(1);
            stubHearing(2, OTHER_COURT, DAY);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1), hearing(2)),
                    null));

            assertRefused(response, 400, "HEARING_NOT_AT_COURT");
            assertThat(named(response)).containsExactly(hearing(2).toString());
            WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(LISTING_PATH)));
        }

        @Test
        void a_hearing_with_no_hearing_day_on_the_date_should_be_named_and_nothing_stored() throws Exception {
            stubHearing(1, COURT, "2026-12-02");
            stubHearing(2);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1), hearing(2)),
                    null));

            assertRefused(response, 400, "HEARING_NOT_ON_DATE");
            assertThat(named(response)).containsExactly(hearing(1).toString());
        }

        @Test
        void a_future_date_the_hearing_does_not_sit_on_should_be_not_on_date_and_never_a_date_refusal()
                throws Exception {
            stubHearing(1);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null,
                    "2027-12-01"));

            assertRefused(response, 400, "HEARING_NOT_ON_DATE");
            assertThat(named(response)).containsExactly(hearing(1).toString());
        }

        @Test
        void one_hearing_not_found_and_another_at_another_court_should_name_only_the_first() throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(1))).willReturn(aResponse().withStatus(404)));
            stubHearing(2, OTHER_COURT, DAY);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(2), hearing(1)),
                    null));

            assertRefused(response, 400, "HEARING_NOT_FOUND");
            assertThat(named(response)).containsExactly(hearing(1).toString());
        }

        @Test
        void a_court_centre_reference_data_answers_404_for_should_be_court_not_found_with_no_hearing_read()
                throws Exception {
            assertCourtNotFound(aResponse().withStatus(404));
        }

        @Test
        void a_court_centre_with_no_ou_code_should_be_court_not_found_with_no_hearing_read() throws Exception {
            assertCourtNotFound(okJson("{\"id\": \"" + COURT + "\"}"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "   ", "null"})
        void a_court_centre_answer_with_no_body_a_blank_body_or_json_null_should_be_502_not_court_not_found(
                final String body) throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(UNIT_PATH + COURT)).atPriority(1).willReturn(aResponse()
                    .withStatus(200).withHeader("Content-Type", "application/json").withBody(body)));
            stubHearing(1);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertRefused(response, 502, "DEPENDENCY_FAILED");
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching(HEARING_PATH + ".*")));
        }

        private void assertCourtNotFound(final ResponseDefinitionBuilder answer) throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(UNIT_PATH + COURT)).atPriority(1).willReturn(answer));
            stubHearing(1);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertRefused(response, 400, "COURT_NOT_FOUND");
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching(HEARING_PATH + ".*")));
            WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(LISTING_PATH)));
        }

        @Test
        void a_hearing_listed_only_in_a_session_of_no_bulk_type_should_be_named_and_nothing_stored()
                throws Exception {
            stubHearing(1);
            stubHearing(2);
            stubListing(OU_CODE, DAY, "ENF", 1, List.of(hearing(1)));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(2), hearing(1)),
                    null));

            assertRefused(response, 400, "HEARING_NOT_BULK_BUSINESS_TYPE");
            assertThat(named(response)).containsExactly(hearing(2).toString());
        }

        @Test
        void a_session_changed_since_the_search_should_be_caught_by_listing_read_fresh() throws Exception {
            // The local stack's court B99ZZ99 lists hearing ...0001 in an ENF session on the day.
            final UUID listed = UUID.fromString("33333333-3333-4333-8333-000000000001");
            final HttpResponse<String> search = http.send(HttpRequest.newBuilder(URI.create(baseUrl(port)
                            + "/bulkresulting/hearings?ouCode=B99ZZ99&hearingDate=" + DAY))
                    .header("CJSCPPUID", USER).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(search.statusCode()).as(search.body()).isEqualTo(200);
            assertThat(search.body()).as("the search primed its candidate cache with the hearing")
                    .contains(listed.toString());
            stubCourt(COURT, "B99ZZ99");
            WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + listed)).willReturn(okJson("""
                    {"hearing": {"id": "%s", "courtCentre": {"id": "%s"},
                      "hearingDays": [{"sittingDay": "%sT10:00:00.000Z"}], "prosecutionCases": []}}"""
                    .formatted(listed, COURT, DAY))));
            // Its session is now of a business type that is not bulk: neither bulk type lists it.
            stubListing("B99ZZ99", DAY, "ENF", 1, List.of());
            stubListing("B99ZZ99", DAY, "ENF_AUTO", 1, List.of());
            WIREMOCK.resetRequests();

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(listed), null));

            assertRefused(response, 400, "HEARING_NOT_BULK_BUSINESS_TYPE");
            assertThat(named(response)).containsExactly(listed.toString());
            WIREMOCK.verify(2, getRequestedFor(urlPathEqualTo(LISTING_PATH)).withQueryParam("ouCode",
                    equalTo("B99ZZ99")));
        }

        @ParameterizedTest(name = "pageCount {0}, results {1}: {2} {3}")
        @CsvSource({"2, 2, 422, TOO_MANY_RESULTS", "1, 4000, 400, HEARING_NOT_BULK_BUSINESS_TYPE",
            "1, 7, 400, HEARING_NOT_BULK_BUSINESS_TYPE"})
        void listing_missing_a_requested_hearing_should_be_refused_by_its_page_count_alone(final int pageCount,
                final int results, final int status, final String code) throws Exception {
            stubHearing(1);
            stubHearing(2);
            stubListing(OU_CODE, DAY, "ENF", pageCount, results, List.of(hearing(1), hearing(3)));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1), hearing(2)),
                    null));

            assertRefused(response, status, code);
        }

        @Test
        void a_submitter_with_no_placement_at_the_court_should_be_accepted_with_no_placement_read() throws Exception {
            stubHearing(1);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(ACCEPTED);
            assertThat(WIREMOCK.findAll(anyRequestedFor(anyUrl()))).extracting(LoggedRequest::getUrl)
                    .allSatisfy(url -> assertThat(url).matches("(" + PERMISSIONS + "|" + PROFILE + "|" + UNIT_PATH
                            + COURT + "|" + ROTA_PATH + "\\?.*|" + HEARING_PATH + hearing(1) + "|" + LISTING_PATH
                            + "\\?.*|" + DEFINITIONS_PATH + "\\?.*|" + NOTEPAD_PATH + "\\?.*)"));
        }

        @Test
        void a_type_newly_marked_bulk_should_admit_hearings_in_its_sessions_with_no_release() throws Exception {
            stubHearing(1);
            stubListing(OU_CODE, DAY, "ENF", 1, List.of());
            stubListing(OU_CODE, DAY, "ENF_NEW", 1, List.of(hearing(1)));
            final HttpResponse<String> before = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));
            assertRefused(before, 400, "HEARING_NOT_BULK_BUSINESS_TYPE");

            gained.gain("ENF_NEW");
            final HttpResponse<String> after = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(after.statusCode()).as(after.body()).isEqualTo(ACCEPTED);
            WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(LISTING_PATH)).withQueryParam("businessType",
                    equalTo("ENF_NEW")));
        }

        @ParameterizedTest(name = "{0} answering {1}: {2} {3}")
        @CsvSource({
            "organisation unit, 403, 403, DEPENDENCY_ACCESS_DENIED",
            "organisation unit, 503, 503, DEPENDENCY_UNAVAILABLE",
            "organisation unit, 500, 502, DEPENDENCY_FAILED",
            "rota business types, 403, 403, DEPENDENCY_ACCESS_DENIED",
            "rota business types, 503, 503, DEPENDENCY_UNAVAILABLE",
            "rota business types, 500, 502, DEPENDENCY_FAILED",
            "listing, 403, 403, DEPENDENCY_ACCESS_DENIED",
            "listing, 503, 503, DEPENDENCY_UNAVAILABLE",
            "listing, 500, 502, DEPENDENCY_FAILED"})
        void a_dependency_refusing_not_answering_or_failing_should_be_mapped_and_nothing_stored(
                final String dependency, final int answer, final int status, final String code) throws Exception {
            stubHearing(1);
            final String path = switch (dependency) {
                case "organisation unit" -> UNIT_PATH + COURT;
                case "rota business types" -> ROTA_PATH;
                default -> LISTING_PATH;
            };
            WIREMOCK.stubFor(get(urlPathEqualTo(path)).atPriority(1).willReturn(aResponse().withStatus(answer)));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertRefused(response, status, code);
        }

        @Test
        void no_type_marked_bulk_should_be_dependency_failed_and_nothing_stored() throws Exception {
            stubHearing(1);
            WIREMOCK.stubFor(get(urlPathEqualTo(ROTA_PATH)).atPriority(1).willReturn(okJson("""
                    {"rotaBusinessTypes": [{"typeCode": "ENF", "bulkResulting": false}]}""")));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertRefused(response, 502, "DEPENDENCY_FAILED");
            WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(LISTING_PATH)));
        }
    }

    @Nested
    @DisplayName("The template's reference data reads failing (FR-029, FR-030): mapped, nothing stored")
    class TemplateReadFailures {

        private static final String DOWNSTREAM = "downstream-detail-not-for-callers";

        private ResponseDefinitionBuilder answer(final String answer) {
            return switch (answer) {
                case "reset" -> aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER);
                case "unreadable" -> okJson("{\"" + DOWNSTREAM + "\": ");
                default -> aResponse().withStatus(Integer.parseInt(answer)).withHeader("Content-Type", "application/json")
                        .withBody("{\"error\": \"" + DOWNSTREAM + "\"}");
            };
        }

        @ParameterizedTest(name = "{0} answering {1}: {2} {3}")
        @CsvSource({
            "result definitions, 401, 403, DEPENDENCY_ACCESS_DENIED",
            "result definitions, 403, 403, DEPENDENCY_ACCESS_DENIED",
            "result definitions, 408, 503, DEPENDENCY_UNAVAILABLE",
            "result definitions, 429, 503, DEPENDENCY_UNAVAILABLE",
            "result definitions, 503, 503, DEPENDENCY_UNAVAILABLE",
            "result definitions, 504, 503, DEPENDENCY_UNAVAILABLE",
            "result definitions, reset, 503, DEPENDENCY_UNAVAILABLE",
            "result definitions, 400, 502, DEPENDENCY_FAILED",
            "result definitions, 500, 502, DEPENDENCY_FAILED",
            "result definitions, unreadable, 502, DEPENDENCY_FAILED",
            "notepad, 401, 403, DEPENDENCY_ACCESS_DENIED",
            "notepad, 403, 403, DEPENDENCY_ACCESS_DENIED",
            "notepad, 408, 503, DEPENDENCY_UNAVAILABLE",
            "notepad, 429, 503, DEPENDENCY_UNAVAILABLE",
            "notepad, 503, 503, DEPENDENCY_UNAVAILABLE",
            "notepad, 504, 503, DEPENDENCY_UNAVAILABLE",
            "notepad, reset, 503, DEPENDENCY_UNAVAILABLE",
            "notepad, 400, 502, DEPENDENCY_FAILED",
            "notepad, 500, 502, DEPENDENCY_FAILED",
            "notepad, unreadable, 502, DEPENDENCY_FAILED"})
        void a_template_read_refusing_not_answering_or_failing_should_be_mapped_and_nothing_stored(
                final String read, final String answer, final int status, final String code) throws Exception {
            stubHearing(1);
            WIREMOCK.stubFor(get(urlPathEqualTo("notepad".equals(read) ? NOTEPAD_PATH : DEFINITIONS_PATH)).atPriority(1)
                    .willReturn(answer(answer)));

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
            final JsonNode problem = json(response);
            assertThat(problem.get(CODE).asString()).isEqualTo(code);
            assertThat(problem.get("status").asInt()).isEqualTo(status);
            assertThat(response.body()).doesNotContain(DOWNSTREAM);
            assertThat(batchCount()).isZero();
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing").query(Integer.class).single())
                    .isZero();
            assertThat(WIREMOCK.findAll(anyRequestedFor(anyUrl()))).allSatisfy(request ->
                    assertThat(request.getMethod().getName()).isEqualTo("GET"));
        }
    }

    @Nested
    @DisplayName("Concurrent submits (User Story 4, FR-003, FR-020)")
    class Concurrent {

        @Test
        void overlapping_submits_should_take_each_hearing_exactly_once() throws Exception {
            final List<UUID> ids = List.of(hearing(1), hearing(2), hearing(3), hearing(4), hearing(5));
            for (int n = 1; n <= 5; n++) {
                stubHearing(n);
            }
            final List<UUID> bulkIds = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

            final List<HttpResponse<String>> responses = parallel(bulkIds.stream()
                    .map(bulkId -> body(bulkId, ids, null)).toList(), USER);

            int taken = 0;
            for (final HttpResponse<String> response : responses) {
                assertThat(response.statusCode()).isIn(202, 409);
                if (response.statusCode() == ACCEPTED) {
                    taken += json(response).get("takenCount").asInt();
                }
            }
            assertThat(taken).isEqualTo(5);
            assertThat(jdbcClient.sql("SELECT count(DISTINCT hearing_id) FROM bulk_resulting_hearing WHERE status = "
                    + "'PENDING'").query(Integer.class).single()).isEqualTo(5);
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing WHERE status = 'PENDING'")
                    .query(Integer.class).single()).isEqualTo(5);
            assertThat(jdbcClient.sql("SELECT count(*) FROM bulk_resulting_hearing").query(Integer.class).single())
                    .isEqualTo(15);
        }

        @Test
        void concurrent_submits_with_one_bulk_id_should_make_one_batch() throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();
            final String same = body(bulkId, List.of(hearing(1), hearing(2)), null);
            final String other = body(bulkId, List.of(hearing(1)), null);

            final List<HttpResponse<String>> responses = parallel(List.of(same, same, other), USER);

            assertThat(batchCount()).isOne();
            final List<Integer> statuses = responses.stream().map(HttpResponse::statusCode).toList();
            assertThat(statuses).allMatch(status -> status == 202 || status == 409);
            assertThat(responses.stream().filter(response -> response.statusCode() == 409)
                    .map(response -> json(response).get("code").asString())).allMatch("BULK_ID_REUSED"::equals);
            assertThat(responses.stream().filter(response -> response.statusCode() == 202).map(BatchSubmitIT::json)
                    .distinct()).hasSize(1);
        }

        private List<HttpResponse<String>> parallel(final List<String> bodies, final String user) throws Exception {
            try (java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors
                    .newVirtualThreadPerTaskExecutor()) {
                final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
                final List<java.util.concurrent.Future<HttpResponse<String>>> futures = bodies.stream()
                        .map(json -> executor.submit(() -> {
                            start.await();
                            return submit(user, json);
                        })).toList();
                start.countDown();
                final List<HttpResponse<String>> responses = new java.util.ArrayList<>();
                for (final java.util.concurrent.Future<HttpResponse<String>> future : futures) {
                    responses.add(future.get());
                }
                return responses;
            }
        }
    }

    @Test
    void submit_should_log_no_user_id_name_prompt_value_or_correlation_id() {
        stubHearing(1);
        WIREMOCK.stubFor(get(urlPathEqualTo(HEARING_PATH + hearing(2))).willReturn(aResponse().withStatus(404)));

        final List<String> lines = CapturedLogs.during(() -> {
            submitQuietly(body(UUID.randomUUID(), List.of(hearing(1)), "IN_PERSON"));
            submitQuietly(body(UUID.randomUUID(), List.of(hearing(2)), null));
            return null;
        });

        assertThat(lines).isNotEmpty().noneMatch(line -> line.contains(USER) || line.contains("Ada")
                || line.contains("Clerk") || line.contains("synthetic value") || line.contains(CORRELATION)
                || line.contains("Logged"));
    }

    private void submitQuietly(final String json) {
        try {
            submit(USER, json);
        } catch (final IOException | InterruptedException failed) {
            throw new IllegalStateException(failed);
        }
    }

    @Nested
    @DisplayName("Submit needs the Bulk resulting for Enforcement permission (FR-036a)")
    class Permission {

        @Test
        void a_caller_without_the_permission_should_be_refused_403_with_no_call_and_nothing_stored()
                throws Exception {
            grantSubmitPermission(false);
            stubHearing(1);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(response.statusCode()).isEqualTo(403);
            assertThat(batchCount()).isZero();
            WIREMOCK.verify(0, getRequestedFor(urlPathMatching("/(usersgroups|hearing)-query-api/.*/(logged-in-user|hearings/.*)")));
        }

        @Test
        void a_permissions_read_with_no_answer_should_be_refused_403_by_the_filter() throws Exception {
            WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(aResponse().withStatus(503)));
            stubHearing(1);

            final HttpResponse<String> response = submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null));

            assertThat(response.statusCode()).isEqualTo(403);
            assertThat(batchCount()).isZero();
            WIREMOCK.verify(0, getRequestedFor(urlPathEqualTo(PROFILE)));
        }
    }

    @Nested
    @DisplayName("Trace and metric data record the route template, never the raw URI (FR-033a, SC-007)")
    class TraceData {

        @Test
        void a_batch_read_should_record_its_route_template_and_never_the_bulk_id() throws Exception {
            stubHearing(1);
            stubHearing(2);
            final UUID bulkId = UUID.randomUUID();
            assertThat(submit(USER, body(bulkId, List.of(hearing(1), hearing(2)), null)).statusCode())
                    .isEqualTo(ACCEPTED);
            requests.forget();

            final HttpResponse<String> read = http.send(HttpRequest.newBuilder(URI.create(baseUrl(port)
                            + "/bulkresulting/batches/" + bulkId))
                    .header("CJSCPPUID", USER)
                    .GET()
                    .build(), HttpResponse.BodyHandlers.ofString());

            assertThat(read.statusCode()).isEqualTo(200);
            final StoppedRequest observed = requests.awaitOne("GET");
            assertThat(observed.keyValues().values()).noneMatch(value -> value.contains(bulkId.toString()));
            assertThat(observed.contextualName()).doesNotContain(bulkId.toString());
            assertThat(observed.keyValues()).containsEntry("http.url", "/batches/{bulkId}")
                    .containsEntry("uri", "/batches/{bulkId}").containsEntry("status", "200");
        }

        @Test
        void a_submit_should_still_record_its_method_status_and_route() throws Exception {
            stubHearing(1);
            requests.forget();

            assertThat(submit(USER, body(UUID.randomUUID(), List.of(hearing(1)), null)).statusCode())
                    .isEqualTo(ACCEPTED);

            assertThat(requests.awaitOne("POST").keyValues()).containsEntry("method", "POST")
                    .containsEntry("status", "202").containsEntry("uri", "/batches").containsEntry("http.url", "/batches");
        }
    }
}
