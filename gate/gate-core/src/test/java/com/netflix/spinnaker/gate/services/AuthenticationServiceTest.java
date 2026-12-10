/*
 * Copyright 2026 Spinnaker Authors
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

package com.netflix.spinnaker.gate.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.netflix.spectator.api.DefaultRegistry;
import com.netflix.spectator.api.Registry;
import com.netflix.spinnaker.fiat.model.UserPermission;
import com.netflix.spinnaker.fiat.model.resources.ServiceAccount;
import com.netflix.spinnaker.fiat.shared.FiatPermissionEvaluator;
import com.netflix.spinnaker.fiat.shared.FiatService;
import com.netflix.spinnaker.fiat.shared.FiatStatus;
import com.netflix.spinnaker.gate.services.internal.Front50Service;
import com.netflix.spinnaker.kork.core.RetrySupport;
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerNetworkException;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import retrofit2.mock.Calls;

class AuthenticationServiceTest {
  private FiatStatus fiatStatus;
  private FiatService fiatService;
  private FiatPermissionEvaluator permissionEvaluator;
  private Front50Service front50Service;
  private Registry registry;
  private AuthenticationService subject;

  @BeforeEach
  void setUp() {
    fiatStatus = mock(FiatStatus.class);
    when(fiatStatus.isEnabled()).thenReturn(true);
    fiatService = mock(FiatService.class);
    permissionEvaluator = mock(FiatPermissionEvaluator.class);
    front50Service = mock(Front50Service.class);
    registry = new DefaultRegistry();
    subject =
        new AuthenticationService(
            fiatStatus,
            fiatService,
            permissionEvaluator,
            front50Service,
            registry,
            new RetrySupport(),
            Duration.ZERO);
  }

  @Test
  void loginCallsFiatInvalidatesThePermissionAndRecordsSuccess() {
    when(fiatService.loginUser("jdoe")).thenReturn(Calls.response((Void) null));

    subject.login("oauth2", "jdoe");

    verify(fiatService).loginUser("jdoe");
    verify(permissionEvaluator).invalidatePermission("jdoe");
    assertThat(loginCount("oauth2", "true")).isEqualTo(1);
  }

  @Test
  void loginWithRolesSendsTheRoles() {
    when(fiatService.loginWithRoles("jdoe", List.of("a", "b")))
        .thenReturn(Calls.response((Void) null));

    subject.loginWithRoles("x509", "jdoe", List.of("a", "b"));

    verify(fiatService).loginWithRoles("jdoe", List.of("a", "b"));
    assertThat(loginCount("x509", "true")).isEqualTo(1);
  }

  @Test
  void loginWithRolesIfPresentLetsFiatResolveRolesWhenThereAreNone() {
    when(fiatService.loginUser("jdoe")).thenReturn(Calls.response((Void) null));

    subject.loginWithRolesIfPresent("oauth2", "jdoe", List.of());

    verify(fiatService).loginUser("jdoe");
    verify(fiatService, never()).loginWithRoles(any(), any());
  }

  @Test
  void usesTheDedicatedLoginClientWhenOneIsConfigured() {
    FiatService loginClient = mock(FiatService.class);
    when(loginClient.loginUser("jdoe")).thenReturn(Calls.response((Void) null));
    subject.setFiatLoginService(loginClient);

    subject.login("oauth2", "jdoe");

    verify(loginClient).loginUser("jdoe");
    verifyNoInteractions(fiatService);
  }

  @Test
  void rejectsNullAndBlankUsernamesWithoutCallingFiat() {
    assertThatThrownBy(() -> subject.login("oauth2", null))
        .isInstanceOf(BadCredentialsException.class);
    assertThatThrownBy(() -> subject.login("oauth2", "  "))
        .isInstanceOf(BadCredentialsException.class);
    assertThatThrownBy(() -> subject.loginWithRoles("saml", "", List.of("a")))
        .isInstanceOf(BadCredentialsException.class);

    verifyNoInteractions(fiatService);
  }

  @Test
  void doesNothingWhenFiatIsDisabled() {
    when(fiatStatus.isEnabled()).thenReturn(false);

    subject.login("oauth2", "jdoe");
    subject.logout("jdoe");

    verifyNoInteractions(fiatService);
    assertThat(subject.resolveAuthorities("jdoe")).isEmpty();
  }

  @Test
  void retriesAFailedLoginBeforeSucceeding() {
    when(fiatService.loginUser("jdoe"))
        .thenReturn(Calls.failure(new IOException("boom")))
        .thenReturn(Calls.failure(new IOException("boom")))
        .thenReturn(Calls.response((Void) null));

    subject.login("ldap", "jdoe");

    verify(fiatService, times(3)).loginUser("jdoe");
    assertThat(loginCount("ldap", "true")).isEqualTo(1);
  }

  @Test
  void failsAfterTheLoginAttemptsAreExhausted() {
    when(fiatService.loginUser("jdoe"))
        .thenAnswer(invocation -> Calls.failure(new IOException("boom")));

    assertThatThrownBy(() -> subject.login("iap", "jdoe"))
        .isInstanceOf(SpinnakerNetworkException.class);

    verify(fiatService, times(AuthenticationService.LOGIN_ATTEMPTS)).loginUser("jdoe");
    verify(permissionEvaluator, never()).invalidatePermission(any());
    assertThat(loginCount("iap", "false")).isEqualTo(1);
  }

  @Test
  void resolveAuthoritiesReadsThePermissionFreshFromFiat() {
    var userPermission = new UserPermission();
    userPermission.setId("jdoe");
    var permission = userPermission.getView();
    when(permissionEvaluator.getPermission("jdoe")).thenReturn(permission);

    assertThat(subject.resolveAuthorities("jdoe")).isEqualTo(permission.toGrantedAuthorities());
    verify(permissionEvaluator).invalidatePermission("jdoe");
  }

  @Test
  void resolveAuthoritiesFailsWhenFiatKnowsNoSuchUser() {
    assertThatThrownBy(() -> subject.resolveAuthorities("ghost"))
        .isInstanceOf(UsernameNotFoundException.class);
  }

  @Test
  void logoutRevokesThePermission() {
    when(fiatService.logoutUser("jdoe")).thenReturn(Calls.response((Void) null));

    subject.logout("jdoe");

    verify(fiatService).logoutUser("jdoe");
    verify(permissionEvaluator).invalidatePermission("jdoe");
  }

  @Test
  void recognisesServiceAccountsCaseInsensitively() {
    when(front50Service.getServiceAccounts())
        .thenReturn(Calls.response(List.of(new ServiceAccount().setName("svc@example.com"))));

    assertThat(subject.isServiceAccount("SVC@example.com")).isTrue();
  }

  @Test
  void aUserThatIsNotAServiceAccountIsNotOne() {
    when(front50Service.getServiceAccounts())
        .thenReturn(Calls.response(List.of(new ServiceAccount().setName("svc@example.com"))));

    assertThat(subject.isServiceAccount("jdoe@example.com")).isFalse();
  }

  @Test
  void treatsAFront50FailureAsNotAServiceAccount() {
    when(front50Service.getServiceAccounts())
        .thenAnswer(invocation -> Calls.failure(new IOException("boom")));

    assertThat(subject.isServiceAccount("svc@example.com")).isFalse();
  }

  @Test
  void aNullNameOrDisabledFiatIsNeverAServiceAccount() {
    assertThat(subject.isServiceAccount(null)).isFalse();

    when(fiatStatus.isEnabled()).thenReturn(false);
    assertThat(subject.isServiceAccount("svc@example.com")).isFalse();
    verifyNoInteractions(front50Service);
  }

  private double loginCount(String type, String success) {
    return registry
        .counter(registry.createId("fiat.login").withTag("type", type).withTag("success", success))
        .count();
  }
}
