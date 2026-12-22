package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.Batches;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.BulkRef;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitDecision;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingCommands;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.HearingRows;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ResultDefinitions;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.StatusChange;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.submit.TemplateLine;

/**
 * Runs one claimed row one action forward. The read (004 User Story 3) reads the hearing as the
 * submitter and records what it decided, sending nothing. A command (User Story 1's save and share,
 * User Story 2's attendance) is recorded as sent (b), checked again, sent as the submitter and its
 * result recorded by FR-034. The save is built before its (b) from the batch's stored template, the
 * targets read and reference data's notepad definitions of the template's short codes on the hearing
 * date, read as the submitter ({@link DraftBuilder}), at the version read plus one; a line that cannot be drafted makes the row
 * TECHNICAL_FAILURE (TEMPLATE_LINK) before any command. The share is built before its (b) from the
 * batch's stored template and clerk ({@link ShareLineBuilder}), at the version read plus one, with
 * today's date in Europe/London. A save or share recorded as sent is never sent again in its attempt
 * (FR-036): past its deadline it goes to the expired-wait rule, and a REPEAT, which only an attendance
 * can have, waits again. Never moves a row
 * past a sent step on a 2xx: only 005's recorded outcome does (FR-038). Logs identifiers and bounded
 * values only: the batch's log reference, the hearing id, the step and the result. Tells the pipeline's
 * hook of each run's end (outside any transaction), an uncertain send, a repeat once its (b) has
 * committed, a lost write, a committed move to UNCONFIRMED and a wait ended by its deadline.
 */
public class PipelineWorker {

    private static final Logger LOGGER = LoggerFactory.getLogger(PipelineWorker.class);
    private static final ZoneId LONDON = ZoneId.of("Europe/London");
    private static final String ATT = "att";
    private static final String SHARE_STEP = "share";
    private static final String SAVE_STEP = "save";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final String REFERENCE_DATA = "step=save;dependency=referencedata;";
    private static final String STATUS = "status=";

    private final HearingRows rows;
    private final HearingCommands commands;
    private final Batches batches;
    private final ResultDefinitions definitions;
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
     * @param idleLimit    {@code idle_in_transaction_session_timeout}: reference data's answers must be in
     *                     by the monotonic deadline less the write reserve and this, so a back-off can still
     *                     be written
     * @param backoff      back-off and budget
     */
    public record Settings(Duration eventWait, Duration sendWindow, Duration callTime, Duration writeReserve,
                           Duration idleLimit, Backoff backoff) {
    }

