package uk.gov.hmcts.cp.bulkresulting.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.search.port.AccountNumbers;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchState;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CandidateSource;
import uk.gov.hmcts.cp.bulkresulting.search.port.Court;
import uk.gov.hmcts.cp.bulkresulting.search.port.Courts;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.search.port.HearingShareState;
import uk.gov.hmcts.cp.bulkresulting.search.port.ListingQuery;
import uk.gov.hmcts.cp.bulkresulting.search.port.ListingResult;
import uk.gov.hmcts.cp.bulkresulting.search.port.ShareStates;

class HearingSearchServiceTest {

    private static final String USER = UUID.randomUUID().toString();
    private static final CallerContext CALLER = new CallerContext(USER, Optional.empty());
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final UUID ROOM = UUID.randomUUID();
    private static final Court COURT = new Court(UUID.randomUUID(), "B01AA00", Map.of(ROOM, "Courtroom 01"));

    private final Courts referenceData = mock(Courts.class);
    private final CandidateSource listing = mock(CandidateSource.class);
    private final ShareStates hearings = mock(ShareStates.class);
    private final AccountNumbers progression = mock(AccountNumbers.class);
    private final BatchState batchState = mock(BatchState.class);
    private final BulkBusinessTypes businessTypes = mock(BulkBusinessTypes.class);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    private final HearingSearchService service = new HearingSearchService(
            new HearingSearchService.Clients(referenceData, listing, hearings, progression, businessTypes),
            batchState, new BoundedParallel(executor, 2), Caffeine.newBuilder().build(), Caffeine.newBuilder().build(),
            new HearingSearchService.Limits(4000));

    @BeforeEach
    void bulkTypes() {
        // Given out of order: the search covers them in ascending code order.
        when(businessTypes.current(any())).thenReturn(new LinkedHashSet<>(List.of("ENF_AUTO", "ENF")));
    }

    @AfterEach
    void close() {
        executor.close();
    }

    private static SearchFilter filter(final int page) {
        return new SearchFilter("B01AA00", DAY, Optional.empty(), Optional.empty(), Optional.of("ENF"),
                page);
    }

    private static CandidateHearing candidate(final String first, final Optional<UUID> room) {
        return new CandidateHearing(UUID.randomUUID(), DAY, room, "Enforcement", Optional.of(1L),
                List.of(new ListedCase(UUID.randomUUID(), "URN", List.of(
                        new ListedDefendant(UUID.randomUUID(), first, "X", null, null, List.of())))));
    }

    private void courtAllowed() {
        when(referenceData.court("B01AA00", CALLER)).thenReturn(Optional.of(COURT));
    }

    @Test
    void search_should_refuse_a_caller_whose_id_is_not_a_uuid() {
        assertThatThrownBy(() -> service.search(new CallerContext("not-a-uuid", Optional.empty()), filter(1)))
                .isInstanceOf(InvalidCallerException.class);
    }

    @Test
    void search_should_fail_with_502_kind_when_reference_data_has_no_court() {
        when(referenceData.court("B01AA00", CALLER)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.search(CALLER, filter(1)))
                .isInstanceOfSatisfying(CpDependencyException.class,
                        failure -> {
                            assertThat(failure.getKind()).isEqualTo(CpDependencyException.Kind.BAD_RESPONSE);
                            assertThat(failure.getDependency()).isEqualTo("referencedata");
                        });
    }

    @Test
    void search_should_page_rows_cache_the_court_and_candidates_and_skip_unroomed_and_unreturned_hearings() {
        courtAllowed();
        final CandidateHearing amy = candidate("Amy", Optional.of(ROOM));
        final CandidateHearing ben = candidate("Ben", Optional.of(ROOM));
        final CandidateHearing cal = candidate("Cal", Optional.of(ROOM));
        final CandidateHearing unroomed = candidate("Dee", Optional.empty());
        final CandidateHearing unreturned = candidate("Eve", Optional.of(ROOM));
        final CandidateHearing multiDay = new CandidateHearing(UUID.randomUUID(), DAY, Optional.of(ROOM), "E",
                Optional.of(3L), List.of());
        // 98 more eligible hearings, so 101 in all: page 1 holds 100 and page 2 the last one.
        final List<CandidateHearing> fillers = IntStream.range(0, 98)
                .mapToObj(number -> candidate(String.format("Fay%03d", number), Optional.of(ROOM))).toList();
        final List<CandidateHearing> all = new ArrayList<>(List.of(cal, amy, ben, unroomed, unreturned, multiDay));
        all.addAll(fillers);
        when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(all.size(), all));
        final Map<UUID, HearingShareState> states = new HashMap<>();
        Stream.concat(Stream.of(amy, ben, cal), fillers.stream())
                .forEach(hearing -> states.put(hearing.hearingId(), new HearingShareState(false, false)));
        when(hearings.shareStates(DAY, COURT.courtCentreId(), ROOM, CALLER)).thenReturn(states);
        when(progression.accountNumber(any(), any())).thenReturn(Optional.of("ACC"));

