package uk.gov.hmcts.cp.bulkresulting.events.jms;

import org.springframework.jms.config.JmsListenerEndpointRegistry;
import org.springframework.jms.listener.MessageListenerContainer;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;

/** 005's outcome source: active once the subscription's listener container is running. */
public class SubscriptionOutcomeSource implements OutcomeSource {

    private final JmsListenerEndpointRegistry registry;

    /**
     * Creates the source.
     *
     * @param registry the listener registry
     */
    public SubscriptionOutcomeSource(final JmsListenerEndpointRegistry registry) {
        this.registry = registry;
    }

    @Override
    public boolean active() {
        final MessageListenerContainer container = registry.getListenerContainer("hearingOutcomes");
        return container != null && container.isRunning();
    }
}
