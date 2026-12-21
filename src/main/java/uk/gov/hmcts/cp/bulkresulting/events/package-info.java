/**
 * Outcome events (005-outcome-events), the core: no JMS, Jackson, JDBC or transaction types.
 *
 * <p>Built in this slice: the intake (foreign events dropped with no read; a bulk event kept after one
 * lookup, FR-004, FR-005, FR-007), the receipt checks (rules 1 and 2), the step check (rule 3), and
 * the attendance rules (4, 5, 6, 10, 11, 12) that mark a defendant confirmed (User Story 1's
 * attendance answer). The applier judges each kept event against the row, writes by
 * compare-and-set, judges again on a lost one, and counts failed applications durably (FR-009).
 * The intake tells the {@code OutcomeEventObserver} of each message taken (whether kept, and its lag),
 * and the applier tells it of each lost compare-and-set.</p>
 *
 * <p>Not built yet: the save, share and rejection outcomes (rules 7 to 9 and the outcome table's other
 * rows), the STATE "207" read, the ownership record and the parks. A kept event
 * for a save or a share stays RECEIVED with reason {@code RULE_NOT_BUILT}: it is never counted as a
 * failure, and is judged once those rules land.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.events;
