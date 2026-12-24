package uk.gov.hmcts.cp.bulkresulting.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Stops start-up unless the authorisation filter is switched on ({@code authz.http.enabled=true}).
 *
 * <p>The filter is the service's only bulk permission check: the pipeline does not re-check the
 * submitter's permission (004 FR-018), so the filter cannot be switched off (dev team decision,
 * 24 Dec 2026). {@code application.yaml} sets the property to {@code true} with no environment switch;
 * this check also catches the property being turned off another way, such as an
 * {@code AUTHZ_HTTP_ENABLED} environment variable. It accepts only {@code true} (any case), the one value
 * for which the library registers the filter, so values Spring would read as true ({@code yes},
 * {@code on}, {@code 1}) are refused too.</p>
 */
@Configuration(proxyBeanMethods = false)
public class AuthorisationRequired {

    /** The authorisation filter's switch. */
    /* default */ static final String PROPERTY = "authz.http.enabled";

    /**
     * Checks the switch.
     *
     * @param environment the environment
     * @throws IllegalStateException when the filter is switched off or the setting is missing
     */
    public AuthorisationRequired(final Environment environment) {
        if (!"true".equalsIgnoreCase(environment.getProperty(PROPERTY))) {
            throw new IllegalStateException(PROPERTY + " must be true: the authorisation filter is the"
                    + " service's only bulk permission check and cannot be switched off");
        }
    }
}
