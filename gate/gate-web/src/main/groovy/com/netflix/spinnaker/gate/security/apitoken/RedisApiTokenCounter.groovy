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

package com.netflix.spinnaker.gate.security.apitoken

import com.netflix.spinnaker.gate.ratelimit.Rate
import com.netflix.spinnaker.gate.ratelimit.RateLimitPrincipal
import com.netflix.spinnaker.gate.ratelimit.RedisRateLimiter
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import redis.clients.jedis.JedisPool

/**
 * Redis-backed {@link ApiTokenCounter}. Not a {@code RateLimiter} bean: Gate's shared rate-limit
 * configuration injects that type, and this counter must not replace it.
 */
class RedisApiTokenCounter implements ApiTokenCounter {

  private final RedisRateLimiter rateLimiter

  RedisApiTokenCounter(JedisPool jedisPool) {
    this.rateLimiter = new RedisRateLimiter(jedisPool)
  }

  @Override
  ApiTokenCounter.Count increment(String bucket, int rateSeconds, int capacity, boolean learning) {
    Rate rate = rateLimiter.incrementAndGetRateUnchecked(
        new RateLimitPrincipal(bucket, rateSeconds, capacity, learning))
    return new ApiTokenCounter.Count(
        (int) rate.capacity,
        (int) rate.remaining,
        (long) rate.reset,
        (boolean) rate.throttled,
        rate.firstThrottled,
        rate.retryAfterSeconds)
  }
}

@Configuration
@ConditionalOnProperty("api-tokens.enabled")
@ConditionalOnExpression(ApiTokenMode.AUTHENTICATION_ENABLED_EXPRESSION)
class RedisApiTokenCounterConfig {

  @Bean
  ApiTokenCounter apiTokenCounter(JedisPool jedisPool) {
    return new RedisApiTokenCounter(jedisPool)
  }
}
