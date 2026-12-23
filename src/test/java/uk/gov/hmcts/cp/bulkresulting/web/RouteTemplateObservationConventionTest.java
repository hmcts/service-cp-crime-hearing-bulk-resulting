package uk.gov.hmcts.cp.bulkresulting.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@DisplayName("Server request observations record the route template, never the raw URI (003 FR-033a, SC-007)")
class RouteTemplateObservationConventionTest {

    private static final String HTTP_URL = "http.url";

    private final RouteTemplateObservationConvention convention = new RouteTemplateObservationConvention();

    private static ServerRequestObservationContext observed(final String method, final String path,
                                                            final String pattern) {
        final MockHttpServletRequest request = new MockHttpServletRequest(method, "/bulkresulting" + path);
        request.setContextPath("/bulkresulting");
        final MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(200);
        final ServerRequestObservationContext context = new ServerRequestObservationContext(request, response);
        context.setPathPattern(pattern);
        return context;
    }

    private KeyValues all(final ServerRequestObservationContext context) {
        return convention.getLowCardinalityKeyValues(context).and(convention.getHighCardinalityKeyValues(context));
    }

    @Test
    void a_batch_read_should_record_its_route_template_and_never_the_bulk_id() {
        final UUID bulkId = UUID.randomUUID();
        final ServerRequestObservationContext context = observed("GET", "/batches/" + bulkId, "/batches/{bulkId}");

        assertThat(all(context).stream().map(KeyValue::getValue)).noneMatch(value -> value.contains(bulkId.toString()));
        assertThat(convention.getContextualName(context)).doesNotContain(bulkId.toString());
        assertThat(convention.getHighCardinalityKeyValues(context).stream()
                .filter(keyValue -> HTTP_URL.equals(keyValue.getKey())).map(KeyValue::getValue))
                .containsExactly("/batches/{bulkId}");
    }

    @Test
    void other_routes_should_keep_their_method_status_and_route() {
        final ServerRequestObservationContext context = observed("GET", "/hearings", "/hearings");

        assertThat(all(context).stream().map(keyValue -> keyValue.getKey() + "=" + keyValue.getValue()))
                .contains("method=GET", "status=200", "uri=/hearings", "http.url=/hearings");
    }

    @Test
    void a_request_no_route_matched_should_record_no_path_at_all() {
        final UUID bulkId = UUID.randomUUID();
        final ServerRequestObservationContext context = observed("GET", "/batches/" + bulkId + "/unknown", null);

        assertThat(all(context).stream().map(KeyValue::getValue)).noneMatch(value -> value.contains(bulkId.toString()));
        assertThat(convention.getHighCardinalityKeyValues(context).stream()
                .filter(keyValue -> HTTP_URL.equals(keyValue.getKey())).map(KeyValue::getValue))
                .containsExactly("UNKNOWN");
    }
}
