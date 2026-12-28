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

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

/**
 * Deny-by-default request allowlists for restricted API tokens. Restrictions only narrow access;
 * Fiat still applies to the principal.
 *
 * <p>A token with {@link TokenRecord#getScopes() scopes} may make a request if at least one of them
 * has a {@link ApiTokenScopes rule} matching it. Scopes are resolved by name on every request, and
 * one that is no longer configured allows nothing.
 *
 * <p>Paths are matched within the servlet context, so a Gate deployed under {@code
 * server.servlet.context-path: /api/v1} sees {@code /applications}, not {@code
 * /api/v1/applications}. Requests whose raw URI contains path parameters, encoded separators or
 * dots, empty segments, or dot segments are denied rather than normalised.
 */
@Slf4j
public class ApiTokenScopeEnforcer {

  private static final Pattern UNSAFE_RAW_URI =
      Pattern.compile("(?i).*(;|%2f|%5c|%2e|%25|\\\\|//|/\\.\\.?(/|$)).*");

  private final ApiTokenScopes scopes;

  public ApiTokenScopeEnforcer(ApiTokenScopes scopes) {
    this.scopes = scopes;
  }

  public boolean isAllowed(HttpServletRequest request, TokenRecord record) {
    if (!record.hasRestriction()) {
      return true;
    }
    if (record.hasRetiredRestriction()) {
      log.warn(
          "API token id={} has a restriction this version no longer supports; denying. Revoke it"
              + " and create a new token with scopes",
          record.getId());
      return false;
    }
    String path = rawPathWithinApplication(request);
    return path != null && isAllowedByAny(record.getScopes(), request.getMethod(), path, record);
  }

  private boolean isAllowedByAny(
      List<String> scopeNames, String method, String path, TokenRecord record) {
    for (String name : scopeNames) {
      Optional<ApiTokenScopes.Scope> scope = scopes.find(name);
      if (scope.isEmpty()) {
        log.warn("API token id={} uses scope '{}', which is not configured", record.getId(), name);
      } else if (scope.get().allows(method, path)) {
        return true;
      }
    }
    return false;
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
}
