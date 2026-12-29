package uk.gov.hmcts.cp.bulkresulting.config;

import java.util.List;
import org.springframework.beans.factory.InitializingBean;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileSettings;
import uk.gov.hmcts.cp.bulkresulting.reconcile.ReconcileSettingsRules;

/**
 * Refuses start-up on inconsistent reconcile settings, naming the setting (006 FR-026). The rules are
 * the core's {@link ReconcileSettingsRules}; this only maps the bound settings to them.
 */
public class ReconcileSettingsValidator implements InitializingBean {

    private final ReconcileProperties reconcile;
    private final PipelineProperties pipeline;

    /**
     * Creates the validator.
     *
     * @param reconcile 006's settings
     * @param pipeline  004's settings, for the event wait
     */
    public ReconcileSettingsValidator(final ReconcileProperties reconcile, final PipelineProperties pipeline) {
        this.reconcile = reconcile;
        this.pipeline = pipeline;
    }

    @Override
    public void afterPropertiesSet() {
        validate();
    }

    /**
     * Checks the settings against the rules.
     *
     * @throws IllegalStateException with the first rule broken, naming its setting
     */
    public void validate() {
        final List<String> violations = ReconcileSettingsRules.violations(settings());
        if (!violations.isEmpty()) {
            throw new IllegalStateException(violations.getFirst());
        }
    }

    /**
     * The bound settings as the core reads them, with 004's event wait as the settle delay.
     *
     * @return the settings
     */
    /* default */ ReconcileSettings settings() {
        return new ReconcileSettings(reconcile.interval(), reconcile.giveUpBudget(), reconcile.lockAtMostFor(),
                reconcile.lockAtLeastFor(), reconcile.runMargin(), reconcile.connectTimeout(), reconcile.readTimeout(),
                reconcile.readsInFlight(), reconcile.giveUpChecksPerRun(), reconcile.giveUpChecksMaxPerRun(),
                reconcile.verificationPeriod(), pipeline.eventWait());
    }
}
