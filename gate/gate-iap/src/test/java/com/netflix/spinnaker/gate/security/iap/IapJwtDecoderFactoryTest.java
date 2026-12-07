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

package com.netflix.spinnaker.gate.security.iap;

import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.spinnaker.gate.security.iap.IapSsoConfig.IapSecurityConfigProperties;
import java.time.Instant;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;

class IapJwtDecoderFactoryTest {

  private final IapSecurityConfigProperties properties = properties();
  private final OAuth2TokenValidator<Jwt> validator = IapJwtDecoderFactory.validator(properties);

  @Test
  void acceptsAValidToken() {
    assertThat(isValid(c -> {})).isTrue();
  }

  @Test
  void rejectsAnotherIssuer() {
    assertThat(isValid(c -> c.put("iss", "https://evil.example.com"))).isFalse();
  }

  @Test
  void rejectsAnotherAudience() {
    assertThat(isValid(c -> c.put("aud", java.util.List.of("other")))).isFalse();
  }

  @Test
  void rejectsAMissingAudience() {
    assertThat(isValid(c -> c.remove("aud"))).isFalse();
  }

  @Test
  void rejectsAnExpiredToken() {
    assertThat(
            isValid(
                c -> {
                  c.put("iat", Instant.now().minusSeconds(400));
                  c.put("exp", Instant.now().minusSeconds(100));
                }))
        .isFalse();
  }

  @Test
  void acceptsAnExpiredTokenWithinTheSkew() {
    assertThat(
            isValid(
                c -> {
                  c.put("iat", Instant.now().minusSeconds(400));
                  c.put("exp", Instant.now().minusMillis(5000));
                }))
        .isTrue();
  }

  @Test
  void rejectsATokenIssuedInTheFuture() {
    assertThat(isValid(c -> c.put("iat", Instant.now().plusSeconds(100)))).isFalse();
  }

  @Test
  void acceptsATokenIssuedInTheFutureWithinTheSkew() {
    assertThat(isValid(c -> c.put("iat", Instant.now().plusMillis(5000)))).isTrue();
  }

  @Test
  void rejectsAMissingIssuedAt() {
    assertThat(isValid(c -> c.remove("iat"))).isFalse();
  }

  @Test
  void rejectsAMissingSubject() {
    assertThat(isValid(c -> c.remove("sub"))).isFalse();
  }

  private boolean isValid(Consumer<Map<String, Object>> customizer) {
    Map<String, Object> claims = new java.util.HashMap<>();
    claims.put("iss", "https://cloud.google.com/iap");
    claims.put("aud", java.util.List.of("test_audience"));
    claims.put("sub", "subject");
    claims.put("iat", Instant.now().minusSeconds(10));
    claims.put("exp", Instant.now().plusSeconds(300));
    customizer.accept(claims);

    Jwt.Builder jwt = Jwt.withTokenValue("token").header("alg", "ES256");
    claims.forEach(jwt::claim);
    // Jwt requires at least one claim; "sub" may have been removed, so always carry one.
    jwt.claim("email", "user@example.com");
    return !validator.validate(jwt.build()).hasErrors();
  }

  private static IapSecurityConfigProperties properties() {
    IapSecurityConfigProperties properties = new IapSecurityConfigProperties();
    properties.setIssuerId("https://cloud.google.com/iap");
    properties.setAudience("test_audience");
    properties.setIssuedAtTimeAllowedSkew(30000L);
    properties.setExpirationTimeAllowedSkew(30000L);
    return properties;
  }
}
