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
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.client.HttpRedirects;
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
 * Integration test for the UI-Gate configuration: {@code api-tokens.enabled=true} with {@code
 * api-tokens.mode=ui}. Token management stays available, but a token-bearing request is NOT
 * authenticated — it falls through to the normal (basic-auth / form-login) chain, so without a
 * session it still redirects to {@code /login}.
 */
@AutoConfigureTestRestTemplate
@SpringBootTest(
    classes = {Main.class, ApiTokenUiModeIntegrationTest.TestConfiguration.class},
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
    properties = {
      "spring.config.location=classpath:gate-test.yml",
      "security.basicform.enabled=true",
      "spring.security.user.name=testuser",
      "spring.security.user.password=testpassword",
      "api-tokens.enabled=true",
      "api-tokens.mode=ui",
    })
class ApiTokenUiModeIntegrationTest {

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
  @DisplayName(
      "in ui mode, a valid token header does NOT authenticate — the request falls through and"
          + " redirects to /login")
  void tokenDoesNotAuthenticateInUiMode() {
    HttpHeaders headers = new HttpHeaders();
    headers.set(ApiTokenAuthenticationFilter.HEADER_X_SPINNAKER_TOKEN, VALID_TOKEN);

    var response =
        restTemplate
            .withRedirects(HttpRedirects.DONT_FOLLOW)
            .exchange("/hello", HttpMethod.GET, new HttpEntity<>(headers), String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
    assertThat(response.getHeaders().getLocation().getPath()).isEqualTo("/login");
  }

  @Test
  @DisplayName("the token authentication filter bean is NOT registered in ui mode")
  void authenticationFilterBeanIsAbsent() {
    assertThat(applicationContext.getBeanNamesForType(ApiTokenAuthenticationFilter.class))
        .as("ApiTokenAuthenticationFilter must not be wired in ui mode")
        .isEmpty();
  }

  @Test
  @DisplayName(
      "the token management controller IS still registered — minting/management stays available on"
          + " a UI Gate")
  void tokenManagementControllerIsPresent() {
    assertThat(applicationContext.getBeanNamesForType(ApiTokenController.class))
        .as("ApiTokenController must remain available in ui mode")
        .isNotEmpty();
  }

  @Test
  @DisplayName("basic-auth still authenticates normally in ui mode")
  void basicAuthStillWorks() {
    var response =
        restTemplate
            .withBasicAuth("testuser", "testpassword")
            .exchange("/hello", HttpMethod.GET, null, String.class);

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
