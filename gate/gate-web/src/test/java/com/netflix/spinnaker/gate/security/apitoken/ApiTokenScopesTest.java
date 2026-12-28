/*
 * Copyright 2026 DoorDash, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.gate.security.apitoken;

import static com.netflix.spinnaker.gate.security.apitoken.ApiTokenScopeFixtures.rule;
import static com.netflix.spinnaker.gate.security.apitoken.ApiTokenScopeFixtures.scope;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.ScopeDefinition;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class ApiTokenScopesTest {

  private static ApiTokenScopes single(String method, String path) {
    return new ApiTokenScopes(Map.of("s", scope("d", rule(method, path))));
  }

  @Test
  @DisplayName("no scopes are configured by default")
  void noScopesByDefault() {
    assertThat(new ApiTokenScopes(new ApiTokenProperties().getScopes()).all()).isEmpty();
    assertThat(new ApiTokenScopes(null).all()).isEmpty();
  }

  @Test
  @DisplayName("scopes keep configuration order and descriptions")
  void keepsOrderAndDescriptions() {
    ApiTokenScopes scopes = ApiTokenScopeFixtures.scopes();
    assertThat(scopes.all())
        .extracting(ApiTokenScopes.Scope::name)
        .containsExactly(ApiTokenScopeFixtures.READ_ONLY, ApiTokenScopeFixtures.CANARY_ANALYSIS);
    assertThat(scopes.find(ApiTokenScopeFixtures.CANARY_ANALYSIS).orElseThrow().description())
        .isEqualTo("Run ad-hoc canary analysis");
    assertThat(scopes.find("missing")).isEmpty();
    assertThat(scopes.find(null)).isEmpty();
  }

  @ParameterizedTest(name = "method \"{0}\"")
  @ValueSource(strings = {"get", "Get", "DELETE", "PATCH"})
  @DisplayName("valid methods are accepted case-insensitively")
  void validMethods(String method) {
    assertThat(single(method, "/applications").all()).hasSize(1);
  }

  @ParameterizedTest(name = "method \"{0}\"")
  @ValueSource(strings = {"", " ", "FETCH", "GET ", "*", "GET,POST"})
  @DisplayName("invalid methods fail")
  void invalidMethods(String method) {
    assertThatThrownBy(() -> single(method, "/applications"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("invalid method");
  }

  @Test
  @DisplayName("a missing method fails")
  void missingMethod() {
    assertThatThrownBy(() -> single(null, "/applications"))
        .isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest(name = "path \"{0}\"")
  @ValueSource(
      strings = {
        "/applications",
        "/applications/{application}",
        "/applications/{application}/pipelineConfigs",
        "/v2/canaryConfig/",
        "/v2/canaries/{application}/executions",
        "/auth/user",
        "/auth",
        "/apiTokens",
        "/x/auth/apiTokens",
        "/pipelines/v2/{application}/Deploy To Staging",
      })
  @DisplayName("valid paths are accepted")
  void validPaths(String path) {
    assertThat(single("GET", path).all()).hasSize(1);
  }

  @ParameterizedTest(name = "path \"{0}\" → {1}")
  @CsvSource(
      delimiter = '|',
      value = {
        // wildcards
        "/applications/*|wildcards",
        "/applications/**|wildcards",
        "/**|wildcards",
        "/applications/{*rest}|wildcards",
        "/applications/app*|wildcards",
        // token management, literally or through variables
        "/auth/apiTokens|/auth/apiTokens",
        "/auth/apiTokens/|/auth/apiTokens",
        "/auth/apiTokens/{id}|/auth/apiTokens",
        "/auth/apiTokens/serviceAccounts|/auth/apiTokens",
        "/auth/APITOKENS|/auth/apiTokens",
        "/auth/{x}|/auth/apiTokens",
        "/{x}/apiTokens|/auth/apiTokens",
        "/{a}/{b}|/auth/apiTokens",
        "/{a}/{b}/{c}|/auth/apiTokens",
        // malformed
        "applications|start with '/'",
        "/|empty segments",
        "//applications|empty segments",
        "/applications//clusters|empty segments",
        "/applications/../auth|dot segments",
        "/applications/.|dot segments",
        "/applications/{app:.+}|segment",
        "/applications/{app}.json|segment",
        "/applications/a?c|segment",
        "/applications/%2F|segment",
        "/applications/a%20b|segment",
        "/applications/ a|segment",
        "/applications;x=y|segment",
        "/applications/{}|segment",
        "/applications/{1app}|segment",
        "/a/{app}/b/{app}|invalid",
      })
  @DisplayName("invalid or over-broad paths fail")
  void invalidPaths(String path, String reason) {
    assertThatThrownBy(() -> single("GET", path))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(reason);
  }

  @Test
  @DisplayName("a missing path fails")
  void missingPath() {
    assertThatThrownBy(() -> single("GET", null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("is required");
  }

  @ParameterizedTest(name = "name \"{0}\"")
  @ValueSource(
      strings = {
        "",
        "-leading",
        "has space",
        "a/b",
        "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"
      })
  @DisplayName("invalid scope names fail")
  void invalidNames(String name) {
    assertThatThrownBy(
            () -> new ApiTokenScopes(Map.of(name, scope("d", rule("GET", "/applications")))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("scope name");
  }

  @Test
  @DisplayName("a scope without rules fails")
  void emptyScope() {
    assertThatThrownBy(() -> new ApiTokenScopes(Map.of("empty", scope("d"))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("at least one allow rule");
  }

  @Test
  @DisplayName("every error is reported, and no scope is usable when any is invalid")
  void reportsAllErrors() {
    Map<String, ScopeDefinition> definitions = new LinkedHashMap<>();
    definitions.put("good", scope("d", rule("GET", "/applications")));
    definitions.put("bad", scope("d", rule("FETCH", "/applications"), rule("GET", "/**")));

    assertThatThrownBy(() -> new ApiTokenScopes(definitions))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("scope 'bad' allow[0] has invalid method 'FETCH'")
        .hasMessageContaining("scope 'bad' allow[1] path '/**' must not contain wildcards");
  }

  @Test
  @DisplayName("a literal with spaces matches the encoded request path")
  void literalWithSpacesMatchesEncodedPath() {
    ApiTokenScopes.Scope scope =
        single("POST", "/pipelines/v2/{application}/Deploy To Staging").find("s").orElseThrow();

    assertThat(scope.allows("POST", "/pipelines/v2/deep-red/Deploy%20To%20Staging")).isTrue();
    assertThat(scope.allows("POST", "/pipelines/v2/deep-red/Deploy%20To%20Prod")).isFalse();
    assertThat(scope.allows("POST", "/pipelines/v2/deep-red/DeployToStaging")).isFalse();
  }

  @Test
  @DisplayName("matching is exact: no optional trailing slash, case-sensitive")
  void exactMatching() {
    ApiTokenScopes.Scope scope =
        single("GET", "/applications/{application}").find("s").orElseThrow();
    assertThat(scope.allows("GET", "/applications/deep-red")).isTrue();
    assertThat(scope.allows("GET", "/applications/deep-red/")).isFalse();
    assertThat(scope.allows("GET", "/Applications/deep-red")).isFalse();
    assertThat(scope.allows("GET", "/applications/")).isFalse();
    assertThat(scope.allows("GET", "/applications")).isFalse();
    assertThat(scope.allows("POST", "/applications/deep-red")).isFalse();
  }

  // ---------------------------------------------------------------------------
  // Startup
  // ---------------------------------------------------------------------------

  @Configuration
  @EnableConfigurationProperties(ApiTokenProperties.class)
  static class ScopesOnly {
    @Bean
    ApiTokenScopes apiTokenScopes(ApiTokenProperties properties) {
      return new ApiTokenScopes(properties.getScopes());
    }
  }

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
          .withUserConfiguration(ScopesOnly.class);

  @Test
  @DisplayName("scopes bind from api-tokens.scopes")
  void bindsFromProperties() {
    runner
        .withPropertyValues(
            "api-tokens.scopes.app-reader.description=Read apps",
            "api-tokens.scopes.app-reader.allow[0].method=GET",
            "api-tokens.scopes.app-reader.allow[0].path=/applications",
            "api-tokens.scopes.app-reader.allow[1].method=GET",
            "api-tokens.scopes.app-reader.allow[1].path=/applications/{application}")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              ApiTokenScopes.Scope scope =
                  context.getBean(ApiTokenScopes.class).find("app-reader").orElseThrow();
              assertThat(scope.description()).isEqualTo("Read apps");
              assertThat(scope.rules()).hasSize(2);
              assertThat(scope.allows("GET", "/applications/deep-red")).isTrue();
            });
  }

  @Test
  @DisplayName("invalid configuration fails startup")
  void invalidConfigurationFailsStartup() {
    runner
        .withPropertyValues(
            "api-tokens.scopes.too-broad.allow[0].method=GET",
            "api-tokens.scopes.too-broad.allow[0].path=/**")
        .run(
            context ->
                assertThat(context)
                    .hasFailed()
                    .getFailure()
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("must not contain wildcards"));
  }

  @Test
  @DisplayName("no configuration starts with no scopes")
  void emptyConfigurationStarts() {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(ApiTokenScopes.class).all()).isEmpty();
        });
  }
}
