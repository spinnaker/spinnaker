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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.ScopeDefinition;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.ScopeRule;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.ScopedMintingRule;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.ServiceAccountMintingRule;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class ApiTokenMintingRulesTest {

  private final ApiTokenProperties properties = new ApiTokenProperties();

  private void validate() {
    ScopeRule allow = new ScopeRule();
    allow.setMethod("GET");
    allow.setPath("/applications");
    ScopeDefinition reader = new ScopeDefinition();
    reader.setAllow(List.of(allow));
    ApiTokenMintingRules.validate(properties, new ApiTokenScopes(Map.of("read-only", reader)));
  }

  private static ScopedMintingRule roleRule(
      List<String> roles, List<String> pipelines, List<String> scopes) {
    ScopedMintingRule rule = new ScopedMintingRule();
    rule.setRoles(roles);
    rule.setAllowedPipelines(pipelines);
    rule.setAllowedScopes(scopes);
    return rule;
  }

  @Test
  void acceptsNoRules() {
    assertThatCode(this::validate).doesNotThrowAnyException();
  }

  @Test
  void acceptsRulesBoundFromConfiguration() {
    ApiTokenProperties bound =
        new Binder(
                new MapConfigurationPropertySource(
                    Map.of(
                        "api-tokens.scoped-minting-rules[0].roles[0]", "eng",
                        "api-tokens.scoped-minting-rules[0].allowed-scopes[0]", "read-only",
                        "api-tokens.service-account-minting-rules[0].service-accounts[0]", "svc-ci",
                        "api-tokens.service-account-minting-rules[0].allowed-pipelines[0]",
                            "deployToStaging")))
            .bind("api-tokens", ApiTokenProperties.class)
            .get();
    properties.setScopedMintingRules(bound.getScopedMintingRules());
    properties.setServiceAccountMintingRules(bound.getServiceAccountMintingRules());

    assertThatCode(this::validate).doesNotThrowAnyException();
    assertThat(properties.getScopedMintingRules())
        .containsExactly(roleRule(List.of("eng"), List.of(), List.of("read-only")));
  }

  private static ServiceAccountMintingRule accountRule(
      String account, boolean matchUserPermissions, List<String> scopes) {
    ServiceAccountMintingRule rule = new ServiceAccountMintingRule();
    rule.setServiceAccounts(List.of(account));
    rule.setMatchUserPermissions(matchUserPermissions);
    rule.setAllowedScopes(scopes);
    return rule;
  }

  @Test
  void acceptsMatchUserPermissionsBoundFromConfiguration() {
    ApiTokenProperties bound =
        new Binder(
                new MapConfigurationPropertySource(
                    Map.of(
                        "api-tokens.require-service-account-minting-rule", "true",
                        "api-tokens.service-account-minting-rules[0].service-accounts[0]", "svc-cd",
                        "api-tokens.service-account-minting-rules[0].match-user-permissions",
                            "true")))
            .bind("api-tokens", ApiTokenProperties.class)
            .get();
    properties.setServiceAccountMintingRules(bound.getServiceAccountMintingRules());

    assertThat(bound.isRequireServiceAccountMintingRule()).isTrue();
    assertThat(properties.getServiceAccountMintingRules())
        .containsExactly(accountRule("svc-cd", true, List.of()));
    assertThatCode(this::validate).doesNotThrowAnyException();
  }

  @Test
  void rejectsMatchUserPermissionsCombinedWithLimits() {
    properties.setServiceAccountMintingRules(
        List.of(
            accountRule("svc-a", true, List.of("read-only")),
            accountRule("svc-b", true, List.of()),
            accountRule("SVC-B", false, List.of("read-only"))));

    assertThatThrownBy(this::validate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            "service-account-minting-rules[0] must not combine match-user-permissions with")
        .hasMessageContaining(
            "must not name 'svc-b' in both a match-user-permissions rule and a limited rule");
  }

  @Test
  void reportsEveryInvalidRule() {
    ServiceAccountMintingRule noAccounts = new ServiceAccountMintingRule();
    noAccounts.setAllowedScopes(List.of("read-only"));
    ServiceAccountMintingRule noLimits = new ServiceAccountMintingRule();
    noLimits.setServiceAccounts(List.of("svc-ci"));
    properties.setServiceAccountMintingRules(List.of(noAccounts, noLimits));
    properties.setScopedMintingRules(
        List.of(
            roleRule(List.of("eng"), List.of(), List.of("read-onyl")),
            roleRule(List.of(" "), List.of(" "), null)));

    assertThatThrownBy(this::validate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            "scoped-minting-rules[0].allowed-scopes has unknown scope 'read-onyl'")
        .hasMessageContaining("scoped-minting-rules[1].roles must not contain blank entries")
        .hasMessageContaining(
            "scoped-minting-rules[1].allowed-pipelines must not contain blank entries")
        .hasMessageContaining("service-account-minting-rules[0].service-accounts must not be empty")
        .hasMessageContaining(
            "service-account-minting-rules[1] must set allowed-pipelines or allowed-scopes");
  }
}
