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

import org.springframework.security.config.annotation.web.builders.HttpSecurity;

/**
 * How users and API clients log in to Gate: OAuth2, SAML, LDAP, form/basic or IAP. Each enabled
 * module contributes one, and {@link LoginSecurityConfig} applies it to the single security filter
 * chain that Gate builds around {@link com.netflix.spinnaker.gate.config.AuthConfig}.
 */
public interface LoginMechanism {

  /** Names the mechanism in the error for conflicting ones. */
  String name();

  void configure(HttpSecurity http) throws Exception;

  @FunctionalInterface
  interface Configurer {
    void configure(HttpSecurity http) throws Exception;
  }

  static LoginMechanism of(String name, Configurer configurer) {
    return new LoginMechanism() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public void configure(HttpSecurity http) throws Exception {
        configurer.configure(http);
      }

      @Override
      public String toString() {
        return name;
      }
    };
  }
}
