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

import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.spinnaker.gate.Main;
import com.netflix.spinnaker.gate.health.DownstreamServicesHealthIndicator;
import com.netflix.spinnaker.gate.services.ApplicationService;
import com.netflix.spinnaker.gate.services.DefaultProviderLookupService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import redis.clients.jedis.JedisPool;

/**
 * Integration test for a {@link ApiTokenMode#UI ui} Gate with <em>no</em> primary auth mechanism
 * (no basicform, OAuth2, SAML, LDAP, x509, IAP, or header auth).
 *
 * <p>In {@code ui} mode there is no token chain, so nothing suppresses anonymous access. The
 * deny-by-default chain, when that class is on the classpath, must stay unwired: the Gate falls
 * back to anonymous access exactly as it would with API tokens switched off.
 */
@AutoConfigureTestRestTemplate
@SpringBootTest(
    classes = {Main.class, ApiTokenUiModeNoOtherAuthIntegrationTest.TestConfiguration.class},
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
    properties = {
      "spring.config.location=classpath:gate-test.yml",
      // Deliberately no security.basicform.enabled and no other auth mechanism.
      "api-tokens.enabled=true",
      "api-tokens.mode=ui",
    })
class ApiTokenUiModeNoOtherAuthIntegrationTest {

  @Autowired TestRestTemplate restTemplate;
  @Autowired ApplicationContext applicationContext;

  @MockitoBean DownstreamServicesHealthIndicator downstreamServicesHealthIndicator;
  @MockitoBean ApplicationService applicationService;
  @MockitoBean DefaultProviderLookupService defaultProviderLookupService;

  /** Prevents real Redis connections required by {@link RedisApiTokenRepository}. */
  @MockitoBean JedisPool jedisPool;

  /** Mocked so the token management beans wire up without a real Redis store. */
  @MockitoBean ApiTokenService apiTokenService;

  @Test
  @DisplayName("the deny-by-default chain is NOT registered in ui mode")
  void fallbackDenyConfigIsAbsent() {
    // The class arrives with the unauthenticated-request rejection. Until then it cannot be a bean.
    Class<?> denyConfig;
    try {
      denyConfig =
          Class.forName("com.netflix.spinnaker.gate.security.apitoken.ApiTokenFallbackDenyConfig");
    } catch (ClassNotFoundException notOnClasspath) {
      return;
    }
    assertThat(applicationContext.getBeanNamesForType(denyConfig))
        .as("the deny chain must not be wired when this Gate does not authenticate tokens")
        .isEmpty();
  }

  @Test
  @DisplayName(
      "a tokenless request falls back to anonymous access rather than being denied with 401 — a ui"
          + " Gate has no token chain, so there is no anonymous suppression to compensate for")
  void tokenlessRequestFallsBackToAnonymous() {
    var response = restTemplate.exchange("/hello", HttpMethod.GET, null, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  @Test
  @DisplayName(
      "a token-bearing request also just falls through to anonymous — tokens are not"
          + " honoured on a ui Gate")
  void tokenBearingRequestFallsThrough() {
    HttpHeaders headers = new HttpHeaders();
    headers.set(
        ApiTokenAuthenticationFilter.HEADER_X_SPINNAKER_TOKEN, "spk_integration_test_token_abc123");

    var response =
        restTemplate.exchange("/hello", HttpMethod.GET, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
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
