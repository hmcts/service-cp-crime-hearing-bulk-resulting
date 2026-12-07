package uk.gov.hmcts.cp.bulkresulting.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class BusinessTypeTest {

    @Test
    void fromValue_with_each_code_should_return_its_type() {
        assertThat(BusinessType.fromValue("ENF")).isEqualTo(BusinessType.ENF);
        assertThat(BusinessType.fromValue("ENF_AUTO")).isEqualTo(BusinessType.ENF_AUTO);
        assertThat(BusinessType.ENF_AUTO.getValue()).isEqualTo("ENF_AUTO");
    }

    @Test
    void fromValue_with_any_other_code_should_refuse_it_as_an_invalid_filter() {
        assertThatThrownBy(() -> BusinessType.fromValue("enf")).isInstanceOf(InvalidFilterException.class);
        assertThatThrownBy(() -> BusinessType.fromValue("APP")).isInstanceOf(InvalidFilterException.class);
        assertThatThrownBy(() -> BusinessType.fromValue("")).isInstanceOf(InvalidFilterException.class);
        assertThatThrownBy(() -> BusinessType.fromValue(null)).isInstanceOf(InvalidFilterException.class);
    }
}
