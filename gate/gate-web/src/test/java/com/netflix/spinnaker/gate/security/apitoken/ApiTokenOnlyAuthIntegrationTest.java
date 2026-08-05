/*
 * Copyright 2026 DoorDash, Inc.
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

package com.netflix.spinnaker.gate.security.apitoken;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.gate.Main;
import com.netflix.spinnaker.gate.health.DownstreamServicesHealthIndicator;
import com.netflix.spinnaker.gate.services.ApplicationService;
import com.netflix.spinnaker.gate.services.DefaultProviderLookupService;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import redis.clients.jedis.JedisPool;

/**
 * Integration test for the token-only deployment shape: API tokens enabled and <em>no</em> primary
 * auth mechanism (no basicform, OAuth2, SAML, LDAP, x509, IAP, or header auth).
 *
 * <p>{@link ApiTokenAuthConfigurerAdapter} matches only token-bearing requests while suppressing
 * {@code AnonymousConfig}, so without {@link ApiTokenFallbackDenyConfig} a tokenless request would
 * match no filter chain and reach the controller unauthenticated. These tests pin the
 * deny-by-default behaviour.
 */
@AutoConfigureTestRestTemplate
@SpringBootTest(
    classes = {Main.class, ApiTokenOnlyAuthIntegrationTest.TestConfiguration.class},
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
    properties = {
      "spring.config.location=classpath:gate-test.yml",
      // Deliberately no security.basicform.enabled and no other auth mechanism.
      "api-tokens.enabled=true",
    })
class ApiTokenOnlyAuthIntegrationTest {

  private static final String VALID_TOKEN = "spk_integration_test_token_abc123";

  @Autowired TestRestTemplate restTemplate;

  @Autowired org.springframework.context.ApplicationContext applicationContext;

  @MockitoBean DownstreamServicesHealthIndicator downstreamServicesHealthIndicator;
  @MockitoBean ApplicationService applicationService;
  @MockitoBean DefaultProviderLookupService defaultProviderLookupService;

  /** Prevents real Redis connections required by {@link RedisApiTokenRepository}. */
  @MockitoBean JedisPool jedisPool;

  /** Mocked so tests control which tokens resolve, without a real Redis store. */
  @MockitoBean ApiTokenService apiTokenService;

  @BeforeEach
  void setup() {
    TokenRecord record = new TokenRecord();
    record.setId("test-token-id");
    record.setPrincipalId("token-user@example.com");
    record.setPrincipalType("USER");
    when(apiTokenService.resolveByHash(ApiTokenHashing.sha256Hex(VALID_TOKEN)))
        .thenReturn(Optional.of(record));
  }

  @Test
  @DisplayName(
      "tokenless request is rejected with 401 rather than reaching the controller unauthenticated"
          + " (the fix)")
  void tokenlessRequestIsDenied() {
    var response = restTemplate.exchange("/hello", HttpMethod.GET, null, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  @DisplayName("a request whose token is not a Spinnaker token at all is also denied")
  void nonSpinnakerBearerTokenIsDenied() {
    HttpHeaders headers = new HttpHeaders();
    headers.set("Authorization", "Bearer some-unrelated-oauth-token");

    var response =
        restTemplate.exchange("/hello", HttpMethod.GET, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  @DisplayName("positive control — a valid token still returns 200 with no primary auth configured")
  void validTokenRequestSucceeds() {
    HttpHeaders headers = new HttpHeaders();
    headers.set(ApiTokenAuthenticationFilter.HEADER_X_SPINNAKER_TOKEN, VALID_TOKEN);

    var response =
        restTemplate.exchange("/hello", HttpMethod.GET, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  @Test
  @DisplayName("an unrecognised Spinnaker token returns 401 from the token chain")
  void unknownTokenReturns401() {
    HttpHeaders headers = new HttpHeaders();
    headers.set(ApiTokenAuthenticationFilter.HEADER_X_SPINNAKER_TOKEN, "spk_not_a_real_token");

    var response =
        restTemplate.exchange("/hello", HttpMethod.GET, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  @DisplayName(
      "the fallback chain keeps AuthConfig's permitAll rules, so preflight OPTIONS is not denied")
  void permittedRequestsAreNotDenied() {
    var options = restTemplate.exchange("/hello", HttpMethod.OPTIONS, null, String.class);
    assertThat(options.getStatusCode()).isEqualTo(HttpStatus.OK);

    // Health must stay reachable for liveness probes; only assert it isn't locked out, since the
    // mapped status depends on actuator configuration. Body is left unbound because the actuator
    // returns a JSON object.
    var health = restTemplate.exchange("/health", HttpMethod.GET, null, Void.class);
    assertThat(health.getStatusCode()).isNotEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  @DisplayName("enabling API tokens registers the fallback deny chain, with no opt-in required")
  void fallbackDenyChainIsRegistered() {
    assertThat(applicationContext.getBeanNamesForType(ApiTokenFallbackDenyConfig.class))
        .isNotEmpty();
  }

  @Test
  @DisplayName(
      "the chain handling tokenless requests carries no FiatSessionFilter, which would log a"
          + " warning per denied request without ever having a session to invalidate")
  void denyChainDoesNotIncludeFiatSessionFilter() {
    var proxy = applicationContext.getBean(FilterChainProxy.class);

    // Some chain matchers resolve the WebApplicationContext from the request's ServletContext.
    var servletContext = ((WebApplicationContext) applicationContext).getServletContext();
    servletContext.setAttribute(
        WebApplicationContext.ROOT_WEB_APPLICATION_CONTEXT_ATTRIBUTE, applicationContext);
    var request = new MockHttpServletRequest(servletContext, "GET", "/hello");

    var matching =
        proxy.getFilterChains().stream().filter(c -> c.matches(request)).collect(toList());

    assertThat(matching).as("exactly one chain should claim a tokenless request").hasSize(1);
    assertThat(matching.get(0).getFilters())
        .noneMatch(f -> f instanceof com.netflix.spinnaker.gate.filters.FiatSessionFilter);
  }

  @Configuration
  static class TestConfiguration {

    @RestController
    static class HelloController {

      @GetMapping("/hello")
      String hello() {
        return "hello";
      }
    }
  }
}
