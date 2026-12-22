package uk.gov.hmcts.cp.bulkresulting.events.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId.CommandStep;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;
import uk.gov.hmcts.cp.bulkresulting.support.CapturedLogs.MdcFixingAppender;

/** One line about a kept event: its MDC fields for that line only, and the command reference. Synthetic ids. */
class OutcomeLogLineTest {

    private static final UUID EVENT = UUID.fromString("e1000000-0000-4000-8000-000000000001");
    private static final UUID BULK = UUID.fromString("b1000000-0000-4000-8000-000000000001");
    private static final UUID HEARING = UUID.fromString("a1000000-0000-4000-8000-000000000001");
    private static final UUID DEFENDANT = UUID.fromString("d1000000-0000-4000-8000-000000000001");
    private static final UUID OTHER_DEFENDANT = UUID.fromString("d1000000-0000-4000-8000-000000000002");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final String NAME = "public.hearing.defendant-attendance-updated";
    private static final String COMMAND_REF = "commandRef";
    private static final String HEARING_ID = "hearingId";

    private final Logger logger = (Logger) LoggerFactory.getLogger(OutcomeLogLineTest.class);
    private final MdcFixingAppender appender = new MdcFixingAppender();

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        MDC.clear();
    }

    private static CorrelationId attendance(final UUID defendant) {
        return new CorrelationId(BULK, HEARING, DAY, 1, CommandStep.ATTENDANCE, defendant);
    }

    private static ReadTargets readOnly(final UUID defendant) {
        return new ReadTargets(List.of(new ReadTargets.CaseTargets(UUID.randomUUID(),
                List.of(new ReadTargets.DefendantTargets(defendant, null, List.of())))));
    }

    private Map<String, String> written(final OutcomeLogLine line) {
        line.writeTo(logger);
        assertThat(appender.list).hasSize(1);
        return appender.list.getFirst().getMDCPropertyMap();
    }

    @Test
    void command_ref_of_an_attendance_with_no_targets_read_should_be_left_out() {
        final Map<String, String> fields = written(OutcomeLogLine.about(EVENT, NAME)
                .command(attendance(DEFENDANT), new OutcomeLogLine.RowFacts(null, "IN_PROGRESS", null))
                .info("Kept event applied: event={}", NAME));

        assertThat(fields).containsEntry(HEARING_ID, HEARING.toString()).containsEntry("step", "att")
                .doesNotContainKey(COMMAND_REF);
    }

    @Test
    void command_ref_of_an_attendance_whose_defendant_was_not_read_should_be_left_out() {
        final Map<String, String> fields = written(OutcomeLogLine.about(EVENT, NAME)
                .command(attendance(DEFENDANT), new OutcomeLogLine.RowFacts(null, "IN_PROGRESS",
                        readOnly(OTHER_DEFENDANT)))
                .info("Kept event applied: event={}", NAME));

        assertThat(fields).containsEntry(HEARING_ID, HEARING.toString()).doesNotContainKey(COMMAND_REF);
    }

    @Test
    void command_ref_of_an_attendance_whose_defendant_was_read_should_carry_its_position() {
        final Map<String, String> fields = written(OutcomeLogLine.about(EVENT, NAME)
                .command(attendance(DEFENDANT), new OutcomeLogLine.RowFacts(null, "IN_PROGRESS", readOnly(DEFENDANT)))
                .info("Kept event applied: event={}", NAME));

        assertThat(fields).containsEntry(COMMAND_REF, BULK + ":" + HEARING + ":2026-12-01:1:att:1");
    }

    @Test
    void write_to_should_put_back_an_mdc_value_the_line_overwrote_and_remove_one_it_added() {
        MDC.put(HEARING_ID, "held-before");

        final Map<String, String> fields = written(OutcomeLogLine.about(EVENT, NAME)
                .command(attendance(DEFENDANT), OutcomeLogLine.RowFacts.NONE)
                .warn(OutcomeLogLine.IN_ERROR, NAME, "PAYLOAD_MISMATCH"));

        final ILoggingEvent line = appender.list.getFirst();
        assertThat(line.getLevel()).isEqualTo(Level.WARN);
        assertThat(line.getFormattedMessage()).isEqualTo("Kept event in ERROR: event=" + NAME
                + ", reason=PAYLOAD_MISMATCH");
        assertThat(fields).containsEntry(HEARING_ID, HEARING.toString()).containsEntry("eventId", EVENT.toString());
        assertThat(MDC.get(HEARING_ID)).isEqualTo("held-before");
        assertThat(MDC.get("eventId")).isNull();
        assertThat(MDC.get("bulkId")).isNull();
    }
}
