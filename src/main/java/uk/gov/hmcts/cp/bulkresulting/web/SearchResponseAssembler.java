package uk.gov.hmcts.cp.bulkresulting.web;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.EligibleHearing;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.HearingCase;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.HearingDefendant;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.HearingGroup;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.HearingOffence;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.HearingSearchResponse;
import uk.gov.hmcts.cp.bulkresulting.search.DisplayedDefendant;
import uk.gov.hmcts.cp.bulkresulting.search.HearingRow;
import uk.gov.hmcts.cp.bulkresulting.search.ListedCase;
import uk.gov.hmcts.cp.bulkresulting.search.ListedDefendant;
import uk.gov.hmcts.cp.bulkresulting.search.ListedOffence;
import uk.gov.hmcts.cp.bulkresulting.search.SearchPage;

/**
 * Shapes a search page for the UI (FR-021): rows in display order, grouped by consecutive
 * courtroom, a new group starting where the labelled rows end. Each group carries the hearing date,
 * the courtroom id and the courtroom's name when it is known. A group that spans pages appears on
 * each page it has rows on.
 */
public final class SearchResponseAssembler {

    private SearchResponseAssembler() {
    }

    /**
     * Builds the response.
     *
     * @param page the search page
     * @return the response body
     */
    // A new group object starts each time the courtroom changes or the labelled rows end.
    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops")
    public static HearingSearchResponse toResponse(final SearchPage page) {
        final List<HearingGroup> groups = new ArrayList<>();
        HearingGroup current = null;
        HearingRow previous = null;
        for (final HearingRow row : page.rows()) {
            if (current == null || !sameGroup(previous, row)) {
                current = HearingGroup.builder()
                        .hearingDate(row.hearing().hearingDate())
                        .courtRoomId(row.hearing().courtRoomId().orElse(null))
                        // Court.courtRoomName already drops a blank name; kept here on purpose
                        // so a blank name never reaches the response whatever built the row.
                        .courtRoomName(row.courtRoomName().filter(name -> !name.isBlank()).orElse(null))
                        .hearings(new ArrayList<>())
                        .build();
                groups.add(current);
            }
            current.getHearings().add(toHearing(row, page));
            previous = row;
        }
        return HearingSearchResponse.builder()
                .page(page.page())
                .pageSize(page.pageSize())
                .totalPages(page.totalPages())
                .totalMatched(page.totalMatched())
                .displayedCount(page.rows().size())
                .inFlightCount(page.inFlightCount())
                .groups(groups)
                .build();
    }

    private static boolean sameGroup(final HearingRow previous, final HearingRow row) {
        return previous.failedToShare() == row.failedToShare()
                && previous.hearing().courtRoomId().equals(row.hearing().courtRoomId());
    }

    private static EligibleHearing toHearing(final HearingRow row, final SearchPage page) {
        final Optional<DisplayedDefendant> displayed = row.displayed();
        final Optional<ListedDefendant> defendant = displayed.map(DisplayedDefendant::defendant);
        final Optional<ListedCase> displayedCase = displayed.map(DisplayedDefendant::listedCase);
        return EligibleHearing.builder()
                .hearingId(row.hearing().hearingId())
                .hearingType(row.hearing().hearingType())
                .businessType(Objects.requireNonNull(row.hearing().businessType(), "businessType"))
                .failedToShare(row.failedToShare())
                .defendantName(displayed.flatMap(DisplayedDefendant::displayName).orElse(null))
                .firstName(defendant.map(ListedDefendant::firstName).orElse(null))
                .lastName(defendant.map(ListedDefendant::lastName).orElse(null))
                .organisationName(defendant.map(ListedDefendant::organisationName).orElse(null))
                .dateOfBirth(defendant.map(ListedDefendant::dateOfBirth).orElse(null))
                .urn(displayedCase.map(ListedCase::urn).orElse(null))
                .accountNumber(displayedCase.map(ListedCase::caseId).flatMap(page::accountNumber).orElse(null))
                .offenceTitles(defendant.map(SearchResponseAssembler::offenceTitles).orElse(new ArrayList<>()))
                .cases(row.hearing().cases().stream().map(listedCase -> toCase(listedCase, page)).toList())
                .build();
    }

    private static List<String> offenceTitles(final ListedDefendant defendant) {
        return defendant.offences().stream().map(ListedOffence::offenceTitle).filter(Objects::nonNull).toList();
    }

    private static HearingCase toCase(final ListedCase listedCase, final SearchPage page) {
        final UUID caseId = listedCase.caseId();
        return HearingCase.builder()
                .caseId(caseId)
                .urn(listedCase.urn())
                .accountNumber(page.accountNumber(caseId).orElse(null))
                .defendants(listedCase.defendants().stream().map(SearchResponseAssembler::toDefendant).toList())
                .build();
    }

    private static HearingDefendant toDefendant(final ListedDefendant defendant) {
        return HearingDefendant.builder()
                .defendantId(defendant.defendantId())
                .firstName(defendant.firstName())
                .lastName(defendant.lastName())
                .organisationName(defendant.organisationName())
                .dateOfBirth(defendant.dateOfBirth())
                .offences(defendant.offences().stream().map(SearchResponseAssembler::toOffence).toList())
                .build();
    }

    private static HearingOffence toOffence(final ListedOffence offence) {
        return HearingOffence.builder()
                .offenceId(offence.offenceId())
                .offenceCode(offence.offenceCode())
                .offenceTitle(offence.offenceTitle())
                .build();
    }
}
