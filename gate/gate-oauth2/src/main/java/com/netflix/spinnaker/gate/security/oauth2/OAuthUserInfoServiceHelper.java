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

import static net.logstash.logback.argument.StructuredArguments.entries;

import com.netflix.spinnaker.gate.security.AllowedAccountsSupport;
import com.netflix.spinnaker.gate.services.AuthenticationService;
import com.netflix.spinnaker.kork.annotations.VisibleForTesting;
import com.netflix.spinnaker.security.SpinnakerAuthorities;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.oidc.OidcUserInfo;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Component;

/**
 * A helper class to handle common user loading logic for both OAuth2 and OIDC authentication. This
 * class extracts shared code to avoid duplication in OAuth2 and OIDC user loading processes.
 */
@Component
@Slf4j
public class OAuthUserInfoServiceHelper {

  private final SpinnakerClaimsMapper claimsMapper;

  private final AuthenticationService authenticationService;

  private final AllowedAccountsSupport allowedAccountsSupport;

  @Autowired
  public OAuthUserInfoServiceHelper(
      SpinnakerClaimsMapper claimsMapper,
      AuthenticationService authenticationService,
      AllowedAccountsSupport allowedAccountsSupport) {
    this.claimsMapper = claimsMapper;
    this.authenticationService = authenticationService;
    this.allowedAccountsSupport = allowedAccountsSupport;
  }

  /**
   * Builds the {@link OAuth2User} that backs the authentication from the given provider {@link
   * OAuth2User} and its {@link OAuth2UserRequest}.
   *
   * <p>The username is read from the attribute configured in {@link
   * OAuth2SsoConfig.UserInfoMapping}. Roles and the accounts those roles allow are granted as
   * authorities. The method also validates user info requirements and triggers a login in Fiat to
   * establish authorization context.
   *
   * @param oAuth2User the raw user object returned by the OAuth2 provider
   * @param userRequest the associated user request, including access token and client registration
   * @return an {@link OAuth2User} named after the username attribute, with roles and allowed
   *     accounts as authorities
   * @throws org.springframework.security.authentication.BadCredentialsException if the user's
   *     attributes do not meet required constraints
   */
  OAuth2User toOAuth2User(OAuth2User oAuth2User, OAuth2UserRequest userRequest) {
    Map<String, Object> details = oAuth2User.getAttributes();

    SpinnakerClaimsMapper.ResolvedUserInfo userInfo = getUserInfo(details, userRequest);

    Map<String, Object> attributes = new LinkedHashMap<>(details);
    attributes.putAll(claimsMapper.standardClaims(details));

    return new DefaultOAuth2User(
        authorities(oAuth2User.getAuthorities(), userInfo),
        attributes,
        claimsMapper.usernameAttribute());
  }

  /**
   * Builds the {@link OidcUser} that backs the authentication from the given provider {@link
   * OidcUser} and its {@link OAuth2UserRequest}. Unlike {@link #toOAuth2User}, this preserves the
   * OIDC-specific {@link org.springframework.security.oauth2.core.oidc.OidcIdToken} and {@link
   * org.springframework.security.oauth2.core.oidc.OidcUserInfo}.
   *
   * @param oidcUser the raw user object returned by the OIDC provider, including ID token and user
   *     info claims
   * @param userRequest the associated user request, including access token and client registration
   * @return an {@link OidcUser} named after the username claim, with roles and allowed accounts as
   *     authorities
   * @throws org.springframework.security.authentication.BadCredentialsException if the user's
   *     claims do not meet required constraints
   */
  OidcUser toOidcUser(OidcUser oidcUser, OAuth2UserRequest userRequest) {
    SpinnakerClaimsMapper.ResolvedUserInfo userInfo =
        getUserInfo(oidcUser.getAttributes(), userRequest);

    Map<String, Object> profile = claimsMapper.standardClaims(oidcUser.getAttributes());
    OidcUserInfo oidcUserInfo = oidcUser.getUserInfo();
    if (!profile.isEmpty()) {
      Map<String, Object> claims = new LinkedHashMap<>();
      if (oidcUserInfo != null) {
        claims.putAll(oidcUserInfo.getClaims());
      }
      claims.putAll(profile);
      oidcUserInfo = new OidcUserInfo(claims);
    }

    return new DefaultOidcUser(
        authorities(oidcUser.getAuthorities(), userInfo),
        oidcUser.getIdToken(),
        oidcUserInfo,
        claimsMapper.usernameAttribute());
  }

  private Collection<GrantedAuthority> authorities(
      Collection<? extends GrantedAuthority> providerAuthorities,
      SpinnakerClaimsMapper.ResolvedUserInfo userInfo) {
    Set<GrantedAuthority> authorities = new LinkedHashSet<>(providerAuthorities);
    authorities.addAll(
        SpinnakerAuthorities.forRolesAndAccounts(
            userInfo.roles(),
            allowedAccountsSupport.filterAllowedAccounts(userInfo.username(), userInfo.roles())));
    return authorities;
  }

  /** Handles validation, login, and metric tracking for a given OAuth2/OIDC user. */
  @VisibleForTesting
  SpinnakerClaimsMapper.ResolvedUserInfo getUserInfo(
      Map<String, Object> details, OAuth2UserRequest userRequest) {
    if (log.isDebugEnabled()) {
      log.debug("UserInfo details: " + entries(details));
    }

    boolean isServiceAccount = isServiceAccount(details);

    if (!isServiceAccount) {
      claimsMapper.validateRequirements(details, userRequest.getAccessToken().getTokenValue());
    }

    SpinnakerClaimsMapper.ResolvedUserInfo userInfo = claimsMapper.resolve(details);
    // Service accounts are already logged in.
    if (!isServiceAccount) {
      authenticationService.loginWithRolesIfPresent(
          "oauth2", userInfo.username(), userInfo.roles());
    }

    return userInfo;
  }

  boolean isServiceAccount(Map<String, Object> details) {
    return authenticationService.isServiceAccount(claimsMapper.serviceAccountEmail(details));
  }
}