        final SearchPage first = service.search(CALLER, filter(1));
        final SearchPage second = service.search(CALLER, filter(2));

        assertThat(first.totalMatched()).isEqualTo(101);
        assertThat(first.totalPages()).isEqualTo(2);
        assertThat(first.pageSize()).isEqualTo(100);
        assertThat(first.rows()).hasSize(100);
        assertThat(first.rows()).extracting(row -> row.displayed().orElseThrow().defendant().firstName())
                .startsWith("Amy", "Ben", "Cal");
        assertThat(second.rows()).extracting(row -> row.displayed().orElseThrow().defendant().firstName())
                .containsExactly("Fay097");
        assertThat(first.accountNumber(cal.cases().get(0).caseId())).contains("ACC");
        assertThat(second.accountNumber(UUID.randomUUID())).isEmpty();
        verify(listing, times(1)).rangeSearch(any(), any());
        verify(referenceData, times(1)).court(anyString(), any());
    }

    @Test
    void search_with_no_eligible_hearing_should_return_no_pages_and_not_call_progression() {
        courtAllowed();
        when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(0, List.of()));

        final SearchPage page = service.search(CALLER, filter(1));

        assertThat(page.totalMatched()).isZero();
        assertThat(page.totalPages()).isZero();
        assertThat(page.pageSize()).isEqualTo(100);
        assertThat(page.rows()).isEmpty();
        verifyNoInteractions(progression);
    }

    @Test
    void search_with_exactly_one_hundred_eligible_hearings_should_fill_one_page_and_leave_page_two_empty() {
        courtAllowed();
        final List<CandidateHearing> all = IntStream.range(0, 100)
                .mapToObj(number -> candidate(String.format("Gus%03d", number), Optional.of(ROOM))).toList();
        when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(all.size(), all));
        final Map<UUID, HearingShareState> states = new HashMap<>();
        all.forEach(hearing -> states.put(hearing.hearingId(), new HearingShareState(false, false)));
        when(hearings.shareStates(DAY, COURT.courtCentreId(), ROOM, CALLER)).thenReturn(states);
        when(progression.accountNumber(any(), any())).thenReturn(Optional.of("ACC"));

        final SearchPage first = service.search(CALLER, filter(1));
        final SearchPage second = service.search(CALLER, filter(2));

        assertThat(first.totalMatched()).isEqualTo(100);
        assertThat(first.totalPages()).isEqualTo(1);
        assertThat(first.rows()).hasSize(100);
        assertThat(second.totalMatched()).isEqualTo(100);
        assertThat(second.totalPages()).isEqualTo(1);
        assertThat(second.rows()).isEmpty();
    }

    @Test
    void search_on_another_hearing_date_should_not_be_served_from_the_candidate_cache() {
        courtAllowed();
        when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(0, List.of()));
        final SearchFilter nextDay = new SearchFilter("B01AA00", DAY.plusDays(1), Optional.empty(), Optional.empty(),
                Optional.of("ENF"), 1);

        service.search(CALLER, filter(1));
        service.search(CALLER, nextDay);

        verify(listing, times(2)).rangeSearch(any(), any());
    }

    @Test
    void search_should_refuse_a_listing_answer_of_more_than_one_page_before_any_share_state_or_batch_read() {
        courtAllowed();
        when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(10, Optional.of(2),
                List.of(candidate("Amy", Optional.of(ROOM)))));

        assertThatThrownBy(() -> service.search(CALLER, filter(1))).isInstanceOf(TooManyResultsException.class);
        verifyNoInteractions(hearings, batchState, progression);
    }

    @Test
    void search_should_accept_a_listing_answer_of_one_page() {
        courtAllowed();
        when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(0, Optional.of(1), List.of()));

        assertThat(service.search(CALLER, filter(1)).totalMatched()).isZero();
    }

    @Nested
    @DisplayName("Bulk business types ENF and ENF_AUTO")
    class BulkTypes {

        private SearchFilter filter(final Optional<String> businessType) {
            return new SearchFilter("B01AA00", DAY, Optional.empty(), Optional.empty(), businessType, 1);
        }

        private void eligible(final CandidateHearing... candidates) {
            final HearingShareState unshared = new HearingShareState(false, false);
            final Map<UUID, HearingShareState> states = new HashMap<>();
            for (final CandidateHearing candidate : candidates) {
                states.put(candidate.hearingId(), unshared);
            }
            when(hearings.shareStates(any(), any(), any(), any())).thenReturn(states);
        }

        @Test
        void search_with_a_business_type_that_is_not_bulk_should_refuse_it_before_any_court_or_listing_call() {
            assertThatThrownBy(() -> service.search(CALLER, filter(Optional.of("REM"))))
                    .isInstanceOf(BusinessTypeNotAllowedException.class);
            verifyNoInteractions(referenceData, listing);
        }

        @Test
        void search_with_a_business_type_should_compare_it_exactly() {
            assertThatThrownBy(() -> service.search(CALLER, filter(Optional.of("enf"))))
                    .isInstanceOf(BusinessTypeNotAllowedException.class);
        }

        @Test
        void search_with_no_business_type_should_search_every_bulk_type_in_code_order() {
            courtAllowed();
            when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(0, List.of()));

            service.search(CALLER, filter(Optional.empty()));

            final ArgumentCaptor<ListingQuery> queries = ArgumentCaptor.forClass(ListingQuery.class);
            verify(listing, times(2)).rangeSearch(queries.capture(), any());
            assertThat(queries.getAllValues()).extracting(ListingQuery::businessType)
                    .containsExactly("ENF", "ENF_AUTO");
        }

        @Test
        void search_should_carry_on_each_row_the_type_that_returned_it_and_enf_for_a_hearing_under_both() {
            courtAllowed();
            final CandidateHearing enfOnly = candidate("Amy", Optional.of(ROOM));
            final CandidateHearing autoOnly = candidate("Ben", Optional.of(ROOM));
            final CandidateHearing both = candidate("Cal", Optional.of(ROOM));
            when(listing.rangeSearch(any(), any())).thenAnswer(invocation ->
                    "ENF".equals(invocation.<ListingQuery>getArgument(0).businessType())
                            ? new ListingResult(2, List.of(enfOnly, both))
                            : new ListingResult(2, List.of(both, autoOnly)));
            eligible(enfOnly, autoOnly, both);

            final SearchPage page = service.search(CALLER, filter(Optional.empty()));

            assertThat(page.rows()).extracting(row -> row.hearing().hearingId(), row -> row.hearing().businessType())
                    .containsExactly(tuple(enfOnly.hearingId(), "ENF"), tuple(autoOnly.hearingId(), "ENF_AUTO"),
                            tuple(both.hearingId(), "ENF"));
        }

        @Test
        void search_should_key_the_candidate_cache_on_the_types_searched() {
            courtAllowed();
            when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(0, List.of()));
            when(businessTypes.current(any())).thenReturn(Set.of("ENF", "ENF_AUTO")).thenReturn(Set.of("ENF"));

            service.search(CALLER, filter(Optional.empty()));
            service.search(CALLER, filter(Optional.empty()));

            // Two listing calls for the first set, and one more once the set has changed.
            verify(listing, times(3)).rangeSearch(any(), any());
        }
    }

    @Nested
    @DisplayName("Hiding by the batch store: in flight, then shared by bulk")
    class BatchStoreHiding {

        private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
        private final Logger logger = (Logger) LoggerFactory.getLogger(HearingSearchService.class);

        @BeforeEach
        void captureLogs() {
            logs.start();
            logger.addAppender(logs);
        }

        @AfterEach
        void releaseLogs() {
            logger.detachAppender(logs);
        }

        @Test
        void search_should_hide_in_flight_then_shared_by_bulk_hearings_counting_each_under_the_first_reason() {
            courtAllowed();
            final CandidateHearing inFlightAndShared = candidate("Amy", Optional.of(ROOM));
            final CandidateHearing shared = candidate("Ben", Optional.of(ROOM));
            final CandidateHearing failed = candidate("Cal", Optional.of(ROOM));
            final CandidateHearing plain = candidate("Dee", Optional.of(ROOM));
            final List<CandidateHearing> all = List.of(inFlightAndShared, shared, failed, plain);
            when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(all.size(), all));
            final Map<UUID, HearingShareState> states = new HashMap<>();
            all.forEach(hearing -> states.put(hearing.hearingId(), new HearingShareState(false, false)));
            when(hearings.shareStates(DAY, COURT.courtCentreId(), ROOM, CALLER)).thenReturn(states);
            when(batchState.inFlight(any())).thenReturn(Set.of(inFlightAndShared.hearingId()));
            when(batchState.sharedByBulk(any(), any()))
                    .thenReturn(Set.of(inFlightAndShared.hearingId(), shared.hearingId()));
            when(batchState.failedToShare(any())).thenReturn(Set.of(failed.hearingId()));
            when(progression.accountNumber(any(), any())).thenReturn(Optional.empty());

            final SearchPage page = service.search(CALLER, filter(1));

            assertThat(page.rows()).extracting(row -> row.hearing().hearingId(), HearingRow::failedToShare)
                    .containsExactly(tuple(failed.hearingId(), true), tuple(plain.hearingId(), false));
            assertThat(page.totalMatched()).isEqualTo(2);
            assertThat(page.hiddenCounts()).isEqualTo(new HiddenCounts(1, 1, 0));
            final ArgumentCaptor<Collection<UUID>> asked = idsCaptor();
            verify(batchState).sharedByBulk(asked.capture(), eq(DAY));
            assertThat(asked.getValue()).containsExactlyInAnyOrder(shared.hearingId(), failed.hearingId(),
                    plain.hearingId());
            final ArgumentCaptor<Collection<UUID>> labelled = idsCaptor();
            verify(batchState).failedToShare(labelled.capture());
            assertThat(labelled.getValue()).containsExactlyInAnyOrder(failed.hearingId(), plain.hearingId());
        }

        @Test
        void search_should_log_one_line_with_the_hidden_counts_and_nothing_else() {
            courtAllowed();
            final CandidateHearing inFlight = candidate("Amy", Optional.of(ROOM));
            final CandidateHearing shared = candidate("Ben", Optional.of(ROOM));
            final List<CandidateHearing> all = List.of(inFlight, shared);
            when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(all.size(), all));
            final Map<UUID, HearingShareState> states = new HashMap<>();
            all.forEach(hearing -> states.put(hearing.hearingId(), new HearingShareState(false, false)));
            when(hearings.shareStates(DAY, COURT.courtCentreId(), ROOM, CALLER)).thenReturn(states);
            when(batchState.inFlight(any())).thenReturn(Set.of(inFlight.hearingId()));
            when(batchState.sharedByBulk(any(), any())).thenReturn(Set.of(shared.hearingId()));

            service.search(CALLER, filter(1));

            final List<String> hidden = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(line -> line.startsWith("Hidden")).toList();
            assertThat(hidden).containsExactly("Hidden: 1 in flight, 1 shared by bulk, 0 with a draft");
            assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                    .noneMatch(line -> line.contains(DAY.toString()) || line.contains(USER)
                            || line.contains("Amy") || line.contains("Ben") || line.contains("URN"));
        }

        @SuppressWarnings("unchecked")
        private ArgumentCaptor<Collection<UUID>> idsCaptor() {
            return ArgumentCaptor.forClass(Collection.class);
        }
    }

    @Test
    void search_should_refuse_too_many_results() {
        courtAllowed();
        when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(4000, List.of()));

        assertThatThrownBy(() -> service.search(CALLER, filter(1))).isInstanceOf(TooManyResultsException.class);
    }
}
