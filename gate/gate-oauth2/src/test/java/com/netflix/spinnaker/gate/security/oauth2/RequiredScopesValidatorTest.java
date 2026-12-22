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

package com.netflix.spinnaker.gate.security.oauth2;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

class RequiredScopesValidatorTest {

  private final RequiredScopesValidator validator = new RequiredScopesValidator(List.of("access"));

  @Test
  void acceptsTheScopeInAnEntraScpString() {
    assertThat(validator.validate(jwt("scp", "access other")).hasErrors()).isFalse();
  }

  @Test
  void acceptsTheScopeInAScopeString() {
    assertThat(validator.validate(jwt("scope", "openid access")).hasErrors()).isFalse();
  }

  @Test
  void acceptsTheScopeInAScopeList() {
    assertThat(validator.validate(jwt("scope", List.of("openid", "access"))).hasErrors()).isFalse();
  }

  @Test
  void rejectsATokenWithoutTheScope() {
    assertThat(validator.validate(jwt("scp", "other")).hasErrors()).isTrue();
  }

  @Test
  void rejectsATokenWithoutAnyScopeClaim() {
    assertThat(validator.validate(jwt("nickname", "x")).hasErrors()).isTrue();
  }

  @Test
  void requiresEveryConfiguredScope() {
    RequiredScopesValidator both = new RequiredScopesValidator(List.of("access", "write"));

    assertThat(both.validate(jwt("scp", "access write")).hasErrors()).isFalse();
    assertThat(both.validate(jwt("scp", "access")).hasErrors()).isTrue();
  }

  @Test
  void acceptsEverythingWithoutRequiredScopes() {
    assertThat(new RequiredScopesValidator(List.of()).validate(jwt("nickname", "x")).hasErrors())
        .isFalse();
  }

  private static Jwt jwt(String claim, Object value) {
    return Jwt.withTokenValue("token")
        .header("alg", "RS256")
        .subject("subject-1")
        .claim(claim, value)
        .issuedAt(Instant.now().minusSeconds(60))
        .expiresAt(Instant.now().plusSeconds(3600))
        .build();
  }
}
