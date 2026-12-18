package uk.gov.hmcts.cp.bulkresulting.search;

import com.github.benmanes.caffeine.cache.Cache;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.gov.hmcts.cp.bulkresulting.search.port.AccountNumbers;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchSnapshot;
import uk.gov.hmcts.cp.bulkresulting.search.port.BatchState;
import uk.gov.hmcts.cp.bulkresulting.search.port.BulkBusinessTypes;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CandidateSource;
import uk.gov.hmcts.cp.bulkresulting.search.port.Court;
import uk.gov.hmcts.cp.bulkresulting.search.port.Courts;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.search.port.HearingDrafts;
import uk.gov.hmcts.cp.bulkresulting.search.port.HearingShareState;
import uk.gov.hmcts.cp.bulkresulting.search.port.ListingQuery;
import uk.gov.hmcts.cp.bulkresulting.search.port.ListingResult;
import uk.gov.hmcts.cp.bulkresulting.search.port.ShareStates;

/**
 * The hearing search (solution design §6), run as the calling user.
 *
 * <ol>
 *     <li>The bulk business types are read; a business type asked for must be one of them. With
 *     none asked for, every bulk business type is searched, in ascending code order.</li>
 *     <li>Listing's range search, once per business type, gives the candidates. A search that
 *     listing reports as too big is refused. Multi-day hearings are dropped and the rest
 *     de-duplicated, each keeping the first business type that returned it. Candidates are cached
 *     per user, filter and the business types searched.</li>
 *     <li>Hearing's share state is read once per date and courtroom, fresh on every request.
 *     Hearings shared for the day, or with an application, are dropped.</li>
 *     <li>A first read of the batch store finds the hearings in flight in any batch and those bulk
 *     shared for the searched date; they stay hidden and their drafts are not read.</li>
 *     <li>Hearing's draft is read for every hearing left, at most the parallelism at once, fresh on
 *     every request and before ordering and paging; a failed read fails the search.</li>
 *     <li>One snapshot of the batch store then decides the page: hearings in flight, shared by bulk,
 *     or with a draft that is not bulk's own (a version bulk recorded) are hidden, each counted under
 *     the first reason; the rest are labelled from their latest bulk attempt, and the caller's
 *     in-flight count is taken from it. The counts are logged and carried on the page.</li>
 *     <li>Progression gives the account number of each case on the page shown.</li>
 * </ol>
 */
public class HearingSearchService {

    /** Hearing rows per page, fixed by the contract. */
    public static final int PAGE_SIZE = 100;

    private static final Logger LOGGER = LoggerFactory.getLogger(HearingSearchService.class);

    private final Courts referenceData;
    private final CandidateSource listing;
    private final ShareStates hearings;
    private final AccountNumbers progression;
    private final BulkBusinessTypes businessTypes;
    private final HearingDrafts drafts;
    private final BatchState batchState;
    private final BoundedParallel parallel;
    private final Cache<CandidateKey, List<CandidateHearing>> candidateCache;
    private final Cache<String, Court> courtCache;
    private final int listingMaxResults;

    /**
     * Creates the service.
     *
     * @param clients        the Common Platform reads
     * @param batchState     the batch store reads
     * @param parallel       bounded parallel calls
     * @param candidateCache listing candidates per user and filter
     * @param courtCache     reference data per OU code
     * @param limits         the listing limit
     */
    public HearingSearchService(final Clients clients, final BatchState batchState,
                                final BoundedParallel parallel,
                                final Cache<CandidateKey, List<CandidateHearing>> candidateCache,
                                final Cache<String, Court> courtCache, final Limits limits) {
        this.referenceData = clients.referenceData();
        this.listing = clients.listing();
        this.hearings = clients.hearings();
        this.progression = clients.progression();
        this.businessTypes = clients.businessTypes();
        this.drafts = clients.drafts();
        this.batchState = batchState;
        this.parallel = parallel;
        this.candidateCache = candidateCache;
        this.courtCache = courtCache;
        this.listingMaxResults = limits.listingMaxResults();
    }

