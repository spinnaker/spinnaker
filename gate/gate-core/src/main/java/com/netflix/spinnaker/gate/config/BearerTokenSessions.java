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

package com.netflix.spinnaker.gate.config;

import org.springframework.security.config.Customizer;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.oauth2.server.resource.OAuth2ResourceServerConfigurer;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.context.DelegatingSecurityContextRepository;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * Configures a chain's {@code oauth2ResourceServer()} so that the authentication of a bearer
 * request is kept, both for the rest of the request and in the session.
 *
 * <p>Spring Security's bearer token filter saves the authentication to request attributes only,
 * which is stateless. Gate keeps the session, so that a client that sends the session cookie does
 * not authenticate (and log in to Fiat) again on every request
 * (https://github.com/spinnaker/spinnaker/issues/7994), and so that an async or error dispatch,
 * which Spring Security authorizes again, still sees the user. The authentication must not be a
 * {@code @Transient} one, such as {@code BearerTokenAuthentication} or {@code
 * JwtAuthenticationToken}, which Spring Security never saves to a session.
 */
public final class BearerTokenSessions {

  private BearerTokenSessions() {}

  public static void oauth2ResourceServer(
      HttpSecurity http, Customizer<OAuth2ResourceServerConfigurer<HttpSecurity>> resourceServer)
      throws Exception {
    SecurityContextRepository repository =
        new DelegatingSecurityContextRepository(
            new RequestAttributeSecurityContextRepository(),
            new HttpSessionSecurityContextRepository());
    http.securityContext(context -> context.securityContextRepository(repository))
        .oauth2ResourceServer(
            configurer -> {
              resourceServer.customize(configurer);
              // The configurer doesn't take the repository of the securityContext() above.
              configurer.withObjectPostProcessor(
                  new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                    @Override
                    public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
                      filter.setSecurityContextRepository(repository);
                      return filter;
                    }
                  });
            });
  }
}
