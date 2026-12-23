package uk.gov.hmcts.cp.bulkresulting.telemetry;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateDifference;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;
import uk.gov.hmcts.cp.bulkresulting.template.port.TemplateCheckRecorder;

/**
 * The default {@link TemplateCheckRecorder} (003 FR-016; plan, TemplateCheckRecorder), until 007
 * supplies its own: logs the mode at INFO once at start-up, and for each {@code log-only} difference
 * writes one WARN line (the telemetry reference, {@code templateLineIndex}, {@code check}, {@code field}
 * and {@code hearingDate}, never a value) and increments {@code bulk.template.check.failures}, tagged
 * by check ({@code bulk_template_check_failures_total}).
 */
public class TemplateCheckMetrics implements TemplateCheckRecorder {

    /** The counter of {@code log-only} differences, tagged by check. */
    public static final String COUNTER = "bulk.template.check.failures";

    private static final Logger LOGGER = LoggerFactory.getLogger(TemplateCheckMetrics.class);
    private static final String CHECK_TAG = "check";

    private final MeterRegistry registry;

    /**
     * Creates the recorder.
     *
     * @param registry the meter registry the counter is kept in
     */
    public TemplateCheckMetrics(final MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void modeInForce(final TemplateValidationMode mode) {
        LOGGER.info("Template check mode in force: {}", mode.value());
    }

    @Override
    public void difference(final TemplateDifference difference) {
        LOGGER.warn("Template check difference accepted in log-only: reference={}, templateLineIndex={}, check={}, "
                        + "field={}, hearingDate={}", difference.reference(), difference.lineIndex(),
                difference.check(), difference.field(), difference.hearingDate());
        registry.counter(COUNTER, CHECK_TAG, difference.check().name()).increment();
    }
}
