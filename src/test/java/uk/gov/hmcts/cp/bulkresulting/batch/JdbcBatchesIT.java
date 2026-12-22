package uk.gov.hmcts.cp.bulkresulting.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.cp.ShareBody;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CourtClerk;
import uk.gov.hmcts.cp.bulkresulting.pipeline.HearingRowRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareBatch;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareCommand;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ShareLineBuilder;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.submit.NewBatch;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.Submission;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfile;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;
import uk.gov.hmcts.cp.bulkresulting.support.PipelineRows;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

/**
 * The share's read of its batch against a real, Flyway-migrated Postgres (T031): what 003's
 * {@link JdbcBatchStore} writes is read back unchanged, each golden file's stored template gives the
 * golden share body, and a missing clerk or a stored value of the wrong type is a store fault. All
 * values are synthetic.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class JdbcBatchesIT {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final UUID BULK = PipelineFixtures.BULK;
    private static final CourtClerk CLERK = new CourtClerk(PipelineRows.USER, "Synthetic", "Clerk");
    private static final LocalDate ORDERED = LocalDate.of(2026, 12, 1);
    private static final LocalDate SHARED = LocalDate.of(2026, 12, 2);
    private static final String WELL_FORMED_LINE = """
            {"lineId": "10000000-0000-4000-8000-000000000001", "childLineIds": [], "shortCode": "WDN",
             "prompts": []}""";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private JdbcBatches batches;

    @BeforeEach
    void emptyStore() {
        PipelineRows.clear(jdbcClient);
        batches = new JdbcBatches(jdbcClient);
    }

    private void seed(final String template, final String clerk) {
        PipelineRows.batch(jdbcClient, "IN_PERSON");
        jdbcClient.sql("UPDATE bulk_resulting SET template = CAST(:t AS jsonb), court_clerk = CAST(:c AS jsonb)"
                        + " WHERE bulk_id = :b")
                .param("t", template).param("c", clerk).param("b", BULK).update();
    }

    @Test
    @DisplayName("What 003's store writes is read back unchanged: every field, prompts, links and order")
    void a_batch_written_by_the_submit_should_be_read_back_unchanged() {
        final UUID parent = UUID.fromString("10000000-0000-4000-8000-000000000001");
        final UUID child = UUID.fromString("10000000-0000-4000-8000-000000000002");
        final List<TemplateLine> template = List.of(
                new TemplateLine(parent, List.of(child), UUID.fromString("20000000-0000-4000-8000-000000000001"),
                        "BWTD", "Synthetic warrant", ResultLevel.DEFENDANT, "I", false,
                        UUID.fromString("20000000-0000-4000-8000-000000000009"),
                        List.of(new TemplatePrompt(UUID.fromString("30000000-0000-4000-8000-000000000001"),
                                "dateToAttend", "Date to attend", "2027-01-15", "Synthetic Welsh"),
                                new TemplatePrompt(null, "note", null, null, null))),
                new TemplateLine(child, List.of(), null, "BAILC", null, null, null, true, null, List.of()));
        final Submission submission = new Submission(BULK, UUID.fromString("11111111-1111-4111-8111-111111111111"),
                ORDERED, List.of(PipelineFixtures.HEARING), template, AttendanceType.IN_PERSON);
        final JdbcBatchStore store = new JdbcBatchStore(jdbcClient, new TransactionTemplate(transactionManager),
                new JdbcBatchStore.Timeouts("2s", "5s", "5s"));
        store.take(new NewBatch(submission, PipelineRows.USER, "hash",
                new SubmitterProfile(CLERK.userId(), CLERK.firstName(), CLERK.lastName()),
                TemplateValidationMode.ENFORCE, null, Map.of()));

        assertThat(batches.shareBatch(BULK)).isEqualTo(new ShareBatch(template, CLERK));
    }

    @Test
    @DisplayName("003's replay read gives back the telemetry reference kept with the batch, or none (FR-033a)")
    void the_replay_read_should_give_back_the_reference_kept_with_the_batch() {
        final JdbcBatchStore store = new JdbcBatchStore(jdbcClient, new TransactionTemplate(transactionManager),
                new JdbcBatchStore.Timeouts("2s", "5s", "5s"));
        final UUID withheld = PipelineRows.USER;
        final UUID kept = UUID.fromString("40000000-0000-4000-8000-000000000001");
        final UUID plain = UUID.fromString("40000000-0000-4000-8000-000000000002");
        final SubmitterProfile clerk = new SubmitterProfile(CLERK.userId(), CLERK.firstName(), CLERK.lastName());
        store.take(new NewBatch(new Submission(withheld, UUID.fromString("11111111-1111-4111-8111-111111111111"),
                ORDERED, List.of(UUID.fromString("50000000-0000-4000-8000-000000000001")), List.of(),
                AttendanceType.IN_PERSON), PipelineRows.USER, "hash", clerk, TemplateValidationMode.ENFORCE, kept,
                Map.of()));
        store.take(new NewBatch(new Submission(plain, UUID.fromString("11111111-1111-4111-8111-111111111111"),
                ORDERED, List.of(UUID.fromString("50000000-0000-4000-8000-000000000002")), List.of(),
                AttendanceType.IN_PERSON), PipelineRows.USER, "hash", clerk, TemplateValidationMode.ENFORCE, null,
                Map.of()));

        assertThat(store.find(withheld)).hasValueSatisfying(batch -> assertThat(batch.batchRef()).isEqualTo(kept));
        assertThat(store.find(plain)).hasValueSatisfying(batch -> assertThat(batch.batchRef()).isNull());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"WDN", "NBWT", "BWTD", "BWTU", "TEXT", "ACNOTE"})
    @DisplayName("Each golden file's stored template, read through the store, gives its golden share body")
    void a_golden_stored_template_should_give_the_golden_share_body(final String code) throws IOException {
        final JsonNode golden;
        try (InputStream in = JdbcBatchesIT.class.getResourceAsStream("/share/" + code + ".json")) {
            assertThat(in).as("golden file for %s", code).isNotNull();
            golden = MAPPER.readTree(in);
        }
        seed(MAPPER.writeValueAsString(golden.path("template")), PipelineRows.CLERK);
        final ReadTargets targets = new ReadTargets(List.of(new ReadTargets.CaseTargets(
                UUID.fromString("c0000000-0000-4000-8000-000000000001"),
                List.of(new ReadTargets.DefendantTargets(UUID.fromString("d0000000-0000-4000-8000-000000000001"),
                        UUID.fromString("d1000000-0000-4000-8000-000000000001"),
                        List.of(UUID.fromString("f0000000-0000-4000-8000-000000000001")))))));

        final ShareBatch batch = batches.shareBatch(BULK);
        final String body = ShareBody.json(new ShareCommand(batch.clerk().userId(), "corr", PipelineFixtures.HEARING,
                ORDERED, 1, batch.clerk(), ShareLineBuilder.lines(new HearingRowRef(BULK, PipelineFixtures.HEARING),
                        targets, batch.template(), ORDERED, SHARED, batch.clerk())));

        assertThat(MAPPER.readTree(body)).isEqualTo(golden.path("body"));
    }

    @Test
    @DisplayName("A stored line with no level and no ancillary flag is read with both absent, and sent without them")
    void a_line_with_no_level_or_flag_should_be_read_as_absent_and_left_out_of_the_body() {
        seed("""
                [{"lineId": "10000000-0000-4000-8000-000000000001", "childLineIds": [], "shortCode": "WDN",
                  "nonStandaloneAncillaryResult": null, "prompts": []}]""", PipelineRows.CLERK);

        final ShareBatch batch = batches.shareBatch(BULK);
        final JsonNode line = MAPPER.readTree(ShareBody.json(new ShareCommand(CLERK.userId(), "corr",
                PipelineFixtures.HEARING, ORDERED, 1, CLERK, ShareLineBuilder.lines(
                        new HearingRowRef(BULK, PipelineFixtures.HEARING), PipelineFixtures.targetsWithOffences(),
                        batch.template(), ORDERED, SHARED, CLERK)))).path("resultLines").path(0);

        assertThat(batch.template()).singleElement().satisfies(stored -> {
            assertThat(stored.level()).isNull();
            assertThat(stored.nonStandaloneAncillaryResult()).isNull();
        });
        assertThat(line.has("level")).isFalse();
        assertThat(line.has("nonStandaloneAncillaryResult")).isFalse();
        assertThat(line.path("shortCode").asString()).isEqualTo("WDN");
    }

    @Nested
    @DisplayName("A missing clerk or a stored value of the wrong type is a store fault, never guessed")
    class StoreFaults {

        private void assertStoreFault(final String template, final String clerk) {
            seed(template, clerk);

            assertThatThrownBy(() -> batches.shareBatch(BULK)).isInstanceOf(IllegalStateException.class);
        }

        @Test
        void a_batch_with_no_clerk_profile_should_be_a_store_fault() {
            assertStoreFault("[" + WELL_FORMED_LINE + "]", null);
        }

        @Test
        void a_clerk_profile_that_is_not_an_object_should_be_a_store_fault() {
            assertStoreFault("[" + WELL_FORMED_LINE + "]", "\"Synthetic Clerk\"");
        }

        @Test
        void a_line_id_stored_as_a_number_should_be_a_store_fault() {
            assertStoreFault("[{\"lineId\": 1, \"childLineIds\": [], \"prompts\": []}]", PipelineRows.CLERK);
        }

        @Test
        void a_line_id_that_is_not_a_uuid_should_be_a_store_fault() {
            assertStoreFault("[{\"lineId\": \"not-a-uuid\", \"childLineIds\": [], \"prompts\": []}]",
                    PipelineRows.CLERK);
        }

        @Test
        void a_level_that_names_no_result_level_should_be_a_store_fault() {
            assertStoreFault("[{\"lineId\": \"10000000-0000-4000-8000-000000000001\", \"level\": \"NOT_A_LEVEL\","
                    + " \"childLineIds\": [], \"prompts\": []}]", PipelineRows.CLERK);
        }

        @Test
        void a_child_id_stored_as_a_number_should_be_a_store_fault() {
            assertStoreFault("[{\"lineId\": \"10000000-0000-4000-8000-000000000001\", \"childLineIds\": [2],"
                    + " \"prompts\": []}]", PipelineRows.CLERK);
        }

        @Test
        void a_short_code_stored_as_a_number_should_be_a_store_fault() {
            assertStoreFault("[{\"childLineIds\": [], \"shortCode\": 7, \"prompts\": []}]", PipelineRows.CLERK);
        }

        @Test
        void an_ancillary_flag_stored_as_a_string_should_be_a_store_fault() {
            assertStoreFault("[{\"childLineIds\": [], \"nonStandaloneAncillaryResult\": \"true\", \"prompts\": []}]",
                    PipelineRows.CLERK);
        }

        @Test
        void a_template_that_is_not_an_array_should_be_a_store_fault() {
            assertStoreFault(WELL_FORMED_LINE, PipelineRows.CLERK);
        }

        @Test
        void child_links_that_are_not_an_array_should_be_a_store_fault() {
            assertStoreFault("[{\"childLineIds\": {\"a\": \"10000000-0000-4000-8000-000000000002\"},"
                    + " \"prompts\": []}]", PipelineRows.CLERK);
        }

        @Test
        void prompts_that_are_not_an_array_should_be_a_store_fault() {
            assertStoreFault("[{\"childLineIds\": [], \"prompts\": \"none\"}]", PipelineRows.CLERK);
        }
    }
}
