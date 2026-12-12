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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.gate.services.AuthenticationService;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;

class IapJwtAuthenticationConverterTest {

  private final AuthenticationService authenticationService = mock(AuthenticationService.class);
  private final IapJwtAuthenticationConverter converter =
      new IapJwtAuthenticationConverter(authenticationService);

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void logsTheEmailInToFiat() {
    Authentication authentication = converter.convert(jwt("user@example.com"));

    assertThat(authentication).isInstanceOf(PreAuthenticatedAuthenticationToken.class);
    assertThat(authentication.getName()).isEqualTo("user@example.com");
    assertThat(authentication.isAuthenticated()).isTrue();
    verify(authenticationService).login("iap", "user@example.com");
  }

  @Test
  void skipsTheFiatLoginForAServiceAccount() {
    when(authenticationService.isServiceAccount("sa@project.iam.gserviceaccount.com"))
        .thenReturn(true);

    converter.convert(jwt("sa@project.iam.gserviceaccount.com"));

    verify(authenticationService, never()).login("iap", "sa@project.iam.gserviceaccount.com");
  }

  @Test
  void skipsTheFiatLoginWhenTheSessionAlreadyHasTheUser() {
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken("user@example.com", "x", List.of()));

    converter.convert(jwt("user@example.com"));

    verify(authenticationService, never()).login("iap", "user@example.com");
  }

  @Test
  void logsInAgainWhenTheSessionHasAnotherUser() {
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken("someone@example.com", "x", List.of()));

    converter.convert(jwt("user@example.com"));

    verify(authenticationService).login("iap", "user@example.com");
  }

  @Test
  void rejectsATokenWithoutAnEmail() {
    Jwt jwt = Jwt.withTokenValue("token").header("alg", "ES256").subject("subject").build();

    assertThatThrownBy(() -> converter.convert(jwt)).isInstanceOf(BadCredentialsException.class);
    verify(authenticationService, never()).login("iap", null);
  }

  private static Jwt jwt(String email) {
    return Jwt.withTokenValue("token")
        .header("alg", "ES256")
        .subject("subject")
        .claim("email", email)
        .build();
  }
}
