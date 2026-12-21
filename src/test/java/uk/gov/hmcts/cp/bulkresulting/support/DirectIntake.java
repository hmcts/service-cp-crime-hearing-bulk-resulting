package uk.gov.hmcts.cp.bulkresulting.support;

import java.time.Clock;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import uk.gov.hmcts.cp.bulkresulting.events.EventIntake;
import uk.gov.hmcts.cp.bulkresulting.events.OutcomeEventApplier;
import uk.gov.hmcts.cp.bulkresulting.events.persistence.JdbcIntakeLookup;
import uk.gov.hmcts.cp.bulkresulting.events.port.KeptEventStore;
import uk.gov.hmcts.cp.bulkresulting.events.port.OutcomeEventObserver;

/**
 * The service's intake as its configuration builds it, from the context's own beans, but applying each
 * kept event on the caller's thread, so a suite that delivers events itself can assert as soon as
 * {@code accept} returns.
 */
public final class DirectIntake {

    private DirectIntake() {
    }

    /**
     * The intake.
     *
     * @param context the service's context, with the outcome events enabled
     * @return the intake, applying inline
     */
    public static EventIntake of(final ApplicationContext context) {
        return new EventIntake(new JdbcIntakeLookup(context.getBean(JdbcClient.class)),
                context.getBean(KeptEventStore.class), context.getBean(OutcomeEventApplier.class),
                context.getBean(OutcomeEventObserver.class), Clock.systemUTC(), Runnable::run);
    }
}
