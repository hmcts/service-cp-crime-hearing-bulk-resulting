package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.search.BoundedParallel;
import uk.gov.hmcts.cp.bulkresulting.search.TooManyResultsException;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BatchStore;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BulkListings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.CourtCentres;
import uk.gov.hmcts.cp.bulkresulting.submit.port.Hearings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitObserver;
import uk.gov.hmcts.cp.bulkresulting.submit.port.SubmitterProfiles;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateChecker;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateRefusedException;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

/**
 * {@code POST /batches} (003-batch-submit), as far as this slice builds it. In order (FR-019): the
 * request checks that need no call (FR-002), the replay rule (FR-003), the batch size (FR-004), the
 * submitter's profile (FR-006), the court centre's OU code (FR-007), every hearing, judged for
 * court consistency once all are read (FR-008), the telemetry reference (FR-033a), the bulk business
 * type from listing read afresh per bulk business type (FR-009, FR-010), the template checks in the
 * mode in force, under the telemetry reference (FR-012 to FR-019, {@link TemplateChecker}), then the
 * take (FR-020 to FR-024). Every fact checked comes from the Common Platform read as the submitter,
 * never from the request beyond its ids, and the submitter's court placements are never read (FR-011).
 *
 * <p>The answer never waits for processing, and the submit sends no hearing command, reads no draft
 * and takes no in-flight slot (FR-025).</p>
 */
public class StoredBatchSubmissionService implements BatchSubmissionService {

    private static final Logger LOGGER = LoggerFactory.getLogger(StoredBatchSubmissionService.class);
    private static final String HEARING_NOT_BULK_BUSINESS_TYPE = "HEARING_NOT_BULK_BUSINESS_TYPE";
    /** The bulk business types are reference data's (002's port), named as its adapter names itself. */
    private static final String BULK_TYPES_DEPENDENCY = "referencedata";
    private static final int HTTP_OK = 200;

    private final Reads reads;
    private final BatchStore store;
    private final TemplateChecker templates;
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
     * @param reads     the Common Platform reads
     * @param store     the batch store
     * @param templates the template checks
     * @param parallel  bounded parallel reads
     * @param settings  the settings
     * @param observer  told once how each submit ended
     */
    public StoredBatchSubmissionService(final Reads reads, final BatchStore store, final TemplateChecker templates,
                                        final BoundedParallel parallel, final Settings settings,
                                        final SubmitObserver observer) {
        this.reads = reads;
        this.store = store;
        this.templates = templates;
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
     * @throws SubmitRequestRefusedException when reference data holds no such court centre
     * @throws HearingCheckRefusedException  when a hearing fails a court consistency check
     * @throws TooManyResultsException       when a hearing is unconfirmed and a listing answer was truncated
     * @throws TemplateRefusedException     when the template refuses the submit
     * @throws CpDependencyException         when a Common Platform read fails, or no type is bulk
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
        final String ouCode = reads.courts().ouCode(submission.courtCentreId(), caller)
                .orElseThrow(() -> new SubmitRequestRefusedException(SubmitRequestRefusedException.Code.COURT_NOT_FOUND,
                        "Reference data holds no court centre with this id"));
        // Every read completes before any is judged; a failed read decides as the first in request order.
        final List<Optional<HearingFacts>> read = parallel.map(submission.hearingIds(),
                hearingId -> reads.hearings().hearing(hearingId, caller));
        CourtConsistencyCheck.judge(submission.courtCentreId(), submission.hearingDate(), submission.hearingIds(), read)
                .ifPresent(refusal -> {
                    throw new HearingCheckRefusedException(refusal.failure().name(), refusal.hearingIds());
                });
        final List<HearingFacts> facts = read.stream().map(Optional::orElseThrow).toList();
        final Map<UUID, List<UUID>> caseIds = new LinkedHashMap<>();
        facts.forEach(hearing -> caseIds.put(hearing.hearingId(), hearing.caseIds()));
        final UUID batchRef = TelemetryReference.decide(submission.bulkId(), submitter, facts);
        checkBusinessTypes(caller, submission, ouCode);
        templates.check(submission.template(), submission.hearingDate(), settings.mode(),
                batchRef == null ? submission.bulkId() : batchRef, caller);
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

    /**
     * Confirms every hearing is listed at the court on the date in a session of a bulk business type,
     * reading listing afresh once per bulk business type (FR-009, FR-010); never the search's cache.
     */
    private void checkBusinessTypes(final CallerContext caller, final Submission submission, final String ouCode) {
        final Set<String> businessTypes = reads.businessTypes().current(caller);
        if (businessTypes.isEmpty()) {
            throw new CpDependencyException(BULK_TYPES_DEPENDENCY, CpDependencyException.Kind.BAD_RESPONSE, HTTP_OK,
                    "reference data marks no rota business type as bulk resulting");
        }
        final Set<UUID> confirmed = new HashSet<>();
        boolean truncated = false;
        for (final String businessType : new TreeSet<>(businessTypes)) {
            final ListedHearings listed = reads.listings().listed(ouCode, submission.hearingDate(), businessType, caller);
            confirmed.addAll(listed.hearingIds());
            truncated |= listed.truncated();
        }
        final List<UUID> unconfirmed = submission.hearingIds().stream()
                .filter(hearingId -> !confirmed.contains(hearingId))
                .toList();
        if (unconfirmed.isEmpty()) {
            return;
        }
        if (truncated) {
            throw new TooManyResultsException("Too many hearings are listed at the court on the date to confirm "
                    + "every hearing's business type");
        }
        throw new HearingCheckRefusedException(HEARING_NOT_BULK_BUSINESS_TYPE, unconfirmed);
    }

    private static SubmitResult.Accepted accepted(final SubmitResult result) {
        return switch (result) {
            case SubmitResult.Accepted accepted -> accepted;
            case SubmitResult.NoneTaken none -> throw new NoHearingsTakenException(none.hearingIds());
        };
    }
}
