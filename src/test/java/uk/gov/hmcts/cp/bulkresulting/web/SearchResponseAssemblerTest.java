package uk.gov.hmcts.cp.bulkresulting.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import uk.gov.hmcts.cp.bulkresulting.openapi.model.HearingSearchResponse;
import uk.gov.hmcts.cp.bulkresulting.search.CandidateHearing;
import uk.gov.hmcts.cp.bulkresulting.search.HearingRow;
import uk.gov.hmcts.cp.bulkresulting.search.HiddenCounts;
import uk.gov.hmcts.cp.bulkresulting.search.SearchPage;

class SearchResponseAssemblerTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    private static SearchPage pageOf(final CandidateHearing hearing) {
        return new SearchPage(1, 100, 1,
                List.of(new HearingRow(hearing, Optional.empty(), Optional.empty(), false)), Map.of(), 0,
                HiddenCounts.NONE);
    }

    private static CandidateHearing hearing() {
        return new CandidateHearing(UUID.randomUUID(), DAY, Optional.of(UUID.randomUUID()), "Enforcement",
                Optional.of(1L), List.of());
    }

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
