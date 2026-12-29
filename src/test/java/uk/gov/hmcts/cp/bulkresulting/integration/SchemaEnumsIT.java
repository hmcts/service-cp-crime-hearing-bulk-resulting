package uk.gov.hmcts.cp.bulkresulting.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeEventName;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.Step;
import uk.gov.hmcts.cp.bulkresulting.reconcile.GiveUpCheck;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileStatus;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

/** The CHECK value sets of V1 to V5 against the Java enums that write them (technical rules, Persistence). */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class SchemaEnumsIT {

    private static final Pattern QUOTED = Pattern.compile("'([^']+)'");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Autowired
    private JdbcClient jdbc;

    private List<String> values(final String constraint) {
        final String definition = jdbc.sql("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = :c")
                .param("c", constraint).query(String.class).single();
        final Matcher matcher = QUOTED.matcher(definition);
        return matcher.results().map(result -> result.group(1)).toList();
    }

    @Test
    void template_validation_mode_should_admit_exactly_the_enum() {
        assertThat(values("bulk_resulting_template_validation_mode_check")).containsExactlyInAnyOrderElementsOf(
                Arrays.stream(TemplateValidationMode.values()).map(TemplateValidationMode::value).toList());
    }

    @Test
    void the_step_check_should_admit_exactly_the_steps() {
        assertThat(values("bulk_resulting_hearing_step_check")).containsExactlyInAnyOrderElementsOf(
                Arrays.stream(Step.values()).map(Step::name).toList());
    }

    @Test
    void the_inbox_checks_should_admit_exactly_the_six_events_and_three_command_steps() {
        assertThat(values("bulk_event_inbox_name_check")).containsExactlyInAnyOrderElementsOf(
                Arrays.stream(OutcomeEventName.values()).map(OutcomeEventName::wireName).toList());
        assertThat(values("bulk_event_inbox_step_check")).containsExactlyInAnyOrderElementsOf(
                Arrays.stream(CommandStep.values()).map(CommandStep::token).toList());
    }

    @Test
    void the_give_up_check_should_admit_exactly_the_give_up_check_states() {
        final List<String> definitions = jdbc.sql("SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conname = 'bulk_resulting_hearing_give_up_check_check'").query(String.class).list();
        assertThat(definitions).as("V5's give_up_check CHECK").hasSize(1);
        assertThat(QUOTED.matcher(definitions.getFirst()).results().map(result -> result.group(1)).toList())
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(GiveUpCheck.values()).map(GiveUpCheck::name)
                        .toList());
    }

    @Test
    void the_hearing_status_check_should_admit_every_status_reconcile_writes() {
        assertThat(values("bulk_resulting_hearing_status_check")).containsAll(
                Arrays.stream(ReconcileStatus.values()).map(ReconcileStatus::name).toList());
    }

    @Test
    void the_status_checks_should_admit_every_status_the_slice_writes() {
        assertThat(values("bulk_resulting_status_check")).contains("IN_PROGRESS", "REFUSED", "COMPLETED", "PARTIAL",
                "FAILED");
        assertThat(values("bulk_resulting_hearing_status_check")).contains("PENDING", "IN_PROGRESS", "UNCONFIRMED",
                "NOT_TAKEN", "NOT_ELIGIBLE", "TECHNICAL_FAILURE", "VALIDATION_FAILED");
        assertThat(Arrays.stream(AttendanceType.values()).map(AttendanceType::name).toList())
                .containsExactlyInAnyOrder("IN_PERSON", "BY_VIDEO", "NOT_PRESENT");
    }
}
