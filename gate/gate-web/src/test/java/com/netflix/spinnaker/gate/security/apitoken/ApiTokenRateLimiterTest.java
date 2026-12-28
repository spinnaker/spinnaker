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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.Limit;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.RateLimitOverride;
import com.netflix.spinnaker.kork.jedis.EmbeddedRedis;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

class ApiTokenRateLimiterTest {

  private static final String USER = "user";
  private static final String SERVICE_ACCOUNT = "service_account";

  private static EmbeddedRedis embeddedRedis;
  private static JedisPool jedisPool;

  private final MeterRegistry registry = new SimpleMeterRegistry();
  private final ApiTokenProperties.RateLimit config = new ApiTokenProperties.RateLimit();
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

  @BeforeAll
  static void startRedis() {
    embeddedRedis = EmbeddedRedis.embed();
    jedisPool = embeddedRedis.getPool();
  }

  @AfterAll
  static void stopRedis() {
    embeddedRedis.destroy();
  }

  @BeforeEach
  void setUp() {
    try (Jedis jedis = jedisPool.getResource()) {
      jedis.flushAll();
    }
    config.setEnabled(true);
    config.setLearning(false);
    config.getUsers().setRead(new Limit(5, 60));
    config.getUsers().setWrite(new Limit(2, 60));
    config.getServiceAccounts().setEnabled(true);
    config.getServiceAccounts().setRead(new Limit(6, 60));
    config.getServiceAccounts().setWrite(new Limit(3, 60));
    logs.start();
    limiterLogger().addAppender(logs);
  }

  @AfterEach
  void tearDown() {
    limiterLogger().detachAppender(logs);
  }

  @Test
  void defaultsAreDisabledLearningAndUsersOnly() {
    ApiTokenProperties.RateLimit defaults = new ApiTokenProperties().getRateLimit();

    assertThat(defaults.isEnabled()).isFalse();
    assertThat(defaults.isLearning()).isTrue();
    assertThat(defaults.getUsers().isEnabled()).isTrue();
    assertThat(defaults.getServiceAccounts().isEnabled()).isFalse();
    assertThatCode(() -> limiter(defaults, jedisPool)).doesNotThrowAnyException();
  }

  @Test
  void disabledLimiterNeverTouchesRedisOrMetrics() throws Exception {
    config.setEnabled(false);

    MockHttpServletResponse response = call(limiter(config, null), "POST", "bob", USER);

    assertAllowed(response);
    assertThat(response.getHeaderNames()).isEmpty();
    assertThat(registry.getMeters()).isEmpty();
  }

