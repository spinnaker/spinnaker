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
import com.netflix.spinnaker.kork.jedis.EmbeddedRedis;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.client.HttpRedirects;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

/** Runs the whole filter chain against a real Redis, with limits bound from properties. */
@SpringBootTest(
    classes = {Main.class, ApiTokenRateLimitIntegrationTest.TestConfiguration.class},
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
    properties = {
      "spring.config.location=classpath:gate-test.yml",
      "security.basicform.enabled=true",
      "spring.security.user.name=bob@example.com",
      "spring.security.user.password=testpassword",
      "api-tokens.enabled=true",
      "api-tokens.mode=auth",
      "api-tokens.scopes.reader.allow[0].method=GET",
      "api-tokens.scopes.reader.allow[0].path=/limited",
      "api-tokens.rate-limit.enabled=true",
      "api-tokens.rate-limit.learning=false",
      "api-tokens.rate-limit.users.read.capacity=3",
      "api-tokens.rate-limit.users.write.capacity=1",
      "api-tokens.rate-limit.overrides[0].principal=vip@example.com",
      "api-tokens.rate-limit.overrides[0].write.capacity=2",
    })
class ApiTokenRateLimitIntegrationTest {

  private static final EmbeddedRedis REDIS = EmbeddedRedis.embed();

  @DynamicPropertySource
  static void redisProperties(DynamicPropertyRegistry registry) {
    registry.add("redis.connection", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getPort());
  }

  /**
   * Token calls use the JDK client. {@link TestRestTemplate} retries a 429 after {@code
   * Retry-After}, which is the rate window, and the test would observe that later 200.
   */
  private final HttpClient httpClient =
      HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

  /** Basic-auth calls only. Built here because the autowired one uses Gate's JSON converters. */
  private final TestRestTemplate restTemplate =
      new TestRestTemplate().withRedirects(HttpRedirects.DONT_FOLLOW);

  @LocalServerPort int port;
  @Autowired JedisPool jedisPool;
  @Autowired RedisApiTokenRepository repository;

  @MockitoBean DownstreamServicesHealthIndicator downstreamServicesHealthIndicator;
  @MockitoBean ApplicationService applicationService;
  @MockitoBean DefaultProviderLookupService defaultProviderLookupService;

  @AfterAll
  static void stopRedis() {
    REDIS.destroy();
  }

  @BeforeEach
  void setUp() {
    try (Jedis jedis = jedisPool.getResource()) {
      jedis.flushAll();
    }
  }

  @Test
  @DisplayName("a user is throttled across tokens, separately for reads and writes")
  void throttlesUserAcrossTokens() {
    String first = mint("1", "bob@example.com", "USER", null);
    String second = mint("2", "bob@example.com", "USER", null);

    assertThat(send(HttpMethod.POST, first).getStatusCode().value()).isEqualTo(200);
    ResponseEntity<String> throttled = send(HttpMethod.POST, second);
    assertThat(throttled.getStatusCode().value()).isEqualTo(429);
    assertThat(Integer.parseInt(throttled.getHeaders().getFirst("Retry-After"))).isBetween(1, 61);
    assertThat(throttled.getHeaders().getFirst("X-RateLimit-Capacity")).isEqualTo("1");
    assertThat(throttled.getHeaders().getFirst("X-RateLimit-Remaining")).isEqualTo("0");
    assertThat(throttled.getBody()).contains("API token rate limit exceeded");

    ResponseEntity<String> read = send(HttpMethod.GET, first);
    assertThat(read.getStatusCode().value()).isEqualTo(200);
    assertThat(read.getHeaders().getFirst("X-RateLimit-Remaining")).isEqualTo("2");
  }

  @Test
  @DisplayName("the same user signing in without a token is not limited")
  void otherAuthenticationIsUnaffected() {
    String token = mint("1", "bob@example.com", "USER", null);
    send(HttpMethod.POST, token);
    assertThat(send(HttpMethod.POST, token).getStatusCode().value()).isEqualTo(429);

    for (int i = 0; i < 3; i++) {
      ResponseEntity<String> response =
          restTemplate
              .withBasicAuth("bob@example.com", "testpassword")
              .exchange(url(), HttpMethod.POST, null, String.class);
      assertThat(response.getStatusCode().value()).isEqualTo(200);
      assertThat(response.getHeaders().getFirst("X-RateLimit-Capacity")).isNull();
    }
  }

  @Test
  @DisplayName("service accounts are not limited by default")
  void serviceAccountsAreExemptByDefault() {
    String token = mint("1", "ci@example.com", "SERVICE_ACCOUNT", null);

    for (int i = 0; i < 5; i++) {
      assertThat(send(HttpMethod.POST, token).getStatusCode().value()).isEqualTo(200);
    }
  }

  @Test
  @DisplayName("per-principal overrides bind from properties and default to a 60s window")
  void overridesApply() {
    String token = mint("1", "vip@example.com", "USER", null);

    assertThat(send(HttpMethod.POST, token).getStatusCode().value()).isEqualTo(200);
    assertThat(send(HttpMethod.POST, token).getStatusCode().value()).isEqualTo(200);
    assertThat(send(HttpMethod.POST, token).getStatusCode().value()).isEqualTo(429);
  }

  @Test
  @DisplayName("requests outside a token's scope count; unknown tokens do not")
  void whatCounts() {
    String scoped = mint("1", "bob@example.com", "USER", List.of("reader"));

    assertThat(send(HttpMethod.POST, "spk_unknown").getStatusCode().value()).isEqualTo(401);
    assertThat(send(HttpMethod.POST, scoped).getStatusCode().value()).isEqualTo(403);
    assertThat(send(HttpMethod.POST, scoped).getStatusCode().value()).isEqualTo(429);
    assertThat(send(HttpMethod.GET, scoped).getStatusCode().value()).isEqualTo(200);
  }

  private String mint(String id, String principal, String type, List<String> scopes) {
    String plaintext = "spk_test_" + id;
    TokenRecord record = new TokenRecord();
    record.setId(id);
    record.setName("token-" + id);
    record.setPrincipalId(principal);
    record.setPrincipalType(type);
    record.setScopes(scopes);
    repository.save(record, ApiTokenHashing.sha256Hex(plaintext));
    return plaintext;
  }

  private String url() {
    return "http://localhost:" + port + "/limited";
  }

  private ResponseEntity<String> send(HttpMethod method, String token) {
    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(url()))
            .timeout(Duration.ofSeconds(5))
            .header(ApiTokenAuthenticationFilter.HEADER_X_SPINNAKER_TOKEN, token)
            .method(method.name(), HttpRequest.BodyPublishers.noBody())
            .build();
    try {
      HttpResponse<String> response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofString());
      HttpHeaders headers = new HttpHeaders();
      response.headers().map().forEach(headers::addAll);
      return ResponseEntity.status(HttpStatusCode.valueOf(response.statusCode()))
          .headers(headers)
          .body(response.body());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Configuration
  static class TestConfiguration {

    @RestController
    static class LimitedController {

      @GetMapping("/limited")
      String read() {
        return "read";
      }

      @PostMapping("/limited")
      String write() {
        return "write";
      }
    }
  }
}
