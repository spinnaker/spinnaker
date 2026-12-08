/*
 * Copyright 2025 OpsMx, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.gate.security.oauth2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.netflix.spinnaker.gate.security.oauth2.provider.SpinnakerProviderTokenServices;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.security.authentication.BadCredentialsException;

class SpinnakerClaimsMapperTest {

  private OAuth2SsoConfig.UserInfoMapping mapping;

  private OAuth2SsoConfig.UserInfoRequirements requirements;

  @BeforeEach
  void setUp() {
    mapping = new OAuth2SsoConfig.UserInfoMapping();
    requirements = new OAuth2SsoConfig.UserInfoRequirements();
  }

  private SpinnakerClaimsMapper mapper() {
    return new SpinnakerClaimsMapper(mapping, requirements, Optional.empty());
  }

  private SpinnakerClaimsMapper mapper(SpinnakerProviderTokenServices provider) {
    return new SpinnakerClaimsMapper(mapping, requirements, Optional.of(provider));
  }

  @Test
  void exposesConfiguredProfileClaimsUnderStandardNames() {
    mapping.setEmail("mail");
    mapping.setFirstName("first");
    mapping.setLastName("last");

    Map<String, Object> claims =
        mapper().standardClaims(Map.of("mail", "jdoe@example.com", "first", "Jane", "last", "Doe"));

    assertThat(claims)
        .containsEntry("email", "jdoe@example.com")
        .containsEntry("given_name", "Jane")
        .containsEntry("family_name", "Doe");
  }

  @Test
  void usernameAttributeAndServiceAccountEmailFollowTheMapping() {
    mapping.setUsername("login");
    mapping.setServiceAccountEmail("sa");

    assertThat(mapper().usernameAttribute()).isEqualTo("login");
    assertThat(mapper().serviceAccountEmail(Map.of("sa", "svc@example.com")))
        .isEqualTo("svc@example.com");
    assertThat(mapper().serviceAccountEmail(Map.of())).isNull();
  }

  @Test
  void resolvesUsernameAndRoles() {
    mapping.setUsername("login");
    mapping.setRoles("groups");

    SpinnakerClaimsMapper.ResolvedUserInfo info =
        mapper().resolve(Map.of("login", "jdoe", "groups", List.of("a", "b")));

    assertThat(info.username()).isEqualTo("jdoe");
    assertThat(info.roles()).containsExactly("a", "b");
  }

  @Test
  void resolveHasNoRolesWhenNoRolesClaimIsConfigured() {
    assertThat(mapper().resolve(Map.of("email", "jdoe@example.com")).roles()).isEmpty();
  }

  @Test
  void resolveRejectsMissingOrBlankUsername() {
    assertThatThrownBy(() -> mapper().resolve(Map.of()))
        .isInstanceOf(BadCredentialsException.class)
        .hasMessageContaining("'email'");
    assertThatThrownBy(() -> mapper().resolve(Map.of("email", "  ")))
        .isInstanceOf(BadCredentialsException.class);
  }

  @Test
  void rolesKeepTheirCase() {
    mapping.setRoles("roles");

    SpinnakerClaimsMapper.ResolvedUserInfo info =
        mapper().resolve(Map.of("email", "jdoe", "roles", List.of("Dev-Team", "ADMIN", "qa")));

    assertThat(info.roles()).containsExactly("Dev-Team", "ADMIN", "qa");
  }

  @Test
  void requirementsPassWhenNoneAreConfigured() {
    mapper().validateRequirements(Map.of(), "token");
  }

  @Test
  void requirementsRejectUserThatDoesNotMatch() {
    requirements.put("hd", "foo.com");

    mapper().validateRequirements(Map.of("hd", "foo.com"), "token");
    assertThatThrownBy(() -> mapper().validateRequirements(Map.of("hd", "bar.com"), "token"))
        .isInstanceOf(BadCredentialsException.class)
        .hasMessage("User's info does not have all required fields.");
    assertThatThrownBy(() -> mapper().validateRequirements(Map.of(), "token"))
        .isInstanceOf(BadCredentialsException.class);
  }

  @Test
  void providerHookIsConsultedWithTheAccessTokenAndClaims() {
    Map<String, Object> details = Map.of("login", "jdoe");
    Map<String, Object> seen = new HashMap<>();
    SpinnakerProviderTokenServices allow =
        (token, claims) -> {
          seen.put("token", token);
          seen.put("claims", claims);
          return true;
        };

    mapper(allow).validateRequirements(details, "the-token");

    assertThat(seen).containsEntry("token", "the-token").containsEntry("claims", details);
  }

  @Test
  void providerHookCanRejectTheUser() {
    SpinnakerProviderTokenServices deny = (token, claims) -> false;

    assertThatThrownBy(() -> mapper(deny).validateRequirements(Map.of(), "token"))
        .isInstanceOf(BadCredentialsException.class)
        .hasMessage("User's provider info does not have all required fields.");
  }

  @Test
  void providerHookIsSkippedWhenUserInfoRequirementsFail() {
    requirements.put("hd", "foo.com");
    SpinnakerProviderTokenServices failIfCalled =
        (token, claims) -> {
          throw new AssertionError("provider hook must not run");
        };

    assertThatThrownBy(() -> mapper(failIfCalled).validateRequirements(Map.of(), "token"))
        .isInstanceOf(BadCredentialsException.class)
        .hasMessage("User's info does not have all required fields.");
  }

  @Test
  void shouldEvaluateUserInfoRequirementsAgainstAuthenticationDetails() {
    // No requirements, everything matches
    assertThat(mapper().hasAllUserInfoRequirements(Map.of())).isTrue();

    // Restricted but not found
    requirements.clear();
    requirements.put("hd", "foo.com");
    assertThat(mapper().hasAllUserInfoRequirements(Map.of())).isFalse();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("hd", "foo.com"))).isTrue();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("bar", "foo.com"))).isFalse();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("bar", "bar.com"))).isFalse();

    // Restricted by regex
    requirements.clear();
    requirements.put("hd", "/foo\\.com|bar\\.com/");
    assertThat(mapper().hasAllUserInfoRequirements(Map.of())).isFalse();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("hd", "foo.com"))).isTrue();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("hd", "bar.com"))).isTrue();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("hd", "baz.com"))).isFalse();

    // Multiple claims
    requirements.clear();
    requirements.put("bar", "bar.com");
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("hd", "foo.com"))).isFalse();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("hd", "foo.com", "bar", "bar.com")))
        .isTrue();

    // Evaluating a list
    requirements.clear();
    requirements.put("roles", "expected-role");
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("roles", "expected-role"))).isTrue();
    assertThat(
            mapper()
                .hasAllUserInfoRequirements(
                    Map.of("roles", List.of("expected-role", "unexpected-role"))))
        .isTrue();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("roles", "unexpected-role"))).isFalse();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("roles", List.of("unexpected-role"))))
        .isFalse();

    // Evaluating a regex in a list
    requirements.clear();
    requirements.put("roles", "/^.+_ADMIN$/");
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("roles", "foo_ADMIN"))).isTrue();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("roles", List.of("foo_ADMIN")))).isTrue();
    assertThat(mapper().hasAllUserInfoRequirements(Map.of("roles", List.of("_ADMIN", "foo_USER"))))
        .isFalse();
    assertThat(
            mapper()
                .hasAllUserInfoRequirements(
                    Map.of("roles", List.of("foo_ADMINISTRATOR", "bar_USER"))))
        .isFalse();
  }

  @ParameterizedTest
  @MethodSource("provideRoleData")
  void shouldExtractRolesFromDetails(Object rolesValue, List<String> expectedRoles) {
    mapping.setRoles("roles");
    Map<String, Object> details = new HashMap<>();
    details.put("roles", rolesValue);

    assertThat(mapper().getRoles(details)).isEqualTo(expectedRoles);
  }

  private static Stream<Arguments> provideRoleData() {
    return Stream.of(
        Arguments.of(null, List.of()),
        Arguments.of("", List.of()),
        Arguments.of(List.of("foo", "bar"), List.of("foo", "bar")),
        Arguments.of("foo,bar", List.of("foo", "bar")),
        Arguments.of("foo bar", List.of("foo", "bar")),
        Arguments.of("foo", List.of("foo")),
        Arguments.of("foo   bar", List.of("foo", "bar")),
        Arguments.of("foo,,,bar", List.of("foo", "bar")),
        Arguments.of("foo, bar", List.of("foo", "bar")),
        Arguments.of(List.of("[]"), List.of()),
        Arguments.of(List.of("[\"foo\"]"), List.of("foo")),
        Arguments.of(List.of("[\"foo\", \"bar\"]"), List.of("foo", "bar")),
        Arguments.of(1, List.of()),
        Arguments.of(Map.of("blergh", "blarg"), List.of()));
  }
}