  @Test
  void throttlesWith429AndHeadersOnceCapacityIsUsed() throws Exception {
    ApiTokenRateLimiter limiter = limiter();

    MockHttpServletResponse first = call(limiter, "POST", "bob", USER);
    assertAllowed(first);
    assertThat(first.getHeader("X-RateLimit-Capacity")).isEqualTo("2");
    assertThat(first.getHeader("X-RateLimit-Remaining")).isEqualTo("1");
    assertThat(first.getHeader("X-RateLimit-Learning")).isEqualTo("false");
    assertThat(first.getHeader("Retry-After")).isNull();
    assertAllowed(call(limiter, "POST", "bob", USER));

    MockHttpServletResponse throttled = call(limiter, "POST", "bob", USER);
    assertThat(throttled.getStatus()).isEqualTo(429);
    assertThat(throttled.getContentType()).startsWith("application/json");
    assertThat(throttled.getContentAsString()).contains("rate limit exceeded for write requests");
    assertThat(Integer.parseInt(throttled.getHeader("Retry-After"))).isBetween(50, 61);
    assertThat(throttled.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
    assertThat(throttled.getHeader("X-RateLimit-Reset")).isNotNull();

    assertThat(counted("allowed", USER, "write")).isEqualTo(2);
    assertThat(counted("throttled", USER, "write")).isEqualTo(1);
  }

  @Test
  void readsAndWritesAreCountedSeparately() throws Exception {
    ApiTokenRateLimiter limiter = limiter();
    for (int i = 0; i < 3; i++) {
      call(limiter, "POST", "bob", USER);
    }

    assertThat(call(limiter, "DELETE", "bob", USER).getStatus()).isEqualTo(429);
    assertAllowed(call(limiter, "GET", "bob", USER));
    assertAllowed(call(limiter, "HEAD", "bob", USER));
  }

  @Test
  void tokensOfOnePrincipalShareALimitAndPrincipalsDoNot() throws Exception {
    ApiTokenRateLimiter limiter = limiter();
    call(limiter, "POST", record("token-1", "bob"), USER);
    call(limiter, "POST", record("token-2", "BOB"), USER);

    assertThat(call(limiter, "POST", record("token-3", "bob"), USER).getStatus()).isEqualTo(429);
    assertAllowed(call(limiter, "POST", "alice", USER));
    assertAllowed(call(limiter, "POST", "bob", SERVICE_ACCOUNT));
  }

  @Test
  void unknownPrincipalTypeGetsUserLimits() throws Exception {
    config.getServiceAccounts().setEnabled(false);
    ApiTokenRateLimiter limiter = limiter();
    call(limiter, "POST", "bob", "unknown");
    call(limiter, "POST", "bob", "unknown");

    assertThat(call(limiter, "POST", "bob", "unknown").getStatus()).isEqualTo(429);
  }

  @Test
  void serviceAccountsAreLimitedWhenEnabled() throws Exception {
    ApiTokenRateLimiter limiter = limiter();
    for (int i = 0; i < 3; i++) {
      assertAllowed(call(limiter, "POST", "ci", SERVICE_ACCOUNT));
    }

    assertThat(call(limiter, "POST", "ci", SERVICE_ACCOUNT).getStatus()).isEqualTo(429);
  }

  @Test
  void serviceAccountLimitsCanBeDisabled() throws Exception {
    config.getServiceAccounts().setEnabled(false);
    ApiTokenRateLimiter limiter = limiter();

    for (int i = 0; i < 10; i++) {
      assertAllowed(call(limiter, "POST", "ci", SERVICE_ACCOUNT));
    }

    assertThat(counted("exempt", SERVICE_ACCOUNT, "write")).isEqualTo(10);
    try (Jedis jedis = jedisPool.getResource()) {
      assertThat(jedis.keys("*")).isEmpty();
    }
  }

  @Test
  void overridesReplaceOnlyTheLimitsTheySet() throws Exception {
    config.setOverrides(List.of(override("Bob", false, null, new Limit(4, 60))));
    ApiTokenRateLimiter limiter = limiter();

    assertThat(call(limiter, "POST", "bob", USER).getHeader("X-RateLimit-Capacity")).isEqualTo("4");
    assertThat(call(limiter, "GET", "bob", USER).getHeader("X-RateLimit-Capacity")).isEqualTo("5");
    assertThat(call(limiter, "POST", "al", USER).getHeader("X-RateLimit-Capacity")).isEqualTo("2");
  }

  @Test
  void overridesCanExemptAPrincipal() throws Exception {
    config.setOverrides(List.of(override("bob", true, null, null)));
    ApiTokenRateLimiter limiter = limiter();

    for (int i = 0; i < 5; i++) {
      assertAllowed(call(limiter, "POST", "bob", USER));
    }
    assertThat(counted("exempt", USER, "write")).isEqualTo(5);
  }

  @Test
  void learningModeRecordsButAllows() throws Exception {
    config.setLearning(true);
    ApiTokenRateLimiter limiter = limiter();

    for (int i = 0; i < 5; i++) {
      MockHttpServletResponse response = call(limiter, "POST", "bob", USER);
      assertAllowed(response);
      assertThat(response.getHeader("X-RateLimit-Learning")).isEqualTo("true");
      assertThat(response.getHeader("Retry-After")).isNull();
    }

    assertThat(counted("allowed", USER, "write")).isEqualTo(2);
    assertThat(counted("throttledLearning", USER, "write")).isEqualTo(3);
    assertThat(counted("throttled", USER, "write")).isZero();
  }

  @Test
  void logsEachThrottledWindowOnceWithTokenAndPrincipal() throws Exception {
    // Two limiters stand in for two pods; only one of them logs.
    ApiTokenRateLimiter one = limiter();
    ApiTokenRateLimiter two = limiter();
    for (int i = 0; i < 10; i++) {
      call(i % 2 == 0 ? one : two, "POST", "bob", USER);
    }

    assertThat(logs.list).hasSize(1);
    assertThat(logs.list.get(0).getFormattedMessage())
        .contains("principal: bob", "tokenId: token-of-bob", "kind: write");
  }

  @Test
  void limitResetsAfterTheWindow() throws Exception {
    config.getUsers().setWrite(new Limit(1, 1));
    ApiTokenRateLimiter limiter = limiter();
    assertAllowed(call(limiter, "POST", "bob", USER));
    MockHttpServletResponse throttled = call(limiter, "POST", "bob", USER);
    assertThat(throttled.getStatus()).isEqualTo(429);

    Thread.sleep(Integer.parseInt(throttled.getHeader("Retry-After")) * 1000L + 50);

    assertAllowed(call(limiter, "POST", "bob", USER));
  }

  @Test
  void counterLeftWithoutAnExpiryRecovers() throws Exception {
    String key = "rateLimit:apiToken:user:write:bob";
    try (Jedis jedis = jedisPool.getResource()) {
      jedis.set(key, "100");

      assertThat(call(limiter(), "POST", "bob", USER).getStatus()).isEqualTo(429);

      assertThat(jedis.pttl(key)).isBetween(1L, 60_000L);
    }
  }

  @Test
  void concurrentRequestsAcrossTwoInstancesNeverExceedCapacity() throws Exception {
    int capacity = 50;
    int requests = 200;
    config.getUsers().setWrite(new Limit(capacity, 60));
    try (JedisPool secondPool = new JedisPool(embeddedRedis.getHost(), embeddedRedis.getPort())) {
      List<ApiTokenRateLimiter> instances =
          List.of(limiter(config, jedisPool), limiter(config, secondPool));
      ExecutorService executor = Executors.newFixedThreadPool(16);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<Integer>> statuses = new ArrayList<>();
      for (int i = 0; i < requests; i++) {
        ApiTokenRateLimiter instance = instances.get(i % 2);
        statuses.add(
            executor.submit(
                () -> {
                  start.await();
                  return call(instance, "POST", "bob", USER).getStatus();
                }));
      }
      start.countDown();
      int throttled = 0;
      for (Future<Integer> status : statuses) {
        throttled += status.get() == 429 ? 1 : 0;
      }
      executor.shutdown();

      assertThat(throttled).isEqualTo(requests - capacity);
      assertThat(counted("allowed", USER, "write")).isEqualTo(capacity);
    }
  }

  @Test
  void allowsRequestsWhenRedisIsUnavailable() throws Exception {
    // Nothing listens on port 1.
    try (JedisPool brokenPool = new JedisPool("localhost", 1)) {
      ApiTokenRateLimiter limiter = limiter(config, brokenPool);
      for (int i = 0; i < 5; i++) {
        MockHttpServletResponse response = call(limiter, "POST", "bob", USER);
        assertAllowed(response);
        assertThat(response.getHeaderNames()).isEmpty();
      }
    }

    assertThat(counted("error", USER, "write")).isEqualTo(5);
    assertThat(logs.list).as("errors are logged at most once a minute").hasSize(1);
  }

  @ParameterizedTest
  @CsvSource({
    "0, 60, capacity",
    "-1, 60, capacity",
    "5, 0, rate-seconds",
    "5, 86401, rate-seconds"
  })
  void rejectsInvalidLimits(int capacity, int rateSeconds, String expected) {
    config.getUsers().setWrite(new Limit(capacity, rateSeconds));

    assertInvalid("users.write." + expected);
  }

  @Test
  void rejectsInvalidOverridesAndReportsThemTogether() {
    config.getServiceAccounts().setRead(null);
    config.setOverrides(
        List.of(
            override(" ", true, null, null),
            override("neither", false, null, null),
            override("both", true, new Limit(1, 1), null),
            override("dup", true, null, null),
            override("DUP", true, null, null),
            override("bad-limit", false, new Limit(0, 1), null)));

    assertInvalid(
        "service-accounts.read must not be empty",
        "overrides[0] must set principal",
        "overrides[1] must set either",
        "overrides[2] must set either",
        "overrides[4] repeats principal 'DUP'",
        "overrides[5].read.capacity");
  }

  private void assertInvalid(String... messages) {
    assertThatThrownBy(this::limiter)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContainingAll(messages);
  }

  private ApiTokenRateLimiter limiter() {
    return limiter(config, jedisPool);
  }

  private ApiTokenRateLimiter limiter(ApiTokenProperties.RateLimit config, JedisPool pool) {
    return new ApiTokenRateLimiter(config, new RedisApiTokenCounter(pool), registry);
  }

  private static MockHttpServletResponse call(
      ApiTokenRateLimiter limiter, String method, String principal, String principalType)
      throws Exception {
    return call(limiter, method, record("token-of-" + principal, principal), principalType);
  }

  private static MockHttpServletResponse call(
      ApiTokenRateLimiter limiter, String method, TokenRecord record, String principalType)
      throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();
    boolean allowed =
        limiter.tryAcquire(
            new MockHttpServletRequest(method, "/pipelines"), response, record, principalType);
    assertThat(allowed).isEqualTo(response.getStatus() != 429);
    return response;
  }

  private static void assertAllowed(MockHttpServletResponse response) {
    assertThat(response.getStatus()).isEqualTo(200);
  }

  private long counted(String outcome, String principalType, String kind) {
    return (long)
        registry
            .counter(
                ApiTokenRateLimiter.METRIC_NAME,
                "outcome",
                outcome,
                "principalType",
                principalType,
                "kind",
                kind)
            .count();
  }

  private static TokenRecord record(String id, String principal) {
    TokenRecord record = new TokenRecord();
    record.setId(id);
    record.setPrincipalId(principal);
    return record;
  }

  private static RateLimitOverride override(
      String principal, boolean exempt, Limit read, Limit write) {
    RateLimitOverride override = new RateLimitOverride();
    override.setPrincipal(principal);
    override.setExempt(exempt);
    override.setRead(read);
    override.setWrite(write);
    return override;
  }

  private static Logger limiterLogger() {
    return (Logger) LoggerFactory.getLogger(ApiTokenRateLimiter.class);
  }
}
