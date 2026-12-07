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

import java.time.Instant;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * Validates a bearer token that is not a JWT for this Gate by presenting it to the provider's
 * user-info endpoint, which is how personal access tokens and other opaque tokens are accepted. The
 * returned claims are mapped to a Spinnaker user like for an interactive login.
 */
@Slf4j
class UserInfoTokenIntrospector implements OpaqueTokenIntrospector {

  private final OAuthUserInfoServiceHelper userInfoServiceHelper;
  private final ClientRegistration clientRegistration;
  private final RestTemplate restTemplate;
  private final String userInfoUri;

  UserInfoTokenIntrospector(
      OAuthUserInfoServiceHelper userInfoServiceHelper,
      ClientRegistration clientRegistration,
      RestTemplate restTemplate) {
    this.userInfoServiceHelper = userInfoServiceHelper;
    this.clientRegistration = clientRegistration;
    this.restTemplate = restTemplate;
    this.userInfoUri = clientRegistration.getProviderDetails().getUserInfoEndpoint().getUri();
    if (userInfoUri == null || userInfoUri.isEmpty()) {
      throw new IllegalArgumentException(
          "No user-info-uri configured for registrationId: "
              + clientRegistration.getRegistrationId());
    }
  }

  @Override
  public OAuth2AuthenticatedPrincipal introspect(String token) {
    Map<String, Object> attributes = fetchUserInfo(token);
    if (attributes == null || attributes.isEmpty()) {
      throw new BadOpaqueTokenException("The user-info endpoint returned no user");
    }
    OAuth2AccessToken accessToken =
        new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, token, Instant.now(), null);
    return userInfoServiceHelper.toOAuth2User(
        new SimpleOAuth2User(attributes),
        new ExternalOAuth2UserRequest(clientRegistration, accessToken));
  }

  private Map<String, Object> fetchUserInfo(String token) {
    try {
      HttpHeaders headers = new HttpHeaders();
      headers.setBearerAuth(token);
      return restTemplate
          .exchange(
              userInfoUri,
              HttpMethod.GET,
              new HttpEntity<Void>(headers),
              new ParameterizedTypeReference<Map<String, Object>>() {})
          .getBody();
    } catch (RestClientException e) {
      log.warn("Failed to fetch user info from {}", userInfoUri, e);
      throw new BadOpaqueTokenException("Failed to fetch user info", e);
    }
  }
}
