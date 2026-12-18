package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Batches;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.StatusChange;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;

/**
 * Runs one claimed row one action forward. The read (004 User Story 3) reads the hearing as the
 * submitter and records what it decided, sending nothing. A command (User Story 2's attendance)
 * is recorded as sent (b), checked again, sent as the submitter and its result recorded by FR-034. Never moves a row
 * past a sent step on a 2xx: only 005's recorded outcome does (FR-038). Logs identifiers and bounded
 * values only: the batch's log reference, the hearing id, the step and the result. Tells the pipeline's
 * hook of each run's end (outside any transaction), an uncertain send, a repeat once its (b) has
 * committed, a lost write, a committed move to UNCONFIRMED and a wait ended by its deadline.
 */
public class PipelineWorker {

    private static final Logger LOGGER = LoggerFactory.getLogger(PipelineWorker.class);
    private static final String STEP = "step=att";
    private static final String ATT = "att";
    private static final String IN_PROGRESS = "IN_PROGRESS";

    private final HearingRows rows;
    private final HearingCommands commands;
    private final Batches batches;
    private final ReadStep readStep;
    private final PermissionSweep permissionSweep;
    private final ExpiredWaitRule expiredWaitRule;
    private final UnconfirmedMove unconfirmedMove;
    private final Settings settings;
    private final PipelineObserver observer;
    private final Clock clock;

    /**
     * The worker's timings.
     *
     * @param eventWait    how long a sent command waits for its outcome
     * @param sendWindow   the send window, checked by the write guard
     * @param callTime     the time a call may take (connect + read timeout); the pre-send check needs
     *                     it plus the write reserve left before the processing deadline
     * @param writeReserve the write reserve: the answer must arrive by the monotonic deadline less it
     * @param backoff      back-off and budget
     */
    public record Settings(Duration eventWait, Duration sendWindow, Duration callTime, Duration writeReserve,
                           Backoff backoff) {
    }

    /**
     * Creates the worker.
     *
     * @param rows            the row store
     * @param commands        hearing's commands
     * @param batches         the share's read of its batch
     * @param readStep        the read step
     * @param permissionSweep the permission sweep
     * @param expiredWaitRule the expired-wait rule
     * @param unconfirmedMove the move to UNCONFIRMED
     * @param settings        the timings
     * @param observer        the pipeline's hook
     * @param clock           the clock the share's date is read from, in Europe/London
     */
    public PipelineWorker(final HearingRows rows, final HearingCommands commands, final Batches batches,
                          final ReadStep readStep, final PermissionSweep permissionSweep,
                          final ExpiredWaitRule expiredWaitRule, final UnconfirmedMove unconfirmedMove,
                          final Settings settings, final PipelineObserver observer, final Clock clock) {
        this.rows = rows;
        this.commands = commands;
        this.batches = batches;
        this.clock = clock;
        this.readStep = readStep;
        this.permissionSweep = permissionSweep;
        this.expiredWaitRule = expiredWaitRule;
        this.unconfirmedMove = unconfirmedMove;
        this.settings = settings;
        this.observer = observer;
    }

    /**
     * Advances one claimed row.
     *
     * @param row the row, as claimed
     */
    public void run(final PipelineRow row) {
        final long started = System.nanoTime();
        final NextAction action = StepPlanner.plan(row);
        try {
            advance(row, action);
        } finally {
            observer.stepRunEnded(stepOf(row, action), Duration.ofNanos(System.nanoTime() - started));
        }
    }

    /** The step a run serves, as the hook names it: {@code read}, {@code save}, {@code att} or {@code share}. */
    private static String stepOf(final PipelineRow row, final NextAction action) {
        final String step;
        if (action instanceof NextAction.Read) {
            step = "read";
        } else if (action instanceof NextAction.SendAttendance || action instanceof NextAction.AwaitOutcome) {
            step = ATT;
        } else if (action instanceof NextAction.Share || row.step() == Step.SHARE_SENT) {
            step = "share";
        } else {
            step = "save";
        }
        return step;
    }

