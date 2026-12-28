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
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.gate.Main;
import com.netflix.spinnaker.gate.controllers.ApiTokenController;
import com.netflix.spinnaker.gate.health.DownstreamServicesHealthIndicator;
import com.netflix.spinnaker.gate.services.ApplicationService;
import com.netflix.spinnaker.gate.services.DefaultProviderLookupService;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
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
 * Integration test for the API-Gate configuration: {@code api-tokens.enabled=true} with {@code
 * api-tokens.mode=auth}. Tokens minted on a separate UI Gate authenticate here, but the {@code
 * /auth/apiTokens} management endpoints are not exposed. Locking the Gate down to tokens alone is
 * left to the operator, so with {@code security.basicform.enabled=true} still configured, basic
 * auth keeps working.
 */
@AutoConfigureTestRestTemplate
@SpringBootTest(
    classes = {Main.class, ApiTokenAuthModeIntegrationTest.TestConfiguration.class},
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
    properties = {
      "spring.config.location=classpath:gate-test.yml",
      "security.basicform.enabled=true",
      "spring.security.user.name=testuser",
      "spring.security.user.password=testpassword",
      "api-tokens.enabled=true",
      "api-tokens.mode=auth",
    })
class ApiTokenAuthModeIntegrationTest {

  private static final String VALID_TOKEN = "spk_integration_test_token_abc123";

  @Autowired TestRestTemplate restTemplate;
  @Autowired ApplicationContext applicationContext;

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
  @DisplayName("request with a valid X-Spinnaker-Token returns 200 in auth mode")
  void validTokenRequestSucceeds() {
    HttpHeaders headers = new HttpHeaders();
    headers.set(ApiTokenAuthenticationFilter.HEADER_X_SPINNAKER_TOKEN, VALID_TOKEN);

    var response =
        restTemplate.exchange("/hello", HttpMethod.GET, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  @Test
  @DisplayName("an unrecognised token returns 401")
  void unknownTokenReturns401() {
    HttpHeaders headers = new HttpHeaders();
    headers.set(ApiTokenAuthenticationFilter.HEADER_X_SPINNAKER_TOKEN, "spk_not_a_real_token");

    var response =
        restTemplate.exchange("/hello", HttpMethod.GET, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  @DisplayName(
      "the token management controller is NOT registered in auth mode — tokens are minted on the UI"
          + " Gate")
  void tokenManagementControllerIsAbsent() {
    assertThat(applicationContext.getBeanNamesForType(ApiTokenController.class))
        .as("ApiTokenController must not be wired in auth mode")
        .isEmpty();
  }

  @Test
  @DisplayName(
      "auth mode does not disable other auth mechanisms — basic auth still works if the operator"
          + " leaves it on")
  void basicAuthStillWorks() {
    var response =
        restTemplate
            .withBasicAuth("testuser", "testpassword")
            .exchange("/hello", HttpMethod.GET, null, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  @Test
  @DisplayName(
      "token-authed request does NOT set a JSESSIONID cookie — the token chain is stateless")
  void tokenAuthIsStateless() {
    HttpHeaders headers = new HttpHeaders();
    headers.set(ApiTokenAuthenticationFilter.HEADER_X_SPINNAKER_TOKEN, VALID_TOKEN);

    var response =
        restTemplate.exchange("/hello", HttpMethod.GET, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    List<String> setCookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
    if (setCookies != null) {
      assertThat(setCookies)
          .as("token-authed response must not create a JSESSIONID cookie")
          .noneMatch(c -> c.toUpperCase(Locale.ROOT).startsWith("JSESSIONID="));
    }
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
