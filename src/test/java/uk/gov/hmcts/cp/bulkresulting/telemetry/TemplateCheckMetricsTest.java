package uk.gov.hmcts.cp.bulkresulting.telemetry;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateCheck;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateDifference;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

@DisplayName("The default template check recorder (003 FR-016, plan: TemplateCheckRecorder)")
class TemplateCheckMetricsTest {

    private static final UUID REFERENCE = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000001");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final TemplateCheckMetrics metrics = new TemplateCheckMetrics(registry);
    private final Logger logger = (Logger) LoggerFactory.getLogger(TemplateCheckMetrics.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void capture() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void release() {
        logger.detachAppender(logs);
    }

    private double counted(final TemplateCheck check) {
        return registry.counter(TemplateCheckMetrics.COUNTER, "check", check.name()).count();
    }

    @Test
    void modeInForce_should_log_the_mode_once_at_info() {
        metrics.modeInForce(TemplateValidationMode.LOG_ONLY);

        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.INFO);
            assertThat(event.getFormattedMessage()).contains("log-only");
        });
    }

    @Test
    void difference_should_write_one_warn_line_with_the_reference_line_check_field_and_date() {
        metrics.difference(new TemplateDifference(2, TemplateCheck.PROMPT_VALUE, "prompts[1].value", DAY, REFERENCE));

        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("reference=" + REFERENCE, "templateLineIndex=2",
                    "check=PROMPT_VALUE", "field=prompts[1].value", "hearingDate=2026-12-01");
        });
    }

    @Test
    void difference_should_count_each_difference_by_its_check() {
        metrics.difference(new TemplateDifference(0, TemplateCheck.LINE_FIELD, "resultLabel", DAY, REFERENCE));
        metrics.difference(new TemplateDifference(1, TemplateCheck.LINE_FIELD, "category", DAY, REFERENCE));
        metrics.difference(new TemplateDifference(1, TemplateCheck.STRUCTURE, "childLineIds", DAY, REFERENCE));

        assertThat(counted(TemplateCheck.LINE_FIELD)).isEqualTo(2.0);
        assertThat(counted(TemplateCheck.STRUCTURE)).isEqualTo(1.0);
        assertThat(counted(TemplateCheck.PROMPT)).isZero();
    }
}
