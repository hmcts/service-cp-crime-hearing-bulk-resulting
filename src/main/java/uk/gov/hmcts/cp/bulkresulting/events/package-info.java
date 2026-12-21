/**
 * Outcome events (005-outcome-events), the core: no JMS, Jackson, JDBC or transaction types.
 *
 * <p>Built in this slice: the intake (foreign events dropped with no read; a bulk event kept after one
 * lookup, FR-004, FR-005, FR-007), the receipt checks (rules 1 and 2), the step check (rule 3), and
 * the attendance rules (4, 5, 6, 10, 11, 12) that mark a defendant confirmed (User Story 1's
 * attendance answer), and the save rules (4 to 6, 9 to 12) that confirm the save and record bulk's
 * draft ownership on hearing's draft-saved only (User Story 3, FR-013, FR-014). The applier judges each kept event against the row, writes by
 * compare-and-set, judges again on a lost one, and counts failed applications durably (FR-009).
 * The intake tells the {@code OutcomeEventObserver} of each message taken (whether kept, and its lag),
 * and the applier tells it of each lost compare-and-set.</p>
 *
 * <p>Not built yet: the share and rejection outcomes (rules 7 and 8 and the outcome table's other
 * rows), the STATE "207" read and the parks. A kept share answer or save rejection stays RECEIVED
 * with reason {@code RULE_NOT_BUILT}: it is never counted as a failure, and is judged once those rules
 * land, as a draft-saved kept with that reason before the save rules is judged by the next sweep.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.events;
