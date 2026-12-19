package uk.gov.hmcts.cp.bulkresulting.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * {@code bulkresulting.inflight.*}: the cap on hearings in flight at once (004).
 *
 * @param maxHearings the slots in use, 1 to 32767
 */
@Validated
@ConfigurationProperties("bulkresulting.inflight")
public record InflightProperties(@Min(1) @Max(Short.MAX_VALUE) int maxHearings) {
}
