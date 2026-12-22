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

import java.util.ArrayList;
import java.util.List;

/**
 * Startup validation for {@code api-tokens.scoped-minting-rules} and {@code
 * api-tokens.service-account-minting-rules}. A rule that names nobody, grants nothing, or refers to
 * an unknown scope throws {@link IllegalStateException} so Gate fails to start rather than applying
 * a policy the operator did not intend.
 */
final class ApiTokenMintingRules {

  private ApiTokenMintingRules() {}

  static void validate(ApiTokenProperties properties, ApiTokenScopes scopes) {
    List<String> errors = new ArrayList<>();

    List<ApiTokenProperties.ScopedMintingRule> roleRules = properties.getScopedMintingRules();
    for (int i = 0; roleRules != null && i < roleRules.size(); i++) {
      ApiTokenProperties.ScopedMintingRule rule = roleRules.get(i);
      String where = "scoped-minting-rules[" + i + "]";
      checkNames(where + ".roles", rule.getRoles(), errors);
      checkLimits(where, rule.getAllowedPipelines(), rule.getAllowedScopes(), scopes, errors);
    }

    List<ApiTokenProperties.ServiceAccountMintingRule> accountRules =
        properties.getServiceAccountMintingRules();
    for (int i = 0; accountRules != null && i < accountRules.size(); i++) {
      ApiTokenProperties.ServiceAccountMintingRule rule = accountRules.get(i);
      String where = "service-account-minting-rules[" + i + "]";
      checkNames(where + ".service-accounts", rule.getServiceAccounts(), errors);
      checkLimits(where, rule.getAllowedPipelines(), rule.getAllowedScopes(), scopes, errors);
    }

    if (!errors.isEmpty()) {
      throw new IllegalStateException(
          "Invalid api-tokens minting rules:\n  " + String.join("\n  ", errors));
    }
  }

  private static void checkNames(String where, List<String> names, List<String> errors) {
    if (names == null || names.isEmpty()) {
      errors.add(where + " must not be empty");
    } else if (names.stream().anyMatch(ApiTokenMintingRules::isBlank)) {
      errors.add(where + " must not contain blank entries");
    }
  }

  private static void checkLimits(
      String where,
      List<String> pipelines,
      List<String> scopeNames,
      ApiTokenScopes scopes,
      List<String> errors) {
    boolean noPipelines = pipelines == null || pipelines.isEmpty();
    boolean noScopes = scopeNames == null || scopeNames.isEmpty();
    if (noPipelines && noScopes) {
      errors.add(where + " must set allowed-pipelines or allowed-scopes");
      return;
    }
    if (!noPipelines && pipelines.stream().anyMatch(ApiTokenMintingRules::isBlank)) {
      errors.add(where + ".allowed-pipelines must not contain blank entries");
    }
    if (!noScopes) {
      for (String scope : scopeNames) {
        if (scopes.find(scope).isEmpty()) {
          errors.add(where + ".allowed-scopes has unknown scope '" + scope + "'");
        }
      }
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
