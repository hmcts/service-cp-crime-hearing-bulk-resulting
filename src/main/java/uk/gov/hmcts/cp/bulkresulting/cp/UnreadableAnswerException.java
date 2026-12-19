package uk.gov.hmcts.cp.bulkresulting.cp;

import java.io.Serial;

/** A pipeline query's 2xx that lacks what the step needs. Carries no text from the answer. */
final class UnreadableAnswerException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** Creates the exception. */
    /* default */ UnreadableAnswerException() {
        super("the answer lacks what the pipeline needs");
    }
}
