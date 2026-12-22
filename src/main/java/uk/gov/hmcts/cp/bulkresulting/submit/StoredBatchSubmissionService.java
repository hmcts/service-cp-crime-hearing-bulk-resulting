package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchStore;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BulkListings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.CourtCentres;
import uk.gov.hmcts.cp.bulkresulting.submit.port.Hearings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitterProfiles;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

/**
 * {@code POST /batches} (003-batch-submit), as far as this slice builds it. In order (FR-019): the
 * request checks that need no call (FR-002), the replay rule (FR-003), the batch size (FR-004), the
 * submitter's profile (FR-006), every hearing (read for its case ids; one hearing does not return
 * refuses the submit), the telemetry reference (FR-033a), then the take (FR-020 to FR-024).
 *
 * <p>Not built in this slice, and the reason {@link StubBatchSubmissionService} answers instead unless
 * {@code bulkresulting.submit.enabled} is true: the court, hearing day and bulk business type checks
 * (FR-007 to FR-011) and the template checks (FR-012 to FR-018).</p>
 *
 * <p>The answer never waits for processing, and the submit sends no hearing command, reads no draft
 * and takes no in-flight slot (FR-025).</p>
 */
public class StoredBatchSubmissionService implements BatchSubmissionService {

    private static final Logger LOGGER = LoggerFactory.getLogger(StoredBatchSubmissionService.class);
    private static final String HEARING_NOT_FOUND = "HEARING_NOT_FOUND";

    private final Reads reads;
    private final BatchStore store;
    private final BoundedParallel parallel;
    private final Settings settings;

    /**
     * The Common Platform reads of the submit, each behind its port and each made as the submitter.
     *
     * @param profiles      the submitter's profile (usersgroups)
     * @param courts        the court centre's OU code (reference data)
     * @param hearings      the hearings (hearing)
     * @param businessTypes the bulk business types (002's port, reference data)
     * @param listings      the hearings listed per bulk business type (listing)
     */
    public record Reads(SubmitterProfiles profiles, CourtCentres courts, Hearings hearings,
                        BulkBusinessTypes businessTypes, BulkListings listings) {
    }

    /**
     * The submit's settings.
     *
     * @param maxBatchSize the most hearings per submission, as {@code GET /config} publishes it
     * @param mode         the template check mode in force, recorded on every batch
     */
    public record Settings(int maxBatchSize, TemplateValidationMode mode) {
    }

    /**
     * Creates the service.
     *
     * @param reads    the Common Platform reads
     * @param store    the batch store
     * @param parallel bounded parallel reads
     * @param settings the settings
     */
    public StoredBatchSubmissionService(final Reads reads, final BatchStore store, final BoundedParallel parallel,
                                        final Settings settings) {
        this.reads = reads;
        this.store = store;
        this.parallel = parallel;
        this.settings = settings;
    }

    /**
     * Submits a batch.
     *
     * @param caller     the submitter
     * @param submission the submission, attendance default applied
     * @return the 202 answer
     * @throws SubmitRequestRefusedException when the request is refused before any call
     * @throws BulkIdReusedException         when the {@code bulkId} is kept for another user or content
     * @throws NoHearingsTakenException      when every hearing is held by another batch
     * @throws HearingCheckRefusedException  when hearing does not return a requested hearing
     * @throws SubmitterProfileException     when the submitter's profile cannot be read
     */
    @Override
    public SubmitResult.Accepted submit(final CallerContext caller, final Submission submission) {
        checkRequest(submission);
        final UUID submitter = UUID.fromString(caller.userId());
        final String requestHash = RequestFingerprint.compute(submission);
        final Optional<RecordedBatch> recorded = store.find(submission.bulkId());
        final SubmitResult result;
        if (recorded.isPresent()) {
            result = replay(recorded.get(), submitter, requestHash);
        } else {
            result = take(caller, submission, submitter, requestHash);
        }
        return accepted(result);
    }

    private void checkRequest(final Submission submission) {
        if (submission.hearingIds().isEmpty() || submission.template().isEmpty()) {
            throw new SubmitRequestRefusedException(SubmitRequestRefusedException.Code.INVALID_REQUEST,
                    "hearingIds and template must each name at least one entry");
        }
        final Set<UUID> distinct = new HashSet<>(submission.hearingIds());
        if (distinct.size() != submission.hearingIds().size()) {
            throw new SubmitRequestRefusedException(SubmitRequestRefusedException.Code.INVALID_REQUEST,
                    "A hearing id is repeated");
        }
    }

    private static SubmitResult replay(final RecordedBatch recorded, final UUID submitter, final String requestHash) {
        if (!recorded.createdBy().equals(submitter) || !recorded.requestHash().equals(requestHash)) {
            throw new BulkIdReusedException();
        }
        return recorded.answer();
    }

    private SubmitResult take(final CallerContext caller, final Submission submission, final UUID submitter,
                              final String requestHash) {
        if (submission.hearingIds().size() > settings.maxBatchSize()) {
            throw new SubmitRequestRefusedException(SubmitRequestRefusedException.Code.BATCH_SIZE_EXCEEDED,
                    "No more than " + settings.maxBatchSize() + " hearings may be submitted at once");
        }
        final SubmitterProfile clerk = reads.profiles().profile(caller);
        final List<Optional<HearingFacts>> read = parallel.map(submission.hearingIds(),
                hearingId -> reads.hearings().hearing(hearingId, caller));
        final List<UUID> missing = submission.hearingIds().stream()
                .filter(hearingId -> read.get(submission.hearingIds().indexOf(hearingId)).isEmpty())
                .toList();
        if (!missing.isEmpty()) {
            throw new HearingCheckRefusedException(HEARING_NOT_FOUND, missing);
        }
        final List<HearingFacts> facts = read.stream().map(Optional::orElseThrow).toList();
        final Map<UUID, List<UUID>> caseIds = new LinkedHashMap<>();
        facts.forEach(hearing -> caseIds.put(hearing.hearingId(), hearing.caseIds()));
        final UUID batchRef = TelemetryReference.decide(submission.bulkId(), submitter, facts);
        final NewBatch batch = new NewBatch(submission, submitter, requestHash, clerk, settings.mode(), batchRef,
                caseIds);
        final Optional<SubmitResult> taken = store.take(batch);
        final SubmitResult result = taken.orElseGet(() -> replay(store.find(submission.bulkId())
                .orElseThrow(() -> new BatchStoreUnavailableException(
                        "The batch store lost the take of a bulkId it then could not read back", null)),
                submitter, requestHash));
        LOGGER.info("Batch submitted: reference={}, requested={}, outcome={}",
                batchRef == null ? submission.bulkId() : batchRef, submission.hearingIds().size(),
                result instanceof SubmitResult.Accepted ? "accepted" : "NO_HEARINGS_TAKEN");
        return result;
    }

    private static SubmitResult.Accepted accepted(final SubmitResult result) {
        return switch (result) {
            case SubmitResult.Accepted accepted -> accepted;
            case SubmitResult.NoneTaken none -> throw new NoHearingsTakenException(none.hearingIds());
        };
    }
}
