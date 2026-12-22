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

package com.netflix.spinnaker.gate.security.iap;

import com.netflix.spinnaker.gate.services.AuthenticationService;
import java.util.List;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;

/**
 * Turns the verified IAP JWT into the Gate user named by its {@code email} claim, and logs that
 * user in to Fiat.
 */
class IapJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

  private final AuthenticationService authenticationService;

  IapJwtAuthenticationConverter(AuthenticationService authenticationService) {
    this.authenticationService = authenticationService;
  }

  @Override
  public AbstractAuthenticationToken convert(Jwt jwt) {
    String email = jwt.getClaimAsString("email");
    if (email == null || email.isBlank()) {
      throw new BadCredentialsException("JWT payload is missing user email (email)");
    }

    // IAP sends the header on every request, and the session keeps the user in between. Log in to
    // Fiat once per session instead of once per request. Service accounts are already logged in.
    if (!isAuthenticated(email) && !authenticationService.isServiceAccount(email)) {
      authenticationService.login("iap", email);
    }

    // Not a JwtAuthenticationToken: that is @Transient and never saved to the session.
    return new PreAuthenticatedAuthenticationToken(
        new User(email, "", List.of()),
        null /* credentials */,
        // Need to set authorities list even if empty to get a valid authentication.
        List.of());
  }

  private static boolean isAuthenticated(String email) {
    Authentication current = SecurityContextHolder.getContext().getAuthentication();
    return current != null && current.isAuthenticated() && email.equals(current.getName());
  }
}
