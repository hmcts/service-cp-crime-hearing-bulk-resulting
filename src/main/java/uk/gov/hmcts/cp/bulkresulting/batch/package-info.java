/**
 * The adapter over the service's own batch tables ({@code bulk_resulting},
 * {@code bulk_resulting_hearing}, {@code bulk_inflight}) and the draft-ownership record
 * ({@code bulk_draft_owner}).
 *
 * <p>{@code JdbcHearingRows}, {@code JdbcDraftOwners}, {@code JdbcBatches} and {@code JdbcInflightSlots}
 * implement the pipeline's row, draft-ownership, batch and in-flight slot ports ({@code pipeline.port});
 * {@code JdbcInflightSlots} inserts at start-up the slots missing up to the instance's cap and never
 * deletes one. {@code BatchStateRepository} implements
 * {@code search.port.BatchState}; {@code JdbcBulkDraftVersions} (the reader over
 * {@code bulk_draft_owner}, run inside the snapshot) implements {@code search.port.BulkDraftVersions}; this package may
 * depend on those ports and their records,
 * and the core never depends on it. {@code JdbcHearingRows} and {@code BatchRollup} tell 007's hook
 * ({@code PipelineObserver}) of each claim, each final move (the template pass's
 * included) and each roll-up that changes the batch, inside the transaction that made it.
 * A resumed attempt's claim checks the draft-ownership record through {@code DraftOwners}, in the claim
 * transaction, and a row the record does not show as the batch's moves to DRAFT_IN_PROGRESS there
 * (004 FR-028; the ownership rule decided 19 Dec 2026, confirmed 22 Dec 2026).
 * {@code OutcomeRollup} is the public entry through which 005's outcome events lock the batch and the
 * row's slot, free the slot and roll the batch up in their own applying transaction, by
 * {@code BatchRollup}'s rule and with 004's lock order ({@code BatchLocks}, shared with 004's final move).
 * {@code ReadTargetsJson} is the one parser of a row's {@code read_targets}, used by 004's row store,
 * 005's applying transaction and 006's store.
 *
 * <p>006: {@code JdbcReconcileStore} implements {@code reconcile.ReconcileStore} (its candidate reads, on
 * the database clock; the orphaned-slot free, its slot taken {@code FOR UPDATE SKIP LOCKED} so a slot whose
 * lock another session holds is skipped and left for the next run; and each settle, give-up, give-up check,
 * correction, expiry, resume and save resend, each behind {@code RunFence}) and 004's
 * {@code pipeline.port.UnconfirmedMove} (an expired wait's move to UNCONFIRMED, in a transaction of its
 * own bounded from the row's processing deadline, lost and writing nothing when the row moved on under
 * the claim); {@code RunFence} wraps each change of a reconcile run in one transaction bounded by the
 * run's cutoff and its lease row, answering a {@code Fenced} outcome. Its log lines are written only
 * once a change has committed.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.batch;
