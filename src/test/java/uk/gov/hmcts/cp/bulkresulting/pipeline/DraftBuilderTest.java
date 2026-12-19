package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.BULK;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.SUBMITTER;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.cp.DraftBody;
import uk.gov.hmcts.cp.bulkresulting.cp.NotepadDefinitionsClient;
import uk.gov.hmcts.cp.bulkresulting.submit.ResultLevel;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplatePrompt;

/**
 * The draft (FR-025; contracts/consumed-apis.md, Draft body, Draft line, Draft prompts, Relations)
 * against the golden draft files of the draft spike (STE-42, 18 Dec 2026). Each file in
 * {@code src/test/resources/draft} holds the stored template, reference data's notepad answer for each
 * short code on the hearing date (in its real shape, trimmed) and the save body for one case, one
 * defendant and one offence, at L = 0. {@code BWTD-HCROOM}'s body is the hearing user interface's own
 * draft with the courtroom filled, as Manage Hearing wrote it on STE-42, apart from the ids, the version,
 * the short code's case and the top-level {@code delegatedPowers}. Names, addresses and values are
 * synthetic.
 */
class DraftBuilderTest {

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
    private static final LocalDate ORDERED = LocalDate.of(2026, 12, 1);
    private static final UUID FIRST_LINE = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final UUID SECOND_LINE = UUID.fromString("10000000-0000-4000-8000-000000000002");
    private static final UUID PARENT_DEFINITION = UUID.fromString("20000000-0000-4000-8000-000000000001");
    private static final UUID CHILD_DEFINITION = UUID.fromString("20000000-0000-4000-8000-000000000002");
    private static final UUID PROMPT_ID = UUID.fromString("30000000-0000-4000-8000-000000000001");

    private static JsonNode golden(final String code) throws IOException {
        try (InputStream in = DraftBuilderTest.class.getResourceAsStream("/draft/" + code + ".json")) {
            assertThat(in).as("golden draft file for %s", code).isNotNull();
            return MAPPER.readTree(in);
        }
    }

    /** Reference data's notepad answers by short code, read as the client reads them. */
    private static Map<String, ResultDefinition> definitions(final JsonNode answered) {
        final Map<String, ResultDefinition> definitions = new HashMap<>();
        answered.properties().forEach(entry -> definitions.put(entry.getKey(),
                NotepadDefinitionsClient.read(entry.getValue()).orElseThrow()));
        return definitions;
    }

    private static ReadTargets oneOffence() {
        return new ReadTargets(List.of(new ReadTargets.CaseTargets(CASE,
                List.of(new ReadTargets.DefendantTargets(DEFENDANT, MASTER, List.of(OFFENCE))))));
    }

    /** Two cases, two defendants and three offences (User Story 1 scenario 4). */
    private static ReadTargets twoCasesThreeOffences() {
        return new ReadTargets(List.of(
                new ReadTargets.CaseTargets(CASE, List.of(
                        new ReadTargets.DefendantTargets(DEFENDANT, MASTER, List.of(OFFENCE, SECOND_OFFENCE)))),
                new ReadTargets.CaseTargets(OTHER_CASE, List.of(
                        new ReadTargets.DefendantTargets(OTHER_DEFENDANT, null, List.of(THIRD_OFFENCE))))));
    }

    private static List<DraftLine> built(final DraftBuilder.Outcome outcome) {
        assertThat(outcome).isInstanceOf(DraftBuilder.Built.class);
        return ((DraftBuilder.Built) outcome).lines();
    }

    private static JsonNode body(final List<DraftLine> lines, final int version) {
        return MAPPER.readTree(DraftBody.json(new SaveCommand(SUBMITTER, "corr", HEARING, ORDERED, version, lines)));
    }

    private static TemplateLine line(final UUID lineId, final List<UUID> children, final UUID definition,
                                     final String shortCode, final List<TemplatePrompt> prompts) {
        return new TemplateLine(lineId, children, definition, shortCode, "Synthetic " + shortCode,
                ResultLevel.OFFENCE, "F", null, null, prompts);
    }

    private static ResultDefinition definition(final UUID id, final List<ResultDefinition.Child> children,
                                               final ResultDefinition.PromptChoice... choices) {
        return new ResultDefinition(id, "bulkResulting", List.of(choices), children);
    }

    private static TemplatePrompt prompt(final UUID id, final String ref, final String value) {
        return new TemplatePrompt(id, ref, "Label " + ref, value, null);
    }

