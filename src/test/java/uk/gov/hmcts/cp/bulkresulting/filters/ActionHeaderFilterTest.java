package uk.gov.hmcts.cp.bulkresulting.filters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import uk.gov.moj.cpp.authz.http.config.HttpAuthzProperties;

class ActionHeaderFilterTest {

    private static final String CONTEXT_PATH = "/bulkresulting";
    private static final String ACTION = "CPP-ACTION";

    private final ActionHeaderFilter filter = new ActionHeaderFilter(properties(List.of("/actuator", "/error")));

    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private static HttpAuthzProperties properties(final List<String> excludePathPrefixes) {
        final HttpAuthzProperties properties = new HttpAuthzProperties();
        properties.setExcludePathPrefixes(excludePathPrefixes);
        return properties;
    }

    private static MockHttpServletRequest request(final String method, final String path) {
        final MockHttpServletRequest request = new MockHttpServletRequest(method, CONTEXT_PATH + path);
        request.setContextPath(CONTEXT_PATH);
        request.setServletPath(path);
        return request;
    }

    private HttpServletRequest pass(final MockHttpServletRequest request) throws Exception {
        return pass(filter, request);
    }

    private HttpServletRequest pass(final ActionHeaderFilter target, final MockHttpServletRequest request)
            throws Exception {
        final AtomicReference<HttpServletRequest> seen = new AtomicReference<>();
        target.doFilter(request, response, (req, res) -> seen.set((HttpServletRequest) req));
        return seen.get();
    }

    @ParameterizedTest
    @CsvSource({
        "GET,  /hearings,      bulkresulting.search-hearings",
        "GET,  /config,        bulkresulting.get-config",
        "GET,  /,              bulkresulting.root",
        "HEAD, /hearings,      bulkresulting.search-hearings",
        "HEAD, /config,        bulkresulting.get-config",
        "HEAD, /,              bulkresulting.root",
        "GET,  /hearings;x=y,  bulkresulting.search-hearings",
        "GET,  /%68earings,    bulkresulting.search-hearings",
        "GET,  /config;jsessionid=1, bulkresulting.get-config",
        "POST, /batches,       bulkresulting.submit-batch",
        "POST, /batches;x=y,   bulkresulting.submit-batch",
        "GET,  /batches,       bulkresulting.list-batches",
        "HEAD, /batches,       bulkresulting.list-batches",
        "GET,  /batches;x=y,   bulkresulting.list-batches",
        "GET,  /batches/b1000000-0000-4000-8000-000000000001, bulkresulting.get-batch",
        "HEAD, /batches/b1000000-0000-4000-8000-000000000001, bulkresulting.get-batch",
        "GET,  /batches/not-a-uuid, bulkresulting.get-batch",
        "GET,  /batches/x;y=z, bulkresulting.get-batch"})
    void each_get_and_head_mapping_should_get_its_action(final String method, final String path,
                                                         final String action) throws Exception {
        final HttpServletRequest seen = pass(request(method, path));

        assertThat(seen.getHeader(ACTION)).isEqualTo(action);
        assertThat(Collections.list(seen.getHeaders("cpp-action"))).containsExactly(action);
        assertThat(Collections.list(seen.getHeaderNames())).containsOnlyOnce(ACTION);
    }

    @Test
    void the_action_constants_should_name_the_rule_actions() {
        assertThat(List.of(ActionHeaderFilter.SEARCH_HEARINGS, ActionHeaderFilter.GET_CONFIG, ActionHeaderFilter.ROOT,
                ActionHeaderFilter.SUBMIT_BATCH, ActionHeaderFilter.LIST_BATCHES, ActionHeaderFilter.GET_BATCH))
                .containsExactly("bulkresulting.search-hearings", "bulkresulting.get-config", "bulkresulting.root",
                        "bulkresulting.submit-batch", "bulkresulting.list-batches", "bulkresulting.get-batch");
    }

    @Test
    void a_known_request_should_get_its_action_even_when_the_caller_sent_another() throws Exception {
        final MockHttpServletRequest request = request("GET", "/hearings");
        request.addHeader(ACTION, "something.else");

        final HttpServletRequest seen = pass(request);

        assertThat(seen.getHeader(ACTION)).isEqualTo(ActionHeaderFilter.SEARCH_HEARINGS);
        assertThat(Collections.list(seen.getHeaders("cpp-action"))).containsExactly(ActionHeaderFilter.SEARCH_HEARINGS);
        assertThat(Collections.list(seen.getHeaderNames())).containsOnlyOnce(ACTION);
        assertThat(seen.getHeader("Other")).isNull();
        assertThat(Collections.list(seen.getHeaders("Other"))).isEmpty();
    }

