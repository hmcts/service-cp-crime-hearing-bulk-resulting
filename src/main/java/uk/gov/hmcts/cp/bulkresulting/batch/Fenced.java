package uk.gov.hmcts.cp.bulkresulting.batch;

/**
 * How one fenced change of a reconcile run ended (006 plan.md, Run, lock and fence; FR-006, FR-009).
 *
 * @param <T> what the change returns
 */
public sealed interface Fenced<T> permits Fenced.Done, Fenced.CutOff, Fenced.Failed {

    /**
     * The change committed.
     *
     * @param value what the change returned
     * @param <T>   its type
     */
    record Done<T>(T value) implements Fenced<T> {
    }

    /**
     * The fence refused the change and nothing of it landed: the run's turn has ended.
     *
     * @param reason why
     * @param <T>    the change's type
     */
    record CutOff<T>(Reason reason) implements Fenced<T> {
    }

    /**
     * A database failure other than the fence's own, or a deadlock or serialisation failure still
     * failing after its retries: nothing of the change landed.
     *
     * @param sqlState the failure's SQLSTATE, or null when none was given
     * @param <T>      the change's type
     */
    record Failed<T>(String sqlState) implements Fenced<T> {
    }

    /** Why a change was cut off. */
    enum Reason {
        /** No time was left before the cutoff to start it. */
        NO_TIME_LEFT,
        /** The lease row no longer matches this run's lease, or the cutoff had passed. */
        LEASE_LOST,
        /** V5's cutoff check refused its commit ({@code BR001}). */
        COMMIT_REFUSED,
        /** A lock, statement or idle timeout, each set to the time left, ended it. */
        TIMED_OUT
    }
}
