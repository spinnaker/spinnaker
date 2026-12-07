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

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Turns a validated JWT into Gate's authentication, the same {@link OAuth2AuthenticationToken} an
 * interactive login produces: the claims are mapped to a username and roles the same way as for an
 * interactive login, and Fiat is logged in.
 *
 * <p>A JWT that has no value for the configured username claim, or that fails {@code
 * user-info-requirements}, is rejected with a {@link
 * org.springframework.security.authentication.BadCredentialsException} before any Fiat login.
 */
class SpinnakerJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

  private final OAuthUserInfoServiceHelper userInfoServiceHelper;
  private final ClientRegistration clientRegistration;

  SpinnakerJwtAuthenticationConverter(
      OAuthUserInfoServiceHelper userInfoServiceHelper, ClientRegistration clientRegistration) {
    this.userInfoServiceHelper = userInfoServiceHelper;
    this.clientRegistration = clientRegistration;
  }

  @Override
  public AbstractAuthenticationToken convert(Jwt jwt) {
    OAuth2AccessToken accessToken =
        new OAuth2AccessToken(
            OAuth2AccessToken.TokenType.BEARER,
            jwt.getTokenValue(),
            jwt.getIssuedAt(),
            jwt.getExpiresAt());
    OAuth2User user =
        userInfoServiceHelper.toOAuth2User(
            new SimpleOAuth2User(jwt.getClaims()),
            new ExternalOAuth2UserRequest(clientRegistration, accessToken));
    // Not a BearerTokenAuthentication: that is @Transient, which Spring Security never saves to the
    // session, and a bearer client is meant to get one.
    return new OAuth2AuthenticationToken(
        user, user.getAuthorities(), clientRegistration.getRegistrationId());
  }
}
