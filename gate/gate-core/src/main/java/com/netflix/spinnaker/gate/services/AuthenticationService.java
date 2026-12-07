/*
 * Copyright 2023 Apple, Inc.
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
 *
 */

package com.netflix.spinnaker.gate.services;

import com.netflix.spectator.api.Registry;
import com.netflix.spinnaker.fiat.shared.FiatPermissionEvaluator;
import com.netflix.spinnaker.fiat.shared.FiatService;
import com.netflix.spinnaker.fiat.shared.FiatStatus;
import com.netflix.spinnaker.gate.retrofit.UpstreamBadRequest;
import com.netflix.spinnaker.gate.services.internal.Front50Service;
import com.netflix.spinnaker.kork.core.RetrySupport;
import com.netflix.spinnaker.kork.retrofit.Retrofit2SyncCall;
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerServerException;
import com.netflix.spinnaker.security.AuthenticatedRequest;
import java.time.Duration;
import java.util.Collection;
import java.util.Set;
import java.util.function.Supplier;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Component;
import retrofit2.Call;

/**
 * The single place where Gate logs a user in to (and out of) Fiat, whatever mechanism authenticated
 * them.
 *
 * <p>Every login retries and records the {@code fiat.login} metric tagged with the authentication
 * {@code type}, so the mechanisms (oauth2, x509, saml, ldap, iap) no longer differ in how they
 * treat a Fiat outage: once the retries are exhausted the login fails.
 */
@Log4j2
@Component
public class AuthenticationService {
  static final int LOGIN_ATTEMPTS = 5;
  static final Duration LOGIN_RETRY_BACKOFF = Duration.ofSeconds(2);

  private final FiatStatus fiatStatus;
  private final FiatService fiatService;
  private final FiatPermissionEvaluator permissionEvaluator;
  private final Front50Service front50Service;
  // TODO: move to a Micrometer MeterRegistry with the rest of Gate's metrics (Spectator is
  // deprecated, see CODE_STYLE.md section 16). Kept as is so the fiat.login metric does not change.
  private final Registry registry;
  private final RetrySupport retrySupport;
  private final Duration retryBackoff;

  private FiatService fiatLoginService;

  @Autowired
  public AuthenticationService(
      FiatStatus fiatStatus,
      FiatService fiatService,
      FiatPermissionEvaluator permissionEvaluator,
      Front50Service front50Service,
      Registry registry) {
    this(
        fiatStatus,
        fiatService,
        permissionEvaluator,
        front50Service,
        registry,
        new RetrySupport(),
        LOGIN_RETRY_BACKOFF);
  }

  AuthenticationService(
      FiatStatus fiatStatus,
      FiatService fiatService,
      FiatPermissionEvaluator permissionEvaluator,
      Front50Service front50Service,
      Registry registry,
      RetrySupport retrySupport,
      Duration retryBackoff) {
    this.fiatStatus = fiatStatus;
    this.fiatService = fiatService;
    this.permissionEvaluator = permissionEvaluator;
    this.front50Service = front50Service;
    this.registry = registry;
    this.retrySupport = retrySupport;
    this.retryBackoff = retryBackoff;
  }

  @Autowired(required = false)
  public void setFiatLoginService(@Qualifier("fiatLoginService") FiatService fiatLoginService) {
    this.fiatLoginService = fiatLoginService;
  }

  /**
   * Logs the user in to Fiat, letting Fiat resolve their roles.
   *
   * @param type the authentication mechanism, used as the {@code type} tag of {@code fiat.login}
   */
  public void login(String type, String username) {
    login(type, username, () -> fiatLogin().loginUser(username), Set.of());
  }

  /** Logs the user in to Fiat with the roles the authentication mechanism supplied. */
  public void loginWithRoles(String type, String username, Collection<String> roles) {
    login(type, username, () -> fiatLogin().loginWithRoles(username, roles), roles);
  }

  /** Logs in with the roles when there are any, otherwise lets Fiat resolve them. */
  public void loginWithRolesIfPresent(String type, String username, Collection<String> roles) {
    if (roles == null || roles.isEmpty()) {
      login(type, username);
    } else {
      loginWithRoles(type, username, roles);
    }
  }

  public void logout(String username) {
    if (!fiatStatus.isEnabled()) {
      return;
    }
    try {
      Retrofit2SyncCall.execute(fiatLogin().logoutUser(username));
      permissionEvaluator.invalidatePermission(username);
    } catch (SpinnakerServerException e) {
      throw UpstreamBadRequest.classifyError(e);
    }
  }

  /**
   * Reads back the authorities Fiat holds for a user that was just logged in, bypassing the local
   * permission cache.
   *
   * @throws UsernameNotFoundException when Fiat has no such user
   */
  public Collection<? extends GrantedAuthority> resolveAuthorities(String username) {
    if (!fiatStatus.isEnabled()) {
      return Set.of();
    }
    permissionEvaluator.invalidatePermission(username);
    var permission = permissionEvaluator.getPermission(username);
    if (permission == null) {
      throw new UsernameNotFoundException(
          String.format("No user found in Fiat named '%s'", username));
    }
    return permission.toGrantedAuthorities();
  }

  /**
   * Whether the name belongs to a Front50 service account. Service accounts are already logged in
   * to Fiat, so mechanisms skip {@link #login} for them.
   */
  public boolean isServiceAccount(String username) {
    if (username == null || !fiatStatus.isEnabled()) {
      return false;
    }
    try {
      var serviceAccounts = Retrofit2SyncCall.execute(front50Service.getServiceAccounts());
      return serviceAccounts != null
          && serviceAccounts.stream().anyMatch(sa -> username.equalsIgnoreCase(sa.getName()));
    } catch (SpinnakerServerException e) {
      log.warn("Could not get list of service accounts.", e);
      return false;
    }
  }

  private void login(
      String type, String username, Supplier<Call<Void>> loginCall, Collection<String> roles) {
    if (!fiatStatus.isEnabled()) {
      return;
    }
    // Fiat rejects a blank user, and retrying that would only stall the login.
    if (username == null || username.isBlank()) {
      throw new BadCredentialsException("Cannot log in to Fiat without a username");
    }

    var id = registry.createId("fiat.login").withTag("type", type);
    try {
      retrySupport.retry(
          () ->
              AuthenticatedRequest.allowAnonymous(
                  () -> {
                    try {
                      Retrofit2SyncCall.execute(loginCall.get());
                    } catch (SpinnakerServerException e) {
                      throw UpstreamBadRequest.classifyError(e);
                    }
                    permissionEvaluator.invalidatePermission(username);
                    return null;
                  }),
          LOGIN_ATTEMPTS,
          retryBackoff,
          false);
      log.debug(
          "Successful {} authentication (user: {}, roleCount: {}, roles: {})",
          type,
          username,
          roles.size(),
          roles);
      id = id.withTag("success", true);
    } catch (RuntimeException e) {
      log.debug(
          "Unsuccessful {} authentication (user: {}, roleCount: {}, roles: {})",
          type,
          username,
          roles.size(),
          roles,
          e);
      id = id.withTag("success", false);
      throw e;
    } finally {
      registry.counter(id).increment();
    }
  }

  private FiatService fiatLogin() {
    return fiatLoginService != null ? fiatLoginService : fiatService;
  }
}
