/*
 * Copyright 2026 DoorDash, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.gate.security.apitoken;

import com.netflix.spinnaker.gate.filters.AuthTypeResolver;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.Limit;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.PrincipalLimits;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties.RateLimitOverride;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

/**
 * Limits how many requests each principal can make with API tokens. Configured by {@link
 * ApiTokenProperties#getRateLimit()}; other authentication mechanisms are never limited here.
 *
 * <p>Limits belong to the principal rather than the token, so minting more tokens does not raise
 * them. Reads and writes are counted separately: polling is frequent and cheap, triggering
 * pipelines is not, and exhausting one should not block the other.
 *
 * <p>If Redis fails the request is allowed and counted with {@code outcome=error}. Tokens are
 * looked up in the same Redis first, so an outage already stops token requests; failing closed here
 * would only turn brief errors into rejected requests.
 *
 * <pre>
 *   name: rateLimit.apiToken.requests
 *   tags:
 *     outcome:       allowed | throttled | throttledLearning | exempt | error
 *     principalType: user | service_account | unknown
 *     kind:          read | write
 * </pre>
 *
 * <p>Token ids and principals are logged when a limit is exceeded, never tagged.
 */
@Slf4j
public class ApiTokenRateLimiter {

  static final String METRIC_NAME = "rateLimit.apiToken.requests";

  private static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");
  private static final int MAX_RATE_SECONDS = 86400;
  private static final long ERROR_LOG_INTERVAL_MILLIS = 60_000;

  private final ApiTokenProperties.RateLimit config;
  private final Map<String, RateLimitOverride> overrides;
  private final ApiTokenCounter counter;
  private final MeterRegistry registry;
  private final AtomicLong nextErrorLogAt = new AtomicLong();

  /** Throws {@link IllegalStateException} on invalid configuration so Gate fails to start. */
  public ApiTokenRateLimiter(
      ApiTokenProperties.RateLimit config, ApiTokenCounter counter, MeterRegistry registry) {
    this.config = config;
    this.overrides = validate(config);
    this.counter = counter;
    this.registry = registry;
  }

