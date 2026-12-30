/**
 * Reconcile's application core (006-reconcile): the rules that settle, resume or give up a hearing
 * whose outcome was never confirmed, and that free in-flight slots no live row holds.
 *
 * <p>{@code GiveUpCheck}, the states V5's {@code give_up_check} column admits, with {@code ReconcileStatus},
 * {@code ReconcileFailureCode} and {@code Park}; {@code ReconcileSettingsRules} over
 * {@code ReconcileSettings}, the FR-026 consistency rules the service checks at start-up, each violation
 * naming its setting; the hook port {@code ReconcileObserver} (every method a no-op by default) with its
 * records ({@code GiveUpEvent}, {@code CorrectionEvent}, {@code ExpiryEvent}, {@code RunOutcome},
 * {@code RunCounts}) and its default bean {@code NoOpReconcileObserver}, which 007's bean replaces; the
 * lease port {@code RunLock} and its {@code RunLease}; the store port {@code ReconcileStore} with its
 * candidates ({@code UnconfirmedRow}, {@code GiveUpCheckRow}, {@code TakenSlot}); the read port
 * {@code HearingRecordReader} with {@code HearingReadKey} and {@code ReadOutcome};
 * {@code ReconcileDecider} and its {@code RowDecision} (settle, CONFLICT, NOT_ELIGIBLE, resume, save
 * resend, give-up and each give-up check's outcome); {@code ReconcileExpiredWaitRule}, 004's
 * {@code ExpiredWaitRule}; and {@code ReconcileRunner}, one run's passes (orphaned slots, expired and
 * due give-up checks, UNCONFIRMED rows, further checks), its admission against the cutoff and its
 * outcome, with {@code RunCutOffException} and {@code RunFailedException} for a fenced change cut off
 * or failed. An orphaned slot whose free is lost or skipped (its lock held) is carried forward, never
 * counted freed; the run's one {@code job run finished} line carries, on a failed run only, its
 * {@code sqlState} (the failed change's or failed query's SQLSTATE, {@code unknown} or {@code none}).</p>
 *
 * <p>Depends only on 004's {@code pipeline} records and rules, {@code pipeline.port} and
 * {@code search.HearingDraft}; never on JDBC, HTTP, Spring Web, {@code config}, a generated contract
 * type or a type of 007's.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.reconcile;
