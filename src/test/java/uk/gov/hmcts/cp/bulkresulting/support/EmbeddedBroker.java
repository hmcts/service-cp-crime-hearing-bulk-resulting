package uk.gov.hmcts.cp.bulkresulting.support;

import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSException;
import jakarta.jms.Session;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import org.apache.activemq.artemis.api.core.QueueConfiguration;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.core.config.CoreAddressConfiguration;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.server.Queue;
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;
import org.apache.activemq.artemis.core.settings.impl.AddressSettings;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import uk.gov.hmcts.cp.bulkresulting.events.jms.HearingOutcomeListener;

/**
 * An Artemis broker over TCP on a free loopback port, outside any application context, so that
 * instances of the service can be stopped and started against it while it keeps their messages: as
 * each environment's broker is configured (005 plan.md, Open points), with security off, 5 deliveries
 * and then the dead-letter address, and the subscription queue provisioned before any instance starts.
 * Nothing is persisted to disk.
 */
public final class EmbeddedBroker {

    /** The dead-letter address and its one queue. */
    public static final String DEAD_LETTERS = "DLQ";
    /** Deliveries before a message is dead-lettered. */
    public static final int MAX_DELIVERIES = 5;

    private static final int ONE_QUEUE = 1;

    private final EmbeddedActiveMQ server;
    private final String brokerUrl;

    private EmbeddedBroker(final EmbeddedActiveMQ server, final String url) {
        this.server = server;
        this.brokerUrl = url;
    }

    /**
     * Starts a broker.
     *
     * @return the broker
     * @throws Exception when it cannot start
     */
    public static EmbeddedBroker start() throws Exception {
        final String url = "tcp://" + Loopback.ADDRESS + ":" + freePort();
        final ConfigurationImpl configuration = new ConfigurationImpl();
        configuration.setPersistenceEnabled(false);
        configuration.setSecurityEnabled(false);
        configuration.setJMXManagementEnabled(false);
        configuration.addAcceptorConfiguration("tcp", url);
        configuration.addAddressSetting("#", new AddressSettings()
                .setDeadLetterAddress(SimpleString.of(DEAD_LETTERS))
                .setMaxDeliveryAttempts(MAX_DELIVERIES)
                .setRedeliveryDelay(0));
        configuration.addAddressConfiguration(new CoreAddressConfiguration().setName(DEAD_LETTERS)
                .addRoutingType(RoutingType.ANYCAST)
                .addQueueConfiguration(QueueConfiguration.of(DEAD_LETTERS).setRoutingType(RoutingType.ANYCAST)));
        final EmbeddedActiveMQ server = new EmbeddedActiveMQ();
        server.setConfiguration(configuration);
        server.start();
        return new EmbeddedBroker(server, url);
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    /**
     * The broker's URL.
     *
     * @return {@code tcp://<loopback address>:<port>}
     */
    public String url() {
        return brokerUrl;
    }

    /**
     * A connection factory for the test's own publishing.
     *
     * @return the factory
     */
    public ConnectionFactory connectionFactory() {
        return new ActiveMQConnectionFactory(brokerUrl);
    }

    /**
     * Provisions the service's subscription as each environment's broker configuration does: the shared
     * durable subscription with no client id on the topic, with the fixed selector.
     *
     * @throws JMSException when the broker refuses it
     */
    public void provisionSubscription() throws JMSException {
        try (Connection connection = connectionFactory().createConnection();
             Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            session.createSharedDurableConsumer(session.createTopic(HearingOutcomeListener.DESTINATION),
                    HearingOutcomeListener.SUBSCRIPTION, HearingOutcomeListener.SELECTOR).close();
        }
    }

    /**
     * Removes the subscription queue and every message on it; no instance may be consuming.
     *
     * @throws Exception when the broker refuses it
     */
    public void removeSubscription() throws Exception {
        for (final SimpleString name : subscriptionQueueNames()) {
            server.getActiveMQServer().destroyQueue(name);
        }
    }

    /**
     * The messages on the subscription queue, delivered but not acknowledged included.
     *
     * @return the count
     * @throws Exception when the broker cannot answer
     */
    public long waiting() throws Exception {
        return subscriptionQueue().getMessageCount();
    }

    /**
     * The consumers on the subscription queue.
     *
     * @return the count
     * @throws Exception when the broker cannot answer
     */
    public int consumers() throws Exception {
        return subscriptionQueue().getConsumerCount();
    }

    /**
     * The dead-lettered messages.
     *
     * @return the count
     */
    public long deadLettered() {
        return deadLetters().getMessageCount();
    }

    /**
     * Replays every dead-lettered message to the queue it came from, as the runbook does.
     *
     * @return how many were replayed
     * @throws Exception when the broker refuses it
     */
    public int replayDeadLetters() throws Exception {
        return deadLetters().retryMessages(null);
    }

    /**
     * Empties the subscription queue and the dead-letter queue.
     *
     * @throws Exception when the broker refuses it
     */
    public void purge() throws Exception {
        subscriptionQueue().deleteAllReferences();
        deadLetters().deleteAllReferences();
    }

    /**
     * Stops the broker.
     *
     * @throws Exception when it cannot stop
     */
    public void stop() throws Exception {
        server.stop();
    }

    private Queue subscriptionQueue() throws Exception {
        final List<SimpleString> names = subscriptionQueueNames();
        if (names.size() != ONE_QUEUE) {
            throw new IllegalStateException("Expected one subscription queue, found " + names.size());
        }
        return server.getActiveMQServer().locateQueue(names.getFirst());
    }

    private List<SimpleString> subscriptionQueueNames() throws Exception {
        return server.getActiveMQServer().bindingQuery(SimpleString.of(HearingOutcomeListener.DESTINATION))
                .getQueueNames();
    }

    private Queue deadLetters() {
        return server.getActiveMQServer().locateQueue(SimpleString.of(DEAD_LETTERS));
    }
}