    private void advance(final PipelineRow row, final NextAction action) {
        if (action instanceof NextAction.Read) {
            read(row);
        } else if (action instanceof NextAction.SendAttendance send) {
            sendAttendance(row, send.defendantId());
        } else if (action instanceof NextAction.AwaitOutcome) {
            expiredWait(row);
        } else {
            LOGGER.info("Pipeline run: batch={}, hearing={}, step={}, {}", row.batch().logRef(), row.ref().hearingId(),
                    row.step(), action instanceof NextAction.Share
                            ? "every attendance confirmed, the share step is not built"
                            : "needs a step not built");
            waitAgain(row);
        }
    }

    private void read(final PipelineRow row) {
        if (row.attempts() > 0 && row.budgetSpent()) {
            finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null);
            LOGGER.info("Pipeline run: batch={}, hearing={}, step=read, result=budget-spent", row.batch().logRef(),
                    row.ref().hearingId());
        } else {
            final String result = switch (readStep.read(row)) {
                case ReadDecision.Recorded recorded -> {
                    if (!rows.recordRead(row, recorded.versionRead(), recorded.targets())) {
                        lost(row, "read");
                    }
                    yield "read";
                }
                case ReadDecision.Settled settled -> {
                    finish(row, row.rowVersion(), settled.outcome(), settled.detail());
                    yield settled.outcome().failureCode() == null ? settled.outcome().status()
                            : settled.outcome().status() + ";code=" + settled.outcome().failureCode();
                }
                case ReadDecision.SharedElsewhere shared -> {
                    if (!rows.finishShared(row, row.rowVersion(), shared.sharedBy(), shared.sharedOn())) {
                        lost(row, "finish");
                    }
                    yield "SHARED_ELSEWHERE";
                }
                case ReadDecision.BackOff backOff -> {
                    if (!rows.backOff(row, settings.backoff().delay(row.attempts() + 1), settings.backoff().budget(),
                            backOff.detail(), backOff.recheckPassed())) {
                        lost(row, "back-off");
                    }
                    yield "back-off";
                }
                case ReadDecision.PermissionWithdrawn withdrawn -> {
                    if (!permissionSweep.sweep(row, withdrawn.detail())) {
                        lost(row, "sweep");
                    }
                    yield "NOT_ELIGIBLE;code=PERMISSION_WITHDRAWN";
                }
            };
            LOGGER.info("Pipeline run: batch={}, hearing={}, step=read, result={}", row.batch().logRef(),
                    row.ref().hearingId(), result);
        }
    }

    private void sendAttendance(final PipelineRow row, final UUID defendantId) {
        final String correlationId = CorrelationId.attendance(row.ref(), row.batch().hearingDate(), row.attempt(),
                defendantId).value();
        final boolean retry = correlationId.equals(row.commandCorrelationId()) && row.attempts() > 0;
        if (retry && row.budgetSpent()) {
            finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null);
        } else {
            final long prepared = System.nanoTime();
            rows.recordAttendanceSent(row, correlationId, defendantId, settings.eventWait())
                    .ifPresentOrElse(version -> send(row, version, retry, correlationId, defendantId, prepared),
                            () -> lost(row, "record"));
        }
    }

    private void expiredWait(final PipelineRow row) {
        final ExpiredWaitDecision decision = expiredWaitRule.decide(row.step(), row.commandCorrelationId(),
                row.repeatUsedCorrelationId());
        if (decision == ExpiredWaitDecision.REPEAT) {
            observer.waitEndedByDeadline(ATT, row.stepAge());
            repeat(row);
        } else if (decision == ExpiredWaitDecision.UNCONFIRM) {
            observer.waitEndedByDeadline(ATT, row.stepAge());
            if (unconfirmedMove.moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken())) {
                observer.movedToUnconfirmed(new StatusChange(StatusChange.WORKER,
                        new BulkRef(row.ref().bulkId(), row.batch().logRef()), row.ref().hearingId(), IN_PROGRESS,
                        "UNCONFIRMED", row.step(), row.attempt(), null, null, null));
            } else {
                lost(row, "unconfirm");
            }
        } else {
            waitAgain(row);
        }
    }

    private void repeat(final PipelineRow row) {
        if (row.budgetSpent()) {
            finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null);
        } else {
            final long prepared = System.nanoTime();
            final Optional<Integer> version = rows.recordRepeatSent(row, settings.eventWait());
            version.ifPresentOrElse(written -> {
                observer.attendanceRepeated();
                send(row, written, true, row.commandCorrelationId(), row.pendingDefendantId(), prepared);
            },
                    () -> lost(row, "repeat"));
        }
    }

    /**
     * Sends a command recorded as sent; its send window started on the monotonic clock just before
     * that (b) was committed ({@code prepared}), and the command client's write guard checks it.
     */
    private void send(final PipelineRow row, final int version, final boolean retry, final String correlationId,
                      final UUID defendantId, final long prepared) {
        // A whole call must fit before the request's own end, D less the write reserve.
        if (rows.mayStillSend(row, version, retry, settings.callTime().plus(settings.writeReserve()))) {
            final CallResult result = commands.attendance(new AttendanceCommand(row.batch().submitterId(),
                    correlationId, row.ref().hearingId(), defendantId, row.batch().hearingDate(),
                    row.batch().attendance()), new SendWindow(prepared, settings.sendWindow(),
                    row.deadlineNanos() - settings.writeReserve().toNanos()));
            record(row, version, result);
        } else {
            LOGGER.info("Pipeline run: batch={}, hearing={}, step=att, not sent: the pre-send check failed",
                    row.batch().logRef(), row.ref().hearingId());
            rollBack(row, version, STEP + ";failure=pre-send-check");
        }
    }

    private void record(final PipelineRow row, final int version, final CallResult result) {
        final String outcome = switch (result) {
            case CallResult.Accepted accepted -> released(row, version, accepted);
            case CallResult.Uncertain uncertain -> {
                observer.commandUncertain(ATT);
                yield released(row, version, uncertain);
            }
            case CallResult.NotSent notSent -> {
                rollBack(row, version, detail(notSent.detail()));
                yield "not-sent";
            }
            case CallResult.Refused refused -> {
                finish(row, version, FinalOutcome.NOT_PERMITTED, detail("status=" + refused.status()));
                yield "refused";
            }
            case CallResult.Rejected rejected -> {
                finish(row, version, FinalOutcome.REQUEST_REJECTED, detail("status=" + rejected.status()));
                yield "rejected";
            }
        };
        LOGGER.info("Pipeline run: batch={}, hearing={}, step=att, result={}", row.batch().logRef(),
                row.ref().hearingId(), outcome);
    }

    private String released(final PipelineRow row, final int version, final CallResult result) {
        if (!rows.release(row, version)) {
            lost(row, "release");
        }
        return result instanceof CallResult.Accepted ? "accepted" : "uncertain";
    }

    private void waitAgain(final PipelineRow row) {
        if (!rows.waitAgain(row, settings.eventWait())) {
            lost(row, "wait");
        }
    }

    private void rollBack(final PipelineRow row, final int version, final String cause) {
        if (!rows.rollBackNotSent(row, version, settings.backoff().delay(row.attempts() + 1),
                settings.backoff().budget(), cause)) {
            lost(row, "rollback");
        }
    }

    private void finish(final PipelineRow row, final int version, final FinalOutcome outcome, final String detail) {
        if (!rows.finish(row, version, outcome, detail)) {
            lost(row, "finish");
        }
    }

    private void lost(final PipelineRow row, final String write) {
        observer.writeLost();
        LOGGER.info("Pipeline run: batch={}, hearing={}, write={} lost its compare-and-set; the row moved on",
                row.batch().logRef(), row.ref().hearingId(), write);
    }

    private static String detail(final String cause) {
        return STEP + ";dependency=hearing;" + cause;
    }
}
