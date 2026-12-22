/**
 * Outcome events (005-outcome-events), the core: no JMS, Jackson, JDBC or transaction types.
 *
 * <p>The intake drops a foreign event with no read and keeps a bulk one after one lookup (FR-004,
 * FR-005, FR-007); the receipt checks (rules 1 and 2) keep a malformed or mismatched event in ERROR.
 * {@link uk.gov.hmcts.cp.bulkresulting.events.OutcomeRules} then judges each kept event against the row
 * by the data model's whole rule order: the step check (rule 3); the attendance rules (4 to 6 and 10 to
 * 12); a share success and a late success, which always wins (rule 7, FR-016); a share's STATE "207",
 * judged first with no read and then with the day's shared results read once as the submitter under
 * a read claim (rule 8, FR-018, {@link uk.gov.hmcts.cp.bulkresulting.events.SharedReadOutcome}); the save
 * confirmed by hearing's draft-saved, with bulk's draft ownership recorded only then (rule 9, FR-013,
 * FR-014; a save whose draft-saved never comes records none, so search fails closed; an earlier
 * attempt's late draft-saved records it at the same version and confirms a resent save still waiting or
 * parked); and the rejection rows of the outcome table ({@link uk.gov.hmcts.cp.bulkresulting.events.RejectionMapping}, FR-012, FR-015): a final status with the
 * slot freed and the batch rolled up through 004's rule, or a park as UNCONFIRMED.</p>
 *
 * <p>The applier writes by compare-and-set, judges again on a lost one, and counts failed applications
 * durably to ERROR (FR-009). Every outcome that commits is logged once, after its commit, with
 * identifiers and codes only in the MDC (FR-010, FR-025). The core tells the
 * {@code OutcomeEventObserver} (no-op by default; 007 supplies its bean) of each message taken, each
 * lost compare-and-set and each change it makes. No hearing command is ever sent from here (FR-026).
 * {@code RULE_NOT_BUILT} is a historic reason only: no rule produces it, and an event stored with it
 * is judged again by the sweep under the rules now built.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.events;