    /**
     * The Common Platform reads the search uses, each behind a port.
     *
     * @param referenceData the court centre for an OU code (reference data)
     * @param listing       the candidate hearings (listing)
     * @param hearings      the share state (hearing)
     * @param progression   the account numbers (progression)
     * @param businessTypes the bulk business types
     * @param drafts        the draft results (hearing)
     */
    public record Clients(Courts referenceData, CandidateSource listing, ShareStates hearings,
                          AccountNumbers progression, BulkBusinessTypes businessTypes, HearingDrafts drafts) {
    }

    /**
     * The listing limit.
     *
     * @param listingMaxResults a range search reporting this many results or more is refused
     */
    public record Limits(int listingMaxResults) {
    }

    /**
     * The candidate cache key: the user, the filter without its page and the business types searched,
     * so a change to the bulk business types applies to the next search.
     *
     * @param userId the user
     * @param filter the filter on page 1
     * @param types  the business type codes searched, in ascending order
     */
    public record CandidateKey(String userId, SearchFilter filter, List<String> types) {

        /**
         * Copies the types.
         *
         * @param userId the user
         * @param filter the filter on page 1
         * @param types  the business type codes searched
         */
        public CandidateKey {
            types = List.copyOf(types);
        }
    }

    /**
     * Runs the search.
     *
     * @param caller the calling user
     * @param filter the checked filter
     * @return the page
     */
    public SearchPage search(final CallerContext caller, final SearchFilter filter) {
        final UUID userId = parseUserId(caller.userId());
        final List<String> types = typesToSearch(caller, filter);
        final Court court = court(caller, filter.ouCode());
        filter.courtRoomId().ifPresent(roomId -> {
            if (!court.hasCourtRoom(roomId)) {
                throw new InvalidFilterException("courtRoomId is not a courtroom at the court");
            }
        });

        final List<CandidateHearing> candidates = candidateCache.get(
                new CandidateKey(caller.userId(), filter.withoutPage(), types),
                key -> loadCandidates(caller, filter, types));
        final List<CandidateHearing> unshared = applyShareState(caller, court, candidates);
        // First read: only to skip the draft reads of hearings already hidden, which stay hidden.
        final Set<UUID> inFlight = batchState.inFlight(idsOf(unshared));
        final List<CandidateHearing> notInFlight = unshared.stream()
                .filter(hearing -> !inFlight.contains(hearing.hearingId())).toList();
        final Set<UUID> sharedByBulk = batchState.sharedByBulk(idsOf(notInFlight), filter.hearingDate());
        final List<CandidateHearing> left = notInFlight.stream()
                .filter(hearing -> !sharedByBulk.contains(hearing.hearingId())).toList();

        // Fresh on every request and page, never cached; a failed read fails the search.
        final List<HearingDraft> draftsLeft = parallel.map(left,
                hearing -> drafts.draft(hearing.hearingId(), filter.hearingDate(), caller));
        final BatchSnapshot snapshot = batchState.snapshot(idsOf(left), filter.hearingDate(), userId);
        final Hiding hiding = new Hiding(unshared.size() - notInFlight.size(), notInFlight.size() - left.size());
        final List<CandidateHearing> listed = new ArrayList<>(left.size());
        for (int i = 0; i < left.size(); i++) {
            if (hiding.keeps(left.get(i).hearingId(), draftsLeft.get(i), snapshot)) {
                listed.add(left.get(i));
            }
        }
        final HiddenCounts hidden = hiding.counts();
        LOGGER.info("Hidden: {} in flight, {} shared by bulk, {} with a draft", hidden.inFlight(),
                hidden.sharedByBulk(), hidden.draft());
        final Set<UUID> failed = snapshot.labelled();

        final List<HearingRow> rows = new ArrayList<>(listed.size());
        for (final CandidateHearing hearing : listed) {
            rows.add(new HearingRow(hearing, hearing.courtRoomId().flatMap(court::courtRoomName),
                    DisplayedDefendant.from(hearing), failed.contains(hearing.hearingId())));
        }
        rows.sort(HearingRowOrder.DISPLAY_ORDER);

        // Computed as a long and clamped before narrowing, so any page the contract allows is safe.
        final int from = (int) Math.min(rows.size(), (filter.page() - 1L) * PAGE_SIZE);
        final List<HearingRow> pageRows = rows.subList(from, Math.min(rows.size(), from + PAGE_SIZE));
        return new SearchPage(filter.page(), PAGE_SIZE, rows.size(), pageRows, accountNumbers(caller, pageRows),
                snapshot.inFlightCount(), hidden);
    }

