package uk.gov.hmcts.cp.bulkresulting.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkDraftVersions;

@ExtendWith(MockitoExtension.class)
class BatchStateRepositoryTest {

    @Mock
    private JdbcClient jdbcClient;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private BulkDraftVersions draftVersions;

    @Nested
    @DisplayName("The snapshot's transaction")
    class SnapshotTransaction {

        @Test
        void snapshot_should_run_in_its_own_read_only_repeatable_read_transaction_whatever_the_template_says() {
            final TransactionTemplate given = new TransactionTemplate(transactionManager);
            given.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            final CannotCreateTransactionException stop = new CannotCreateTransactionException("stop");
            when(transactionManager.getTransaction(any())).thenThrow(stop);
            final BatchStateRepository repository = new BatchStateRepository(jdbcClient, given, draftVersions);

            assertThatThrownBy(() -> repository.snapshot(List.of(UUID.randomUUID()), LocalDate.of(2026, 12, 1),
                    UUID.randomUUID())).isSameAs(stop);

            final ArgumentCaptor<TransactionDefinition> definition =
                    ArgumentCaptor.forClass(TransactionDefinition.class);
            verify(transactionManager).getTransaction(definition.capture());
            assertThat(definition.getValue().isReadOnly()).isTrue();
            assertThat(definition.getValue().getIsolationLevel())
                    .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(definition.getValue().getPropagationBehavior())
                    .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            verifyNoInteractions(jdbcClient, draftVersions);
        }
    }
}
