package uk.gov.hmcts.cp.bulkresulting.scheduling;

import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;

/**
 * The default dispatch gate (004 FR-008a), from {@code bulkresulting.pipeline.dispatch}:
 * {@code off} (the default everywhere) claims nothing; {@code on} opens only when the expired-wait
 * pair and the outcome source are not 004's defaults, checked at start-up, and the source is active
 * at the poll; {@code unguarded} opens without those checks, for local runs and suites only, with a
 * WARN at start-up.
 */
public class ConfiguredDispatchGate implements DispatchGate {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConfiguredDispatchGate.class);
    private static final String SETTING = "bulkresulting.pipeline.dispatch";

    private final Mode mode;
    private final OutcomeSource outcomeSource;

    /** The dispatch setting. */
    public enum Mode {
        /** Claim nothing. */
        OFF,
        /** Claim when guarded. */
        ON,
        /** Claim without the guards. */
        UNGUARDED;

        /**
         * Parses the setting; any other value stops start-up.
         *
         * @param value the value
         * @return the mode
         */
        public static Mode fromValue(final String value) {
            try {
                return valueOf(value.trim().toUpperCase(Locale.ROOT));
            } catch (final IllegalArgumentException unknown) {
                throw new IllegalStateException(SETTING + " must be off, on or unguarded", unknown);
            }
        }
    }

    /**
     * Creates the gate, refusing {@code on} with any of 004's defaults in place.
     *
     * @param mode            the setting
     * @param outcomeSource   the outcome source
     * @param defaultsInPlace whether 004's default expired-wait pair or outcome source is in place
     */
    public ConfiguredDispatchGate(final Mode mode, final OutcomeSource outcomeSource, final boolean defaultsInPlace) {
        if (mode == Mode.ON && defaultsInPlace) {
            throw new IllegalStateException(SETTING + "=on needs 006's expired-wait pair and 005's outcome source;"
                    + " 004's defaults are in place");
        }
        if (mode == Mode.UNGUARDED) {
            LOGGER.warn("{}=unguarded: rows are claimed without the outcome source and expired-wait checks;"
                    + " never set this in a deployed environment", SETTING);
        }
        this.mode = mode;
        this.outcomeSource = outcomeSource;
    }

    @Override
    public boolean open() {
        return switch (mode) {
            case OFF -> false;
            case ON -> outcomeSource.active();
            case UNGUARDED -> true;
        };
    }
}
