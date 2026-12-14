/**
 * The JMS adapter for hearing's public events: the one outcome source adapter (005). Present only when
 * {@code bulkresulting.events.enabled} is true; it reads messages into {@code ReceivedEvent}s and
 * hands them to the core.
 */
package uk.gov.hmcts.cp.bulkresulting.events.jms;
