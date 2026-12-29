/**
 * Reconcile's application core (006-reconcile): the rules that settle, resume or give up a hearing
 * whose outcome was never confirmed, and that free in-flight slots no live row holds.
 *
 * <p>Built so far: {@code GiveUpCheck}, the states V5's {@code give_up_check} column admits; and
 * {@code ReconcileSettingsRules} over {@code ReconcileSettings}, the FR-026 consistency rules the
 * service checks at start-up, each violation naming its setting; the hook port {@code ReconcileObserver}
 * (every method a no-op by default) with its records ({@code GiveUpEvent}, {@code CorrectionEvent},
 * {@code ExpiryEvent}, {@code RunOutcome}, {@code RunCounts}) and its default bean
 * {@code NoOpReconcileObserver}, which 007's bean replaces; the lease port {@code RunLock} and its
 * {@code RunLease}; the store port {@code ReconcileStore} with its candidates ({@code UnconfirmedRow},
 * {@code GiveUpCheckRow}, {@code TakenSlot}); the read port {@code HearingRecordReader} and its
 * {@code ReadOutcome}; {@code ReconcileDecider} and its {@code RowDecision}; {@code ReconcileExpiredWaitRule}, 004's
 * {@code ExpiredWaitRule}; and {@code ReconcileRunner},
 * one run's passes, admission and outcome, with {@code RunCutOffException} and
 * {@code RunFailedException} for a fenced change cut off or failed. The rest of the rules and the
 * run's changes land with 006's tasks (specs/006-reconcile/tasks.md).</p>
 *
 * <p>Depends only on 004's {@code pipeline} records and rules, {@code pipeline.port} and
 * {@code search.HearingDraft}; never on JDBC, HTTP, Spring Web, {@code config}, a generated contract
 * type or a type of 007's.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.reconcile;