    private static List<UUID> idsOf(final List<CandidateHearing> hearings) {
        return hearings.stream().map(CandidateHearing::hearingId).toList();
    }

    private static UUID parseUserId(final String userId) {
        try {
            return UUID.fromString(userId);
        } catch (final IllegalArgumentException notUuid) {
            throw new InvalidCallerException("CJSCPPUID is not a user id");
        }
    }

    // Read on every request, before the court and the candidate cache; a given code is compared exactly.
    private List<String> typesToSearch(final CallerContext caller, final SearchFilter filter) {
        final Set<String> bulkTypes = businessTypes.current(caller);
        return filter.businessType()
                .map(code -> {
                    if (!bulkTypes.contains(code)) {
                        throw new BusinessTypeNotAllowedException("businessType is not a bulk business type");
                    }
                    return List.of(code);
                })
                .orElseGet(() -> bulkTypes.stream().sorted().toList());
    }

    private Court court(final CallerContext caller, final String ouCode) {
        // Atomic per OU code: concurrent searches for one court on a cold entry share one reference data read.
        return courtCache.get(ouCode, code -> referenceData.court(code, caller).orElseThrow(
                () -> new CpDependencyException(Courts.DEPENDENCY, CpDependencyException.Kind.BAD_RESPONSE, 200,
                        "reference data has no court centre for the OU code")));
    }

    // One listing query per bulk business type searched.
    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops")
    private List<CandidateHearing> loadCandidates(final CallerContext caller, final SearchFilter filter,
                                                  final List<String> types) {
        final Map<UUID, CandidateHearing> unique = new LinkedHashMap<>();
        int multiDay = 0;
        for (final String businessType : types) {
            final ListingResult result = listing.rangeSearch(new ListingQuery(filter.ouCode(), filter.hearingDate(),
                    filter.courtRoomId(), filter.session(), businessType), caller);
            // A page count above 1 means listing's own page cap cut the list short.
            if (result.results() >= listingMaxResults || result.pageCount().orElse(1) > 1) {
                throw new TooManyResultsException("Too many hearings match. Narrow the search, for example "
                        + "by courtroom, session or business type");
            }
            for (final CandidateHearing hearing : result.hearings()) {
                if (hearing.isMultiDay()) {
                    multiDay++;
                } else {
                    unique.putIfAbsent(hearing.hearingId(), hearing.withBusinessType(businessType));
                }
            }
        }
        LOGGER.info("Listing returned {} single-day candidate hearing(s); dropped {} multi-day hearing day(s)",
                unique.size(), multiDay);
        return List.copyOf(unique.values());
    }

