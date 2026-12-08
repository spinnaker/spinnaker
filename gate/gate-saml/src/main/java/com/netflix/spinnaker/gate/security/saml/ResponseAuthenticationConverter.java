/*
 * Copyright 2023 Apple, Inc.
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
 *
 */

package com.netflix.spinnaker.gate.security.saml;

import com.netflix.spinnaker.gate.security.AllowedAccountsSupport;
import com.netflix.spinnaker.gate.security.UserProfileMapping;
import com.netflix.spinnaker.gate.services.AuthenticationService;
import com.netflix.spinnaker.security.SpinnakerAuthorities;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.ObjectFactory;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.saml2.provider.service.authentication.OpenSaml5AuthenticationProvider;
import org.springframework.security.saml2.provider.service.authentication.OpenSaml5AuthenticationProvider.ResponseToken;
import org.springframework.security.saml2.provider.service.authentication.Saml2AuthenticatedPrincipal;
import org.springframework.security.saml2.provider.service.authentication.Saml2Authentication;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.util.CollectionUtils;

/**
 * Handles conversion of an authenticated SAML user into a Spring principal and populating Fiat. The
 * principal's attributes carry the user's email and name under the standard claim names, as mapped
 * by {@link SecuritySamlProperties.UserAttributeMapping}.
 */
@Log4j2
@RequiredArgsConstructor
public class ResponseAuthenticationConverter
    implements Converter<ResponseToken, PreAuthenticatedAuthenticationToken> {
  private final SecuritySamlProperties properties;
  private final ObjectFactory<UserIdentifierExtractor> userIdentifierExtractorFactory;
  private final ObjectFactory<UserRolesExtractor> userRolesExtractorFactory;
  private final ObjectFactory<AuthenticationService> authenticationServiceFactory;
  private final ObjectFactory<AllowedAccountsSupport> allowedAccountsSupportFactory;

  @Override
  public PreAuthenticatedAuthenticationToken convert(ResponseToken source) {
    UserIdentifierExtractor userIdentifierExtractor = userIdentifierExtractorFactory.getObject();
    UserRolesExtractor userRolesExtractor = userRolesExtractorFactory.getObject();
    AuthenticationService authenticationService = authenticationServiceFactory.getObject();
    AllowedAccountsSupport allowedAccountsSupport = allowedAccountsSupportFactory.getObject();
    log.debug("Decoding SAML response: {}", source.getToken());

    Saml2Authentication authentication = convertToken(source);
    Saml2AuthenticatedPrincipal principal =
        (Saml2AuthenticatedPrincipal) authentication.getPrincipal();
    String principalName = principal.getName();
    var userAttributeMapping = properties.getUserAttributeMapping();
    Map<String, Object> profile =
        userAttributeMapping.standardClaims(name -> principal.getFirstAttribute(name));
    // The email attribute is optional: identify the user by the SAML name when it is missing.
    String email = (String) profile.computeIfAbsent(UserProfileMapping.EMAIL, k -> principalName);
    String userid = userIdentifierExtractor.fromPrincipal(principal);

    Set<String> roles = userRolesExtractor.getRoles(principal);

    if (!CollectionUtils.isEmpty(properties.getRequiredRoles())) {
      var requiredRoles = Set.copyOf(properties.getRequiredRoles());
      // check for at least one common role in both sets
      if (Collections.disjoint(roles, requiredRoles)) {
        throw new BadCredentialsException(
            String.format("User %s is not in any required role from %s", email, requiredRoles));
      }
    }

    Set<GrantedAuthority> authorities = new LinkedHashSet<>();
    authenticationService.loginWithRoles("saml", userid, roles);
    authorities.addAll(authenticationService.resolveAuthorities(userid));
    authorities.addAll(
        SpinnakerAuthorities.forRolesAndAccounts(
            roles, allowedAccountsSupport.filterAllowedAccounts(userid, roles)));
    return new PreAuthenticatedAuthenticationToken(
        new DefaultOAuth2AuthenticatedPrincipal(userid, profile, authorities),
        principal,
        authorities);
  }

  private static final Converter<ResponseToken, Saml2Authentication> DEFAULT_CONVERTER =
      OpenSaml5AuthenticationProvider.createDefaultResponseAuthenticationConverter();

  // Overridable so tests can supply the SAML authentication without a real response.
  Saml2Authentication convertToken(ResponseToken token) {
    Saml2Authentication authentication = DEFAULT_CONVERTER.convert(token);
    if (authentication == null) {
      throw new IllegalArgumentException("Response token could not be converted");
    }
    return authentication;
  }
}
