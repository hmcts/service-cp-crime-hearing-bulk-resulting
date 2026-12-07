package uk.gov.hmcts.cp.bulkresulting.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import uk.gov.hmcts.cp.bulkresulting.search.InvalidCallerException;

class CallerIdentityInterceptorTest {

    private final CallerIdentityInterceptor interceptor = new CallerIdentityInterceptor();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private static MockHttpServletRequest request(final String user) {
        final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/hearings");
        if (user != null) {
            request.addHeader("CJSCPPUID", user);
        }
        return request;
    }

    @Test
    void preHandle_with_a_user_id_should_let_the_request_through() throws Exception {
        assertThat(interceptor.preHandle(request(UUID.randomUUID().toString()), response, new Object())).isTrue();
    }

    @Test
    void preHandle_with_a_user_id_that_is_not_a_uuid_should_refuse_it() {
        assertThatThrownBy(() -> interceptor.preHandle(request("not-a-uuid"), response, new Object()))
                .isInstanceOf(InvalidCallerException.class)
                .hasMessageNotContaining("not-a-uuid");
    }

    @Test
    void preHandle_with_no_or_a_blank_user_id_should_refuse_it() {
        assertThatThrownBy(() -> interceptor.preHandle(request(null), response, new Object()))
                .isInstanceOf(InvalidCallerException.class);
        assertThatThrownBy(() -> interceptor.preHandle(request(" "), response, new Object()))
                .isInstanceOf(InvalidCallerException.class);
    }
}
