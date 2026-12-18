package uk.gov.hmcts.cp.bulkresulting.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.hmcts.cp.bulkresulting.pipeline.QueryResult;
import uk.gov.hmcts.cp.bulkresulting.pipeline.port.AccessRecheck;
import uk.gov.moj.cpp.authz.drools.DroolsAuthzEngine;
import uk.gov.moj.cpp.authz.http.config.HttpAuthzProperties;

/**
 * The access re-check (004 FR-018, FR-018a) over the service's own rules in {@code acl/*.drl}, run
 * through the authorisation filter's Drools engine, with the submitter's permissions mocked. Every
 * value is synthetic.
 */
@ExtendWith(MockitoExtension.class)
class AccessRecheckTest {

    private static final DroolsAuthzEngine ENGINE = new DroolsAuthzEngine(properties());
    private static final UUID SUBMITTER = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UserPermissions.Permission BULK =
            new UserPermissions.Permission("Bulk resulting for Enforcement", "Home page link");

    @Mock
    private SubmitterPermissions permissions;

    private AccessRecheck recheck;

    private static HttpAuthzProperties properties() {
        final HttpAuthzProperties properties = new HttpAuthzProperties();
        properties.setDroolsClasspathPattern("classpath:/acl/**/*.drl");
        return properties;
    }

    @BeforeEach
    void setUp() {
        recheck = new DroolsAccessRecheck(ENGINE, permissions);
    }

    private void holds(final List<String> groups, final UserPermissions.Permission... held) {
        when(permissions.permissions(SUBMITTER)).thenReturn(new QueryResult.Ok<>(
                new UserPermissions(groups, List.of(held))));
    }

    @Nested
    @DisplayName("The permission rule for bulkresulting.submit-batch (FR-018a)")
    class Rule {

        @Test
        void recheck_with_the_bulk_permission_should_pass() {
            holds(List.of(), BULK);

            assertThat(recheck.recheck(SUBMITTER)).isEqualTo(new QueryResult.Ok<>(AccessRecheck.Verdict.PASSED));
        }

        @Test
        void recheck_should_match_the_permission_ignoring_case_as_usersgroups_does() {
            holds(List.of(), new UserPermissions.Permission("BULK RESULTING FOR ENFORCEMENT", "home page link"));

            assertThat(recheck.recheck(SUBMITTER)).isEqualTo(new QueryResult.Ok<>(AccessRecheck.Verdict.PASSED));
        }

        @Test
        void recheck_with_the_bulk_permission_among_others_should_pass() {
            holds(List.of("Court Clerks"), new UserPermissions.Permission("Results", "View"), BULK);

            assertThat(recheck.recheck(SUBMITTER)).isEqualTo(new QueryResult.Ok<>(AccessRecheck.Verdict.PASSED));
        }

        @Test
        void recheck_without_the_permission_should_be_withdrawn() {
            holds(List.of(), new UserPermissions.Permission("Results", "View"));

            assertThat(recheck.recheck(SUBMITTER)).isEqualTo(new QueryResult.Ok<>(AccessRecheck.Verdict.WITHDRAWN));
        }

        @Test
        void recheck_with_no_permission_at_all_should_be_withdrawn() {
            holds(List.of());

            assertThat(recheck.recheck(SUBMITTER)).isEqualTo(new QueryResult.Ok<>(AccessRecheck.Verdict.WITHDRAWN));
        }

        @Test
        void recheck_in_a_group_the_interim_rule_admitted_but_without_the_permission_should_be_withdrawn() {
            holds(List.of("Court Clerks", "Legal Advisers", "Court Administrators"));

            assertThat(recheck.recheck(SUBMITTER)).as("the interim rule never applies to the re-check")
                    .isEqualTo(new QueryResult.Ok<>(AccessRecheck.Verdict.WITHDRAWN));
        }

        @Test
        void recheck_with_the_permissions_object_but_another_action_should_be_withdrawn() {
            holds(List.of(), new UserPermissions.Permission("Bulk resulting for Enforcement", "Edit"));

            assertThat(recheck.recheck(SUBMITTER)).isEqualTo(new QueryResult.Ok<>(AccessRecheck.Verdict.WITHDRAWN));
        }
    }

    @Test
    void recheck_should_read_the_permissions_once_as_the_submitter() {
        holds(List.of(), BULK);

        recheck.recheck(SUBMITTER);

        verify(permissions).permissions(SUBMITTER);
        verifyNoMoreInteractions(permissions);
    }

    @Nested
    @DisplayName("A permission read that fails decides before the rule (FR-034, query column)")
    class ReadFailures {

        static Stream<Arguments> failures() {
            return Stream.of(
                    Arguments.of(new QueryResult.Refused<UserPermissions>(403), new QueryResult.Refused<>(403)),
                    Arguments.of(new QueryResult.Refused<UserPermissions>(401), new QueryResult.Refused<>(401)),
                    Arguments.of(new QueryResult.Unavailable<UserPermissions>("status=503"),
                            new QueryResult.Unavailable<>("status=503")),
                    Arguments.of(new QueryResult.Unavailable<UserPermissions>("failure=timeout"),
                            new QueryResult.Unavailable<>("failure=timeout")),
                    Arguments.of(new QueryResult.Rejected<UserPermissions>(404), new QueryResult.Rejected<>(404)),
                    Arguments.of(new QueryResult.Unreadable<UserPermissions>(), new QueryResult.Unreadable<>()));
        }

        @ParameterizedTest
        @MethodSource("failures")
        void recheck_with_the_read_failing_should_carry_the_failure(final QueryResult<UserPermissions> read,
                                                                   final QueryResult<AccessRecheck.Verdict> expected) {
            when(permissions.permissions(SUBMITTER)).thenReturn(read);

            assertThat(recheck.recheck(SUBMITTER)).isEqualTo(expected);
        }
    }
}
