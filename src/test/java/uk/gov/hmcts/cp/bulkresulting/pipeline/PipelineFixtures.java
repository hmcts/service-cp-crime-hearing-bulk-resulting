package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.submit.AttendanceType;

/** Synthetic pipeline rows. */
public final class PipelineFixtures {

    /** A batch. */
    public static final UUID BULK = UUID.fromString("b0000000-0000-4000-8000-000000000001");
    /** A hearing. */
    public static final UUID HEARING = UUID.fromString("a0000000-0000-4000-8000-000000000001");
    /** The submitter. */
    public static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    /** The hearing day. */
    public static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    /** First defendant. */
    public static final UUID D1 = UUID.fromString("d0000000-0000-4000-8000-000000000001");
    /** Second defendant. */
    public static final UUID D2 = UUID.fromString("d0000000-0000-4000-8000-000000000002");
    /** A case. */
    public static final UUID C1 = UUID.fromString("c0000000-0000-4000-8000-000000000001");
    /** Another case. */
    public static final UUID C2 = UUID.fromString("c0000000-0000-4000-8000-000000000002");
    /** The batch's court centre. */
    public static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    /** The claim. */
    public static final UUID TOKEN = UUID.fromString("e0000000-0000-4000-8000-000000000001");

    /** The claim's processing deadline, on the database clock: an hour from the class's loading. */
    public static final OffsetDateTime DEADLINE = OffsetDateTime.now().plusHours(1);
    /** The same deadline on the monotonic clock. */
    public static final long DEADLINE_NANOS = System.nanoTime() + Duration.ofHours(1).toNanos();

    /** The draft version the read step found, L: the share is sent at L + 1. */
    public static final int VERSION_READ = 2;
    /** An offence of D1 under the first case. */
    public static final UUID O1 = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    /** An offence of D2 under the second case. */
    public static final UUID O2 = UUID.fromString("f0000000-0000-4000-8000-000000000002");

    /** The time since the row's step started, at the claim. */
    public static final Duration STEP_AGE = Duration.ofSeconds(75);

    private PipelineFixtures() {
    }

    /**
     * Two cases: D1 under the first, D2 and D1 again under the second.
     *
     * @return the targets
     */
    public static ReadTargets targets() {
        return new ReadTargets(List.of(
                new ReadTargets.CaseTargets(C1, List.of(new ReadTargets.DefendantTargets(D1, null, List.of()))),
                new ReadTargets.CaseTargets(C2, List.of(new ReadTargets.DefendantTargets(D2, null, List.of()),
                        new ReadTargets.DefendantTargets(D1, null, List.of())))));
    }

    /**
     * A claimed row.
     *
     * @param step      the step
     * @param pending   the defendant awaited
     * @param confirmed the defendants confirmed
     * @param commandId the current id
     * @param attempts  tries so far
     * @param spent     whether the budget is spent
     * @return the row
     */
    public static PipelineRow row(final Step step, final UUID pending, final List<UUID> confirmed,
                                  final String commandId, final int attempts, final boolean spent) {
        return row(step, pending, confirmed, commandId, attempts, spent, false);
    }

    /**
     * A claimed row, its access re-check passed or not.
     *
     * @param step          the step
     * @param pending       the defendant awaited
     * @param confirmed     the defendants confirmed
     * @param commandId     the current id
     * @param attempts      tries so far
     * @param spent         whether the budget is spent
     * @param recheckPassed whether the re-check has passed
     * @return the row
     */
    public static PipelineRow row(final Step step, final UUID pending, final List<UUID> confirmed,
                                  final String commandId, final int attempts, final boolean spent,
                                  final boolean recheckPassed) {
        return new PipelineRow(new HearingRowRef(BULK, HEARING), 3, TOKEN, step, 1, attempts, pending, confirmed,
                commandId, null, targets(), 1, spent, recheckPassed,
                new BatchFacts(SUBMITTER, DAY, AttendanceType.NOT_PRESENT, BULK, COURT, 2),
                DEADLINE, DEADLINE_NANOS, STEP_AGE, VERSION_READ);
    }

    /**
     * Two cases with an offence each: D1 and O1 under the first, D2 (with a master defendant) and O2
     * under the second.
     *
     * @return the targets
     */
    public static ReadTargets targetsWithOffences() {
        return new ReadTargets(List.of(
                new ReadTargets.CaseTargets(C1, List.of(new ReadTargets.DefendantTargets(D1, null, List.of(O1)))),
                new ReadTargets.CaseTargets(C2, List.of(new ReadTargets.DefendantTargets(D2, D2, List.of(O2))))));
    }

    /**
     * A claimed row with every defendant's attendance confirmed: the share is next.
     *
     * @param step      the step (ATTENDANCE_SENT with no defendant awaited, or SHARE_SENT)
     * @param commandId the current id
     * @param attempts  tries so far
     * @param spent     whether the budget is spent
     * @return the row
     */
    public static PipelineRow shareRow(final Step step, final String commandId, final int attempts,
                                       final boolean spent) {
        return new PipelineRow(new HearingRowRef(BULK, HEARING), 3, TOKEN, step, 1, attempts, null, List.of(D1, D2),
                commandId, null, targetsWithOffences(), 1, spent, true,
                new BatchFacts(SUBMITTER, DAY, AttendanceType.NOT_PRESENT, BULK, COURT, 2),
                DEADLINE, DEADLINE_NANOS, STEP_AGE, VERSION_READ);
    }

    /**
     * A claimed row the read step has recorded at READ (L = {@link #VERSION_READ}, re-check passed):
     * the save is next.
     *
     * @param commandId the current id
     * @param attempts  tries so far
     * @param spent     whether the budget is spent
     * @return the row
     */
    public static PipelineRow saveRow(final String commandId, final int attempts, final boolean spent) {
        return new PipelineRow(new HearingRowRef(BULK, HEARING), 3, TOKEN, Step.READ, 1, attempts, null, List.of(),
                commandId, null, targetsWithOffences(), 1, spent, true,
                new BatchFacts(SUBMITTER, DAY, AttendanceType.NOT_PRESENT, BULK, COURT, 2),
                DEADLINE, DEADLINE_NANOS, STEP_AGE, VERSION_READ);
    }

    /**
     * The save id in attempt 1.
     *
     * @return the id
     */
    public static String saveId() {
        return CorrelationId.save(new HearingRowRef(BULK, HEARING), DAY, 1).value();
    }

    /**
     * The share id in attempt 1.
     *
     * @return the id
     */
    public static String shareId() {
        return CorrelationId.share(new HearingRowRef(BULK, HEARING), DAY, 1).value();
    }

    /**
     * The attendance id for a defendant in attempt 1.
     *
     * @param defendant the defendant
     * @return the id
     */
    public static String attendanceId(final UUID defendant) {
        return CorrelationId.attendance(new HearingRowRef(BULK, HEARING), DAY, 1, defendant).value();
    }
}
