package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.pipeline.CorrelationId;

/**
 * A kept event, as stored in {@code bulk_event_inbox}.
 *
 * @param eventId       the event id
 * @param name          the event
 * @param correlationId the parsed correlation id
 * @param payload       the fields stored
 */
public record KeptEvent(UUID eventId, OutcomeEventName name, CorrelationId correlationId, PayloadFields payload) {
}
