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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.gate.config.AuthConfig;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;

class LoginSecurityConfigTest {

  private final LoginSecurityConfig config = new LoginSecurityConfig();
  private final HttpSecurity http = mock(HttpSecurity.class);
  private final AuthConfig authConfig = mock(AuthConfig.class);

  @Test
  void hasNoChainWithoutALoginMechanism() throws Exception {
    assertThat(config.loginSecurityFilterChain(http, authConfig, mechanisms())).isNull();
  }

  @Test
  void rejectsMoreThanOneLoginMechanism() {
    assertThatThrownBy(
            () ->
                config.loginSecurityFilterChain(
                    http,
                    authConfig,
                    mechanisms(
                        LoginMechanism.of("ldap", h -> {}), LoginMechanism.of("saml", h -> {}))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ldap")
        .hasMessageContaining("saml");
  }

  @Test
  void appliesAuthConfigThenTheMechanism() throws Exception {
    StringBuilder calls = new StringBuilder();
    org.mockito.Mockito.doAnswer(
            i -> {
              calls.append("authConfig;");
              return null;
            })
        .when(authConfig)
        .configure(http);

    config.loginSecurityFilterChain(
        http, authConfig, mechanisms(LoginMechanism.of("basic", h -> calls.append("basic;"))));

    assertThat(calls).hasToString("authConfig;basic;");
    verify(http).build();
  }

  @SuppressWarnings("unchecked")
  private static ObjectProvider<LoginMechanism> mechanisms(LoginMechanism... mechanisms) {
    ObjectProvider<LoginMechanism> provider = mock(ObjectProvider.class);
    when(provider.orderedStream()).thenAnswer(i -> Stream.of(mechanisms));
    return provider;
  }
}
