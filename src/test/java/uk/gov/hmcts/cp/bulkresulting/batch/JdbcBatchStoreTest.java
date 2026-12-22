package uk.gov.hmcts.cp.bulkresulting.batch;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.submit.BatchStoreUnavailableException;
import uk.gov.hmcts.cp.bulkresulting.submit.NewBatch;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmissionFixtures;
import uk.gov.hmcts.cp.bulkresulting.submit.SubmitterProfile;
import uk.gov.hmcts.cp.bulkresulting.template.TemplateValidationMode;

class JdbcBatchStoreTest {

    @Test
    void a_transaction_that_cannot_begin_should_be_store_unavailable_never_a_500() {
        final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenThrow(new CannotCreateTransactionException("pool exhausted"));
        final JdbcBatchStore store = new JdbcBatchStore(mock(JdbcClient.class), new TransactionTemplate(manager),
                new JdbcBatchStore.Timeouts("2s", "5s", "5s"));
        final UUID bulkId = UUID.randomUUID();

        assertThatThrownBy(() -> store.find(bulkId)).isInstanceOf(BatchStoreUnavailableException.class);
        assertThatThrownBy(() -> store.take(new NewBatch(SubmissionFixtures.submission(bulkId,
                List.of(UUID.randomUUID())), UUID.randomUUID(), "hash", new SubmitterProfile(UUID.randomUUID(), "A", "B"),
                TemplateValidationMode.ENFORCE, null, Map.of())))
                .isInstanceOf(BatchStoreUnavailableException.class);
        assertThatThrownBy(() -> store.batch(bulkId)).isInstanceOf(BatchStoreUnavailableException.class);
        assertThatThrownBy(() -> store.atCourt(UUID.randomUUID(), 30)).isInstanceOf(BatchStoreUnavailableException.class);
    }
}
