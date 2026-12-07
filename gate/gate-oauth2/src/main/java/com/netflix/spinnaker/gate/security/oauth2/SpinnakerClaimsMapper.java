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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.gate.security.oauth2.provider.SpinnakerProviderTokenServices;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Component;

/**
 * Maps the claims (attributes) an identity provider returned for a user onto what Spinnaker needs:
 * the username, the roles, the standard profile claims, and the decision whether the user is
 * allowed in at all ({@code user-info-requirements} and the optional provider-specific check, such
 * as a GitHub organization).
 *
 * <p>This class has no knowledge of Fiat or Spring Security principals; it only turns claims into
 * values or rejects them.
 */
@Component
@Slf4j
public class SpinnakerClaimsMapper {

  private final OAuth2SsoConfig.UserInfoMapping userInfoMapping;

  private final OAuth2SsoConfig.UserInfoRequirements userInfoRequirements;

  private final SpinnakerProviderTokenServices providerTokenServices;

  @Autowired
  public SpinnakerClaimsMapper(
      OAuth2SsoConfig.UserInfoMapping userInfoMapping,
      OAuth2SsoConfig.UserInfoRequirements userInfoRequirements,
      Optional<SpinnakerProviderTokenServices> providerTokenServices) {
    this.userInfoMapping = userInfoMapping;
    this.userInfoRequirements = userInfoRequirements;
    this.providerTokenServices = providerTokenServices.orElse(null);
  }

  /** The username and roles resolved from a user's claims. */
  public record ResolvedUserInfo(String username, List<String> roles) {}

  /** The name of the claim that holds the username. */
  String usernameAttribute() {
    return userInfoMapping.getUsername();
  }

  /** The value of the claim that identifies a service account, or null when it is absent. */
  String serviceAccountEmail(Map<String, Object> details) {
    return (String) details.get(userInfoMapping.getServiceAccountEmail());
  }

  /** The configured profile claims, exposed under their standard OIDC names. */
  Map<String, Object> standardClaims(Map<String, Object> details) {
    return userInfoMapping.standardClaims(details::get);
  }

  /**
   * Rejects users that do not satisfy {@code user-info-requirements} or the provider specific
   * requirements.
   *
   * @param details the claims returned by the provider
   * @param accessToken the access token the claims were obtained with, for provider checks
   * @throws BadCredentialsException if a requirement is not met
   */
  void validateRequirements(Map<String, Object> details, String accessToken) {
    if (!hasAllUserInfoRequirements(details)) {
      throw new BadCredentialsException("User's info does not have all required fields.");
    }
    if (providerTokenServices != null
        && !providerTokenServices.hasAllProviderRequirements(accessToken, details)) {
      throw new BadCredentialsException("User's provider info does not have all required fields.");
    }
  }

  /**
   * Resolves the username and roles from the claims.
   *
   * @throws BadCredentialsException if there is no username claim value
   */
  ResolvedUserInfo resolve(Map<String, Object> details) {
    final String username = Objects.toString(details.get(userInfoMapping.getUsername()), null);
    if (username == null || username.isBlank()) {
      throw new BadCredentialsException(
          "User's info does not have a value for the username attribute '"
              + userInfoMapping.getUsername()
              + "'.");
    }
    List<String> roles = Optional.ofNullable(getRoles(details)).orElse(Collections.emptyList());
    return new ResolvedUserInfo(username, roles);
  }

  private static boolean valueMatchesConstraint(Object value, String requiredVal) {
    if (value == null) {
      return false;
    }

    if (isRegexExpression(requiredVal)) {
      return String.valueOf(value).matches(mutateRegexPattern(requiredVal));
    }

    return value.equals(requiredVal);
  }

  boolean hasAllUserInfoRequirements(Map<String, Object> details) {
    if (userInfoRequirements == null || userInfoRequirements.isEmpty()) {
      return true;
    }

    Map<String, String> invalidFields =
        userInfoRequirements.entrySet().stream()
            .filter(
                entry -> {
                  String reqKey = entry.getKey();
                  String reqVal = entry.getValue();
                  Object value = details.get(reqKey);

                  if (value instanceof Collection<?> collection) {
                    return collection.stream()
                        .noneMatch(item -> valueMatchesConstraint(item, reqVal));
                  }
                  return !valueMatchesConstraint(value, reqVal);
                })
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

    if (!invalidFields.isEmpty() && log.isDebugEnabled()) {
      log.debug(
          "Invalid userInfo response: "
              + invalidFields.entrySet().stream()
                  .map(
                      entry ->
                          "got "
                              + entry.getKey()
                              + "="
                              + details.get(entry.getKey())
                              + ", wanted "
                              + entry.getValue())
                  .collect(Collectors.joining(", ")));
    }

    return invalidFields.isEmpty();
  }

  private static boolean isRegexExpression(String val) {
    if (val.startsWith("/") && val.endsWith("/")) {
      try {
        Pattern.compile(val);
        return true;
      } catch (PatternSyntaxException ignored) {
        return false;
      }
    }

    return false;
  }

  private static String mutateRegexPattern(String val) {
    // "/expr/" -> "expr"
    return val.substring(1, val.length() - 1);
  }

  List<String> getRoles(Map<String, Object> details) {
    if (userInfoMapping == null || userInfoMapping.getRoles() == null) {
      return List.of();
    }

    Object roles = Optional.ofNullable(details.get(userInfoMapping.getRoles())).orElse(List.of());
    if (roles instanceof Collection<?> collection) {
      // Some providers (Azure AD) return roles in this format: ["[\"role-1\", \"role-2\"]"]
      if (!collection.isEmpty()
          && collection.iterator().next() instanceof String firstRole
          && firstRole.startsWith("[")) {
        return parseJsonRoles(firstRole);
      }
      return collection.stream().map(Object::toString).collect(Collectors.toList());
    }

    if (roles instanceof String roleString) {
      if (roleString.trim().isEmpty()) {
        return new ArrayList<>();
      }

      return Arrays.asList(roleString.split("[, ]+"));
    }
    log.warn("unsupported roles value in details, type: {}, value: {}", roles.getClass(), roles);
    return List.of();
  }

  private List<String> parseJsonRoles(String jsonString) {
    ObjectMapper objectMapper = new ObjectMapper();
    try {
      return objectMapper.readValue(jsonString, List.class);
    } catch (JsonProcessingException e) {
      log.warn("Failed to parse JSON roles: {}", jsonString, e);
      return List.of();
    }
  }
}
