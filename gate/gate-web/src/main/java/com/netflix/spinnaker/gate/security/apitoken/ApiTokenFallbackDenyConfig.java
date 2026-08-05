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

import com.netflix.spinnaker.gate.config.AuthConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;

/**
 * Catch-all chain that rejects unauthenticated requests with 401 whenever this Gate authenticates
 * API tokens.
 *
 * <p>{@link ApiTokenAuthConfigurerAdapter} narrows its request matcher to token-bearing requests
 * only, yet is annotated {@code @SpinnakerAuthConfig}, which suppresses anonymous access. Without
 * this chain, a deployment where API tokens are the only enabled auth mechanism leaves tokenless
 * requests matching <em>no</em> filter chain at all, so they reach controllers with an empty {@code
 * SecurityContext} instead of being rejected. Enabling API tokens already rules out anonymous
 * access, so denying is the only coherent outcome here.
 *
 * <p>Registered at {@link Ordered#LOWEST_PRECEDENCE} minus one so any real auth mechanism
 * (basicform, OAuth2, SAML, LDAP, x509, IAP, header), all of which match every request at a lower
 * order, wins first and keeps its own login/redirect behaviour. This chain is therefore unreachable
 * — and behaviour unchanged — whenever a primary auth method is configured.
 *
 * <p>Only registered when this Gate authenticates tokens ({@code api-tokens.mode} of {@link
 * ApiTokenMode#AUTH auth} or {@link ApiTokenMode#BOTH both}). A {@link ApiTokenMode#UI ui} Gate has
 * no token chain, so nothing suppresses anonymous access and there is no hole to plug — it behaves
 * exactly as it would with API tokens switched off.
 *
 * <p>Authorization rules come from {@link AuthConfig#configure(HttpSecurity)}, so the endpoints it
 * permits anonymously stay reachable without a token: {@code /health}, {@code /error}, preflight
 * {@code OPTIONS}, and — unless {@code security.webhooks.default-auth-enabled=true} — {@code POST
 * /webhooks/**} and the notification callbacks.
 */
@ConditionalOnProperty("api-tokens.enabled")
@ConditionalOnExpression(ApiTokenMode.AUTHENTICATION_ENABLED_EXPRESSION)
@Configuration
@EnableWebSecurity
public class ApiTokenFallbackDenyConfig {

  @Autowired AuthConfig authConfig;

  @Bean
  @Order(Ordered.LOWEST_PRECEDENCE - 1)
  SecurityFilterChain apiTokenFallbackDenySecurityFilterChain(HttpSecurity http) throws Exception {
    // Reuse AuthConfig's rules so the permitAll set can't drift from the other chains, but skip
    // FiatSessionFilter: this chain is stateless, so it would only ever log about the absent user.
    authConfig.configure(http, false);

    return http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .exceptionHandling(
            eh -> eh.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
        .build();
  }
}
