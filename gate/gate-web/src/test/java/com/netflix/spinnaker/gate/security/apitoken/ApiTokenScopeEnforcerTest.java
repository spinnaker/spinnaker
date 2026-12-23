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

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;

class ApiTokenScopeEnforcerTest {

  private static TokenRecord token(String... scopes) {
    TokenRecord record = new TokenRecord();
    record.setId("token-id");
    record.setScopes(List.of(scopes));
    return record;
  }

  ApiTokenScopeEnforcer enforcer;

  @BeforeEach
  void setUp() {
    enforcer = new ApiTokenScopeEnforcer(ApiTokenScopeFixtures.scopes());
  }

  private static final TokenRecord READ_ONLY_TOKEN = token(ApiTokenScopeFixtures.READ_ONLY);

  private static final TokenRecord CANARY_TOKEN = token(ApiTokenScopeFixtures.CANARY_ANALYSIS);

  private static final String CONTEXT_PATH = "/api/v1";

  /**
   * Builds a request the way Gate sees it in production: deployed under {@code
   * server.servlet.context-path: /api/v1}, with {@code uri} being the raw (undecoded) path after
   * the context path, optionally followed by a query string.
   */
  private static MockHttpServletRequest gateRequest(String method, String uri) {
    String path = uri;
    String query = null;
    int q = uri.indexOf('?');
    if (q >= 0) {
      path = uri.substring(0, q);
      query = uri.substring(q + 1);
    }
    MockHttpServletRequest request = new MockHttpServletRequest(method, CONTEXT_PATH + path);
    request.setContextPath(CONTEXT_PATH);
    if (query != null) {
      request.setQueryString(query);
      for (String pair : query.split("&")) {
        int eq = pair.indexOf('=');
        request.addParameter(
            eq >= 0 ? pair.substring(0, eq) : pair, eq >= 0 ? pair.substring(eq + 1) : "");
      }
    }
    return request;
  }

  private boolean readOnlyAllows(String method, String uri) {
    return enforcer.isAllowed(gateRequest(method, uri), READ_ONLY_TOKEN);
  }

  @ParameterizedTest(name = "GET {0}")
  @CsvSource({
    "/auth/user",
    "/applications",
    "/applications/deep-red",
    "/applications/deep-red/pipelineConfigs",
    "/applications/deep-red/clusters",
    "/applications/deep-red/tasks?statuses=RUNNING",
    "/credentials",
    "/v2/canaryConfig",
    "/v2/canaryConfig/",
    "/v2/canaryConfig/3f2b9c4e-1111-2222-3333-444455556666",
    "/v2/canaries/deep-red/executions?limit=20&page=1&statuses=SUCCEEDED",
    "/v2/canaries/canary/01HXCANARYEXECUTION",
    "/pipelines/01HXEXECUTIONID",
  })
  @DisplayName("read-only: allowed GETs pass")
  void readOnlyAllowedGets(String uri) {
    assertThat(readOnlyAllows("GET", uri)).isTrue();
  }

  @ParameterizedTest(name = "{0} {1}")
  @CsvSource({
    "POST, /tasks",
    "POST, /applications/deep-red/tasks",
    "POST, /pipelines/start",
    "POST, /pipelines",
    "POST, /pipelines/bulksave?application=deep-red",
    "PUT, /pipelines/abc123",
    "DELETE, /pipelines/deep-red/sandboxBundleDeploy",
    "POST, /pipelines/deep-red/sandboxBundleDeploy",
    "POST, /pipelines/v2/deep-red/sandboxBundleDeploy",
    "PUT, /pipelines/01HXEXECUTIONID/cancel",
    "PATCH, /pipelines/01HXEXECUTIONID/stages/stage1",
    "POST, /v2/canaryConfig",
    "PUT, /v2/canaryConfig/abc",
    "DELETE, /v2/canaryConfig/abc",
    // only the canary-analysis fixture allows ad-hoc canary runs
    "POST, /v2/canaries/canary?application=deep-red",
    "POST, /credentials",
    "PUT, /credentials",
    "DELETE, /credentials/some-account",
    "POST, /auth/apiTokens",
    "DELETE, /auth/apiTokens/some-token-id",
    // only GET, not the implicit HEAD/OPTIONS handlers
    "HEAD, /applications",
    "OPTIONS, /applications",
    "PUT, /applications/deep-red",
    "PATCH, /applications/deep-red",
  })
  @DisplayName("read-only: every non-GET is denied")
  void readOnlyDeniesWrites(String method, String uri) {
    assertThat(readOnlyAllows(method, uri)).isFalse();
  }

