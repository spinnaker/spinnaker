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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spectator.api.Registry;
import com.netflix.spinnaker.fiat.shared.FiatPermissionEvaluator;
import com.netflix.spinnaker.gate.ratelimit.RedisRateLimiter;
import com.netflix.spinnaker.gate.security.AllowedAccountsSupport;
import com.netflix.spinnaker.gate.services.PermissionService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import redis.clients.jedis.JedisPool;

/**
 * Registers API token beans when {@code api-tokens.enabled=true}. The management beans (store +
 * service) are registered in every {@link ApiTokenMode}; the {@link ApiTokenAuthenticationFilter}
 * is additionally gated on the mode, so a {@link ApiTokenMode#UI ui} Gate can manage tokens without
 * accepting them as a login mechanism. All token state is stored in Redis via {@link
 * RedisApiTokenRepository}; no Front50 dependency for token operations.
 */
@Configuration
@ConditionalOnProperty("api-tokens.enabled")
@EnableConfigurationProperties(ApiTokenProperties.class)
public class ApiTokenConfig {

  @Bean
  public RedisApiTokenRepository redisApiTokenRepository(
      JedisPool jedisPool, ObjectMapper objectMapper, ApiTokenProperties properties) {
    return new RedisApiTokenRepository(jedisPool, objectMapper, properties.getRedisKeyPrefix());
  }

  @Bean
  public ApiTokenService apiTokenService(
      RedisApiTokenRepository redisApiTokenRepository,
      PermissionService permissionService,
      ApiTokenProperties properties,
      ApiTokenScopes apiTokenScopes) {
    ApiTokenMintingRules.validate(properties, apiTokenScopes);
    return new ApiTokenService(redisApiTokenRepository, permissionService, properties);
  }

  /** Throws on invalid {@code api-tokens.scopes} so a misconfigured Gate fails to start. */
  @Bean
  public ApiTokenScopes apiTokenScopes(ApiTokenProperties properties) {
    return new ApiTokenScopes(properties.getScopes());
  }

  /**
   * The authentication filter is only needed when this Gate accepts API tokens as a login
   * mechanism. In {@code api-tokens.mode=ui} it is skipped, so token management still works but
   * token-bearing requests are never authenticated here.
   */
  @Bean
  @ConditionalOnExpression(ApiTokenMode.AUTHENTICATION_ENABLED_EXPRESSION)
  public ApiTokenAuthenticationFilter apiTokenAuthenticationFilter(
      ApiTokenProperties properties,
      ApiTokenService apiTokenService,
      PermissionService permissionService,
      FiatPermissionEvaluator permissionEvaluator,
      AllowedAccountsSupport allowedAccountsSupport,
      ApiTokenScopes apiTokenScopes,
      ApiTokenRateLimiter apiTokenRateLimiter) {
    return new ApiTokenAuthenticationFilter(
        properties,
        apiTokenService,
        permissionService,
        permissionEvaluator,
        allowedAccountsSupport,
        new ApiTokenScopeEnforcer(apiTokenScopes),
        apiTokenRateLimiter);
  }

  /** Throws on invalid {@code api-tokens.rate-limit} so a misconfigured Gate fails to start. */
  @Bean
  @ConditionalOnExpression(ApiTokenMode.AUTHENTICATION_ENABLED_EXPRESSION)
  public ApiTokenRateLimiter apiTokenRateLimiter(
      ApiTokenProperties properties, JedisPool jedisPool, Registry registry) {
    // The inner limiter is deliberately not a bean: RateLimiterConfig injects RateLimiter by type.
    return new ApiTokenRateLimiter(
        properties.getRateLimit(), new RedisRateLimiter(jedisPool), registry);
  }

  /**
   * Prevent Boot from auto-registering this filter as a standalone servlet filter; it's already
   * wired into the {@code ApiTokenAuthConfigurerAdapter} chain and would otherwise run twice.
   */
  @Bean
  @ConditionalOnExpression(ApiTokenMode.AUTHENTICATION_ENABLED_EXPRESSION)
  public FilterRegistrationBean<ApiTokenAuthenticationFilter> apiTokenFilterRegistration(
      ApiTokenAuthenticationFilter filter) {
    FilterRegistrationBean<ApiTokenAuthenticationFilter> registration =
        new FilterRegistrationBean<>(filter);
    registration.setEnabled(false);
    return registration;
  }
}
