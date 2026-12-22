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

import com.netflix.spinnaker.gate.services.internal.Front50Service;
import com.netflix.spinnaker.kork.retrofit.Retrofit2SyncCall;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.util.UrlPathHelper;

/**
 * Deny-by-default request allowlists for restricted API tokens. Paths are matched within the
 * servlet context, so a Gate deployed under {@code server.servlet.context-path: /api/v1} sees
 * {@code /applications}, not {@code /api/v1/applications}. Restrictions only narrow access; Fiat
 * still applies to the principal.
 *
 * <p>A token with a {@link TokenRecord#getScope() scope} may only make requests matching one of
 * that scope's {@link ApiTokenScopes rules}, resolved by name on every request. A scope no longer
 * in configuration denies everything. Requests whose raw URI contains path parameters, encoded
 * separators or dots, empty segments, or dot segments are denied rather than normalised.
 *
 * <p>A token with {@link TokenRecord#getAllowedPipelines()} may only:
 *
 * <ul>
 *   <li>{@code GET /auth/user}
 *   <li>{@code GET /pipelines/{executionId}}
 *   <li>{@code POST /pipelines/{application}/{name}} and {@code POST
 *       /pipelines/v2/{application}/{name}} where {@code name} is an allowed pipeline name that
 *       Front50 confirms exists by name in {@code application}
 * </ul>
 *
 * <p>The Front50 check is required because Gate's trigger path falls back to an application-blind
 * lookup by pipeline <em>id</em> when no pipeline with that name exists, so an allowed name alone
 * could resolve to an unrelated pipeline whose id happens to equal it.
 *
 * <p>A record carrying both a scope and allowed pipelines is invalid and denied everything.
 */
@Slf4j
public class ApiTokenScopeEnforcer {

  private static final Pattern EXECUTION_READ = Pattern.compile("^/pipelines/[^/]+/?$");

  private static final Pattern TRIGGER =
      Pattern.compile("^/pipelines/(?:v2/)?(?<application>[^/]+)/(?<name>[^/]+)/?$");

  private static final Pattern UNSAFE_RAW_URI =
      Pattern.compile("(?i).*(;|%2f|%5c|%2e|%25|\\\\|//|/\\.\\.?(/|$)).*");

  private final Front50Service front50Service;
  private final ApiTokenScopes scopes;
  private final UrlPathHelper urlPathHelper = new UrlPathHelper();

  public ApiTokenScopeEnforcer(Front50Service front50Service, ApiTokenScopes scopes) {
    this.front50Service = front50Service;
    this.scopes = scopes;
  }

  public boolean isAllowed(HttpServletRequest request, TokenRecord record) {
    String scope = record.getScope();
    List<String> allowedPipelines = record.getAllowedPipelines();
    if (scope != null && allowedPipelines != null) {
      log.warn(
          "API token id={} has both a scope and allowedPipelines; denying all requests",
          record.getId());
      return false;
    }
    if (scope != null) {
      return isAllowedByScope(request, record.getId(), scope);
    }
    if (allowedPipelines != null) {
      return isAllowedForPipelines(request, allowedPipelines);
    }
    return true;
  }

  private boolean isAllowedByScope(HttpServletRequest request, String tokenId, String scopeName) {
    Optional<ApiTokenScopes.Scope> scope = scopes.find(scopeName);
    if (scope.isEmpty()) {
      log.warn(
          "API token id={} uses scope '{}', which is not configured; denying", tokenId, scopeName);
      return false;
    }
    String path = rawPathWithinApplication(request);
    return path != null && scope.get().allows(request.getMethod(), path);
  }

  /** The still-encoded request path after the context path, or {@code null} if it is unsafe. */
  private static String rawPathWithinApplication(HttpServletRequest request) {
    String uri = request.getRequestURI();
    if (uri == null || UNSAFE_RAW_URI.matcher(uri).matches()) {
      return null;
    }
    String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
    if (!uri.startsWith(contextPath)) {
      return null;
    }
    String path = uri.substring(contextPath.length());
    return path.isEmpty() ? "/" : path;
  }

  private boolean isAllowedForPipelines(HttpServletRequest request, List<String> allowedPipelines) {
    String method = request.getMethod();
    String path = urlPathHelper.getPathWithinApplication(request);

    if ("GET".equals(method)) {
      return "/auth/user".equals(path) || EXECUTION_READ.matcher(path).matches();
    }

    if ("POST".equals(method)) {
      Matcher trigger = TRIGGER.matcher(path);
      if (trigger.matches()) {
        String application = trigger.group("application");
        String name = trigger.group("name");
        return allowedPipelines.contains(name) && pipelineExistsByName(application, name);
      }
    }

    return false;
  }

  private boolean pipelineExistsByName(String application, String name) {
    try {
      Map config =
          Retrofit2SyncCall.execute(
              front50Service.getPipelineConfigByApplicationAndName(application, name, true));
      return config != null && name.equals(config.get("name"));
    } catch (Exception e) {
      log.info(
          "Denying scoped API token trigger: no pipeline named '{}' in application '{}' ({})",
          name,
          application,
          e.getMessage());
      return false;
    }
  }
}
