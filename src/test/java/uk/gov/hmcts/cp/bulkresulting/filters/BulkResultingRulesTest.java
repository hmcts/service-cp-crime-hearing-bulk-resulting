package uk.gov.hmcts.cp.bulkresulting.filters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.bulkresulting.filters.PermissionRuleConstants.bulkResultingForEnforcementAccessPermission;
import static uk.gov.hmcts.cp.bulkresulting.filters.PermissionRuleConstants.secondLineSupportGroup;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.moj.cpp.authz.drools.Action;
import uk.gov.moj.cpp.authz.drools.DroolsAuthzEngine;
import uk.gov.moj.cpp.authz.http.config.HttpAuthzProperties;
import uk.gov.moj.cpp.authz.http.providers.UserAndGroupProvider;

/**
 * The rules in {@code acl/bulkresulting-rules.drl}, run through the authorisation filter's own Drools
 * engine with the user's permissions mocked, as progression tests its permission rules.
 */
@ExtendWith(MockitoExtension.class)
class BulkResultingRulesTest {

    private static final DroolsAuthzEngine ENGINE = new DroolsAuthzEngine(properties());

    @Mock
    private UserAndGroupProvider userAndGroupProvider;

    private static HttpAuthzProperties properties() {
        final HttpAuthzProperties properties = new HttpAuthzProperties();
        properties.setDroolsClasspathPattern("classpath:/acl/**/*.drl");
        return properties;
    }

    private static Action action(final String name) {
        return new Action(name, Map.of());
    }

    @Test
    void the_permission_should_be_bulk_resulting_for_enforcement_access() {
        final JsonNode permission = JsonMapper.builder().build()
                .readTree(bulkResultingForEnforcementAccessPermission());

        assertThat(permission.propertyNames()).containsExactly("object", "action");
        assertThat(permission.get("object").asString()).isEqualTo("Bulk resulting for Enforcement");
        assertThat(permission.get("action").asString()).isEqualTo("Home page link");
    }

    @Test
    void the_support_group_should_be_second_line_support() {
        assertThat(secondLineSupportGroup()).isEqualTo("Second Line Support");
    }

    @Nested
    @DisplayName("Every action but the root needs the Bulk resulting for Enforcement permission")
    class Permission {

        @ParameterizedTest
        @ValueSource(strings = {"bulkresulting.search-hearings", "bulkresulting.get-config",
            "bulkresulting.submit-batch", "bulkresulting.get-batch", "bulkresulting.list-batches"})
        void evaluate_withThePermission_should_allow(final String name) {
            final Action action = action(name);
            when(userAndGroupProvider.hasPermission(action, bulkResultingForEnforcementAccessPermission()))
                    .thenReturn(true);

            assertThat(ENGINE.evaluate(userAndGroupProvider, action)).isTrue();
            verify(userAndGroupProvider).hasPermission(action, bulkResultingForEnforcementAccessPermission());
        }

        @ParameterizedTest
        @ValueSource(strings = {"bulkresulting.search-hearings", "bulkresulting.get-config",
            "bulkresulting.submit-batch", "bulkresulting.get-batch", "bulkresulting.list-batches"})
        void evaluate_withoutThePermission_should_refuse(final String name) {
            final Action action = action(name);
            when(userAndGroupProvider.hasPermission(action, bulkResultingForEnforcementAccessPermission()))
                    .thenReturn(false);

            assertThat(ENGINE.evaluate(userAndGroupProvider, action)).isFalse();
            verify(userAndGroupProvider).hasPermission(action, bulkResultingForEnforcementAccessPermission());
        }
    }

    @Nested
    @DisplayName("Second Line Support is admitted to the two batch reads and to nothing else (003 FR-036)")
    class SecondLineSupport {

        @ParameterizedTest
        @ValueSource(strings = {"bulkresulting.get-batch", "bulkresulting.list-batches"})
        void evaluate_aBatchReadByAMemberWithoutThePermission_should_allow(final String name) {
            final Action action = action(name);
            lenient().when(userAndGroupProvider.hasPermission(action, bulkResultingForEnforcementAccessPermission()))
                    .thenReturn(false);
            when(userAndGroupProvider.isMemberOfAnyOfTheSuppliedGroups(action, secondLineSupportGroup()))
                    .thenReturn(true);

            assertThat(ENGINE.evaluate(userAndGroupProvider, action)).isTrue();
            verify(userAndGroupProvider).isMemberOfAnyOfTheSuppliedGroups(action, secondLineSupportGroup());
        }

        @ParameterizedTest
        @ValueSource(strings = {"bulkresulting.get-batch", "bulkresulting.list-batches"})
        void evaluate_aBatchReadByANonMemberWithoutThePermission_should_refuse(final String name) {
            final Action action = action(name);
            lenient().when(userAndGroupProvider.hasPermission(action, bulkResultingForEnforcementAccessPermission()))
                    .thenReturn(false);
            lenient().when(userAndGroupProvider.isMemberOfAnyOfTheSuppliedGroups(action, secondLineSupportGroup()))
                    .thenReturn(false);

            assertThat(ENGINE.evaluate(userAndGroupProvider, action)).isFalse();
        }

        @ParameterizedTest
        @ValueSource(strings = {"bulkresulting.search-hearings", "bulkresulting.get-config",
            "bulkresulting.submit-batch", "POST /batches/x", "DELETE /batches"})
        void evaluate_anyOtherActionByAMemberWithoutThePermission_should_refuse(final String name) {
            final Action action = action(name);
            lenient().when(userAndGroupProvider.hasPermission(any(), any())).thenReturn(false);
            lenient().when(userAndGroupProvider.isMemberOfAnyOfTheSuppliedGroups(any(), any())).thenReturn(true);

            assertThat(ENGINE.evaluate(userAndGroupProvider, action)).isFalse();
        }
    }

    @Test
    void evaluate_root_should_allow_any_identified_caller_without_a_permission_check() {
        assertThat(ENGINE.evaluate(userAndGroupProvider, action(ActionHeaderFilter.ROOT))).isTrue();
        verify(userAndGroupProvider, never()).hasPermission(any(), any());
    }

    @Test
    void evaluate_an_unmapped_action_should_refuse() {
        assertThat(ENGINE.evaluate(userAndGroupProvider, action("POST /hearings"))).isFalse();
    }
}
