package uk.gov.hmcts.cp.bulkresulting.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * The service's settings, bound from {@code bulkresulting.*}.
 *
 * @param cp                 the Common Platform client settings
 * @param search             the search settings
 * @param submit             the batch submit settings (003)
 * @param templateValidation the template check mode (003 FR-016)
 */
@Validated
@ConfigurationProperties("bulkresulting")
public record BulkResultingProperties(@Valid @NotNull Cp cp, @Valid @NotNull Search search,
                                      @Valid @NotNull Submit submit,
                                      @Valid @NotNull TemplateValidation templateValidation) {

    /**
     * Batch submit settings.
     *
     * @param enabled whether {@code POST /batches} takes hearings; when false the UI stub answers and
     *                stores nothing. False until the court consistency and template checks are built
     *                (constitution Principle VI)
     * @param take    the take's transaction bounds
     * @param reads   the batch reads' transaction bounds
     */
    public record Submit(boolean enabled, @Valid @NotNull Take take, @Valid @NotNull Reads reads) {
    }

    /**
     * The take's transaction bounds, {@code bulkresulting.submit.take.*} (003 plan).
     *
     * @param lockTimeout      PostgreSQL {@code lock_timeout}
     * @param statementTimeout PostgreSQL {@code statement_timeout}
     * @param idleTimeout      PostgreSQL {@code idle_in_transaction_session_timeout}
     */
    public record Take(@NotBlank String lockTimeout, @NotBlank String statementTimeout, @NotBlank String idleTimeout) {
    }

    /**
     * The batch reads' transaction bounds, {@code bulkresulting.submit.reads.*}: the batch, its rows and the
     * batches at a court, the replay read and the read back after an uncertain commit (dev team decision,
     * 22 Dec 2026).
     *
     * @param statementTimeout PostgreSQL {@code statement_timeout}
     * @param idleTimeout      PostgreSQL {@code idle_in_transaction_session_timeout}
     */
    public record Reads(@NotBlank String statementTimeout, @NotBlank String idleTimeout) {
    }

    /**
     * The template check mode: {@code enforce}, {@code log-only} or {@code off}; any other value
     * stops start-up.
     *
     * @param mode the mode
     */
    public record TemplateValidation(@NotBlank String mode) {
    }

    /**
     * Common Platform client settings.
     *
     * @param baseUrl        host of the internal gateway; each client appends its own path
     * @param connectTimeout connect timeout per attempt
     * @param readTimeout    read timeout per attempt
     * @param maxAttempts    attempts per call, including the first
     * @param initialBackoff the first back-off between attempts
     * @param maxBackoff     the back-off cap
     * @param parallelism    concurrent calls per search
     */
    public record Cp(@NotBlank String baseUrl,
                     @NotNull Duration connectTimeout,
                     @NotNull Duration readTimeout,
                     @Min(1) int maxAttempts,
                     @NotNull Duration initialBackoff,
                     @NotNull Duration maxBackoff,
                     @Min(1) int parallelism) {
    }

    /**
     * Search settings.
     *
     * @param maxBatchSize             maximum hearings per submission, published by {@code GET /config}
     * @param listingMaxResults        a range search reporting this many results or more is refused
     * @param candidateCacheTtl        how long listing candidates are cached per user and filter
     * @param candidateCacheMaxEntries the most cached candidate lists
     * @param courtCacheTtl            how long a court's reference data is cached
     */
    public record Search(@Min(1) int maxBatchSize,
                         @Min(1) int listingMaxResults,
                         @NotNull Duration candidateCacheTtl,
                         @Min(1) long candidateCacheMaxEntries,
                         @NotNull Duration courtCacheTtl) {
    }
}
