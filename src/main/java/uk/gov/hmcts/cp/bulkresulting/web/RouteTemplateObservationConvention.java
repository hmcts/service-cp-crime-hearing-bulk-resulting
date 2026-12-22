package uk.gov.hmcts.cp.bulkresulting.web;

import io.micrometer.common.KeyValue;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerHttpObservationDocumentation;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;

/**
 * The server request observation of every route, recording the route template (for example
 * {@code /batches/{bulkId}}) as {@code http.url} where Spring's default records the raw request URI.
 * Observations become metrics and spans, and spans are exported over OTLP; a raw URI would put the
 * {@code bulkId} of {@code GET /batches/{bulkId}} there, which may be withheld (003 FR-033a, SC-007).
 * A request no route matched records {@code UNKNOWN}, as the default's {@code uri} does. Method,
 * status, outcome, exception and {@code uri} are the default's, which already use the template.
 *
 * <p>Spring Boot's web MVC observation filter uses this bean in place of its default convention.</p>
 */
@Component
public class RouteTemplateObservationConvention extends DefaultServerRequestObservationConvention {

    private static final String UNKNOWN = "UNKNOWN";

    @Override
    protected KeyValue httpUrl(final ServerRequestObservationContext context) {
        final String pattern = context.getPathPattern();
        return KeyValue.of(ServerHttpObservationDocumentation.HighCardinalityKeyNames.HTTP_URL,
                pattern == null ? UNKNOWN : pattern);
    }
}
