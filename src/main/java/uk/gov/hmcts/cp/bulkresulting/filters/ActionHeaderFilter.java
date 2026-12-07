package uk.gov.hmcts.cp.bulkresulting.filters;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;
import uk.gov.moj.cpp.authz.http.config.HttpAuthzProperties;

/**
 * Sets the CPP-ACTION header from the request method and path, and refuses vendor media types,
 * for the Drools authorisation filter of {@code cp-auth-rules-filter}.
 *
 * <p>That filter's {@code RequestActionResolver} names the action from, in order: (1) an
 * {@code application/vnd.*} token in Content-Type, (2) the first such token in Accept, (3) the
 * CPP-ACTION header, (4) {@code "<METHOD> <path>"}. This filter makes sure only (3) or (4) can
 * apply, and that (3) is always the service's own choice:</p>
 * <ul>
 *   <li><b>Method-aware actions.</b> The action comes from the method and the path within the
 *   application together ({@code GET /hearings}, {@code GET /config}, {@code GET /}), never from
 *   the caller: a CPP-ACTION header the caller sent is replaced, or removed when the method and
 *   path have no action. A request with no action (for example {@code POST /hearings}) is then
 *   named {@code "<METHOD> <path>"} by the authorisation filter, which no rule admits, so it is
 *   refused with 403.</li>
 *   <li><b>No vendor media types.</b> Because the resolver ranks a vendor media type above
 *   CPP-ACTION, a caller could otherwise choose the action (for example by sending
 *   {@code Content-Type: application/vnd.bulkresulting.get-config+json}). The service consumes and
 *   produces only plain JSON, so a request with {@code application/vnd.} (any case) in its
 *   Content-Type is refused with 415, and one with it in any part of any Accept header with 406,
 *   before authorisation runs.</li>
 * </ul>
 *
 * <p>OPTIONS requests and paths under the authorisation filter's
 * {@code authz.http.exclude-path-prefixes} are passed through unchanged, as that filter does not
 * authorise them. Paths are read as that filter reads them
 * ({@link UrlPathHelper#getPathWithinApplication}, without the context path).</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ActionHeaderFilter extends OncePerRequestFilter {

    /** The action for {@code GET /hearings}. */
    public static final String SEARCH_HEARINGS = "bulkresulting.search-hearings";
    /** The action for {@code GET /config}. */
    public static final String GET_CONFIG = "bulkresulting.get-config";
    /** The action for {@code GET /}. */
    public static final String ROOT = "bulkresulting.root";

    private static final String ACTION_HEADER = "CPP-ACTION";
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String ACCEPT = "Accept";
    private static final String GET = "GET";
    private static final String OPTIONS = "OPTIONS";

    /**
     * The literal every vendor token of the resolver starts with, matched case-insensitively as the
     * resolver does, so this refuses at least every value the resolver would read an action from.
     */
    private static final Pattern VENDOR_MEDIA_TYPE = Pattern.compile("(?i)application/vnd\\.");

    /** Each action with the method and the whole path within the application it is given for. */
    private static final List<Route> ROUTES = List.of(
            new Route(GET, Pattern.compile("/hearings"), SEARCH_HEARINGS),
            new Route(GET, Pattern.compile("/config"), GET_CONFIG),
            new Route(GET, Pattern.compile("/"), ROOT));

    private final UrlPathHelper urlPathHelper = new UrlPathHelper();
    private final List<String> excludePathPrefixes;

    /**
     * Reads the excluded path prefixes from the authorisation filter's properties, or from their
     * defaults when that filter is disabled.
     *
     * @param authzProperties the authorisation filter's properties
     */
    @Autowired
    public ActionHeaderFilter(final ObjectProvider<HttpAuthzProperties> authzProperties) {
        this(authzProperties.getIfAvailable(HttpAuthzProperties::new).getExcludePathPrefixes());
    }

    /**
     * Uses the given excluded path prefixes.
     *
     * @param excludePathPrefixes the paths, within the application, the authorisation filter skips
     */
    public ActionHeaderFilter(final List<String> excludePathPrefixes) {
        super();
        this.excludePathPrefixes = List.copyOf(excludePathPrefixes);
    }

    @Override
    protected void doFilterInternal(final HttpServletRequest request, final HttpServletResponse response,
                                    final FilterChain filterChain) throws ServletException, IOException {
        final String path = urlPathHelper.getPathWithinApplication(request);
        if (OPTIONS.equalsIgnoreCase(request.getMethod()) || isExcluded(path)) {
            filterChain.doFilter(request, response);
        } else if (hasVendorMediaType(request, CONTENT_TYPE) || hasVendorMediaType(request.getContentType())) {
            response.sendError(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
        } else if (hasVendorMediaType(request, ACCEPT)) {
            response.sendError(HttpServletResponse.SC_NOT_ACCEPTABLE);
        } else {
            filterChain.doFilter(new ActionHeaderRequestWrapper(request, actionFor(request.getMethod(), path)),
                    response);
        }
    }

    private boolean isExcluded(final String path) {
        return excludePathPrefixes.stream().anyMatch(path::startsWith);
    }

    private static boolean hasVendorMediaType(final HttpServletRequest request, final String header) {
        final Enumeration<String> values = request.getHeaders(header);
        return values != null && Collections.list(values).stream().anyMatch(ActionHeaderFilter::hasVendorMediaType);
    }

    private static boolean hasVendorMediaType(final String value) {
        return value != null && VENDOR_MEDIA_TYPE.matcher(value).find();
    }

    private static String actionFor(final String method, final String path) {
        return ROUTES.stream()
                .filter(route -> route.matches(method, path))
                .map(Route::action)
                .findFirst()
                .orElse(null);
    }

    /** An action for one method and the paths its pattern matches whole. */
    private record Route(String method, Pattern path, String action) {

        /* default */ boolean matches(final String requestMethod, final String requestPath) {
            return method.equals(requestMethod) && path.matcher(requestPath).matches();
        }
    }

    /** Presents the service's action, or no action at all, as the CPP-ACTION header. */
    private static final class ActionHeaderRequestWrapper extends HttpServletRequestWrapper {

        private final String action;

        /* default */ ActionHeaderRequestWrapper(final HttpServletRequest request, final String action) {
            super(request);
            this.action = action;
        }

        @Override
        public String getHeader(final String name) {
            return ACTION_HEADER.equalsIgnoreCase(name) ? action : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(final String name) {
            final Enumeration<String> values;
            if (ACTION_HEADER.equalsIgnoreCase(name)) {
                values = action == null ? Collections.emptyEnumeration() : Collections.enumeration(List.of(action));
            } else {
                values = super.getHeaders(name);
            }
            return values;
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            final List<String> names = Collections.list(super.getHeaderNames());
            names.removeIf(ACTION_HEADER::equalsIgnoreCase);
            if (action != null) {
                names.add(ACTION_HEADER);
            }
            return Collections.enumeration(names);
        }
    }
}
