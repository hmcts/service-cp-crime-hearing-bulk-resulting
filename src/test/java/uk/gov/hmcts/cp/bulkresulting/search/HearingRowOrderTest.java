package uk.gov.hmcts.cp.bulkresulting.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * FR-019: labelled hearings first by the displayed defendant's sort name, then the rest by
 * courtroom. Synthetic names only.
 */
class HearingRowOrderTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    /*
     * Ordered one way by their canonical text (unsigned bytes) and the other by Java's signed
     * UUID.compareTo, so an order that falls back on UUID.compareTo puts them the wrong way round.
     */
    private static final UUID LOW_ID = UUID.fromString("7fffffff-ffff-4fff-bfff-ffffffffffff");
    private static final UUID HIGH_ID = UUID.fromString("80000000-0000-4000-8000-000000000000");
    private static final UUID ROOM_1 = UUID.fromString("22222222-2222-4222-8222-000000000001");
    private static final UUID ROOM_2 = UUID.fromString("22222222-2222-4222-8222-000000000002");
    private static final UUID ROOM_3 = UUID.fromString("22222222-2222-4222-8222-000000000003");

    private static HearingRow row(final UUID hearingId, final UUID roomId, final String roomName, final String first,
                                  final String last, final String organisation, final boolean failed) {
        final List<ListedCase> cases = first == null && last == null && organisation == null
                ? List.of()
                : List.of(new ListedCase(UUID.randomUUID(), "URN",
                        List.of(new ListedDefendant(UUID.randomUUID(), first, last, organisation, null, List.of()))));
        final CandidateHearing hearing = new CandidateHearing(hearingId, DAY, Optional.ofNullable(roomId),
                "Enforcement", Optional.of(1L), cases, "ENF");
        return new HearingRow(hearing, Optional.ofNullable(roomName), DisplayedDefendant.from(hearing), failed);
    }

    private static HearingRow person(final UUID roomId, final String roomName, final String first, final String last,
                                     final boolean failed) {
        return row(UUID.randomUUID(), roomId, roomName, first, last, null, failed);
    }

    private static List<HearingRow> sorted(final HearingRow... rows) {
        final List<HearingRow> list = new ArrayList<>(List.of(rows));
        Collections.reverse(list);
        list.sort(HearingRowOrder.DISPLAY_ORDER);
        return list;
    }

    @Nested
    @DisplayName("The labelled part")
    class LabelledPart {

        @Test
        void sort_with_labelled_and_unlabelled_rows_should_put_every_labelled_row_first() {
            final HearingRow restA = person(ROOM_1, "Courtroom 01", "Amy", "Adams", false);
            final HearingRow labelledZ = person(ROOM_2, "Courtroom 02", "Zed", "Young", true);
            final HearingRow restB = person(ROOM_2, "Courtroom 02", "Bob", "Brown", false);

            assertThat(sorted(restA, labelledZ, restB)).containsExactly(labelledZ, restA, restB);
        }

        @Test
        void sort_labelled_rows_should_order_by_surname_then_first_name_across_courtrooms() {
            final HearingRow clarkRoom1 = person(ROOM_1, "Courtroom 01", "Amy", "Clark", true);
            final HearingRow adamsBenRoom2 = person(ROOM_2, "Courtroom 02", "Ben", "Adams", true);
            final HearingRow adamsAlRoom3 = person(ROOM_3, "Courtroom 03", "al", "adams", true);

            assertThat(sorted(clarkRoom1, adamsBenRoom2, adamsAlRoom3))
                    .containsExactly(adamsAlRoom3, adamsBenRoom2, clarkRoom1);
        }

        @Test
        void sort_labelled_rows_should_use_the_organisation_name_as_the_sort_name() {
            final HearingRow brown = person(ROOM_1, "Courtroom 01", "Amy", "Brown", true);
            final HearingRow acme = row(UUID.randomUUID(), ROOM_1, "Courtroom 01", null, null, "Acme Haulage Ltd",
                    true);
            final HearingRow carter = person(ROOM_1, "Courtroom 01", "Amy", "Carter", true);

            assertThat(sorted(brown, acme, carter)).containsExactly(acme, brown, carter);
        }

        @Test
        void sort_labelled_rows_with_one_name_should_order_by_courtroom_name_then_courtroom_id_then_hearing_id() {
            final HearingRow room2 = row(LOW_ID, ROOM_2, "Courtroom 02", "Amy", "Adams", null, true);
            final HearingRow highRoomHighHearing = row(HIGH_ID, HIGH_ID, "Courtroom 01", "Amy", "Adams", null, true);
            final HearingRow highRoomLowHearing = row(LOW_ID, HIGH_ID, "Courtroom 01", "Amy", "Adams", null, true);
            final HearingRow lowRoom = row(HIGH_ID, LOW_ID, "Courtroom 01", "Amy", "Adams", null, true);

            assertThat(sorted(room2, highRoomHighHearing, highRoomLowHearing, lowRoom))
                    .containsExactly(lowRoom, highRoomLowHearing, highRoomHighHearing, room2);
        }

        @Test
        void sort_labelled_rows_with_missing_names_should_put_them_last() {
            final HearingRow noDefendant = row(UUID.randomUUID(), ROOM_1, "Courtroom 01", null, null, null, true);
            final HearingRow noFirstName = person(ROOM_1, "Courtroom 01", null, "Adams", true);
            final HearingRow named = person(ROOM_1, "Courtroom 01", "Zed", "Adams", true);

            assertThat(sorted(noDefendant, noFirstName, named)).containsExactly(named, noFirstName, noDefendant);
        }

        @Test
        void sort_labelled_rows_with_an_organisation_and_a_last_name_should_sort_by_the_organisation_name() {
            final HearingRow brown = person(ROOM_1, "Courtroom 01", "Amy", "Brown", true);
            final HearingRow acmeZulu = row(UUID.randomUUID(), ROOM_1, "Courtroom 01", null, "Zulu", "Acme", true);

            assertThat(sorted(brown, acmeZulu)).containsExactly(acmeZulu, brown);
        }

        @Test
        void sort_labelled_rows_with_a_blank_organisation_name_should_sort_by_the_last_name() {
            final HearingRow adams = person(ROOM_1, "Courtroom 01", "Amy", "Adams", true);
            final HearingRow blankOrganisationBrown = row(UUID.randomUUID(), ROOM_1, "Courtroom 01", "Amy", "Brown",
                    "  ", true);
            final HearingRow carter = person(ROOM_1, "Courtroom 01", "Amy", "Carter", true);

            assertThat(sorted(adams, blankOrganisationBrown, carter))
                    .containsExactly(adams, blankOrganisationBrown, carter);
        }

        @Test
        void sort_labelled_rows_with_a_blank_last_name_and_no_organisation_should_put_it_after_named_rows() {
            final HearingRow blankSurname = person(ROOM_1, "Courtroom 01", "Amy", " ", true);
            final HearingRow adams = person(ROOM_1, "Courtroom 01", "Amy", "Adams", true);

            assertThat(sorted(blankSurname, adams)).containsExactly(adams, blankSurname);
        }

        @Test
        void sort_labelled_rows_with_a_blank_first_name_should_put_it_after_a_present_one() {
            final HearingRow blankFirstName = person(ROOM_1, "Courtroom 01", "  ", "Adams", true);
            final HearingRow zed = person(ROOM_1, "Courtroom 01", "Zed", "Adams", true);

            assertThat(sorted(blankFirstName, zed)).containsExactly(zed, blankFirstName);
        }
    }

    @Nested
    @DisplayName("The rest, by courtroom")
    class UnlabelledPart {

        @Test
        void sort_unlabelled_rows_should_order_by_courtroom_name_then_surname_then_first_name() {
            final HearingRow room2Adams = person(ROOM_2, "Courtroom 02", "Amy", "Adams", false);
            final HearingRow room1Young = person(ROOM_1, "courtroom 01", "Amy", "Young", false);
            final HearingRow room1BrownZed = person(ROOM_1, "courtroom 01", "Zed", "brown", false);
            final HearingRow room1BrownAl = person(ROOM_1, "courtroom 01", "al", "Brown", false);

            assertThat(sorted(room2Adams, room1Young, room1BrownZed, room1BrownAl))
                    .containsExactly(room1BrownAl, room1BrownZed, room1Young, room2Adams);
        }

        @Test
        void sort_two_courtrooms_with_one_name_should_keep_each_courtrooms_rows_together() {
            final HearingRow highAdams = person(HIGH_ID, "Courtroom 01", "Amy", "Adams", false);
            final HearingRow lowBrown = person(LOW_ID, "Courtroom 01", "Amy", "Brown", false);
            final HearingRow highClark = person(HIGH_ID, "Courtroom 01", "Amy", "Clark", false);
            final HearingRow lowYoung = person(LOW_ID, "Courtroom 01", "Amy", "Young", false);

            assertThat(sorted(highAdams, lowBrown, highClark, lowYoung))
                    .containsExactly(lowBrown, lowYoung, highAdams, highClark);
        }

        @Test
        void sort_unlabelled_rows_with_a_blank_or_missing_courtroom_name_should_put_them_after_named_rooms() {
            final HearingRow blank = person(LOW_ID, " ", "Amy", "Adams", false);
            final HearingRow named = person(ROOM_3, "Courtroom 09", "Amy", "Young", false);
            final HearingRow missing = person(HIGH_ID, null, "Amy", "Adams", false);

            assertThat(sorted(missing, blank, named)).containsExactly(named, blank, missing);
        }

        @Test
        void sort_unlabelled_rows_equal_on_every_display_key_should_put_the_lower_hearing_id_first() {
            final HearingRow high = row(HIGH_ID, ROOM_1, "Courtroom 01", "Amy", "Adams", null, false);
            final HearingRow low = row(LOW_ID, ROOM_1, "Courtroom 01", "Amy", "Adams", null, false);

            assertThat(sorted(high, low)).containsExactly(low, high);
        }
    }
}
