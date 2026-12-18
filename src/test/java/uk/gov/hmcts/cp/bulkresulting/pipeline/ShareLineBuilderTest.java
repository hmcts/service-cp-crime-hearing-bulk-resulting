package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.BULK;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.cp.ShareBody;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

/**
 * The share's lines (FR-023, FR-024) against golden share bodies, one per result offered (SC-006,
 * delegated powers on). The golden files in {@code src/test/resources/share} are synthetic: each holds
 * a template in its stored form (as 003 stores it) and the share body hearing is sent for one case,
 * one defendant and one offence. They are written from FR-023, FR-024 and consumed-apis.md's Share
 * line, not taken from the hearing user interface's own builder, which SC-006's fixtures will be.
 */
class ShareLineBuilderTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final HearingRowRef ROW = new HearingRowRef(BULK, HEARING);
    private static final UUID CASE = UUID.fromString("c0000000-0000-4000-8000-000000000001");
    private static final UUID OTHER_CASE = UUID.fromString("c0000000-0000-4000-8000-000000000002");
    private static final UUID DEFENDANT = UUID.fromString("d0000000-0000-4000-8000-000000000001");
    private static final UUID OTHER_DEFENDANT = UUID.fromString("d0000000-0000-4000-8000-000000000002");
    private static final UUID MASTER = UUID.fromString("d1000000-0000-4000-8000-000000000001");
    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final UUID SECOND_OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000002");
    private static final UUID THIRD_OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000003");
    private static final CourtClerk CLERK = new CourtClerk(UUID.fromString("77777777-7777-4777-8777-777777777777"),
            "Synthetic", "Clerk");
    private static final LocalDate ORDERED = LocalDate.of(2026, 12, 1);
    private static final LocalDate SHARED = LocalDate.of(2026, 12, 2);

    private static JsonNode golden(final String code) throws IOException {
        try (InputStream in = ShareLineBuilderTest.class.getResourceAsStream("/share/" + code + ".json")) {
            assertThat(in).as("golden file for %s", code).isNotNull();
            return MAPPER.readTree(in);
        }
    }

    /** The template in its stored form, as 003 writes it to {@code bulk_resulting.template}. */
    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops") // one list and one line per stored line
    private static List<TemplateLine> template(final JsonNode stored) {
        final List<TemplateLine> lines = new ArrayList<>();
        for (final JsonNode line : stored) {
            final List<UUID> children = new ArrayList<>();
            line.path("childLineIds").forEach(child -> children.add(UUID.fromString(child.asString())));
            final List<TemplatePrompt> prompts = new ArrayList<>();
            line.path("prompts").forEach(prompt -> prompts.add(new TemplatePrompt(uuid(prompt.path("id")),
                    text(prompt.path("promptRef")), text(prompt.path("label")), text(prompt.path("value")),
                    text(prompt.path("welshValue")))));
            lines.add(new TemplateLine(uuid(line.path("lineId")), children, uuid(line.path("resultDefinitionId")),
                    text(line.path("shortCode")), text(line.path("resultLabel")),
                    ResultLevel.valueOf(line.path("level").asString()), text(line.path("category")),
                    line.path("nonStandaloneAncillaryResult").isBoolean()
                            ? line.path("nonStandaloneAncillaryResult").asBoolean() : null,
                    uuid(line.path("autoPopulateBooleanResult")), prompts));
        }
        return lines;
    }

    private static UUID uuid(final JsonNode node) {
        return node.isString() ? UUID.fromString(node.asString()) : null;
    }

    private static String text(final JsonNode node) {
        return node.isString() ? node.asString() : null;
    }

    private static ReadTargets oneOffence() {
        return new ReadTargets(List.of(new ReadTargets.CaseTargets(CASE,
                List.of(new ReadTargets.DefendantTargets(DEFENDANT, MASTER, List.of(OFFENCE))))));
    }

    /** Two cases and three offences (User Story 1 scenario 4). */
    private static ReadTargets twoCasesThreeOffences() {
        return new ReadTargets(List.of(
                new ReadTargets.CaseTargets(CASE, List.of(
                        new ReadTargets.DefendantTargets(DEFENDANT, MASTER, List.of(OFFENCE, SECOND_OFFENCE)))),
                new ReadTargets.CaseTargets(OTHER_CASE, List.of(
                        new ReadTargets.DefendantTargets(OTHER_DEFENDANT, null, List.of(THIRD_OFFENCE))))));
    }

    private static TemplateLine result(final UUID lineId, final List<UUID> children, final String shortCode) {
        return new TemplateLine(lineId, children, UUID.randomUUID(), shortCode, "Synthetic " + shortCode,
                ResultLevel.OFFENCE, "F", null, null, List.of());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"WDN", "NBWT", "BWTD", "BWTU", "TEXT", "ACNOTE"})
    @DisplayName("The share body matches the golden file, delegated powers on (SC-006)")
    void lines_should_match_the_golden_share_body(final String code) throws IOException {
        final JsonNode golden = golden(code);
        final List<ShareResultLine> lines = ShareLineBuilder.lines(ROW, oneOffence(), template(golden.path("template")),
                ORDERED, SHARED, CLERK);

        final JsonNode body = MAPPER.readTree(ShareBody.json(new ShareCommand(CLERK.userId(), "corr", HEARING, ORDERED,
                1, CLERK, lines)));

        assertThat(body).isEqualTo(golden.path("body"));
    }

    @Nested
    @DisplayName("One copy of each template line per offence read (FR-023, User Story 1 scenario 4)")
    class Copies {

        private final UUID first = UUID.fromString("10000000-0000-4000-8000-000000000001");
        private final UUID second = UUID.fromString("10000000-0000-4000-8000-000000000002");
        private final List<TemplateLine> template = List.of(result(first, List.of(), "ONE"),
                result(second, List.of(), "TWO"));

        @Test
        void two_cases_three_offences_and_two_results_should_be_six_lines_offence_by_offence_in_template_order() {
            final List<ShareResultLine> lines = ShareLineBuilder.lines(ROW, twoCasesThreeOffences(), template, ORDERED,
                    SHARED, CLERK);

            assertThat(lines).extracting(ShareResultLine::offenceId).containsExactly(OFFENCE, OFFENCE,
                    SECOND_OFFENCE, SECOND_OFFENCE, THIRD_OFFENCE, THIRD_OFFENCE);
            assertThat(lines).extracting(line -> line.result().shortCode()).containsExactly("ONE", "TWO", "ONE", "TWO",
                    "ONE", "TWO");
            assertThat(lines).extracting(ShareResultLine::caseId).containsExactly(CASE, CASE, CASE, CASE, OTHER_CASE,
                    OTHER_CASE);
            assertThat(lines).extracting(ShareResultLine::defendantId).containsExactly(DEFENDANT, DEFENDANT, DEFENDANT,
                    DEFENDANT, OTHER_DEFENDANT, OTHER_DEFENDANT);
            assertThat(lines).extracting(ShareResultLine::masterDefendantId).containsExactly(MASTER, MASTER, MASTER,
                    MASTER, null, null);
            assertThat(lines).extracting(ShareResultLine::resultLineId).containsExactly(
                    ResultLineIds.lineId(BULK, HEARING, OFFENCE, 0), ResultLineIds.lineId(BULK, HEARING, OFFENCE, 1),
                    ResultLineIds.lineId(BULK, HEARING, SECOND_OFFENCE, 0),
                    ResultLineIds.lineId(BULK, HEARING, SECOND_OFFENCE, 1),
                    ResultLineIds.lineId(BULK, HEARING, THIRD_OFFENCE, 0),
                    ResultLineIds.lineId(BULK, HEARING, THIRD_OFFENCE, 1));
        }

        @Test
        void every_line_should_carry_the_hearing_date_the_date_sent_and_the_clerk() {
            final LocalDate future = LocalDate.of(2027, 2, 3);

            final List<ShareResultLine> lines = ShareLineBuilder.lines(ROW, twoCasesThreeOffences(), template, future,
                    SHARED, CLERK);

            assertThat(lines).hasSize(6).allSatisfy(line -> {
                assertThat(line.orderedDate()).isEqualTo(future);
                assertThat(line.sharedDate()).isEqualTo(SHARED);
                assertThat(line.delegatedPowers()).isEqualTo(CLERK);
            });
        }

        @Test
        void the_line_ids_should_be_the_same_on_every_replay_and_recognised_as_this_batchs() {
            final List<ShareResultLine> once = ShareLineBuilder.lines(ROW, twoCasesThreeOffences(), template, ORDERED,
                    SHARED, CLERK);
            final List<ShareResultLine> again = ShareLineBuilder.lines(ROW, twoCasesThreeOffences(), template, ORDERED,
                    SHARED.plusDays(1), CLERK);

            assertThat(once).hasSize(6);
            assertThat(again).extracting(ShareResultLine::resultLineId)
                    .containsExactlyElementsOf(once.stream().map(ShareResultLine::resultLineId).toList());
            assertThat(once).allSatisfy(line -> assertThat(ResultLineIds.isThisBatchs(line.resultLineId(), BULK,
                    HEARING, line.offenceId(), template.size())).isTrue());
        }

        @Test
        void child_links_should_name_the_child_lines_on_the_same_offence() {
            final List<TemplateLine> linked = List.of(result(first, List.of(second), "PARENT"),
                    result(second, List.of(), "CHILD"));

            final List<ShareResultLine> lines = ShareLineBuilder.lines(ROW, twoCasesThreeOffences(), linked, ORDERED,
                    SHARED, CLERK);

            assertThat(lines).extracting(ShareResultLine::childResultLineIds).containsExactly(
                    List.of(ResultLineIds.lineId(BULK, HEARING, OFFENCE, 1)), List.of(),
                    List.of(ResultLineIds.lineId(BULK, HEARING, SECOND_OFFENCE, 1)), List.of(),
                    List.of(ResultLineIds.lineId(BULK, HEARING, THIRD_OFFENCE, 1)), List.of());
        }

        @Test
        void a_link_to_no_line_of_the_template_should_be_a_fault_never_guessed() {
            final List<TemplateLine> broken = List.of(result(first, List.of(UUID.randomUUID()), "PARENT"));

            assertThatThrownBy(() -> ShareLineBuilder.lines(ROW, oneOffence(), broken, ORDERED, SHARED, CLERK))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void the_text_forms_should_carry_no_name_or_prompt_value() throws IOException {
        final JsonNode golden = golden("ACNOTE");
        final List<ShareResultLine> lines = ShareLineBuilder.lines(ROW, oneOffence(), template(golden.path("template")),
                ORDERED, SHARED, CLERK);
        final ShareCommand command = new ShareCommand(CLERK.userId(), "corr", HEARING, ORDERED, 1, CLERK, lines);

        assertThat(lines).isNotEmpty();
        assertThat(List.of(CLERK.toString(), command.toString(), lines.getFirst().toString()))
                .allSatisfy(text -> assertThat(text).doesNotContain("Synthetic", "Nodyn"));
    }
}
