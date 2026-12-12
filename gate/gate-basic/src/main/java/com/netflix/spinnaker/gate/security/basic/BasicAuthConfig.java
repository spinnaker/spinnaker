/*
 * Copyright 2018 Google, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License")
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

package com.netflix.spinnaker.gate.security.basic;

import com.netflix.spinnaker.gate.config.AuthConfig;
import com.netflix.spinnaker.gate.security.SpinnakerAuthConfig;
import com.netflix.spinnaker.kork.annotations.VisibleForTesting;
import com.netflix.spinnaker.security.SpinnakerAuthorities;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.security.autoconfigure.SecurityProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;

@ConditionalOnExpression("${security.basicform.enabled:false}")
@Configuration
@SpinnakerAuthConfig
@EnableWebSecurity
public class BasicAuthConfig {

  @VisibleForTesting protected final AuthConfig authConfig;

  private final UserDetailsService userDetailsService;

  @Autowired
  public BasicAuthConfig(AuthConfig authConfig, SecurityProperties securityProperties) {
    this.authConfig = authConfig;
    this.userDetailsService = singleUser(securityProperties);
  }

  /** The one user configured with {@code spring.security.user.*}. */
  private static UserDetailsService singleUser(SecurityProperties securityProperties) {
    SecurityProperties.User user = securityProperties.getUser();
    if (user == null) {
      throw new AuthenticationServiceException("User credentials are not configured");
    }
    return new InMemoryUserDetailsManager(
        User.withUsername(user.getName())
            .password(
                PasswordEncoderFactories.createDelegatingPasswordEncoder()
                    .encode(user.getPassword()))
            .authorities(SpinnakerAuthorities.forRolesAndAccounts(List.of("USER"), null))
            .build());
  }

  @Bean
  // ManagedDeliverySchemaEndpointConfiguration#schemaSecurityFilterChain should go first
  @Order(3)
  public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
    // Configure request cache to save original requests.  This enables the "continue" by doing a
    // session lookup
    // See: https://stackoverflow.com/a/75228661
    HttpSessionRequestCache requestCache = new HttpSessionRequestCache();
    requestCache.setMatchingRequestParameterName(null);
    http.formLogin(
            form ->
                form
                    // Serve the branded Spinnaker login page (see LoginController) instead of the
                    // default Spring Security one. POST /login still processes the
                    // username/password
                    // form. permitAll() grants access to the login page, the login processing URL
                    // and
                    // the failure URL.
                    .loginPage("/login")
                    .permitAll())
        .requestCache(cache -> cache.requestCache(requestCache))
        .userDetailsService(userDetailsService)
        .httpBasic(
            basic ->
                basic.authenticationEntryPoint(new LoginUrlAuthenticationEntryPoint("/login")));
    authConfig.configure(http);
    return http.build();
  }
}