    // One key per hearing day and courtroom, and one list per key, is the point of the loop.
    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops")
    private List<CandidateHearing> applyShareState(final CallerContext caller, final Court court,
                                                   final List<CandidateHearing> candidates) {
        final Map<RoomDay, List<CandidateHearing>> byRoomDay = new LinkedHashMap<>();
        int noRoom = 0;
        for (final CandidateHearing hearing : candidates) {
            if (hearing.courtRoomId().isPresent()) {
                byRoomDay.computeIfAbsent(new RoomDay(hearing.hearingDate(), hearing.courtRoomId().get()),
                        key -> new ArrayList<>()).add(hearing);
            } else {
                noRoom++;
            }
        }
        if (noRoom > 0) {
            LOGGER.warn("Excluded {} candidate hearing(s) with no courtroom: their share state cannot be read",
                    noRoom);
        }
        final List<RoomDay> roomDays = List.copyOf(byRoomDay.keySet());
        final List<Map<UUID, HearingShareState>> states = parallel.map(roomDays, roomDay ->
                hearings.shareStates(roomDay.date(), court.courtCentreId(), roomDay.courtRoomId(), caller));

        final List<CandidateHearing> eligible = new ArrayList<>();
        int notReturned = 0;
        int shared = 0;
        for (int i = 0; i < roomDays.size(); i++) {
            final Map<UUID, HearingShareState> roomStates = states.get(i);
            for (final CandidateHearing hearing : byRoomDay.get(roomDays.get(i))) {
                final HearingShareState state = roomStates.get(hearing.hearingId());
                if (state == null) {
                    notReturned++;
                } else if (state.isEligible()) {
                    eligible.add(hearing);
                } else {
                    shared++;
                }
            }
        }
        LOGGER.info("Share state: {} eligible, {} shared or with an application, {} not returned by hearing",
                eligible.size(), shared, notReturned);
        return eligible;
    }

    private Map<UUID, Optional<String>> accountNumbers(final CallerContext caller, final List<HearingRow> rows) {
        final Set<UUID> caseIds = new LinkedHashSet<>();
        rows.forEach(row -> row.hearing().cases().forEach(listedCase -> caseIds.add(listedCase.caseId())));
        final List<UUID> ordered = List.copyOf(caseIds);
        final List<Optional<String>> numbers = parallel.map(ordered,
                caseId -> progression.accountNumber(caseId, caller));
        final Map<UUID, Optional<String>> byCase = new LinkedHashMap<>();
        for (int i = 0; i < ordered.size(); i++) {
            byCase.put(ordered.get(i), numbers.get(i));
        }
        return byCase;
    }

    private record RoomDay(LocalDate date, UUID courtRoomId) {
    }

    /**
     * Decides, from the snapshot, whether each hearing left after the first read is listed, and counts
     * each hidden hearing under the first reason that hides it: in flight, shared by bulk, then a
     * draft that is not bulk's own.
     */
    private static final class Hiding {

        private int inFlight;
        private int sharedByBulk;
        private int draft;

        private Hiding(final int inFlight, final int sharedByBulk) {
            this.inFlight = inFlight;
            this.sharedByBulk = sharedByBulk;
        }

        private boolean keeps(final UUID hearingId, final HearingDraft hearingDraft, final BatchSnapshot snapshot) {
            boolean kept = false;
            if (snapshot.inFlight().contains(hearingId)) {
                inFlight++;
            } else if (snapshot.sharedByBulk().contains(hearingId)) {
                sharedByBulk++;
            } else if (isBulksOrNone(hearingId, hearingDraft, snapshot)) {
                kept = true;
            } else {
                draft++;
            }
            return kept;
        }

        // Bulk's own draft is the one whose version bulk recorded for the hearing and date. An empty
        // draft is no draft, whatever its version. Every variant is named so a new one fails to compile.
        @SuppressWarnings("PMD.UnusedLocalVariable")
        private static boolean isBulksOrNone(final UUID hearingId, final HearingDraft hearingDraft,
                                             final BatchSnapshot snapshot) {
            final Integer written = snapshot.versionsWritten().get(hearingId);
            return switch (hearingDraft) {
                case HearingDraft.None none -> true;
                case HearingDraft.Versioned(int version) -> Integer.valueOf(version).equals(written);
                case HearingDraft.NotBulks() -> false;
            };
        }

        private HiddenCounts counts() {
            return new HiddenCounts(inFlight, sharedByBulk, draft);
        }
    }
}
