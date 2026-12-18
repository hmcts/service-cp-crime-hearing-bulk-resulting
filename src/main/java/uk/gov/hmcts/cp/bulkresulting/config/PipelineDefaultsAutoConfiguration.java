package uk.gov.hmcts.cp.bulkresulting.config;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.InactiveOutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpCallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.NoOpPipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.UnreachableUnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.pipeline.defaults.WaitAgainExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.CallObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.DispatchGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.ExpiredWaitRule;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.OutcomeSource;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PipelineObserver;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.PollGate;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.UnconfirmedMove;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ConfiguredDispatchGate;
import uk.gov.hmcts.cp.bulkresulting.scheduling.ReadinessPollGate;

/**
 * 004's default beans for the ports 005, 006 and 007 replace. An auto-configuration, so that
 * {@code @ConditionalOnMissingBean} is decided after every bean of the service is registered and a
 * replacement always wins.
 */
@AutoConfiguration
public class PipelineDefaultsAutoConfiguration {

    /**
     * 004's expired-wait rule: always WAIT, until 006 supplies its own.
     *
     * @return the rule
     */
    @Bean
    @ConditionalOnMissingBean
    public ExpiredWaitRule expiredWaitRule() {
        return new WaitAgainExpiredWaitRule();
    }

    /**
     * 004's unreachable move, until 006 supplies its own.
     *
     * @return the move
     */
    @Bean
    @ConditionalOnMissingBean
    public UnconfirmedMove unconfirmedMove() {
        return new UnreachableUnconfirmedMove();
    }

    /**
     * 004's inactive outcome source, until 005's subscription is enabled.
     *
     * @return the source
     */
    @Bean
    @ConditionalOnMissingBean
    public OutcomeSource outcomeSource() {
        return new InactiveOutcomeSource();
    }

    /**
     * 004's poll gate: open while the application accepts traffic, until 007 supplies its own.
     *
     * @return the gate
     */
    @Bean
    @ConditionalOnMissingBean
    public PollGate pollGate() {
        return new ReadinessPollGate();
    }

    /**
     * 004's pipeline observer: records nothing, until 007 supplies its own.
     *
     * @return the observer
     */
    @Bean
    @ConditionalOnMissingBean
    public PipelineObserver pipelineObserver() {
        return new NoOpPipelineObserver();
    }

    /**
     * 004's CP call observer: records nothing, until 007 supplies its own.
     *
     * @return the observer
     */
    @Bean
    @ConditionalOnMissingBean
    public CallObserver callObserver() {
        return new NoOpCallObserver();
    }

    /**
     * The dispatch gate; refuses {@code on} with any of 004's defaults, and a mixed expired-wait pair.
     *
     * @param pipeline the settings
     * @param rule     the expired-wait rule
     * @param move     the move to UNCONFIRMED
     * @param source   the outcome source
     * @return the gate
     */
    @Bean
    @ConditionalOnMissingBean
    public DispatchGate dispatchGate(final PipelineProperties pipeline, final ExpiredWaitRule rule,
                                     final UnconfirmedMove move, final OutcomeSource source) {
        pipeline.check();
        final boolean defaultRule = rule instanceof WaitAgainExpiredWaitRule;
        final boolean defaultMove = move instanceof UnreachableUnconfirmedMove;
        if (defaultRule != defaultMove) {
            throw new IllegalStateException("The expired-wait rule and the move to UNCONFIRMED must both be 004's"
                    + " defaults or both be replaced");
        }
        return new ConfiguredDispatchGate(ConfiguredDispatchGate.Mode.fromValue(pipeline.dispatch()), source,
                defaultRule || source instanceof InactiveOutcomeSource);
    }

}
