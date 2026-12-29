package uk.gov.hmcts.cp.bulkresulting.reconcile;

/**
 * 006's default reconcile observer: records nothing, until 007 supplies its own bean, which replaces this
 * one ({@code @ConditionalOnMissingBean}).
 */
public class NoOpReconcileObserver implements ReconcileObserver {
}
