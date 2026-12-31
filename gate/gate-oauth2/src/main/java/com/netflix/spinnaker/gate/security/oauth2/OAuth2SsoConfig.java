/*
 * Copyright 2025 OpsMx, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License")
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

import com.netflix.spinnaker.gate.config.AuthConfig;
import com.netflix.spinnaker.gate.config.BearerTokenSessions;
import com.netflix.spinnaker.gate.config.PermissionRevokingLogoutSuccessHandler;
import com.netflix.spinnaker.gate.security.LogoutRedirectPolicy;
import com.netflix.spinnaker.gate.security.SpinnakerAuthConfig;
import com.netflix.spinnaker.gate.security.UserProfileMapping;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoderInitializationException;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.authentication.OpaqueTokenAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

@Slf4j
@Configuration
@EnableWebSecurity
@SpinnakerAuthConfig
@Conditional(OAuthConfigEnabled.class)
@EnableConfigurationProperties(BearerTokenProperties.class)
public class OAuth2SsoConfig {

  @Autowired private AuthConfig authConfig;
  @Autowired private SpinnakerOAuth2UserInfoService customOAuth2UserService;
  @Autowired private SpinnakerOIDCUserInfoService oidcUserInfoService;
  @Autowired private ClientRegistrationRepository clientRegistrationRepository;
  @Autowired private OAuthUserInfoServiceHelper userInfoServiceHelper;
  @Autowired private BearerTokenProperties bearerTokenProperties;

  @Autowired
  private OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> tokenResponseClient;

  /**
   * The decoder Spring Boot builds from {@code spring.security.oauth2.resourceserver.jwt.*}. It is
   * absent unless one of those keys, such as {@code issuer-uri} or {@code jwk-set-uri}, is set.
   */
  @Autowired private ObjectProvider<JwtDecoder> jwtDecoder;

  /** Adds the {@code security.oauth2.resource-server.required-scopes} check to Boot's decoder. */
  @Bean
  OAuth2TokenValidator<Jwt> requiredScopesValidator() {
    return new RequiredScopesValidator(bearerTokenProperties.getRequiredScopes());
  }

  @Bean
  LogoutRedirectPolicy oidcLogoutRedirectPolicy() {
    return authentication -> {
      if (!(authentication instanceof OAuth2AuthenticationToken token)
          || !(token.getPrincipal() instanceof OidcUser)) {
        return false;
      }
      ClientRegistration registration =
          clientRegistrationRepository.findByRegistrationId(
              token.getAuthorizedClientRegistrationId());
      if (registration == null) {
        return false;
      }
      Object endpoint =
          registration.getProviderDetails().getConfigurationMetadata().get("end_session_endpoint");
      return endpoint != null && !endpoint.toString().isBlank();
    };
  }

  @Bean
  // ManagedDeliverySchemaEndpointConfiguration#schemaSecurityFilterChain should go first
  @Order(3)
  SecurityFilterChain securityFilterChain(
      HttpSecurity httpSecurity,
      PermissionRevokingLogoutSuccessHandler permissions,
      LogoutRedirectPolicy logoutRedirectPolicy,
      @Value("${services.deck.base-url:}") String deckBaseUrl)
      throws Exception {
    authConfig.configure(httpSecurity);
    String registrationId = getFirstRegistrationId();
    HttpSessionRequestCache requestCache = new HttpSessionRequestCache();
    requestCache.setMatchingRequestParameterName(null);

    var oidcLogout = new OidcClientInitiatedLogoutSuccessHandler(clientRegistrationRepository);
    oidcLogout.setDefaultTargetUrl(PermissionRevokingLogoutSuccessHandler.LOGGED_OUT_URL);
    if (!deckBaseUrl.isBlank()) {
      oidcLogout.setPostLogoutRedirectUri(deckBaseUrl);
    }

    httpSecurity
        .logout(
            logout ->
                logout.logoutSuccessHandler(
                    (request, response, authentication) -> {
                      if (!logoutRedirectPolicy.requiresRedirect(authentication)) {
                        permissions.onLogoutSuccess(request, response, authentication);
                        return;
                      }
                      try {
                        permissions.revokePermissions(authentication);
                      } catch (RuntimeException e) {
                        // The local session is already gone. Still terminate the provider session.
                        log.warn("Failed to revoke Fiat permissions during OIDC logout", e);
                      }
                      oidcLogout.onLogoutSuccess(request, response, authentication);
                    }))
        .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
        .requestCache(cache -> cache.requestCache(requestCache))
        .oauth2Login(
            oauth2 -> {
              // Redirect /login directly to the OAuth2 provider instead of showing the
              // default login page.  This restores the behavior of the legacy
              // @EnableOAuth2Sso stack where /login issued a 302 to the authorization
              // endpoint.
              if (registrationId != null) {
                oauth2.loginPage(
                    OAuth2AuthorizationRequestRedirectFilter.DEFAULT_AUTHORIZATION_REQUEST_BASE_URI
                        + "/"
                        + registrationId);
              }
              oauth2
                  .failureHandler(
                      (request, response, exception) -> {
                        String reason =
                            exception instanceof BadCredentialsException ? "denied" : "error";
                        response.sendRedirect(
                            request.getContextPath() + "/auth/denied?reason=" + reason);
                      })
                  .userInfoEndpoint(
                      userInfo ->
                          userInfo
                              .userService(customOAuth2UserService)
                              .oidcUserService(oidcUserInfoService))
                  // Using same token response client that get sets by default this is to allows
                  // injection of a mock or test implementation
                  // for unit/integration tests, so we don't need to call GitHub (or any real
                  // OAuth2 provider)
                  .tokenEndpoint(token -> token.accessTokenResponseClient(tokenResponseClient));
            });
    if (registrationId != null) {
      AuthenticationManager bearerTokenAuthenticationManager =
          bearerTokenAuthenticationManager(
              ((InMemoryClientRegistrationRepository) clientRegistrationRepository)
                  .findByRegistrationId(registrationId));
      BearerTokenSessions.oauth2ResourceServer(
          httpSecurity,
          resourceServer ->
              resourceServer
                  .bearerTokenResolver(
                      ignoringBearerTokenOfAuthenticatedSession(new DefaultBearerTokenResolver()))
                  .authenticationManagerResolver(request -> bearerTokenAuthenticationManager));
      httpSecurity.addFilterAfter(
          new AuthenticatedLoginRedirectFilter(), BearerTokenAuthenticationFilter.class);
    }

    return httpSecurity.build();
  }

  /**
   * A request that already carries an authenticated session is not authenticated again from its
   * bearer token, which would repeat the user-info call or the Fiat login on every request of a
   * client that keeps both its session cookie and its token.
   */
  private static BearerTokenResolver ignoringBearerTokenOfAuthenticatedSession(
      BearerTokenResolver delegate) {
    return request -> {
      Authentication current = SecurityContextHolder.getContext().getAuthentication();
      boolean authenticated =
          current != null
              && current.isAuthenticated()
              && !(current instanceof AnonymousAuthenticationToken);
      return authenticated ? null : delegate.resolve(request);
    };
  }

  /**
   * Authenticates a bearer token as a JWT for this Gate when a decoder is configured, and as an
   * opaque token at the user-info endpoint otherwise or as the fallback. {@link ProviderManager}
   * tries the next provider when one rejects the token.
   */
  private AuthenticationManager bearerTokenAuthenticationManager(ClientRegistration registration) {
    List<AuthenticationProvider> providers = new ArrayList<>();
    JwtDecoder decoder = jwtDecoder.getIfAvailable();
    if (decoder != null) {
      JwtAuthenticationProvider jwtProvider =
          new JwtAuthenticationProvider(withInitializationFailureAsJwtException(decoder));
      jwtProvider.setJwtAuthenticationConverter(
          new SpinnakerJwtAuthenticationConverter(userInfoServiceHelper, registration));
      providers.add(jwtProvider);
      log.info(
          "Bearer tokens are validated as JWTs (user-info fallback: {})",
          bearerTokenProperties.isUserInfoFallback());
    }
    if (decoder == null || bearerTokenProperties.isUserInfoFallback()) {
      OpaqueTokenAuthenticationProvider opaqueProvider =
          new OpaqueTokenAuthenticationProvider(
              new UserInfoTokenIntrospector(
                  userInfoServiceHelper, registration, createRestTemplateWithTimeouts()));
      // The default BearerTokenAuthentication is @Transient and never saved to the session.
      opaqueProvider.setAuthenticationConverter(
          (token, principal) ->
              new OAuth2AuthenticationToken(
                  (OAuth2User) principal,
                  principal.getAuthorities(),
                  registration.getRegistrationId()));
      providers.add(opaqueProvider);
    }
    return new ProviderManager(providers);
  }

  /**
   * A decoder that can't be built, typically because issuer discovery failed, throws a
   * RuntimeException that would escape as a 500. Report it as a rejected token instead, so that the
   * user-info fallback still serves opaque tokens while discovery is failing.
   */
  private static JwtDecoder withInitializationFailureAsJwtException(JwtDecoder decoder) {
    return token -> {
      try {
        return decoder.decode(token);
      } catch (JwtDecoderInitializationException e) {
        throw new JwtException("The JWT decoder could not be initialized: " + e.getMessage(), e);
      }
    };
  }

  private RestTemplate createRestTemplateWithTimeouts() {
    return new RestTemplateBuilder()
        .connectTimeout(Duration.ofMillis(bearerTokenProperties.getConnectTimeoutMs()))
        .readTimeout(Duration.ofMillis(bearerTokenProperties.getReadTimeoutMs()))
        .build();
  }

  private String getFirstRegistrationId() {
    if (clientRegistrationRepository instanceof InMemoryClientRegistrationRepository inMemoryRepo) {
      return inMemoryRepo.iterator().next().getRegistrationId();
    }
    log.warn(
        "ClientRegistrationRepository is not an InMemoryClientRegistrationRepository (found: {}). "
            + "Bearer token authentication will not be enabled.",
        clientRegistrationRepository.getClass().getName());
    return null;
  }

  /**
   * Use this class to specify how to map fields from the userInfoUri response to what's expected to
   * be in the User.
   */
  @Component
  @ConfigurationProperties("spring.security.oauth2.client.registration.user-info-mapping")
  @Data
  @EqualsAndHashCode(callSuper = true)
  public static class UserInfoMapping extends UserProfileMapping {
    public UserInfoMapping() {
      setEmail("email");
      setFirstName("given_name");
      setLastName("family_name");
    }

    private String username = "email";
    private String serviceAccountEmail = "client_email";
    private String roles = null;
  }

  @Component
  @ConfigurationProperties("spring.security.oauth2.client.registration.user-info-requirements")
  public static class UserInfoRequirements extends HashMap<String, String> {}
}
