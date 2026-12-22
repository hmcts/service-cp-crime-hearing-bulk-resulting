package uk.gov.hmcts.cp.bulkresulting.template.port;

import uk.gov.hmcts.cp.bulkresulting.template.TemplateDifference;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

/**
 * Where the template checks report what telemetry records (FR-016): the mode in force, once at
 * start-up, and each {@code log-only} difference. The default bean is the {@code telemetry} adapter's;
 * a later feature may supply its own, which replaces it.
 */
public interface TemplateCheckRecorder {

    /**
     * The template check mode in force, called once at start-up after the mode is bound.
     *
     * @param mode the mode
     */
    void modeInForce(TemplateValidationMode mode);

    /**
     * One {@code log-only} difference, called once per difference before the submit is answered,
     * whether it is then accepted or refused.
     *
     * @param difference the difference, without any value
     */
    void difference(TemplateDifference difference);
}