    @Test
    void the_path_should_be_read_without_a_context_path_when_there_is_none() throws Exception {
        final HttpServletRequest seen = pass(new MockHttpServletRequest("GET", "/config"));

        assertThat(seen.getHeader(ACTION)).isEqualTo(ActionHeaderFilter.GET_CONFIG);
    }

    @ParameterizedTest
    @CsvSource({
        "POST,   /hearings",
        "PUT,    /hearings",
        "DELETE, /hearings",
        "PATCH,  /hearings",
        "POST,   /hearings;x=y",
        "POST,   /%68earings",
        "POST,   /config",
        "PUT,    /config",
        "DELETE, /config",
        "POST,   /",
        "PUT,    /",
        "DELETE, /",
        "get,    /hearings",
        "GET,    /hearings/extra",
        "PUT,    /batches",
        "DELETE, /batches",
        "PATCH,  /batches",
        "POST,   /batches/extra",
        "PUT,    /batches/x",
        "DELETE, /batches/x",
        "PATCH,  /batches/x",
        "GET,    /batches/x/more",
        "HEAD,   /batches/x/more",
        "GET,    /batches/",
        "get,    /batches",
        "GET,    /unknown"})
    void other_methods_and_paths_should_get_no_action_and_lose_the_callers(final String method, final String path)
            throws Exception {
        final MockHttpServletRequest request = request(method, path);
        request.addHeader(ACTION, ActionHeaderFilter.SEARCH_HEARINGS);
        request.addHeader("Other", "kept");

        final HttpServletRequest seen = pass(request);

        assertThat(seen.getHeader(ACTION)).isNull();
        assertThat(seen.getHeader("cpp-action")).isNull();
        assertThat(Collections.list(seen.getHeaders(ACTION))).isEmpty();
        assertThat(Collections.list(seen.getHeaderNames())).doesNotContain(ACTION).contains("Other");
        assertThat(seen.getHeader("Other")).isEqualTo("kept");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "application/vnd.bulkresulting.get-config+json",
        "APPLICATION/VND.bulkresulting.search-hearings+JSON",
        "application/vnd.bulkresulting.root+json; charset=UTF-8",
        "  application/vnd.x  ",
        "Application/Vnd.anything"})
    void a_vendor_content_type_should_be_refused_with_415_before_the_chain(final String contentType)
            throws Exception {
        final MockHttpServletRequest request = request("GET", "/hearings");
        request.addHeader("Content-Type", contentType);

        assertThat(pass(request)).isNull();
        assertThat(response.getStatus()).isEqualTo(415);
    }

    @Test
    void a_vendor_media_type_in_a_second_content_type_header_should_be_refused_with_415() throws Exception {
        final MockHttpServletRequest request = request("GET", "/hearings");
        request.addHeader("Content-Type", "application/json");
        request.addHeader("Content-Type", "application/vnd.bulkresulting.get-config+json");

        assertThat(pass(request)).isNull();
        assertThat(response.getStatus()).isEqualTo(415);
    }

    @Test
    void a_vendor_content_type_set_only_as_the_content_type_should_be_refused_with_415() throws Exception {
        final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/hearings") {
            @Override
            public String getContentType() {
                return "application/vnd.bulkresulting.search-hearings+json";
            }
        };

        assertThat(pass(request)).isNull();
        assertThat(response.getStatus()).isEqualTo(415);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "application/vnd.bulkresulting.get-config+json",
        "application/json, application/vnd.bulkresulting.get-config+json",
        "application/json,application/VND.bulkresulting.get-config+json;q=0.9",
        "APPLICATION/VND.BULKRESULTING.ROOT+JSON",
        "*/*;q=0.1, text/plain , application/vnd.x+json; charset=utf-8"})
    void a_vendor_accept_should_be_refused_with_406_before_the_chain(final String accept) throws Exception {
        final MockHttpServletRequest request = request("GET", "/config");
        request.addHeader("Accept", accept);

        assertThat(pass(request)).isNull();
        assertThat(response.getStatus()).isEqualTo(406);
    }

    @Test
    void a_vendor_media_type_in_a_second_accept_header_should_be_refused_with_406() throws Exception {
        final MockHttpServletRequest request = request("GET", "/config");
        request.addHeader("Accept", "application/json");
        request.addHeader("Accept", "application/vnd.bulkresulting.get-config+json");

        assertThat(pass(request)).isNull();
        assertThat(response.getStatus()).isEqualTo(406);
    }

    @Test
    void a_vendor_content_type_should_win_over_a_vendor_accept() throws Exception {
        final MockHttpServletRequest request = request("GET", "/config");
        request.addHeader("Content-Type", "application/vnd.a+json");
        request.addHeader("Accept", "application/vnd.b+json");

        assertThat(pass(request)).isNull();
        assertThat(response.getStatus()).isEqualTo(415);
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "*/*", "application/problem+json",
        "application/json, application/problem+json;q=0.9, */*;q=0.1"})
    void plain_media_types_should_pass(final String mediaType) throws Exception {
        final MockHttpServletRequest request = request("GET", "/hearings");
        request.addHeader("Accept", mediaType);
        request.addHeader("Content-Type", mediaType);

        final HttpServletRequest seen = pass(request);

        assertThat(seen).isNotNull();
        assertThat(seen.getHeader(ACTION)).isEqualTo(ActionHeaderFilter.SEARCH_HEARINGS);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health", "/actuator", "/error"})
    void excluded_paths_should_pass_unchanged_and_unguarded(final String path) throws Exception {
        final MockHttpServletRequest request = request("GET", path);
        request.addHeader("Content-Type", "application/vnd.bulkresulting.get-config+json");
        request.addHeader("Accept", "application/vnd.bulkresulting.get-config+json");

        assertThat(pass(request)).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void options_should_pass_unchanged_and_unguarded() throws Exception {
        final MockHttpServletRequest request = request("OPTIONS", "/hearings");
        request.addHeader("Content-Type", "application/vnd.bulkresulting.get-config+json");
        request.addHeader("Accept", "application/vnd.bulkresulting.get-config+json");

        assertThat(pass(request)).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void the_action_header_should_be_the_one_the_authorisation_filter_reads() throws Exception {
        final HttpAuthzProperties properties = properties(List.of("/actuator", "/error"));
        properties.setActionHeader("X-Action");
        final ActionHeaderFilter configured = new ActionHeaderFilter(properties);
        final MockHttpServletRequest known = request("GET", "/hearings");
        known.addHeader("x-action", "something.else");
        final MockHttpServletRequest unknown = request("POST", "/hearings");
        unknown.addHeader("X-Action", ActionHeaderFilter.SEARCH_HEARINGS);

        final HttpServletRequest seenKnown = pass(configured, known);
        final HttpServletRequest seenUnknown = pass(configured, unknown);

        assertThat(seenKnown.getHeader("X-Action")).isEqualTo(ActionHeaderFilter.SEARCH_HEARINGS);
        assertThat(Collections.list(seenKnown.getHeaders("x-action"))).containsExactly(ActionHeaderFilter.SEARCH_HEARINGS);
        assertThat(Collections.list(seenKnown.getHeaderNames())).containsOnlyOnce("X-Action");
        assertThat(seenKnown.getHeader(ACTION)).isNull();
        assertThat(seenUnknown.getHeader("X-Action")).isNull();
        assertThat(Collections.list(seenUnknown.getHeaderNames())).doesNotContain("X-Action");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void a_null_or_blank_action_header_setting_should_stop_start_up(final String header) {
        final HttpAuthzProperties properties = properties(List.of());
        properties.setActionHeader(header);

        assertThatThrownBy(() -> new ActionHeaderFilter(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("authz.http.action-header");
    }

    @Test
    void the_default_properties_should_use_cpp_action() throws Exception {
        assertThat(pass(new ActionHeaderFilter(new HttpAuthzProperties()), request("GET", "/config"))
                .getHeader(ACTION)).isEqualTo(ActionHeaderFilter.GET_CONFIG);
    }

    @Test
    void excluded_paths_should_come_from_the_authorisation_properties() throws Exception {
        final HttpAuthzProperties properties = properties(List.of("/hearings"));
        final StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("authz", properties);
        final ActionHeaderFilter configured = new ActionHeaderFilter(beans.getBeanProvider(HttpAuthzProperties.class));
        final MockHttpServletRequest request = request("GET", "/hearings");
        request.addHeader("Accept", "application/vnd.x+json");

        assertThat(pass(configured, request)).isSameAs(request);
    }

    @Test
    void excluded_paths_should_default_to_the_authorisation_filters_defaults_when_it_is_disabled()
            throws Exception {
        final ActionHeaderFilter unconfigured = new ActionHeaderFilter(
                new StaticListableBeanFactory().getBeanProvider(HttpAuthzProperties.class));
        final MockHttpServletRequest health = request("GET", "/actuator/health");
        health.addHeader("Accept", "application/vnd.x+json");

        assertThat(pass(unconfigured, health)).isSameAs(health);

        final MockHttpServletRequest hearings = request("GET", "/hearings");
        hearings.addHeader("Accept", "application/vnd.x+json");
        assertThat(pass(unconfigured, hearings)).isNull();
        assertThat(response.getStatus()).isEqualTo(406);
    }
}
