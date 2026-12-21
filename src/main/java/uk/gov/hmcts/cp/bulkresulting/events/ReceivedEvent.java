package uk.gov.hmcts.cp.bulkresulting.events;

import java.time.Instant;
import java.util.UUID;

/**
 * One event as received, before intake.
 *
 * @param eventId       {@code _metadata.id}
 * @param eventName     {@code _metadata.name}, as received
 * @param correlationId {@code _metadata.correlation.client}, or null; matched only, never logged
 * @param payload       the fields read
 * @param createdAt     {@code _metadata.createdAt}, or null when absent or unreadable; read for the lag
 *                      measurement only, never stored
 */
public record ReceivedEvent(UUID eventId, String eventName, String correlationId, PayloadFields payload,
                            Instant createdAt) {

    /**
     * An event with no readable {@code _metadata.createdAt}.
     *
     * @param eventId       {@code _metadata.id}
     * @param eventName     {@code _metadata.name}, as received
     * @param correlationId {@code _metadata.correlation.client}, or null
     * @param payload       the fields read
     */
    public ReceivedEvent(final UUID eventId, final String eventName, final String correlationId,
                         final PayloadFields payload) {
        this(eventId, eventName, correlationId, payload, null);
    }
}
