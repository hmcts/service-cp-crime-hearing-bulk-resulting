package uk.gov.hmcts.cp.bulkresulting.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class SearchFilterFactoryTest {

    private static final ZoneId LONDON = ZoneId.of("Europe/London");
    // 23:30 UTC on 30 June is 00:30 on 1 July in London (summer time): today is 1 July.
    private static final Clock SUMMER_CLOCK = Clock.fixed(Instant.parse("2026-06-30T23:30:00Z"), LONDON);
    private static final LocalDate TODAY = LocalDate.of(2026, 7, 1);
    private final SearchFilterFactory factory = new SearchFilterFactory(SUMMER_CLOCK);

    @Nested
    @DisplayName("Hearing date: today or any earlier date")
    class HearingDate {

        @Test
        void create_with_today_should_accept_it() {
            assertThat(factory.create("B01AA00", TODAY, null, null, null, null).hearingDate()).isEqualTo(TODAY);
        }

        @Test
        void create_with_yesterday_should_accept_it() {
            assertThat(factory.create("B01AA00", TODAY.minusDays(1), null, null, null, null).hearingDate())
                    .isEqualTo(TODAY.minusDays(1));
        }

        @Test
        void create_with_a_date_a_year_ago_should_accept_it_as_there_is_no_look_back_limit() {
            assertThat(factory.create("B01AA00", TODAY.minusDays(365), null, null, null, null).hearingDate())
                    .isEqualTo(TODAY.minusDays(365));
        }

        @Test
        void create_with_tomorrow_should_refuse_it_without_echoing_the_date() {
            final LocalDate tomorrow = TODAY.plusDays(1);

            assertThatThrownBy(() -> factory.create("B01AA00", tomorrow, null, null, null, null))
                    .isInstanceOf(HearingDateOutOfRangeException.class)
                    .hasMessageNotContaining(tomorrow.toString())
                    .hasMessageNotContaining("2026");
        }

        @Test
        void create_just_after_midnight_in_summer_time_should_take_today_as_the_london_date() {
            assertThat(factory.create("B01AA00", LocalDate.of(2026, 7, 1), null, null, null, null).hearingDate())
                    .isEqualTo(LocalDate.of(2026, 7, 1));
            assertThatThrownBy(() -> factory.create("B01AA00", LocalDate.of(2026, 7, 2), null, null, null, null))
                    .isInstanceOf(HearingDateOutOfRangeException.class);
        }

        @Test
        void create_just_after_midnight_in_winter_time_should_take_today_as_the_london_date() {
            // 00:30 GMT on 1 January: London and UTC agree, and today is 1 January.
            final SearchFilterFactory winter =
                    new SearchFilterFactory(Clock.fixed(Instant.parse("2027-01-01T00:30:00Z"), LONDON));

            assertThat(winter.create("B01AA00", LocalDate.of(2027, 1, 1), null, null, null, null).hearingDate())
                    .isEqualTo(LocalDate.of(2027, 1, 1));
            assertThat(winter.create("B01AA00", LocalDate.of(2026, 12, 31), null, null, null, null).hearingDate())
                    .isEqualTo(LocalDate.of(2026, 12, 31));
            assertThatThrownBy(() -> winter.create("B01AA00", LocalDate.of(2027, 1, 2), null, null, null, null))
                    .isInstanceOf(HearingDateOutOfRangeException.class);
        }

        @Test
        void create_with_no_hearing_date_should_refuse_it_as_an_invalid_filter() {
            assertThatThrownBy(() -> factory.create("B01AA00", null, null, null, null, null))
                    .isInstanceOf(InvalidFilterException.class)
                    .isNotInstanceOf(HearingDateOutOfRangeException.class);
        }

        @Test
        void create_with_an_invalid_page_and_tomorrow_should_refuse_the_page_first() {
            assertThatThrownBy(() -> factory.create("B01AA00", TODAY.plusDays(1), null, null, null, 0))
                    .isInstanceOf(InvalidFilterException.class)
                    .isNotInstanceOf(HearingDateOutOfRangeException.class);
        }

        @Test
        void create_with_an_empty_business_type_and_tomorrow_should_refuse_the_business_type_first() {
            assertThatThrownBy(() -> factory.create("B01AA00", TODAY.plusDays(1), null, null, "", null))
                    .isInstanceOf(InvalidFilterException.class)
                    .isNotInstanceOf(HearingDateOutOfRangeException.class);
        }
    }

    @Test
    void create_with_defaults_should_use_the_hearing_date_any_session_every_type_and_page_one() {
        final SearchFilter filter = factory.create(" b01aa00 ", TODAY, null, null, null, null);

        assertThat(filter.ouCode()).isEqualTo("B01AA00");
        assertThat(filter.hearingDate()).isEqualTo(TODAY);
        assertThat(filter.session()).isEmpty();
        assertThat(filter.businessType()).isEmpty();
        assertThat(filter.courtRoomId()).isEmpty();
        assertThat(filter.page()).isEqualTo(1);
    }

    @Test
    void create_with_every_value_should_keep_them_and_drop_the_page_for_the_cache_key() {
        final UUID room = UUID.randomUUID();
        final SearchFilter filter = factory.create("B01AA00", TODAY.minusDays(3), room, "PM",
                "ENF_AUTO", 3);

        assertThat(filter.courtRoomId()).contains(room);
        assertThat(filter.session()).contains("PM");
        assertThat(filter.businessType()).contains("ENF_AUTO");
        assertThat(filter.withoutPage().page()).isEqualTo(1);
        assertThat(filter.withoutPage().hearingDate()).isEqualTo(TODAY.minusDays(3));
    }

    @Test
    void create_with_a_missing_or_invalid_value_should_refuse_it() {
        assertThatThrownBy(() -> factory.create(" ", TODAY, null, null, null, null))
                .isInstanceOf(InvalidFilterException.class);
        assertThatThrownBy(() -> factory.create(null, TODAY, null, null, null, null))
                .isInstanceOf(InvalidFilterException.class);
        assertThatThrownBy(() -> factory.create("B01AA00", TODAY, null, null, null, 0))
                .isInstanceOf(InvalidFilterException.class);
        assertThatThrownBy(() -> factory.create("B01AA00", TODAY, null, null, "", null))
                .isInstanceOf(InvalidFilterException.class)
                .isNotInstanceOf(BusinessTypeNotAllowedException.class);
    }

    @Test
    void create_with_a_business_type_code_should_pass_it_on_for_the_search_to_check() {
        assertThat(factory.create("B01AA00", TODAY, null, null, "REM", null).businessType()).contains("REM");
    }
}