  @ParameterizedTest(name = "GET {0}")
  @CsvSource({
    // stored account definitions, including cluster tokens
    "/credentials/type/kubernetes",
    "/credentials/type/kubernetes?limit=100",
    // full serialized account details
    "/credentials/some-account",
    // token management
    "/auth/apiTokens",
    "/auth/apiTokens/serviceAccounts",
    "/auth/apiTokens/admin/users",
    // reads not on the list
    "/applications/deep-red/pipelines",
    "/applications/deep-red/serverGroups",
    "/applications/deep-red/tasks/01HXTASK",
    "/applications/deep-red/clusters/prod-account",
    "/pipelines/01HXEXECUTIONID/evaluateExpression?expression=x",
    "/pipelineConfigs",
    "/tasks/01HXTASK",
    "/v2/canaries/canary",
    "/v2/canaryConfigs",
    "/v2/canaries/deep-red/executions/extra",
    "/webhooks/webhook/x",
    "/version",
    "/",
  })
  @DisplayName("read-only: unlisted and sensitive GETs are denied")
  void readOnlyDeniesUnlistedGets(String uri) {
    assertThat(readOnlyAllows("GET", uri)).isFalse();
  }

  @ParameterizedTest(name = "GET {0}")
  @CsvSource({
    // trailing slash only tolerated on /v2/canaryConfig
    "/applications/",
    "/applications/deep-red/",
    "/applications/deep-red/pipelineConfigs/",
    "/credentials/",
    "/auth/user/",
    "/pipelines/01HXEXECUTIONID/",
    // encoded separators
    "/applications/deep-red%2Fpipelines",
    "/applications/deep-red%2fclusters",
    "/applications/deep-red%5Cclusters",
    "/applications/deep-red%252Fclusters",
    // dot segments, raw and encoded
    "/applications/deep-red/../../auth/apiTokens",
    "/applications/./deep-red",
    "/applications/..",
    "/applications/%2e%2e/auth/apiTokens",
    "/applications/%2E/clusters",
    // path parameters
    "/applications;x=y",
    "/credentials;expand=true",
    "/applications/deep-red;jsessionid=abc/clusters",
    // empty segments
    "//applications",
    "/applications//deep-red",
    "/v2/canaryConfig//",
  })
  @DisplayName("read-only: path tricks are denied")
  void readOnlyDeniesPathTricks(String uri) {
    assertThat(readOnlyAllows("GET", uri)).isFalse();
  }

  @Test
  @DisplayName("read-only: matches the path within the servlet context, not the raw /api/v1 URI")
  void readOnlyMatchesWithinContextPath() {
    MockHttpServletRequest withoutContext = new MockHttpServletRequest("GET", "/applications");
    assertThat(enforcer.isAllowed(withoutContext, READ_ONLY_TOKEN)).isTrue();

    MockHttpServletRequest doublePrefixed =
        new MockHttpServletRequest("GET", "/api/v1/api/v1/applications");
    doublePrefixed.setContextPath(CONTEXT_PATH);
    assertThat(enforcer.isAllowed(doublePrefixed, READ_ONLY_TOKEN)).isFalse();
  }

  @ParameterizedTest(name = "{0} {1}")
  @CsvSource({
    "GET, /auth/user",
    "GET, /applications",
    "POST, /pipelines/deep-red/sandboxBundleDeploy",
  })
  @DisplayName("a restriction written by a pre-release build denies everything")
  void retiredRestrictionsFailClosed(String method, String uri) {
    TokenRecord singleScope = new TokenRecord();
    singleScope.setScope(ApiTokenScopeFixtures.READ_ONLY);
    TokenRecord pipelines = new TokenRecord();
    pipelines.setAllowedPipelines(List.of("sandboxBundleDeploy"));
    TokenRecord withScopes = token(ApiTokenScopeFixtures.READ_ONLY);
    withScopes.setAllowedPipelines(List.of("sandboxBundleDeploy"));

    for (TokenRecord record : List.of(singleScope, pipelines, withScopes)) {
      assertThat(enforcer.isAllowed(gateRequest(method, uri), record)).isFalse();
    }
  }

  @Test
  @DisplayName("several scopes allow what any one of them allows, and nothing more")
  void scopesAreUnioned() {
    TokenRecord both =
        token(ApiTokenScopeFixtures.READ_ONLY, ApiTokenScopeFixtures.CANARY_ANALYSIS);

    // only in read-only
    assertThat(enforcer.isAllowed(gateRequest("GET", "/credentials"), both)).isTrue();
    // only in canary-analysis
    assertThat(enforcer.isAllowed(gateRequest("POST", "/v2/canaries/canary"), both)).isTrue();
    // each scope covers either the method or the path, but no single rule covers both
    assertThat(enforcer.isAllowed(gateRequest("POST", "/credentials"), both)).isFalse();
    assertThat(enforcer.isAllowed(gateRequest("POST", "/tasks"), both)).isFalse();
  }

  @Test
  @DisplayName("a scope that is not configured allows nothing, and leaves the others working")
  void unknownScopeDoesNotAffectOthers() {
    TokenRecord mixed = token("no-such-scope", ApiTokenScopeFixtures.READ_ONLY);

    assertThat(enforcer.isAllowed(gateRequest("GET", "/applications"), mixed)).isTrue();
    assertThat(enforcer.isAllowed(gateRequest("POST", "/tasks"), mixed)).isFalse();
  }

