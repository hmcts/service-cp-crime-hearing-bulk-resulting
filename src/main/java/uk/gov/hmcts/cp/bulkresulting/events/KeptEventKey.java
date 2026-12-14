package uk.gov.hmcts.cp.bulkresulting.events;

import java.util.UUID;

/**
 * A kept event's key.
 *
 * @param eventId   {@code _metadata.id}
 * @param eventName {@code _metadata.name}
 */
public record KeptEventKey(UUID eventId, String eventName) {
}
