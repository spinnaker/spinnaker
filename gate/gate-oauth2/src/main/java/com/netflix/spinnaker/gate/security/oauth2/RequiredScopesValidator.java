/*
 * Copyright 2026 Spinnaker.io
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

import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Requires every configured scope in a JWT's {@code scp} (Microsoft Entra) or {@code scope} claim.
 * Registered as a bean, Spring Boot adds it to the validators of its {@code JwtDecoder}.
 */
public final class RequiredScopesValidator implements OAuth2TokenValidator<Jwt> {

  private final List<String> requiredScopes;

  public RequiredScopesValidator(List<String> requiredScopes) {
    this.requiredScopes = List.copyOf(requiredScopes);
  }

  @Override
  public OAuth2TokenValidatorResult validate(Jwt token) {
    if (grantedScopes(token).containsAll(requiredScopes)) {
      return OAuth2TokenValidatorResult.success();
    }
    return OAuth2TokenValidatorResult.failure(
        new OAuth2Error(
            OAuth2ErrorCodes.INVALID_TOKEN,
            "The token doesn't have all required scopes " + requiredScopes,
            null));
  }

  private static Set<String> grantedScopes(Jwt token) {
    Object claim = token.getClaims().get("scp");
    if (claim == null) {
      claim = token.getClaims().get("scope");
    }
    Set<String> scopes = new HashSet<>();
    if (claim instanceof String value) {
      scopes.addAll(Arrays.asList(value.trim().split("\\s+")));
    } else if (claim instanceof Collection<?> values) {
      values.forEach(value -> scopes.add(String.valueOf(value)));
    }
    return scopes;
  }
}
