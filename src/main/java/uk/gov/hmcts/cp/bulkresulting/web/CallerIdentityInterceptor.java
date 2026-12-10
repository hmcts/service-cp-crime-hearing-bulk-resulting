package uk.gov.hmcts.cp.bulkresulting.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.web.servlet.HandlerInterceptor;
import uk.gov.hmcts.cp.bulkresulting.search.InvalidCallerException;

/**
 * Refuses a request whose {@code CJSCPPUID} is missing or not a user id, before its parameters are
 * bound or validated, so identity is always the first check (401 through
 * {@link ProblemDetailsHandler}). It runs after the authorisation filter.
 */
public class CallerIdentityInterceptor implements HandlerInterceptor {

    private static final String USER_HEADER = "CJSCPPUID";

    @Override
    public boolean preHandle(final HttpServletRequest request, final HttpServletResponse response,
                             final Object handler) {
        final String user = request.getHeader(USER_HEADER);
        if (user == null || user.isBlank()) {
            throw new InvalidCallerException("The CJSCPPUID header is required");
        }
        try {
            UUID.fromString(user.trim());
        } catch (final IllegalArgumentException notUuid) {
            throw new InvalidCallerException("CJSCPPUID is not a user id");
        }
        return true;
    }
}