  @Test
  @DisplayName("an empty scope list denies everything")
  void emptyScopesDenyEverything() {
    assertThat(enforcer.isAllowed(gateRequest("GET", "/auth/user"), token())).isFalse();
  }

  @Test
  @DisplayName("an unscoped record is not restricted by the enforcer")
  void unscopedRecordAllowed() {
    assertThat(enforcer.isAllowed(gateRequest("POST", "/tasks"), new TokenRecord())).isTrue();
  }

  @Test
  @DisplayName("rules match the path only; query parameters are not inspected")
  void queryParametersAreNotInspected() {
    assertThat(readOnlyAllows("GET", "/credentials?expand=true")).isTrue();
  }

  @ParameterizedTest(name = "{0} {1}")
  @CsvSource({
    "GET, /auth/user",
    "GET, /applications",
    "POST, /tasks",
  })
  @DisplayName("a scope name not in configuration denies everything")
  void unknownScopeDeniesEverything(String method, String uri) {
    assertThat(enforcer.isAllowed(gateRequest(method, uri), token("no-such-scope"))).isFalse();
  }

  @Test
  @DisplayName("removing a scope from configuration denies tokens that still carry it")
  void removedScopeDeniesEverything() {
    MockHttpServletRequest request = gateRequest("GET", "/applications");
    assertThat(enforcer.isAllowed(request, READ_ONLY_TOKEN)).isTrue();

    Map<String, ApiTokenProperties.ScopeDefinition> remaining = ApiTokenScopeFixtures.definitions();
    remaining.remove(ApiTokenScopeFixtures.READ_ONLY);
    ApiTokenScopeEnforcer reconfigured = new ApiTokenScopeEnforcer(new ApiTokenScopes(remaining));

    assertThat(reconfigured.isAllowed(request, READ_ONLY_TOKEN)).isFalse();
    assertThat(reconfigured.isAllowed(gateRequest("GET", "/auth/user"), READ_ONLY_TOKEN)).isFalse();
  }

  @ParameterizedTest(name = "{0} {1}")
  @CsvSource({
    // GET-only rules
    "POST, /applications",
    "PUT, /v2/canaryConfig/abc",
    "DELETE, /pipelines/01HXEXECUTIONID",
    // POST-only rule
    "GET, /v2/canaries/canary",
    "PUT, /v2/canaries/canary",
  })
  @DisplayName("method must match the rule, not just the path")
  void methodMismatchDenied(String method, String uri) {
    TokenRecord token = uri.startsWith("/v2/canaries/canary") ? CANARY_TOKEN : READ_ONLY_TOKEN;
    assertThat(enforcer.isAllowed(gateRequest(method, uri), token)).isFalse();
  }

  @ParameterizedTest(name = "GET {0}")
  @CsvSource({
    "/applications/deep-red/extra",
    "/applications/deep-red/pipelineConfigs/extra",
    "/applications/a/b/clusters",
    "/pipelines/01HXEXECUTIONID/stages",
    "/v2/canaryConfig/abc/def",
    "/v2/canaries/canary/abc/def",
    "/v2/canaries/a/b/executions",
  })
  @DisplayName("a {variable} matches exactly one segment")
  void variableDoesNotSpanSegments(String uri) {
    assertThat(readOnlyAllows("GET", uri)).isFalse();
  }

  @ParameterizedTest(name = "{0} {1}")
  @CsvSource({
    "GET, /auth/user",
    "GET, /applications/deep-red",
    "GET, /applications/deep-red/tasks?statuses=running",
    "GET, /v2/canaryConfig/",
    "GET, /v2/canaryConfig/abc",
    "GET, /v2/canaries/deep-red/executions?limit=100&page=1",
    "GET, /v2/canaries/canary/01HXCANARYEXECUTION",
    "POST, /v2/canaries/canary?application=deep-red&metricsAccountName=m&storageAccountName=s",
  })
  @DisplayName("canary-analysis fixture: allowed requests pass")
  void canaryScopeAllows(String method, String uri) {
    assertThat(enforcer.isAllowed(gateRequest(method, uri), CANARY_TOKEN)).isTrue();
  }

  @ParameterizedTest(name = "{0} {1}")
  @CsvSource({
    "GET, /applications",
    "GET, /v2/canaryConfig",
    "POST, /v2/canaryConfig",
    "PUT, /v2/canaryConfig/abc",
    "POST, /tasks",
    "POST, /pipelines/v2/deep-red/sandboxBundleDeploy",
    "POST, /v2/canaries/canary/",
    "POST, /v2/canaries/canary;x=y",
  })
  @DisplayName("canary-analysis fixture: everything else is denied")
  void canaryScopeDenies(String method, String uri) {
    assertThat(enforcer.isAllowed(gateRequest(method, uri), CANARY_TOKEN)).isFalse();
  }
}