    /**
     * Creates the worker.
     *
     * @param rows            the row store
     * @param commands        hearing's commands
     * @param batches         the share's read of its batch
     * @param definitions     reference data's notepad definitions, for the save
     * @param readStep        the read step
     * @param permissionSweep the permission sweep
     * @param expiredWaitRule the expired-wait rule
     * @param unconfirmedMove the move to UNCONFIRMED
     * @param settings        the timings
     * @param observer        the pipeline's hook
     * @param clock           the clock the share's date is read from, in Europe/London
     */
    public PipelineWorker(final HearingRows rows, final HearingCommands commands, final Batches batches,
                          final ResultDefinitions definitions, final ReadStep readStep, final PermissionSweep permissionSweep,
                          final ExpiredWaitRule expiredWaitRule, final UnconfirmedMove unconfirmedMove,
                          final Settings settings, final PipelineObserver observer, final Clock clock) {
        this.rows = rows;
        this.commands = commands;
        this.batches = batches;
        this.definitions = definitions;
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
        } else if (action instanceof NextAction.Save) {
            step = SAVE_STEP;
        } else if (action instanceof NextAction.SendAttendance) {
            step = ATT;
        } else if (action instanceof NextAction.Share) {
            step = SHARE_STEP;
        } else {
            step = sentStep(row.step());
        }
        return step;
    }

    /** The command a step recorded as sent belongs to, as the hook and the failure detail name it. */
    private static String sentStep(final Step step) {
        final String name;
        if (step == Step.DRAFT_SENT) {
            name = SAVE_STEP;
        } else if (step == Step.SHARE_SENT) {
            name = SHARE_STEP;
        } else {
            name = ATT;
        }
        return name;
    }

    private void advance(final PipelineRow row, final NextAction action) {
        if (action instanceof NextAction.Read) {
            read(row);
        } else if (action instanceof NextAction.Save) {
            save(row);
        } else if (action instanceof NextAction.SendAttendance send) {
            sendAttendance(row, send.defendantId());
        } else if (action instanceof NextAction.Share) {
            share(row);
        } else {
            expiredWait(row);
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
                case ReadDecision.Succeeded succeeded -> {
                    if (!rows.finishSuccess(row, row.rowVersion(), succeeded.sharedBy(), succeeded.sharedOn())) {
                        lost(row, "finish");
                    }
                    yield "SUCCESS";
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
                    .ifPresentOrElse(version -> send(row, version, retry, ATT, window -> commands.attendance(
                            new AttendanceCommand(row.batch().submitterId(), correlationId, row.ref().hearingId(),
                                    defendantId, row.batch().hearingDate(), row.batch().attendance()), window),
                                    prepared),
                            () -> lost(row, "record"));
        }
    }

    /**
     * The save (FR-025, FR-027): the row has been read. With a spent budget (a retry of the save, or a
     * reference data read that has backed off) the row fails with no call. Otherwise reference data's
     * notepad definitions of the template's short codes are read as the submitter (once per short code per
     * batch on each instance while held, answered by the monotonic deadline less the write reserve and the
     * idle limit; later is a back-off), the draft is built and the save recorded as sent at the version
     * read plus one; a retry of a save shown not sent reuses the attempt's id.
     */
    // The unreadable case names its pattern variable for the exhaustive switch; it carries nothing.
    @SuppressWarnings("PMD.UnusedLocalVariable")
    private void save(final PipelineRow row) {
        if (row.versionRead() == null) {
            throw new IllegalStateException("A row at the save has no version read");
        }
        if (row.attempts() > 0 && row.budgetSpent()) {
            finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null);
            LOGGER.info("Pipeline run: batch={}, hearing={}, step=save, result=budget-spent", row.batch().logRef(),
                    row.ref().hearingId());
        } else {
            final List<TemplateLine> template = batches.shareBatch(row.ref().bulkId()).template();
            final List<String> shortCodes = template.stream().map(TemplateLine::shortCode).distinct().toList();
            final long answerBy = row.deadlineNanos() - settings.writeReserve().toNanos()
                    - settings.idleLimit().toNanos();
            switch (definitions.definitions(row.ref().bulkId(), shortCodes, row.batch().hearingDate(),
                    row.batch().submitterId(), answerBy)) {
                case QueryResult.Ok<Map<String, ResultDefinition>> read -> draft(row, template, read.value());
                case QueryResult.Refused<Map<String, ResultDefinition>> refused -> settle(row,
                        FinalOutcome.NOT_PERMITTED, REFERENCE_DATA + STATUS + refused.status());
                case QueryResult.Unavailable<Map<String, ResultDefinition>> unavailable -> {
                    if (!rows.backOff(row, settings.backoff().delay(row.attempts() + 1), settings.backoff().budget(),
                            REFERENCE_DATA + unavailable.detail(), row.recheckPassed())) {
                        lost(row, "back-off");
                    }
                    LOGGER.info("Pipeline run: batch={}, hearing={}, step=save, result=back-off",
                            row.batch().logRef(), row.ref().hearingId());
                }
                case QueryResult.Rejected<Map<String, ResultDefinition>> rejected -> settle(row,
                        FinalOutcome.REQUEST_REJECTED, REFERENCE_DATA + STATUS + rejected.status());
                case QueryResult.Unreadable<Map<String, ResultDefinition>> unreadable -> settle(row,
                        FinalOutcome.UNREADABLE_RESPONSE, REFERENCE_DATA + "failure=unreadable");
            }
        }
    }

    /** Builds the draft from the definitions read and sends it, or fails the row when it cannot be drafted. */
    private void draft(final PipelineRow row, final List<TemplateLine> template,
                       final Map<String, ResultDefinition> read) {
        switch (DraftBuilder.lines(row.ref(), row.readTargets(), template, read, row.batch().hearingDate())) {
            case DraftBuilder.Undraftable undraftable -> settle(row, FinalOutcome.TEMPLATE_LINK,
                    REFERENCE_DATA + undraftable.detail());
            case DraftBuilder.Built built -> {
                final String correlationId = CorrelationId.save(row.ref(), row.batch().hearingDate(), row.attempt())
                        .value();
                // The pre-send check tests the step's budget whenever one is running: on a retry of the save,
                // and on a first save after a back-off of the step (reference data), whose id is new (FR-035).
                final boolean budgetRunning = row.attempts() > 0;
                final SaveCommand command = new SaveCommand(row.batch().submitterId(), correlationId,
                        row.ref().hearingId(), row.batch().hearingDate(), row.versionRead() + 1, built.lines());
                final long prepared = System.nanoTime();
                rows.recordSaveSent(row, correlationId, settings.eventWait())
                        .ifPresentOrElse(version -> send(row, version, budgetRunning, SAVE_STEP,
                                        window -> commands.save(command, window), prepared),
                                () -> lost(row, "record"));
            }
        }
    }

    /** A final move of the save step before any command, logged with its outcome. */
    private void settle(final PipelineRow row, final FinalOutcome outcome, final String detail) {
        finish(row, row.rowVersion(), outcome, detail);
        LOGGER.info("Pipeline run: batch={}, hearing={}, step=save, result={};code={}", row.batch().logRef(),
                row.ref().hearingId(), outcome.status(), outcome.failureCode());
    }

    /**
     * The share (FR-031): every defendant's attendance is confirmed in this attempt. Built before its
     * (b), with {@code sharedDate} today in Europe/London fixed in the body; a retry of a share shown not
     * sent reuses the attempt's id.
     */
    private void share(final PipelineRow row) {
        if (row.versionRead() == null) {
            throw new IllegalStateException("A row at the share has no version read");
        }
        final String correlationId = CorrelationId.share(row.ref(), row.batch().hearingDate(), row.attempt()).value();
        final boolean retry = correlationId.equals(row.commandCorrelationId()) && row.attempts() > 0;
        if (retry && row.budgetSpent()) {
            finish(row, row.rowVersion(), FinalOutcome.DEPENDENCY_UNAVAILABLE, null);
        } else {
            final ShareBatch batch = batches.shareBatch(row.ref().bulkId());
            final LocalDate today = LocalDate.ofInstant(clock.instant(), LONDON);
            final ShareCommand command = new ShareCommand(row.batch().submitterId(), correlationId,
                    row.ref().hearingId(), row.batch().hearingDate(), row.versionRead() + 1, batch.clerk(),
                    ShareLineBuilder.lines(row.ref(), row.readTargets(), batch.template(), row.batch().hearingDate(),
                            today, batch.clerk()));
            final long prepared = System.nanoTime();
            rows.recordShareSent(row, correlationId, settings.eventWait())
                    .ifPresentOrElse(version -> send(row, version, retry, SHARE_STEP,
                                    window -> commands.share(command, window), prepared),
                            () -> lost(row, "record"));
        }
    }

    private void expiredWait(final PipelineRow row) {
        final String step = sentStep(row.step());
        final ExpiredWaitDecision decision = expiredWaitRule.decide(row.step(), row.commandCorrelationId(),
                row.repeatUsedCorrelationId());
        if (decision == ExpiredWaitDecision.REPEAT && row.step() == Step.ATTENDANCE_SENT) {
            observer.waitEndedByDeadline(step, row.stepAge());
            repeat(row);
        } else if (decision == ExpiredWaitDecision.UNCONFIRM) {
            observer.waitEndedByDeadline(step, row.stepAge());
            if (unconfirmedMove.moveToUnconfirmed(row.ref(), row.rowVersion(), row.claimToken())) {
                observer.movedToUnconfirmed(new StatusChange(StatusChange.WORKER,
                        new BulkRef(row.ref().bulkId(), row.batch().logRef()), row.ref().hearingId(), IN_PROGRESS,
                        "UNCONFIRMED", row.step(), row.attempt(), null, null, null));
            } else {
                lost(row, "unconfirm");
            }
        } else {
            if (decision == ExpiredWaitDecision.REPEAT) {
                LOGGER.info("Pipeline run: batch={}, hearing={}, step={}, a repeat is for an attendance only;"
                        + " nothing is sent again", row.batch().logRef(), row.ref().hearingId(), step);
            }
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
                send(row, written, true, ATT, window -> commands.attendance(new AttendanceCommand(
                        row.batch().submitterId(), row.commandCorrelationId(), row.ref().hearingId(),
                        row.pendingDefendantId(), row.batch().hearingDate(), row.batch().attendance()), window),
                        prepared);
            },
                    () -> lost(row, "repeat"));
        }
    }

    /**
     * Sends a command recorded as sent; its send window started on the monotonic clock just before
     * that (b) was committed ({@code prepared}), and the command client's write guard checks it.
     */
    private void send(final PipelineRow row, final int version, final boolean retry, final String step,
                      final Function<SendWindow, CallResult> call, final long prepared) {
        // A whole call must fit before the request's own end, D less the write reserve.
        if (rows.mayStillSend(row, version, retry, settings.callTime().plus(settings.writeReserve()))) {
            record(row, version, step, call.apply(new SendWindow(prepared, settings.sendWindow(),
                    row.deadlineNanos() - settings.writeReserve().toNanos())));
        } else {
            LOGGER.info("Pipeline run: batch={}, hearing={}, step={}, not sent: the pre-send check failed",
                    row.batch().logRef(), row.ref().hearingId(), step);
            rollBack(row, version, "step=" + step + ";failure=pre-send-check");
        }
    }

    private void record(final PipelineRow row, final int version, final String step, final CallResult result) {
        final String outcome = switch (result) {
            case CallResult.Accepted accepted -> released(row, version, accepted);
            case CallResult.Uncertain uncertain -> {
                observer.commandUncertain(step);
                yield released(row, version, uncertain);
            }
            case CallResult.NotSent notSent -> {
                rollBack(row, version, detail(step, notSent.detail()));
                yield "not-sent";
            }
            case CallResult.Refused refused -> {
                finish(row, version, FinalOutcome.NOT_PERMITTED, detail(step, STATUS + refused.status()));
                yield "refused";
            }
            case CallResult.Rejected rejected -> {
                finish(row, version, FinalOutcome.REQUEST_REJECTED, detail(step, STATUS + rejected.status()));
                yield "rejected";
            }
        };
        LOGGER.info("Pipeline run: batch={}, hearing={}, step={}, result={}", row.batch().logRef(),
                row.ref().hearingId(), step, outcome);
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

    private static String detail(final String step, final String cause) {
        return "step=" + step + ";dependency=hearing;" + cause;
    }
}
