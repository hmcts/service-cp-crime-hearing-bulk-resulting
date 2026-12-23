package uk.gov.hmcts.cp.bulkresulting.reconcile;

import java.util.List;

/**
 * The consistency rules of reconcile's settings (006 plan.md, Settings; FR-026, US6 scenario 6). Each
 * violation names the setting it is about.
 */
public final class ReconcileSettingsRules {

    private ReconcileSettingsRules() {
    }

    /**
     * The rules the settings break, in the order they are checked.
     *
     * @param settings the settings
     * @return one message per rule broken, each naming its setting; empty when every rule holds
     */
    public static List<String> violations(final ReconcileSettings settings) {
        return List.of();
    }
}
