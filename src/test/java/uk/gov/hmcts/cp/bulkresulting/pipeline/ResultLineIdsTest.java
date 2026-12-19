package uk.gov.hmcts.cp.bulkresulting.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.BULK;
import static uk.gov.hmcts.cp.bulkresulting.pipeline.PipelineFixtures.HEARING;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ResultLineIdsTest {

    private static final UUID OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000001");
    private static final UUID OTHER_OFFENCE = UUID.fromString("f0000000-0000-4000-8000-000000000002");

    @Test
    void lineId_should_be_the_type_3_uuid_of_the_documented_name() {
        final UUID expected = UUID.nameUUIDFromBytes(("bulkresulting:" + BULK + ":" + HEARING + ":" + OFFENCE + ":1")
                .getBytes(StandardCharsets.UTF_8));

        assertThat(ResultLineIds.lineId(BULK, HEARING, OFFENCE, 1)).isEqualTo(expected);
        assertThat(ResultLineIds.lineId(BULK, HEARING, OFFENCE, 1).version()).isEqualTo(3);
    }

    @Test
    void lineId_should_be_the_same_on_every_replay_and_distinct_per_offence_and_index() {
        assertThat(ResultLineIds.lineId(BULK, HEARING, OFFENCE, 0)).isEqualTo(ResultLineIds.lineId(BULK, HEARING, OFFENCE, 0))
                .isNotEqualTo(ResultLineIds.lineId(BULK, HEARING, OFFENCE, 1))
                .isNotEqualTo(ResultLineIds.lineId(BULK, HEARING, OTHER_OFFENCE, 0))
                .isNotEqualTo(ResultLineIds.lineId(UUID.randomUUID(), HEARING, OFFENCE, 0));
    }

    @Test
    void isThisBatchs_should_match_only_an_index_below_the_template_line_count() {
        final UUID second = ResultLineIds.lineId(BULK, HEARING, OFFENCE, 1);

        assertThat(ResultLineIds.isThisBatchs(second, BULK, HEARING, OFFENCE, 2)).isTrue();
        assertThat(ResultLineIds.isThisBatchs(second, BULK, HEARING, OFFENCE, 1)).isFalse();
        assertThat(ResultLineIds.isThisBatchs(second, BULK, HEARING, OTHER_OFFENCE, 2)).isFalse();
        assertThat(ResultLineIds.isThisBatchs(UUID.randomUUID(), BULK, HEARING, OFFENCE, 2)).isFalse();
        assertThat(ResultLineIds.isThisBatchs(null, BULK, HEARING, OFFENCE, 2)).isFalse();
    }
}