  /**
   * Counts a request against its principal's limit. Call only once the token is known to be valid,
   * so that rejected credentials cannot use up a principal's quota.
   *
   * @param principalType one of the {@code AuthTypeResolver.PRINCIPAL_KIND_*} values
   * @return {@code false} if the request was throttled, in which case the 429 has been written
   */
  boolean tryAcquire(
      HttpServletRequest request,
      HttpServletResponse response,
      TokenRecord record,
      String principalType)
      throws IOException {
    if (!config.isEnabled()) {
      return true;
    }
    boolean read = READ_METHODS.contains(request.getMethod());
    String kind = read ? "read" : "write";

    // Tokens of an unknown type get the user limits rather than none.
    boolean serviceAccount = AuthTypeResolver.PRINCIPAL_KIND_SERVICE_ACCOUNT.equals(principalType);
    PrincipalLimits limits = serviceAccount ? config.getServiceAccounts() : config.getUsers();
    String principal = normalise(record.getPrincipalId());
    RateLimitOverride override = overrides.get(principal);
    if (!limits.isEnabled() || (override != null && override.isExempt())) {
      count("exempt", principalType, kind);
      return true;
    }

    Limit limit = read ? limits.getRead() : limits.getWrite();
    if (override != null) {
      Limit replacement = read ? override.getRead() : override.getWrite();
      limit = replacement == null ? limit : replacement;
    }

    String bucket =
        String.join(":", "apiToken", serviceAccount ? "service_account" : "user", kind, principal);
    ApiTokenCounter.Count rate;
    try {
      rate =
          counter.increment(
              bucket, limit.getRateSeconds(), limit.getCapacity(), config.isLearning());
    } catch (RuntimeException e) {
      count("error", principalType, kind);
      logError(e);
      return true;
    }

    rate.assignHttpHeaders(response, config.isLearning());
    if (!rate.throttled()) {
      count("allowed", principalType, kind);
      return true;
    }

    count(config.isLearning() ? "throttledLearning" : "throttled", principalType, kind);
    if (rate.firstThrottled()) {
      log.warn(
          "API token rate limit exceeded (principal: {}, principalType: {}, tokenId: {}, kind: {},"
              + " capacity: {}, rateSeconds: {}, learning: {}); not logged again this window",
          record.getPrincipalId(),
          principalType,
          record.getId(),
          kind,
          limit.getCapacity(),
          limit.getRateSeconds(),
          config.isLearning());
    }
    if (config.isLearning()) {
      return true;
    }

    // Written directly, like RateLimitingFilter, to avoid a dispatch to /error. A Content-Length
    // that the container does not finish sending leaves the client waiting until the keep-alive
    // timeout, after which it retries and the new request falls in a fresh window.
    String body = "{\"message\": \"API token rate limit exceeded for " + kind + " requests\"}";
    byte[] payload = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
    response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(rate.retryAfterSeconds()));
    response.setHeader(HttpHeaders.CONNECTION, "close");
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.setContentLength(payload.length);
    response.getOutputStream().write(payload);
    response.flushBuffer();
    return false;
  }

  private void count(String outcome, String principalType, String kind) {
    registry
        .counter(METRIC_NAME, "outcome", outcome, "principalType", principalType, "kind", kind)
        .increment();
  }

  /** Logs at most once a minute; the metric has the full count. */
  private void logError(RuntimeException e) {
    long now = System.currentTimeMillis();
    long next = nextErrorLogAt.get();
    if (now >= next && nextErrorLogAt.compareAndSet(next, now + ERROR_LOG_INTERVAL_MILLIS)) {
      log.error("Could not check API token rate limits; allowing requests", e);
    }
  }

  private static String normalise(String principal) {
    return principal == null ? "" : principal.toLowerCase(Locale.ROOT);
  }

  private static Map<String, RateLimitOverride> validate(ApiTokenProperties.RateLimit config) {
    List<String> errors = new ArrayList<>();
    checkLimits("users", config.getUsers(), errors);
    checkLimits("service-accounts", config.getServiceAccounts(), errors);

    Map<String, RateLimitOverride> byPrincipal = new HashMap<>();
    List<RateLimitOverride> configured =
        config.getOverrides() == null ? List.of() : config.getOverrides();
    for (int i = 0; i < configured.size(); i++) {
      RateLimitOverride override = configured.get(i);
      String where = "overrides[" + i + "]";
      if (override == null
          || override.getPrincipal() == null
          || override.getPrincipal().isBlank()) {
        errors.add(where + " must set principal");
        continue;
      }
      if (byPrincipal.put(normalise(override.getPrincipal()), override) != null) {
        errors.add(where + " repeats principal '" + override.getPrincipal() + "'");
      }
      boolean hasLimit = override.getRead() != null || override.getWrite() != null;
      if (override.isExempt() == hasLimit) {
        errors.add(where + " must set either exempt or at least one of read and write");
      }
      if (override.getRead() != null) {
        checkLimit(where + ".read", override.getRead(), errors);
      }
      if (override.getWrite() != null) {
        checkLimit(where + ".write", override.getWrite(), errors);
      }
    }

    if (!errors.isEmpty()) {
      throw new IllegalStateException(
          "Invalid api-tokens.rate-limit configuration:\n  " + String.join("\n  ", errors));
    }
    return byPrincipal;
  }

  private static void checkLimits(String where, PrincipalLimits limits, List<String> errors) {
    if (limits == null) {
      errors.add(where + " must not be empty");
      return;
    }
    checkLimit(where + ".read", limits.getRead(), errors);
    checkLimit(where + ".write", limits.getWrite(), errors);
  }

  private static void checkLimit(String where, Limit limit, List<String> errors) {
    if (limit == null) {
      errors.add(where + " must not be empty");
      return;
    }
    if (limit.getCapacity() < 1) {
      errors.add(where + ".capacity must be at least 1");
    }
    if (limit.getRateSeconds() < 1 || limit.getRateSeconds() > MAX_RATE_SECONDS) {
      errors.add(where + ".rate-seconds must be between 1 and " + MAX_RATE_SECONDS);
    }
  }
}
