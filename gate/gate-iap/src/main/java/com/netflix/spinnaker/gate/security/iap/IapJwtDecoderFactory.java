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

import com.netflix.spinnaker.gate.security.iap.IapSsoConfig.IapSecurityConfigProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Builds the {@link JwtDecoder} for the signed header that Cloud IAP adds to a request: an ES256
 * signature against IAP's public keys, the issuer, the audience Gate is configured for, and the
 * issue and expiry times within the allowed clock skew. See <a
 * href="https://cloud.google.com/iap/docs/signed-headers-howto#verifying_the_jwt_payload">Verifying
 * the JWT payload</a>.
 */
final class IapJwtDecoderFactory {

  private IapJwtDecoderFactory() {}

  /** The keys are fetched, and cached by the decoder, on the first token. */
  static JwtDecoder create(IapSecurityConfigProperties properties) {
    NimbusJwtDecoder decoder =
        NimbusJwtDecoder.withJwkSetUri(properties.getIapVerifyKeyUrl())
            .jwsAlgorithm(SignatureAlgorithm.ES256)
            .build();
    decoder.setJwtValidator(validator(properties));
    return decoder;
  }

  static OAuth2TokenValidator<Jwt> validator(IapSecurityConfigProperties properties) {
    return new DelegatingOAuth2TokenValidator<>(
        new JwtIssuerValidator(properties.getIssuerId()),
        new JwtClaimValidator<List<String>>(
            JwtClaimNames.AUD, aud -> aud != null && aud.contains(properties.getAudience())),
        new JwtClaimValidator<>(JwtClaimNames.SUB, Objects::nonNull),
        new JwtClaimValidator<>(JwtClaimNames.EXP, Objects::nonNull),
        new JwtTimestampValidator(Duration.ofMillis(properties.getExpirationTimeAllowedSkew())),
        new JwtClaimValidator<Instant>(
            JwtClaimNames.IAT,
            iat ->
                iat != null
                    && iat.isBefore(
                        Instant.now().plusMillis(properties.getIssuedAtTimeAllowedSkew()))));
  }
}
