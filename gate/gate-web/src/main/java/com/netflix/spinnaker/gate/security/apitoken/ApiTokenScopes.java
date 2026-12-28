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
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import org.springframework.web.util.pattern.PatternParseException;

/**
 * The operator-defined scopes from {@link ApiTokenProperties#getScopes()}, validated and compiled
 * once at startup. Invalid configuration throws {@link IllegalStateException} so Gate fails to
 * start rather than enforcing a rule it misread.
 *
 * <p>A rule path is a sequence of literal segments and {@code {variable}} segments, each variable
 * matching exactly one non-empty path segment. Literals are written decoded and may contain spaces,
 * as pipeline names can. Matching is exact and case-sensitive: no optional trailing slash, so
 * {@code /a} and {@code /a/} are separate rules. Wildcards ({@code *}, {@code **}, {@code {*var}}),
 * {@code ?}, regex variables, partial-segment variables, dot segments and empty segments are
 * rejected, as is any rule that could match {@code /auth/apiTokens} or a path beneath it.
 */
public class ApiTokenScopes {

  private static final Pattern SCOPE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
  private static final Pattern VARIABLE_SEGMENT = Pattern.compile("\\{[A-Za-z][A-Za-z0-9_]*}");
  private static final Pattern LITERAL_SEGMENT =
      Pattern.compile("[A-Za-z0-9._~-]+( +[A-Za-z0-9._~-]+)*");
  private static final List<String> TOKEN_MANAGEMENT_SEGMENTS = List.of("auth", "apitokens");

  private final Map<String, Scope> scopes;

  public ApiTokenScopes(Map<String, ScopeDefinition> definitions) {
    PathPatternParser parser = new PathPatternParser();
    parser.setCaseSensitive(true);

    List<String> errors = new ArrayList<>();
    Map<String, Scope> compiled = new LinkedHashMap<>();
    if (definitions != null) {
      definitions.forEach(
          (name, definition) -> compile(name, definition, parser, errors, compiled));
    }
    if (!errors.isEmpty()) {
      throw new IllegalStateException(
          "Invalid api-tokens.scopes configuration:\n  " + String.join("\n  ", errors));
    }
    this.scopes = Collections.unmodifiableMap(compiled);
  }

  public Optional<Scope> find(String name) {
    return Optional.ofNullable(name).map(scopes::get);
  }

  /** Configured scopes, in configuration order. */
  public Collection<Scope> all() {
    return scopes.values();
  }

  private void compile(
      String name,
      ScopeDefinition definition,
      PathPatternParser parser,
      List<String> errors,
      Map<String, Scope> compiled) {
    if (name == null || !SCOPE_NAME.matcher(name).matches()) {
      errors.add("scope name '" + name + "' must match " + SCOPE_NAME.pattern());
      return;
    }
    if (definition == null || definition.getAllow() == null || definition.getAllow().isEmpty()) {
      errors.add("scope '" + name + "' must have at least one allow rule");
      return;
    }

    List<Rule> rules = new ArrayList<>();
    int errorsBefore = errors.size();
    for (int i = 0; i < definition.getAllow().size(); i++) {
      String where = "scope '" + name + "' allow[" + i + "]";
      ScopeRule rule = definition.getAllow().get(i);
      if (rule == null) {
        errors.add(where + " is empty");
        continue;
      }
      HttpMethod method = parseMethod(rule.getMethod());
      if (method == null) {
        errors.add(where + " has invalid method '" + rule.getMethod() + "'");
      }
      String pathError = validatePath(rule.getPath());
      if (pathError != null) {
        errors.add(where + " path '" + rule.getPath() + "' " + pathError);
        continue;
      }
      PathPattern pattern;
      try {
        pattern = parser.parse(rule.getPath());
      } catch (PatternParseException e) {
        errors.add(where + " path '" + rule.getPath() + "' is invalid: " + e.getMessage());
        continue;
      }
      if (method != null) {
        rules.add(new Rule(method, pattern));
      }
    }
    if (errors.size() == errorsBefore) {
      String description = definition.getDescription() == null ? "" : definition.getDescription();
      compiled.put(name, new Scope(name, description, List.copyOf(rules)));
    }
  }

  private static HttpMethod parseMethod(String method) {
    if (method == null || method.isBlank() || !method.equals(method.trim())) {
      return null;
    }
    // HttpMethod.valueOf accepts any token in current Spring, including methods this config
    // rejects. Only the standard methods are valid here.
    String normalized = method.toUpperCase(Locale.ROOT);
    for (HttpMethod candidate : HttpMethod.values()) {
      if (candidate.name().equals(normalized)) {
        return candidate;
      }
    }
    return null;
  }

  /** Returns a reason the path is unacceptable, or {@code null} if it is valid. */
  static String validatePath(String path) {
    if (path == null || path.isEmpty()) {
      return "is required";
    }
    if (path.contains("*")) {
      return "must not contain wildcards";
    }
    if (!path.startsWith("/")) {
      return "must start with '/'";
    }
    String[] segments = path.substring(1).split("/", -1);
    for (int i = 0; i < segments.length; i++) {
      String segment = segments[i];
      boolean trailingSlash = i == segments.length - 1 && i > 0 && segment.isEmpty();
      if (trailingSlash) {
        continue;
      }
      if (segment.isEmpty()) {
        return "must not contain empty segments";
      }
      if (segment.equals(".") || segment.equals("..")) {
        return "must not contain dot segments";
      }
      if (!VARIABLE_SEGMENT.matcher(segment).matches()
          && !LITERAL_SEGMENT.matcher(segment).matches()) {
        return "segment '"
            + segment
            + "' must be a literal of "
            + LITERAL_SEGMENT.pattern()
            + " or a whole-segment {variable}";
      }
    }
    if (coversTokenManagement(segments)) {
      return "must not cover /auth/apiTokens";
    }
    return null;
  }

  /**
   * A rule reaches token management if its first two segments can match {@code auth} and {@code
   * apiTokens}, either literally (compared case-insensitively, to stay conservative) or through a
   * variable.
   */
  private static boolean coversTokenManagement(String[] segments) {
    if (segments.length < TOKEN_MANAGEMENT_SEGMENTS.size()) {
      return false;
    }
    for (int i = 0; i < TOKEN_MANAGEMENT_SEGMENTS.size(); i++) {
      String segment = segments[i];
      boolean matches =
          VARIABLE_SEGMENT.matcher(segment).matches()
              || segment.toLowerCase(Locale.ROOT).equals(TOKEN_MANAGEMENT_SEGMENTS.get(i));
      if (!matches) {
        return false;
      }
    }
    return true;
  }

  public record Scope(String name, String description, List<Rule> rules) {

    /**
     * @param method the request's HTTP method
     * @param rawPath the request path within the servlet context, still percent-encoded
     */
    public boolean allows(String method, String rawPath) {
      PathContainer path = PathContainer.parsePath(rawPath);
      return rules.stream().anyMatch(rule -> rule.matches(method, path));
    }
  }

  public record Rule(HttpMethod method, PathPattern pattern) {

    boolean matches(String requestMethod, PathContainer path) {
      return method.matches(requestMethod) && pattern.matches(path);
    }
  }
}
