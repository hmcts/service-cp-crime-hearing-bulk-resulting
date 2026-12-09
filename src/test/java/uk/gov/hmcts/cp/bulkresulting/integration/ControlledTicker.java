package uk.gov.hmcts.cp.bulkresulting.integration;

import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * A Caffeine time source the test moves on by hand, so the bulk business types' 5-minute hold can
 * pass within a test. Import {@link Configuration} to bind it in place of the system ticker.
 */
public final class ControlledTicker implements Ticker {

    private final AtomicLong nanos = new AtomicLong(1_000L);

    @Override
    public long read() {
        return nanos.get();
    }

    /**
     * Moves the time on.
     *
     * @param by how far
     */
    public void advance(final Duration by) {
        nanos.addAndGet(by.toNanos());
    }

    /** Binds a controlled ticker in the test context. */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Configuration {

        /**
         * The controlled ticker.
         *
         * @return a ticker the test moves on by hand
         */
        @Bean
        public ControlledTicker controlledTicker() {
            return new ControlledTicker();
        }
    }
}
