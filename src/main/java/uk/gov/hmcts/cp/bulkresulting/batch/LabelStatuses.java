package uk.gov.hmcts.cp.bulkresulting.batch;

import java.util.List;

/**
 * How the search reads each {@code bulk_resulting_hearing.status} (data-model.md, Status groups).
 *
 * <ul>
 *     <li><b>In flight:</b> hidden from everyone and counted in the submitter's in-flight count.</li>
 *     <li><b>Failed to share:</b> labelled when it is the hearing's latest attempt.</li>
 *     <li><b>Shared by bulk:</b> hidden for the batch's hearing date, whichever batch holds the row.</li>
 *     <li><b>Ignored for the label:</b> never the latest attempt.</li>
 * </ul>
 */
public final class LabelStatuses {

    /** Statuses of a hearing still being worked on by a batch. */
    public static final List<String> IN_FLIGHT = List.of("PENDING", "IN_PROGRESS", "UNCONFIRMED");

    /**
     * Statuses of a bulk attempt that did not share. SLOTS_UNAVAILABLE is not among them: no slice
     * writes it, and the contract's hearing status leaves it out.
     */
    public static final List<String> FAILED_TO_SHARE =
            List.of("DRAFT_IN_PROGRESS", "CONFLICT", "VALIDATION_FAILED", "TECHNICAL_FAILURE", "NOT_SHARED");

    /** Statuses of a hearing bulk shared, or found shared by someone else. */
    public static final List<String> SHARED_BY_BULK = List.of("SUCCESS", "SHARED_ELSEWHERE");

    /** The status of a hearing a batch did not take: never the latest attempt. */
    public static final String IGNORED_FOR_LABEL = "NOT_TAKEN";

    private LabelStatuses() {
    }
}
