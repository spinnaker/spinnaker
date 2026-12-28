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

import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.ScopeDefinition;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.ScopeRule;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Representative scope configurations for tests; production ships none. */
final class ApiTokenScopeFixtures {

  static final String READ_ONLY = "read-only";
  static final String CANARY_ANALYSIS = "canary-analysis";

  private ApiTokenScopeFixtures() {}

  static ScopeRule rule(String method, String path) {
    ScopeRule rule = new ScopeRule();
    rule.setMethod(method);
    rule.setPath(path);
    return rule;
  }

  static ScopeDefinition scope(String description, ScopeRule... rules) {
    ScopeDefinition definition = new ScopeDefinition();
    definition.setDescription(description);
    definition.setAllow(Arrays.stream(rules).collect(Collectors.toList()));
    return definition;
  }

  static ScopeDefinition gets(String description, String... paths) {
    return scope(
        description, Arrays.stream(paths).map(p -> rule("GET", p)).toArray(ScopeRule[]::new));
  }

  static Map<String, ScopeDefinition> definitions() {
    Map<String, ScopeDefinition> definitions = new LinkedHashMap<>();
    definitions.put(
        READ_ONLY,
        gets(
            "Read applications, pipelines, accounts and canary configs",
            "/auth/user",
            "/applications",
            "/applications/{application}",
            "/applications/{application}/pipelineConfigs",
            "/applications/{application}/clusters",
            "/applications/{application}/tasks",
            "/credentials",
            "/v2/canaryConfig",
            "/v2/canaryConfig/",
            "/v2/canaryConfig/{id}",
            "/v2/canaries/{application}/executions",
            "/v2/canaries/canary/{executionId}",
            "/pipelines/{executionId}"));

    List<ScopeRule> canary =
        List.of(
            rule("GET", "/auth/user"),
            rule("GET", "/applications/{application}"),
            rule("GET", "/applications/{application}/tasks"),
            rule("GET", "/v2/canaryConfig/"),
            rule("GET", "/v2/canaryConfig/{id}"),
            rule("GET", "/v2/canaries/{application}/executions"),
            rule("GET", "/v2/canaries/canary/{executionId}"),
            rule("POST", "/v2/canaries/canary"));
    definitions.put(
        CANARY_ANALYSIS, scope("Run ad-hoc canary analysis", canary.toArray(ScopeRule[]::new)));
    return definitions;
  }

  static ApiTokenScopes scopes() {
    return new ApiTokenScopes(definitions());
  }
}
