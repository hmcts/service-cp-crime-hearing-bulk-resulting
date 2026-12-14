package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.UUID;

/**
 * One event as received, before intake.
 *
 * @param eventId       {@code _metadata.id}
 * @param eventName     {@code _metadata.name}, as received
 * @param correlationId {@code _metadata.correlation.client}, or null; matched only, never logged
 * @param payload       the fields read
 */
public record ReceivedEvent(UUID eventId, String eventName, String correlationId, PayloadFields payload) {
}