    private static ResultDefinition.PromptChoice choice(final String ref, final String type,
                                                        final String componentType) {
        return new ResultDefinition.PromptChoice(PROMPT_ID, ref, "Choice " + ref, type, componentType, false, List.of());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"WDN", "NBWT", "BWTD", "BWTU", "TEXT", "ACNOTE", "BWTD-HCROOM"})
    @DisplayName("The save body matches the golden draft file in every field (FR-025, SC-006)")
    void lines_should_match_the_golden_draft_body(final String code) throws IOException {
        final JsonNode golden = golden(code);

        final List<DraftLine> lines = built(DraftBuilder.lines(ROW, oneOffence(),
                ShareLineBuilderTest.template(golden.path("template")), definitions(golden.path("definitions")),
                ORDERED));

        assertThat(body(lines, 1)).isEqualTo(golden.path("body"));
    }

    @Nested
    @DisplayName("One copy of each template line per offence read, with the share's line ids")
    class Copies {

        private final List<TemplateLine> template = List.of(
                line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE", List.of()),
                line(SECOND_LINE, List.of(), CHILD_DEFINITION, "TWO", List.of()));
        private final Map<String, ResultDefinition> definitions = Map.of(
                "ONE", definition(PARENT_DEFINITION, List.of()),
                "TWO", definition(CHILD_DEFINITION, List.of()));

        @Test
        void two_cases_two_defendants_and_three_offences_should_be_six_lines_offence_by_offence() {
            final List<DraftLine> lines = built(DraftBuilder.lines(ROW, twoCasesThreeOffences(), template,
                    definitions, ORDERED));

            assertThat(lines).extracting(DraftLine::offenceId).containsExactly(OFFENCE, OFFENCE,
                    SECOND_OFFENCE, SECOND_OFFENCE, THIRD_OFFENCE, THIRD_OFFENCE);
            assertThat(lines).extracting(DraftLine::caseId).containsExactly(CASE, CASE, CASE, CASE, OTHER_CASE,
                    OTHER_CASE);
            assertThat(lines).extracting(DraftLine::defendantId).containsExactly(DEFENDANT, DEFENDANT, DEFENDANT,
                    DEFENDANT, OTHER_DEFENDANT, OTHER_DEFENDANT);
            assertThat(lines).extracting(DraftLine::masterDefendantId).containsExactly(MASTER, MASTER, MASTER,
                    MASTER, null, null);
            assertThat(lines).extracting(line -> line.result().shortCode()).containsExactly("ONE", "TWO", "ONE",
                    "TWO", "ONE", "TWO");
        }

        @Test
        void the_line_ids_should_be_the_shares() {
            final CourtClerk clerk = new CourtClerk(SUBMITTER, "Synthetic", "Clerk");

            final List<DraftLine> lines = built(DraftBuilder.lines(ROW, twoCasesThreeOffences(), template,
                    definitions, ORDERED));

            assertThat(lines).extracting(DraftLine::resultLineId).containsExactlyElementsOf(
                    ShareLineBuilder.lines(ROW, twoCasesThreeOffences(), template, ORDERED, ORDERED, clerk).stream()
                            .map(ShareResultLine::resultLineId).toList());
        }

        @Test
        void the_body_should_key_each_line_by_its_id_with_one_standalone_relation_per_line_in_order() {
            final List<DraftLine> lines = built(DraftBuilder.lines(ROW, twoCasesThreeOffences(), template,
                    definitions, ORDERED));

            final JsonNode body = body(lines, 4);

            assertThat(body.path("version").asInt()).isEqualTo(4);
            assertThat(body.path("resultLines").propertyNames()).containsExactlyElementsOf(
                    lines.stream().map(line -> line.resultLineId().toString()).toList());
            assertThat(body.path("relations").valueStream().map(relation -> relation.path("resultLineId").asString())
                    .toList()).containsExactlyElementsOf(lines.stream().map(line -> line.resultLineId().toString())
                    .toList());
            assertThat(body.path("relations").valueStream()).allSatisfy(relation -> {
                assertThat(relation.path("ruleType").asString()).isEqualTo("standalone");
                assertThat(relation.path("childResultLineIds").isEmpty()).isTrue();
            });
            final JsonNode third = body.path("resultLines").path(lines.get(4).resultLineId().toString());
            assertThat(third.path("caseId").asString()).isEqualTo(OTHER_CASE.toString());
            assertThat(third.path("defendantId").asString()).isEqualTo(OTHER_DEFENDANT.toString());
            assertThat(third.has("masterDefendantId")).as("no master defendant read, none written").isFalse();
        }

        @Test
        void a_child_line_should_be_related_to_its_parent_by_the_childs_rule_type_in_the_parent_definition() {
            final List<TemplateLine> linked = List.of(
                    line(FIRST_LINE, List.of(SECOND_LINE), PARENT_DEFINITION, "PARENT", List.of()),
                    line(SECOND_LINE, List.of(), CHILD_DEFINITION, "CHILD", List.of()));
            final Map<String, ResultDefinition> withRule = Map.of(
                    "PARENT", definition(PARENT_DEFINITION,
                            List.of(new ResultDefinition.Child(CHILD_DEFINITION, "mandatory"))),
                    "CHILD", definition(CHILD_DEFINITION, List.of()));

            final List<DraftLine> lines = built(DraftBuilder.lines(ROW, twoCasesThreeOffences(), linked, withRule,
                    ORDERED));

            assertThat(lines).extracting(DraftLine::ruleType).containsExactly("standalone", "mandatory",
                    "standalone", "mandatory", "standalone", "mandatory");
            assertThat(lines).extracting(DraftLine::childResultLineIds).containsExactly(
                    List.of(ResultLineIds.lineId(BULK, HEARING, OFFENCE, 1)), List.of(),
                    List.of(ResultLineIds.lineId(BULK, HEARING, SECOND_OFFENCE, 1)), List.of(),
                    List.of(ResultLineIds.lineId(BULK, HEARING, THIRD_OFFENCE, 1)), List.of());
            final JsonNode relation = body(lines, 1).path("relations").get(0);
            assertThat(relation.path("childResultLineIds").get(0).asString())
                    .isEqualTo(ResultLineIds.lineId(BULK, HEARING, OFFENCE, 1).toString());
        }

        @Test
        void a_link_to_no_line_of_the_template_should_be_a_fault_never_guessed() {
            final List<TemplateLine> broken = List.of(line(FIRST_LINE, List.of(UUID.randomUUID()),
                    PARENT_DEFINITION, "PARENT", List.of()));

            assertThatThrownBy(() -> DraftBuilder.lines(ROW, oneOffence(), broken, definitions, ORDERED))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Nested
    @DisplayName("A template that cannot be drafted on the date: TEMPLATE_LINK, nothing guessed")
    class Undraftable {

        @Test
        void a_definition_missing_on_the_date_should_be_undraftable() {
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of()));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), template, Map.of(), ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=definition-missing"));
        }

        @Test
        void a_short_code_whose_definition_is_another_should_be_undraftable() {
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of()));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), template,
                    Map.of("ONE", definition(CHILD_DEFINITION, List.of())), ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=definition-mismatch"));
        }

        @Test
        void a_template_prompt_with_no_prompt_choice_should_be_undraftable() {
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of(prompt(PROMPT_ID, "gone", "a value"))));
            final Map<String, ResultDefinition> definitions = Map.of("ONE",
                    definition(PARENT_DEFINITION, List.of(), choice("other", "TXT", null)));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), template, definitions, ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=definition-prompt-missing"));
        }

        @Test
        void a_prompt_choice_with_no_reference_should_never_match_a_template_prompt() {
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of(prompt(PROMPT_ID, null, "a value"))));
            final Map<String, ResultDefinition> definitions = Map.of("ONE",
                    definition(PARENT_DEFINITION, List.of(), choice(null, "TXT", null)));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), template, definitions, ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=definition-prompt-missing"));
        }

        @Test
        void an_address_part_its_choice_does_not_list_should_be_undraftable() {
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of(prompt(PROMPT_ID, "payeeAddress9", "1 Synthetic Street"))));
            final Map<String, ResultDefinition> definitions = Map.of("ONE", definition(PARENT_DEFINITION, List.of(),
                    new ResultDefinition.PromptChoice(PROMPT_ID, "payee", "Payee", "ADDRESS", null, false,
                            List.of("payeeAddress1"))));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), template, definitions, ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=definition-prompt-missing"));
        }

        @Test
        void a_template_prompt_naming_a_name_and_address_choice_itself_should_be_undraftable() {
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of(prompt(PROMPT_ID, "payee", "Synthetic payee"))));
            final Map<String, ResultDefinition> definitions = Map.of("ONE", definition(PARENT_DEFINITION, List.of(),
                    new ResultDefinition.PromptChoice(PROMPT_ID, "payee", "Payee", "NAMEADDRESS", null, false,
                            List.of("payeeOrganisationName"))));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), template, definitions, ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=definition-prompt-missing"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"defendantExcusedAttendanceAtNextHearing", "defendantToAttendTheNextHearing"})
        void a_prompt_of_a_one_of_should_be_undraftable_until_008(final String promptRef) {
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of(prompt(PROMPT_ID, promptRef, "true"))));
            final Map<String, ResultDefinition> definitions = Map.of("ONE", definition(PARENT_DEFINITION, List.of(),
                    new ResultDefinition.PromptChoice(PROMPT_ID, "defendantExcusedAttendanceAtNextHearing",
                            "Defendant excused attendance at next hearing", "BOOLEAN", "ONEOF", false,
                            List.of("defendantExcusedAttendanceAtNextHearing", "defendantToAttendTheNextHearing"))));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), template, definitions, ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=one-of-prompt"));
        }

        @Test
        void a_one_of_the_template_does_not_fill_should_not_stop_the_draft() {
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of()));
            final Map<String, ResultDefinition> definitions = Map.of("ONE", definition(PARENT_DEFINITION, List.of(),
                    choice("excused", "BOOLEAN", "ONEOF")));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), template, definitions, ORDERED))
                    .isInstanceOf(DraftBuilder.Built.class);
        }

        @Test
        void a_child_its_parent_definition_does_not_name_should_be_undraftable() {
            final List<TemplateLine> linked = List.of(
                    line(FIRST_LINE, List.of(SECOND_LINE), PARENT_DEFINITION, "PARENT", List.of()),
                    line(SECOND_LINE, List.of(), CHILD_DEFINITION, "CHILD", List.of()));
            final Map<String, ResultDefinition> definitions = Map.of(
                    "PARENT", definition(PARENT_DEFINITION, List.of()),
                    "CHILD", definition(CHILD_DEFINITION, List.of()));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), linked, definitions, ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=child-rule-missing"));
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = " ")
        void a_child_its_parent_definition_names_with_no_rule_type_should_be_undraftable(final String ruleType) {
            final List<TemplateLine> linked = List.of(
                    line(FIRST_LINE, List.of(SECOND_LINE), PARENT_DEFINITION, "PARENT", List.of()),
                    line(SECOND_LINE, List.of(), CHILD_DEFINITION, "CHILD", List.of()));
            final Map<String, ResultDefinition> definitions = Map.of(
                    "PARENT", definition(PARENT_DEFINITION,
                            List.of(new ResultDefinition.Child(CHILD_DEFINITION, ruleType))),
                    "CHILD", definition(CHILD_DEFINITION, List.of()));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), linked, definitions, ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=child-rule-missing"));
        }

        @Test
        void a_missing_parent_definition_after_its_child_should_be_reported_as_the_definition_missing() {
            final List<TemplateLine> childFirst = List.of(
                    line(SECOND_LINE, List.of(), CHILD_DEFINITION, "CHILD", List.of()),
                    line(FIRST_LINE, List.of(SECOND_LINE), PARENT_DEFINITION, "PARENT", List.of()));
            final Map<String, ResultDefinition> definitions = Map.of(
                    "CHILD", definition(CHILD_DEFINITION, List.of()));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), childFirst, definitions, ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=definition-missing"));
        }
    }

    @Test
    void a_template_line_with_no_level_should_have_no_result_level_in_the_draft() {
        final List<TemplateLine> template = List.of(new TemplateLine(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                "Synthetic ONE", null, "F", null, null, List.of()));
        final List<DraftLine> lines = built(DraftBuilder.lines(ROW, oneOffence(), template,
                Map.of("ONE", definition(PARENT_DEFINITION, List.of())), ORDERED));

        final JsonNode line = body(lines, 1).path("resultLines").path(lines.getFirst().resultLineId().toString());

        assertThat(line.has("resultLevel")).isFalse();
        assertThat(line.path("shortCode").asString()).isEqualTo("ONE");
    }

    @Nested
    @DisplayName("Prompts in the draft's typed form")
    class Prompts {

        @Test
        void address_parts_should_be_grouped_under_their_choice_at_the_first_parts_place_others_kept_in_order() {
            final UUID addressPrompt = UUID.fromString("30000000-0000-4000-8000-000000000002");
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of(prompt(addressPrompt, "payeeAddress1", "1 Synthetic Street"),
                            prompt(PROMPT_ID, "amount", "10.00"),
                            prompt(addressPrompt, "payeePostCode", "ZZ99 9ZZ"))));
            final Map<String, ResultDefinition> definitions = Map.of("ONE", definition(PARENT_DEFINITION,
                    List.of(),
                    new ResultDefinition.PromptChoice(PROMPT_ID, "amount", "Amount", "CURR", null, false, List.of()),
                    new ResultDefinition.PromptChoice(addressPrompt, "payee", "Payee", "ADDRESS", null, false,
                            List.of("payeeAddress1", "payeeAddress2", "payeePostCode"))));

            final List<DraftLine> lines = built(DraftBuilder.lines(ROW, oneOffence(), template, definitions,
                    ORDERED));

            assertThat(lines).hasSize(1);
            final JsonNode prompts = body(lines, 1).path("resultLines").path(lines.getFirst().resultLineId().toString())
                    .path("resultPrompts");
            assertThat(prompts).isEqualTo(MAPPER.readTree("""
                    [{"type":"ADDRESS","label":"Payee","promptId":"30000000-0000-4000-8000-000000000002",
                      "promptRef":"payee","value":[
                        {"type":"TXT","label":"Label payeeAddress1","value":"1 Synthetic Street",
                         "promptId":"30000000-0000-4000-8000-000000000002","promptRef":"payeeAddress1"},
                        {"type":"TXT","label":"Label payeePostCode","value":"ZZ99 9ZZ",
                         "promptId":"30000000-0000-4000-8000-000000000002","promptRef":"payeePostCode"}]},
                     {"type":"CURR","label":"Label amount","value":"10.00",
                      "promptId":"30000000-0000-4000-8000-000000000001","promptRef":"amount"}]
                    """));
        }

        @Test
        void a_prompt_should_take_its_choices_component_type_when_there_is_one_else_its_type() {
            final UUID room = UUID.fromString("30000000-0000-4000-8000-000000000003");
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of(prompt(room, "HCROOM", "Courtroom 02"), prompt(PROMPT_ID, "reasons", "Synthetic"))));
            final Map<String, ResultDefinition> definitions = Map.of("ONE", definition(PARENT_DEFINITION, List.of(),
                    new ResultDefinition.PromptChoice(room, "HCROOM", "Courtroom", "INT", "HCROOM", false, List.of()),
                    choice("reasons", "TXT", null)));

            final List<DraftLine> lines = built(DraftBuilder.lines(ROW, oneOffence(), template, definitions,
                    ORDERED));

            assertThat(lines.getFirst().prompts()).extracting(prompt -> ((DraftPrompt.Single) prompt).type())
                    .containsExactly("HCROOM", "TXT");
        }

        @Test
        void a_hidden_choice_should_be_typed_hidden_as_manage_hearing_types_it_whatever_its_component_type() {
            final UUID room = UUID.fromString("30000000-0000-4000-8000-000000000003");
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of(prompt(room, "HCROOM", "Courtroom 02"), prompt(PROMPT_ID, "secret", "Synthetic"))));
            final Map<String, ResultDefinition> definitions = Map.of("ONE", definition(PARENT_DEFINITION, List.of(),
                    new ResultDefinition.PromptChoice(room, "HCROOM", "Courtroom", "INT", "HCROOM", true, List.of()),
                    new ResultDefinition.PromptChoice(PROMPT_ID, "secret", "Secret", "TXT", null, true, List.of())));

            final List<DraftLine> lines = built(DraftBuilder.lines(ROW, oneOffence(), template, definitions,
                    ORDERED));

            final JsonNode prompts = body(lines, 1).path("resultLines").path(lines.getFirst().resultLineId().toString())
                    .path("resultPrompts");
            assertThat(prompts.valueStream().map(prompt -> prompt.path("type").asString()).toList())
                    .containsExactly("HIDDEN", "HIDDEN");
        }

        @Test
        void a_part_of_a_hidden_name_and_address_choice_should_be_undraftable() {
            final UUID addressPrompt = UUID.fromString("30000000-0000-4000-8000-000000000002");
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of(prompt(addressPrompt, "payeeAddress1", "1 Synthetic Street"))));
            final Map<String, ResultDefinition> definitions = Map.of("ONE", definition(PARENT_DEFINITION, List.of(),
                    new ResultDefinition.PromptChoice(addressPrompt, "payee", "Payee", "ADDRESS", null, true,
                            List.of("payeeAddress1"))));

            assertThat(DraftBuilder.lines(ROW, oneOffence(), template, definitions, ORDERED))
                    .isEqualTo(new DraftBuilder.Undraftable("failure=hidden-address-prompt"));
        }

        @Test
        void a_welsh_value_should_be_carried_when_the_template_has_one_and_left_out_when_not() {
            final UUID addressPrompt = UUID.fromString("30000000-0000-4000-8000-000000000002");
            final List<TemplateLine> template = List.of(line(FIRST_LINE, List.of(), PARENT_DEFINITION, "ONE",
                    List.of(new TemplatePrompt(PROMPT_ID, "reasons", "Reasons", "Synthetic", "Synthetig"),
                            new TemplatePrompt(addressPrompt, "payeeAddress1", "Address 1", "1 Synthetic Street",
                                    "1 Stryd Synthetig"),
                            prompt(PROMPT_ID, "other", "No Welsh"))));
            final Map<String, ResultDefinition> definitions = Map.of("ONE", definition(PARENT_DEFINITION, List.of(),
                    choice("reasons", "TXT", null), choice("other", "TXT", null),
                    new ResultDefinition.PromptChoice(addressPrompt, "payee", "Payee", "ADDRESS", null, false,
                            List.of("payeeAddress1"))));

            final List<DraftLine> lines = built(DraftBuilder.lines(ROW, oneOffence(), template, definitions,
                    ORDERED));

            final JsonNode prompts = body(lines, 1).path("resultLines").path(lines.getFirst().resultLineId().toString())
                    .path("resultPrompts");
            assertThat(prompts.get(0).path("welshValue").asString()).isEqualTo("Synthetig");
            assertThat(prompts.get(1).path("value").get(0).path("welshValue").asString())
                    .isEqualTo("1 Stryd Synthetig");
            assertThat(prompts.get(2).has("welshValue")).isFalse();
        }

        @Test
        void the_flags_should_be_written_as_consumed_apis_says() {
            final UUID booleanResult = UUID.fromString("20000000-0000-4000-8000-000000000009");
            final List<TemplateLine> template = List.of(new TemplateLine(FIRST_LINE, List.of(), PARENT_DEFINITION,
                    "ONE", "Synthetic ONE", ResultLevel.DEFENDANT, "I", null, booleanResult, List.of()),
                    new TemplateLine(SECOND_LINE, List.of(), CHILD_DEFINITION, "TWO", "Synthetic TWO",
                            ResultLevel.CASE, "A", true, null, List.of()));
            final Map<String, ResultDefinition> definitions = Map.of(
                    "ONE", definition(PARENT_DEFINITION, List.of()),
                    "TWO", definition(CHILD_DEFINITION, List.of()));

            final List<DraftLine> lines = built(DraftBuilder.lines(ROW, oneOffence(), template, definitions,
                    ORDERED));

            assertThat(lines).hasSize(2);
            final JsonNode body = body(lines, 1).path("resultLines");
            final JsonNode first = body.path(lines.get(0).resultLineId().toString());
            final JsonNode second = body.path(lines.get(1).resultLineId().toString());
            assertThat(first.path("resultLevel").asString()).isEqualTo("D");
            assertThat(first.path("nonStandaloneAncillaryResult").asBoolean(true)).as("absent read as false")
                    .isFalse();
            assertThat(first.path("autoPopulateBooleanResult").asString()).isEqualTo(booleanResult.toString());
            assertThat(second.path("resultLevel").asString()).isEqualTo("C");
            assertThat(second.path("nonStandaloneAncillaryResult").asBoolean()).isTrue();
            assertThat(second.has("autoPopulateBooleanResult")).isFalse();
            assertThat(List.of(first, second)).allSatisfy(line -> assertThat(line.has("delegatedPowers")
                    || line.has("conditionalMandatory") || line.has("promptChoices")
                    || line.has("childResultDefinitions") || line.has("excludedFromResults")
                    || line.has("bailStatusCode")).as("never written on a line").isFalse());
        }
    }

    @Test
    void the_text_forms_should_carry_no_prompt_value_or_label() throws IOException {
        final JsonNode golden = golden("BWTD");
        final List<DraftLine> lines = built(DraftBuilder.lines(ROW, oneOffence(),
                ShareLineBuilderTest.template(golden.path("template")), definitions(golden.path("definitions")),
                ORDERED));
        final SaveCommand command = new SaveCommand(SUBMITTER, "corr", HEARING, ORDERED, 1, lines);

        assertThat(lines).isNotEmpty();
        assertThat(List.of(command.toString(), lines.getFirst().toString(),
                lines.getFirst().prompts().toString())).allSatisfy(text -> assertThat(text)
                .doesNotContain("Synthetic", "Courthouse", "2027-01-15", "Bail"));
    }
}
