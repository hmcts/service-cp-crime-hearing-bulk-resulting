package uk.gov.hmcts.cp.bulkresulting.telemetry;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.lang.reflect.RecordComponent;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitSummary;

@DisplayName("The default submit observer (003 FR-033, plan: Logging)")
class LoggingSubmitObserverTest {

    private static final UUID COURT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BULK_ID = UUID.fromString("b1000000-0000-4000-8000-000000000001");
    private static final UUID BATCH_REF = UUID.fromString("f0000000-0000-4000-8000-000000000009");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final String ELAPSED = "elapsedMs=1234";

    private final LoggingSubmitObserver observer = new LoggingSubmitObserver();
    private final Logger logger = (Logger) LoggerFactory.getLogger(LoggingSubmitObserver.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void capture() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void release() {
        logger.detachAppender(logs);
    }

    @Test
    void an_accepted_submit_should_write_one_info_line_with_its_outcome_court_date_reference_counts_calls_and_time() {
        observer.submitFinished(new SubmitSummary(SubmitSummary.ACCEPTED, COURT, DAY, BULK_ID, null, 3, 2, 1,
                Map.of("hearing", 3, "listing", 2, "referencedata", 4, "usersgroups", 1), Duration.ofMillis(1234)));

        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.INFO);
            assertThat(event.getFormattedMessage()).startsWith("submit completed").contains("outcome=accepted",
                    "courtCentreId=" + COURT, "hearingDate=2026-12-01", "bulkId=" + BULK_ID, "requested=3", "taken=2",
                    "notTaken=1", "calls={hearing=3, listing=2, referencedata=4, usersgroups=1}", ELAPSED)
                    .doesNotContain("batchRef");
        });
    }

    @Test
    void a_withheld_bulk_id_should_be_written_as_its_batch_ref_only() {
        observer.submitFinished(new SubmitSummary(SubmitSummary.ACCEPTED, COURT, DAY, null, BATCH_REF, 1, 1, 0,
                Map.of(), Duration.ofMillis(1234)));

        assertThat(logs.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                .contains("batchRef=" + BATCH_REF).doesNotContain("bulkId"));
    }

    @Test
    void a_refusal_before_the_court_and_reference_are_decided_should_write_only_what_was_decided() {
        observer.submitFinished(new SubmitSummary("HEARING_NOT_AT_COURT", null, null, null, null, 2, 0, 0,
                Map.of("hearing", 2), Duration.ofMillis(1234)));

        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.INFO);
            assertThat(event.getFormattedMessage()).startsWith("submit completed")
                    .contains("outcome=HEARING_NOT_AT_COURT", "requested=2", "taken=0", "notTaken=0",
                            "calls={hearing=2}", ELAPSED)
                    .doesNotContain("courtCentreId").doesNotContain("hearingDate").doesNotContain("bulkId")
                    .doesNotContain("batchRef");
        });
    }

    @Test
    void a_request_refusal_with_no_body_bound_should_write_the_requested_count_as_unknown() {
        observer.submitFinished(new SubmitSummary("INVALID_REQUEST", null, null, null, null, null, 0, 0, Map.of(),
                Duration.ZERO));

        assertThat(logs.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                .contains("outcome=INVALID_REQUEST", "requested=unknown", "taken=0", "notTaken=0"));
    }

    @Test
    void the_summary_should_carry_identifiers_and_counts_only() {
        assertThat(Arrays.stream(SubmitSummary.class.getRecordComponents()).map(RecordComponent::getName))
                .containsExactly("outcome", "courtCentreId", "hearingDate", "bulkId", "batchRef", "requested", "taken",
                        "notTaken", "calls", "elapsed");
    }
}
