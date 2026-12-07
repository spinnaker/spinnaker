/*
 * Copyright 2026 Spinnaker.io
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

package com.netflix.spinnaker.gate.security;

import com.netflix.spinnaker.gate.config.AuthConfig;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.lang.Nullable;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * The one security filter chain for the login mechanism that is enabled, if any. The module that
 * provides a {@link LoginMechanism} imports this configuration.
 *
 * <p>Only one mechanism can be enabled: each of them used to build its own chain over the same
 * requests, so only the first would ever have run.
 */
@Configuration
@EnableWebSecurity
public class LoginSecurityConfig {

  // ManagedDeliverySchemaEndpointConfiguration#schemaSecurityFilterChain should go first
  @Bean
  @Order(3)
  @Nullable
  public SecurityFilterChain loginSecurityFilterChain(
      HttpSecurity http, AuthConfig authConfig, ObjectProvider<LoginMechanism> mechanisms)
      throws Exception {
    List<LoginMechanism> enabled = mechanisms.orderedStream().collect(Collectors.toList());
    if (enabled.isEmpty()) {
      // Gate scans this configuration even when no login module is on the classpath or enabled.
      // A null bean is left out of the chains Spring Security collects.
      return null;
    }
    if (enabled.size() > 1) {
      throw new IllegalStateException(
          "Only one login mechanism can be enabled, but found "
              + enabled.stream().map(LoginMechanism::name).collect(Collectors.toList())
              + ". Enable only one of oauth2, saml, ldap, basic form and IAP.");
    }
    authConfig.configure(http);
    enabled.get(0).configure(http);
    return http.build();
  }
}
