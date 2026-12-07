package uk.gov.hmcts.cp.bulkresulting.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.search.port.AccountNumbers;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchState;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CandidateSource;
import uk.gov.hmcts.cp.bulkresulting.search.port.Court;
import uk.gov.hmcts.cp.bulkresulting.search.port.Courts;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.search.port.HearingShareState;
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
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    private final HearingSearchService service = new HearingSearchService(
            new HearingSearchService.Clients(referenceData, listing, hearings, progression),
            batchState, new BoundedParallel(executor, 2), Caffeine.newBuilder().build(), Caffeine.newBuilder().build(),
            new HearingSearchService.Limits(4000));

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

    @Test
    void search_should_refuse_too_many_results() {
        courtAllowed();
        when(listing.rangeSearch(any(), any())).thenReturn(new ListingResult(4000, List.of()));

        assertThatThrownBy(() -> service.search(CALLER, filter(1))).isInstanceOf(TooManyResultsException.class);
    }
}
