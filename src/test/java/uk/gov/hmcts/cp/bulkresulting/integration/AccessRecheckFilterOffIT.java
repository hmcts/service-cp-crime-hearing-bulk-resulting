package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.baseUrl;
import static uk.gov.hmcts.cp.bulkresulting.support.Loopback.wireMockOptions;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.AccessRecheck;
import uk.gov.hmcts.cp.bulkresulting.support.Loopback;
import uk.gov.moj.cpp.authz.drools.DroolsAuthzEngine;

/**
 * The access re-check with the authorisation filter switched off ({@code AUTHZ_ENABLED=false}): it
 * still runs the service's own rules over {@code classpath:/acl/**}{@code /*.drl}, so it never depends
 * on the filter's switch (004 FR-018a). usersgroups is WireMock; every fixture is synthetic.
 */
@Testcontainers
@SpringBootTest(properties = "authz.http.enabled=false")
class AccessRecheckFilterOffIT {

    private static final String PERMISSIONS =
            "/usersgroups-query-api/query/api/rest/usersgroups/users/logged-in-user/permissions";
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777777");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    static final WireMockServer WIREMOCK = new WireMockServer(wireMockOptions());

    @Autowired
    private ApplicationContext context;

    @Autowired
    private AccessRecheck recheck;

    @BeforeAll
    static void startWireMock() {
        WIREMOCK.start();
    }

    @AfterAll
    static void stopWireMock() {
        WIREMOCK.stop();
    }

    @DynamicPropertySource
    static void cpBaseUrl(final DynamicPropertyRegistry registry) {
        registry.add(Loopback.SERVER_ADDRESS_PROPERTY, () -> Loopback.ADDRESS);
        registry.add("bulkresulting.cp.base-url", () -> baseUrl(WIREMOCK));
    }

    @BeforeEach
    void reset() {
        WIREMOCK.resetAll();
    }

    @Test
    void the_filter_off_should_leave_no_engine_of_its_own() {
        assertThat(context.getBeanNamesForType(DroolsAuthzEngine.class)).isEmpty();
    }

    @Test
    void recheck_with_the_bulk_permission_should_pass_as_the_submitter() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(okJson("""
                {"groups": [], "permissions": [{"object": "Bulk resulting for Enforcement", "action": "Home page link"}]}""")));

        assertThat(recheck.recheck(SUBMITTER)).isEqualTo(new QueryResult.Ok<>(AccessRecheck.Verdict.PASSED));
        WIREMOCK.verify(1, getRequestedFor(urlPathEqualTo(PERMISSIONS))
                .withHeader("CJSCPPUID", equalTo(SUBMITTER.toString())));
    }

    @Test
    void recheck_without_the_bulk_permission_should_be_withdrawn() {
        WIREMOCK.stubFor(get(urlPathEqualTo(PERMISSIONS)).willReturn(okJson("""
                {"groups": [{"groupName": "Court Clerks"}], "permissions": [{"object": "Results", "action": "View"}]}""")));

        assertThat(recheck.recheck(SUBMITTER)).isEqualTo(new QueryResult.Ok<>(AccessRecheck.Verdict.WITHDRAWN));
    }
}
