package uk.gov.hmcts.cp.bulkresulting.events.jms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.hmcts.cp.bulkresulting.events.PayloadFields;
import uk.gov.hmcts.cp.bulkresulting.events.ReceivedEvent;

class EnvelopeReaderTest {

    private static final String ID = "11111111-0000-4000-8000-000000000001";
    private static final String HEARING = "a0000000-0000-4000-8000-000000000001";
    private static final String DEFENDANT = "d0000000-0000-4000-8000-000000000001";

    private static String envelope(final String name, final String payload) {
        return """
                {"_metadata": {"id": "%s", "name": "%s", "correlation": {"client": "corr"},
                               "context": {"user": "not-read"}}%s}""".formatted(ID, name, payload);
    }

    @Test
    void the_created_time_should_be_read_for_the_lag_and_an_absent_or_unreadable_one_should_not_fail() {
        final String created = """
                {"_metadata": {"id": "%s", "name": "public.hearing.draft-result-saved", "createdAt": "%s"}}""";

        assertThat(EnvelopeReader.read(created.formatted(ID, "2026-12-01T10:15:30.123Z")).createdAt())
                .isEqualTo(Instant.parse("2026-12-01T10:15:30.123Z"));
        assertThat(EnvelopeReader.read(created.formatted(ID, "2026-12-01T11:15:30+01:00")).createdAt())
                .isEqualTo(Instant.parse("2026-12-01T10:15:30Z"));
        assertThat(EnvelopeReader.read(created.formatted(ID, "yesterday")).createdAt()).isNull();
        assertThat(EnvelopeReader.read(envelope("public.hearing.draft-result-saved", "")).createdAt()).isNull();
    }

    @Test
    void an_attendance_event_should_read_its_ids_and_day_only() {
        final ReceivedEvent event = EnvelopeReader.read(envelope("public.hearing.defendant-attendance-updated", """
                , "hearingId": "%s", "defendantId": "%s",
                  "attendanceDay": {"day": "2026-12-01", "attendanceType": "NOT_PRESENT"}""".formatted(HEARING, DEFENDANT)));

        assertThat(event.eventId()).isEqualTo(UUID.fromString(ID));
        assertThat(event.correlationId()).isEqualTo("corr");
        assertThat(event.payload()).isEqualTo(new PayloadFields(false, UUID.fromString(HEARING),
                UUID.fromString(DEFENDANT), LocalDate.of(2026, 12, 1), null, null, null, null));
    }

    @Test
    void a_rejection_should_read_its_error_and_info_and_bounded_rules() {
        final ReceivedEvent failed = EnvelopeReader.read(envelope("public.hearing.manage-results-failed", """
                , "hearingId": "%s", "error": {"type": "VERSION", "code": "101", "reason": "free text"},
                  "metaData": {"hearingDay": "2026-12-01", "lastUpdatedVersion": 3, "userName": "not read"}"""
                .formatted(HEARING)));
        final ReceivedEvent validation = EnvelopeReader.read(envelope("public.hearing.results-validation-failed", """
                , "hearingId": "%s", "hearingDay": "2026-12-01", "rulesEvaluated": ["R1", "R.2"]""".formatted(HEARING)));
        final ReceivedEvent unbounded = EnvelopeReader.read(envelope("public.hearing.results-validation-failed", """
                , "hearingId": "%s", "rulesEvaluated": ["R1", "has space"]""".formatted(HEARING)));

        assertThat(failed.payload()).isEqualTo(new PayloadFields(false, UUID.fromString(HEARING), null,
                LocalDate.of(2026, 12, 1), "VERSION", "101", 3, null));
        assertThat(validation.payload().rulesEvaluated()).containsExactly("R1", "R.2");
        assertThat(unbounded.payload().rulesEvaluated()).isNull();
        assertThat(unbounded.payload().malformed()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {", \"hearingId\": \"not-a-uuid\"", ", \"hearingId\": 1", ", \"error\": {\"type\": \"\"}",
        ", \"error\": {\"code\": 101}", ", \"info\": {\"lastUpdatedVersion\": \"3\"}",
        ", \"info\": {\"hearingDay\": \"01/12/2026\"}"})
    void a_field_present_but_malformed_should_be_marked(final String payload) {
        assertThat(EnvelopeReader.read(envelope("public.hearing.manage-results-failed", payload)).payload().malformed())
                .isTrue();
    }

    @Test
    void a_success_with_an_empty_payload_should_read_with_no_fields() {
        final ReceivedEvent event = EnvelopeReader.read(envelope("public.events.hearing.hearing-resulted-success", ""));

        assertThat(event.payload()).isEqualTo(new PayloadFields(false, null, null, null, null, null, null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[]", "{}", "{\"_metadata\": {\"id\": \"x\", \"name\": \"n\"}}",
        "{\"_metadata\": {\"id\": \"" + ID + "\"}}", "{\"_metadata\": {\"id\": \"" + ID + "\", \"name\": \"\"}}"})
    void text_that_is_not_an_event_should_be_unreadable(final String text) {
        assertThatThrownBy(() -> EnvelopeReader.read(text)).isInstanceOf(UnreadableEnvelopeException.class);
    }

    @Test
    void no_text_should_be_unreadable_and_no_correlation_should_be_null() {
        assertThatThrownBy(() -> EnvelopeReader.read(null)).isInstanceOf(UnreadableEnvelopeException.class);
        assertThat(EnvelopeReader.read("{\"_metadata\": {\"id\": \"" + ID + "\", \"name\": \"n\"}}").correlationId())
                .isNull();
    }
}
