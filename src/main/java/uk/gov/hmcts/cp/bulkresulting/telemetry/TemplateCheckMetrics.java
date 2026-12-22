package uk.gov.hmcts.cp.bulkresulting.telemetry;

import io.micrometer.core.instrument.MeterRegistry;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateDifference;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;
import uk.gov.hmcts.cp.bulkresulting.template.port.TemplateCheckRecorder;

/**
 * The default {@link TemplateCheckRecorder}. Not built yet: it records nothing.
 */
public class TemplateCheckMetrics implements TemplateCheckRecorder {

    /** The counter of {@code log-only} differences, tagged by check. */
    public static final String COUNTER = "bulk.template.check.failures";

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
        // Seam until T025.
        registry.config();
    }

    @Override
    public void difference(final TemplateDifference difference) {
        // Seam until T025.
        registry.config();
    }
}
