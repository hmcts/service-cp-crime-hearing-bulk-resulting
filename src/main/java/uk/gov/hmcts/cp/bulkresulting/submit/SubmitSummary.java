package uk.gov.hmcts.cp.bulkresulting.submit;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * How one submit ended, for {@link uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitObserver} (003
 * plan, Logging). Identifiers and counts only: never the submitter's id, the clerk's name, a prompt
 * value, a body or a defendant field. A replay, and a {@code BULK_ID_REUSED} refusal found before any
 * hearing read, read no hearing, so they carry no court centre or hearing date and no Common Platform
 * calls. A replay carries the reference its take decided. A {@code BULK_ID_REUSED} refusal found
 * before any hearing read never carries the {@code bulkId}, only the {@code batch_ref} kept with the
 * batch found, if any: with no hearing read, a {@code bulkId} equal to a requested defendant's id
 * cannot be told apart (FR-033a). One found after a lost take (another request took the same
 * {@code bulkId} first) carries the reference decided for this request, its {@code bulkId} or its own
 * telemetry reference, never the found batch's: this request's hearings were read, so that decision is
 * FR-033a-safe; it also carries the court centre and date they showed. A lost take whose found batch
 * is replayed (the same submitter's same content) carries the reference kept with that batch, as any
 * replay does, never this request's own, which was never stored; it keeps the court centre and date.
 *
 * @param outcome       {@code accepted}, or the problem code the submit answers
 * @param courtCentreId the court centre, once hearing has shown every hearing there on the date; else null
 * @param hearingDate   the hearing date, on the same terms; else null
 * @param bulkId        the {@code bulkId}, once decided and not withheld (FR-033a); else null
 * @param batchRef      the telemetry reference of a withheld {@code bulkId}; else null
 * @param requested     the hearings requested; null when unknown, for a request-step refusal whose
 *                      body was never bound (a parameter or method validation refusal)
 * @param taken         the hearings taken
 * @param notTaken      the hearings held by another batch
 * @param calls         the reads asked of each Common Platform dependency, by dependency name
 * @param elapsed       the time the submit took
 */
public record SubmitSummary(String outcome, UUID courtCentreId, LocalDate hearingDate, UUID bulkId, UUID batchRef,
                            Integer requested, int taken, int notTaken, Map<String, Integer> calls, Duration elapsed) {

    /** The outcome of an accepted submit. */
    public static final String ACCEPTED = "accepted";

    /**
     * Copies the calls, in dependency name order.
     *
     * @param outcome       the outcome
     * @param courtCentreId the court centre, or null
     * @param hearingDate   the hearing date, or null
     * @param bulkId        the {@code bulkId}, or null
     * @param batchRef      the telemetry reference, or null
     * @param requested     hearings requested, or null when unknown
     * @param taken         hearings taken
     * @param notTaken      hearings not taken
     * @param calls         calls by dependency
     * @param elapsed       the time taken
     */
    public SubmitSummary {
        calls = Collections.unmodifiableMap(new TreeMap<>(calls));
    }
}
