package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;

/**
 * Simulates acceptance for UI testing without storing, queuing or sharing results. It answers unless
 * {@code bulkresulting.submit.enabled} is true, when {@link StoredBatchSubmissionService} does.
 */
@Service
@ConditionalOnProperty(prefix = "bulkresulting.submit", name = "enabled", havingValue = "false", matchIfMissing = true)
public class StubBatchSubmissionService implements BatchSubmissionService {

    @Override
    public SubmitResult.Accepted submit(final CallerContext caller, final Submission submission) {
        checkRequest(submission);
        return new SubmitResult.Accepted(submission.bulkId(), submission.hearingIds().size(), List.of());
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
}
