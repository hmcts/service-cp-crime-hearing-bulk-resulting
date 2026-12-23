package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.batch.JdbcBatchStore;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchStoreUnavailableException;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;

/**
 * The batch reads' bounds and the stored template's short codes (003 plan, Batch reads; dev team decisions,
 * 22 Dec 2026): {@code GET /batches/{bulkId}} and {@code GET /batches?court&amp;days} run under a
 * {@code statement_timeout} and an {@code idle_in_transaction_session_timeout}
 * ({@code bulkresulting.submit.reads.*}), so a read held up by a lock answers 503
 * {@code DEPENDENCY_UNAVAILABLE} within the bound instead of holding a pooled connection; a stored
 * template line with no short code string, or a stored template that is not an array, is data the
 * contract does not define: the read answers 503 {@code BATCH_DATA_CORRUPTED} naming the line and the
 * batch reference, never a 500 and never a short code list with the line left out. Every fixture is
 * synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bulkresulting.submit.reads.statement-timeout=" + BatchReadBoundsIT.BOUND_MILLIS + "ms",
            "bulkresulting.submit.reads.idle-timeout=" + BatchReadBoundsIT.BOUND_MILLIS + "ms"})
class BatchReadBoundsIT {

    /** The reads' bounds in this suite. */
    static final int BOUND_MILLIS = 500;
    private static final long WAIT_SECONDS = 4;
    private static final String USER = "77777777-7777-4777-8777-777777777777";
    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BULK = UUID.fromString("b2000000-0000-4000-8000-000000000001");
    private static final UUID NO_SHORT_CODE = UUID.fromString("b2000000-0000-4000-8000-000000000002");
    private static final UUID HEARING = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final String TEMPLATE = """
            [{"lineId": "44444444-4444-4444-8444-444444444441", "childLineIds": [], "shortCode": "WDN",
              "prompts": []}]""";
    private static final UUID REFERENCE = UUID.fromString("f2000000-0000-4000-8000-000000000009");
    private static final String CORRUPTED = "The stored batch is corrupted and cannot be read: ";
    private static final String CONTACT = ". Contact support with batch reference ";
    private static final String WDN_LINE = """
            {"lineId": "44444444-4444-4444-8444-444444444441", "childLineIds": [], "shortCode": "WDN",
             "prompts": []}""";
    private static final String TEXT_LINE = """
            {"lineId": "44444444-4444-4444-8444-444444444444", "childLineIds": [], "shortCode": "TEXT",
             "prompts": []}""";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer USERSGROUPS = new WireMockServer(wireMockOptions());

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startWireMock() {
        USERSGROUPS.start();
    }

    @AfterAll
    static void stopWireMock() {
        USERSGROUPS.stop();
    }

    @DynamicPropertySource
    static void properties(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("authz.http.identity-url-template", () -> baseUrl(USERSGROUPS) + PERMISSIONS);
    }

    @BeforeEach
    void seed() {
        USERSGROUPS.resetAll();
        USERSGROUPS.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(okJson("""
                {"groups": [], "switchableRoles": [], "permissions": [{"permissionId":
                  "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", "object": "Bulk resulting for Enforcement",
                  "action": "Home page link"}]}""")));
        jdbcClient.sql("DELETE FROM bulk_resulting_hearing").update();
        jdbcClient.sql("DELETE FROM bulk_resulting").update();
        batch(BULK, TEMPLATE, null);
    }

    private void batch(final UUID bulkId, final String template, final UUID batchRef) {
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting (bulk_id, created_by, request_hash, court_centre_id, hearing_day,
                                                    hearing_date, template, template_validation_mode, status,
                                                    hearing_count, batch_ref)
                        VALUES (:b, :u, 'hash', :court, DATE '2026-12-01', DATE '2026-12-01',
                                CAST(:template AS jsonb), 'off', 'IN_PROGRESS', 1, :ref)""")
                .param("b", bulkId).param("u", UUID.fromString(USER)).param("court", COURT)
                .param("template", template).param("ref", batchRef).update();
        jdbcClient.sql("""
                        INSERT INTO bulk_resulting_hearing (bulk_id, hearing_id, status)
                        VALUES (:b, :h, 'SUCCESS')""")
                .param("b", bulkId).param("h", HEARING).update();
    }

    @Test
    @DisplayName("A stored batch whose template lines all carry a short code reads them in template order")
    void a_stored_template_should_read_its_short_codes_in_order() throws Exception {
        batch(NO_SHORT_CODE, "[" + WDN_LINE + ", " + TEXT_LINE + "]", REFERENCE);

        final HttpResponse<String> response = read("/batches/" + NO_SHORT_CODE);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(MAPPER.readTree(response.body()).get("resultShortCodes").valueStream().map(JsonNode::asString))
                .containsExactly("WDN", "TEXT");
    }

    @ParameterizedTest(name = "{0}")
    @DisplayName("A stored template line with no short code string is 503 BATCH_DATA_CORRUPTED naming it, never left out")
    @ValueSource(strings = {
        "{\"lineId\": \"44444444-4444-4444-8444-444444444442\", \"childLineIds\": [], \"prompts\": []}",
        "{\"lineId\": \"44444444-4444-4444-8444-444444444442\", \"shortCode\": null, \"prompts\": []}",
        "{\"lineId\": \"44444444-4444-4444-8444-444444444442\", \"shortCode\": 5, \"prompts\": []}",
        "\"WDN\""})
    void a_stored_line_with_no_short_code_should_be_503_batch_data_corrupted(final String line) throws Exception {
        batch(NO_SHORT_CODE, "[" + WDN_LINE + ", " + line + ", " + TEXT_LINE + "]", REFERENCE);

        assertCorrupted(NO_SHORT_CODE, "bulk_resulting.template line at index 1 has no shortCode");
    }

    @ParameterizedTest(name = "{0}")
    @DisplayName("A stored template that is not an array is 503 BATCH_DATA_CORRUPTED, never a store failure")
    @ValueSource(strings = {"{\"lines\": []}", "\"WDN\"", "null"})
    void a_stored_template_that_is_not_an_array_should_be_503_batch_data_corrupted(final String template)
            throws Exception {
        batch(NO_SHORT_CODE, template, REFERENCE);

        assertCorrupted(NO_SHORT_CODE, "bulk_resulting.template is not an array of template lines");
    }

    /**
     * Reads the batch: 503 {@code BATCH_DATA_CORRUPTED} whose detail gives the reason and the batch
     * reference, never the {@code bulkId}, and an ERROR line naming the reference and the column.
     */
    private void assertCorrupted(final UUID bulkId, final String reason) throws Exception {
        final HttpResponse<String> response;
        final List<ILoggingEvent> events;
        try (CapturedLogs.Capture capture = CapturedLogs.capture()) {
            response = read("/batches/" + bulkId);
            events = capture.quietEvents();
        }

        assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
        final JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo("BATCH_DATA_CORRUPTED");
        assertThat(body.get("detail").asString()).isEqualTo(CORRUPTED + reason + CONTACT + REFERENCE);
        assertThat(response.body()).doesNotContain(bulkId.toString());
        assertThat(events).filteredOn(event -> event.getLevel() == Level.ERROR)
                .extracting(ILoggingEvent::getFormattedMessage)
                .anySatisfy(logged -> assertThat(logged).contains(REFERENCE.toString())
                        .contains("bulk_resulting.template"));
    }

    @Test
    @DisplayName("A batch read held up past its statement_timeout answers 503 within the bound")
    void a_batch_read_held_up_by_a_lock_should_answer_503_within_the_bound() throws Exception {
        assertReadHeldUpAnswers503("/batches/" + BULK);
    }

    @Test
    @DisplayName("A batches-at-court read held up past its statement_timeout answers 503 within the bound")
    void a_court_read_held_up_by_a_lock_should_answer_503_within_the_bound() throws Exception {
        assertReadHeldUpAnswers503("/batches?court=" + COURT);
    }

    @Test
    @DisplayName("A batch read left idle in its transaction past the bound is ended, and answers 503")
    void a_batch_read_left_idle_in_its_transaction_should_be_ended_and_be_unavailable() {
        final AtomicBoolean idleOnce = new AtomicBoolean(true);
        final JdbcBatchStore store = new JdbcBatchStore(jdbcClient, new TransactionTemplate(transactionManager),
                new JdbcBatchStore.Timeouts("2s", "5s", "5s"),
                new JdbcBatchStore.ReadTimeouts("5s", BOUND_MILLIS + "ms"), new JdbcBatchStore.Hooks() {
                    @Override
                    public void beforeRows() {
                        if (idleOnce.getAndSet(false)) {
                            pause(Duration.ofMillis(BOUND_MILLIS * 3L));
                        }
                    }
                });

        assertThatThrownBy(() -> store.batch(BULK)).isInstanceOf(BatchStoreUnavailableException.class);
        assertThat(store.batch(BULK)).as("a fresh connection reads the batch").isPresent();
    }

    /**
     * Holds an ACCESS EXCLUSIVE lock on the batch table on a connection of its own, as a migration
     * would, and reads: the read must answer 503 well before the lock is let go. Should it not answer
     * in time, the lock is let go and the read's answer is judged all the same.
     */
    private void assertReadHeldUpAnswers503(final String path) throws Exception {
        final HttpResponse<String> response;
        final long started = System.nanoTime();
        try (Connection holder = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            holder.setAutoCommit(false);
            try (Statement lock = holder.createStatement()) {
                lock.execute("LOCK TABLE bulk_resulting IN ACCESS EXCLUSIVE MODE");
            }
            final CompletableFuture<HttpResponse<String>> pending = http.sendAsync(request(path),
                    HttpResponse.BodyHandlers.ofString());
            response = answerOrLetGo(pending, holder);
        }
        final Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
        assertThat(MAPPER.readTree(response.body()).get("code").asString()).isEqualTo("DEPENDENCY_UNAVAILABLE");
        assertThat(elapsed).isLessThan(Duration.ofSeconds(WAIT_SECONDS));
    }

    private static HttpResponse<String> answerOrLetGo(final CompletableFuture<HttpResponse<String>> pending,
                                                      final Connection holder) throws Exception {
        try {
            return pending.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (final TimeoutException unbounded) {
            holder.rollback();
            return pending.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } finally {
            rollbackQuietly(holder);
        }
    }

    private static void rollbackQuietly(final Connection holder) throws SQLException {
        if (!holder.isClosed()) {
            holder.rollback();
        }
    }

    private HttpRequest request(final String path) {
        return HttpRequest.newBuilder(URI.create(baseUrl(port) + "/bulkresulting" + path))
                .header("CJSCPPUID", USER).GET().build();
    }

    private HttpResponse<String> read(final String path) throws Exception {
        return http.send(request(path), HttpResponse.BodyHandlers.ofString());
    }

    private static void pause(final Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
