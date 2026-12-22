package uk.gov.hmcts.cp.bulkresulting.web;

import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.stereotype.Component;

/**
 * The server request observation of every route, recording the route template where Spring records the
 * raw request URI.
 */
@Component
public class RouteTemplateObservationConvention extends DefaultServerRequestObservationConvention {
}
