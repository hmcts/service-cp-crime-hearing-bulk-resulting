package uk.gov.hmcts.cp.bulkresulting.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.EligibleHearing;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.HearingGroup;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.HearingSearchResponse;
import uk.gov.hmcts.cp.bulkresulting.search.CandidateHearing;
import uk.gov.hmcts.cp.bulkresulting.search.HearingRow;
import uk.gov.hmcts.cp.bulkresulting.search.HiddenCounts;
import uk.gov.hmcts.cp.bulkresulting.search.SearchPage;

class SearchResponseAssemblerTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final UUID ROOM_1 = UUID.fromString("22222222-2222-4222-8222-000000000001");
    private static final UUID ROOM_2 = UUID.fromString("22222222-2222-4222-8222-000000000002");

    private static SearchPage pageOf(final CandidateHearing hearing) {
        return pageOf(List.of(new HearingRow(hearing, Optional.empty(), Optional.empty(), false)));
    }

    private static SearchPage pageOf(final List<HearingRow> rows) {
        return new SearchPage(1, 100, rows.size(), rows, Map.of(), 0, HiddenCounts.NONE);
    }

    private static CandidateHearing hearing() {
        return new CandidateHearing(UUID.randomUUID(), DAY, Optional.of(UUID.randomUUID()), "Enforcement",
                Optional.of(1L), List.of());
    }

    private static HearingRow row(final UUID roomId, final String roomName, final boolean failed) {
        final CandidateHearing hearing = new CandidateHearing(UUID.randomUUID(), DAY, Optional.ofNullable(roomId),
                "Enforcement", Optional.of(1L), List.of(), "ENF");
        return new HearingRow(hearing, Optional.ofNullable(roomName), Optional.empty(), failed);
    }

    private static List<List<UUID>> groupedIds(final HearingSearchResponse response) {
        return response.getGroups().stream()
                .map(group -> group.getHearings().stream().map(EligibleHearing::getHearingId).toList())
                .toList();
    }

    private static UUID id(final HearingRow row) {
        return row.hearing().hearingId();
    }

    @Nested
    @DisplayName("Hearing rows")
    class HearingRows {

        @Test
        void shaping_a_row_with_a_business_type_should_carry_it_on_the_row() {
            final HearingSearchResponse response =
                    SearchResponseAssembler.toResponse(pageOf(hearing().withBusinessType("ENF")));

            assertThat(response.getGroups().get(0).getHearings().get(0).getBusinessType()).isEqualTo("ENF");
        }

        @Test
        void shaping_a_row_without_a_business_type_should_refuse_it_as_the_contract_requires_one() {
            assertThatThrownBy(() -> SearchResponseAssembler.toResponse(pageOf(hearing())))
                    .isInstanceOf(NullPointerException.class);
        }
    }

    @Nested
    @DisplayName("Groups: by consecutive courtroom, split where the labelled rows end")
    class Groups {

        @Test
        void shaping_consecutive_rows_of_one_courtroom_should_put_them_in_one_group_and_start_another_when_it_changes() {
            final HearingRow first = row(ROOM_1, "Courtroom 01", false);
            final HearingRow second = row(ROOM_1, "Courtroom 01", false);
            final HearingRow third = row(ROOM_2, "Courtroom 02", false);

            final HearingSearchResponse response = SearchResponseAssembler.toResponse(pageOf(List.of(first, second,
                    third)));

            assertThat(groupedIds(response)).containsExactly(List.of(id(first), id(second)), List.of(id(third)));
        }

        @Test
        void shaping_a_courtroom_with_labelled_and_unlabelled_rows_should_give_two_groups_with_no_mixed_group() {
            final HearingRow labelled = row(ROOM_1, "Courtroom 01", true);
            final HearingRow unlabelled = row(ROOM_1, "Courtroom 01", false);
            final HearingRow alsoUnlabelled = row(ROOM_1, "Courtroom 01", false);

            final HearingSearchResponse response = SearchResponseAssembler.toResponse(pageOf(List.of(labelled,
                    unlabelled, alsoUnlabelled)));

            assertThat(groupedIds(response))
                    .containsExactly(List.of(id(labelled)), List.of(id(unlabelled), id(alsoUnlabelled)));
            assertThat(response.getGroups()).extracting(HearingGroup::getCourtRoomId).containsExactly(ROOM_1, ROOM_1);
        }

        @Test
        void shaping_labelled_rows_whose_courtroom_recurs_should_give_one_group_per_run() {
            final HearingRow room1 = row(ROOM_1, "Courtroom 01", true);
            final HearingRow room2 = row(ROOM_2, "Courtroom 02", true);
            final HearingRow room1Again = row(ROOM_1, "Courtroom 01", true);

            final HearingSearchResponse response = SearchResponseAssembler.toResponse(pageOf(List.of(room1, room2,
                    room1Again)));

            assertThat(groupedIds(response))
                    .containsExactly(List.of(id(room1)), List.of(id(room2)), List.of(id(room1Again)));
        }

        @Test
        void shaping_groups_should_carry_the_hearing_date_and_courtroom_id_and_the_name_only_when_known() {
            final HearingRow named = row(ROOM_1, "Courtroom 01", false);
            final HearingRow blank = row(ROOM_2, "  ", false);
            final HearingRow unnamed = row(UUID.randomUUID(), null, false);

            final HearingSearchResponse response = SearchResponseAssembler.toResponse(pageOf(List.of(named, blank,
                    unnamed)));

            assertThat(response.getGroups()).extracting(HearingGroup::getHearingDate).containsOnly(DAY);
            assertThat(response.getGroups()).extracting(HearingGroup::getCourtRoomId)
                    .containsExactly(ROOM_1, ROOM_2, unnamed.hearing().courtRoomId().orElseThrow());
            assertThat(response.getGroups()).extracting(HearingGroup::getCourtRoomName)
                    .containsExactly("Courtroom 01", null, null);
        }

        @Test
        void shaping_consecutive_rows_with_no_courtroom_id_should_put_them_in_one_group_with_no_courtroom() {
            final HearingRow room1 = row(ROOM_1, "Courtroom 01", false);
            final HearingRow noRoom = row(null, null, false);
            final HearingRow alsoNoRoom = row(null, null, false);

            final HearingSearchResponse response = SearchResponseAssembler.toResponse(pageOf(List.of(room1, noRoom,
                    alsoNoRoom)));

            assertThat(groupedIds(response))
                    .containsExactly(List.of(id(room1)), List.of(id(noRoom), id(alsoNoRoom)));
            assertThat(response.getGroups().get(1).getCourtRoomId()).isNull();
            assertThat(response.getGroups().get(1).getCourtRoomName()).isNull();
        }
    }
}
