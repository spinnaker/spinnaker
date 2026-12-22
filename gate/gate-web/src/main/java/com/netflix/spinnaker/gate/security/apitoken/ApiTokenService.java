/*
 * Copyright 2026 DoorDash, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.gate.security.apitoken;

import com.netflix.spinnaker.fiat.model.resources.Role;
import com.netflix.spinnaker.gate.services.PermissionService;
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerHttpException;
import com.netflix.spinnaker.security.AuthenticatedRequest;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;

/**
 * Resolves API token hashes to {@link TokenRecord}s, using Redis as the authoritative store
 * (revocation is therefore instantly visible across all Gate replicas).
 *
 * <p>When {@code api-tokens.reject-if-no-principal-permissions} is {@code true}, Fiat is called at
 * most once per {@code reject-check-interval-seconds} per token; the last-check timestamp is stored
 * on the token record so the throttle is shared across replicas.
 */
@Slf4j
public class ApiTokenService {

  private final RedisApiTokenRepository redisRepo;
  private final PermissionService permissionService;
  private final ApiTokenProperties properties;

  /**
   * Fire-and-forget executor for {@code lastUsedAt} updates so the auth hot path is never blocked
   * on a Redis write. Instance-scoped so {@link #shutdownAsyncPool()} drains it on context refresh.
   */
  private final ExecutorService asyncPool =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "api-token-lastused-updater");
            t.setDaemon(true);
            return t;
          });

  public ApiTokenService(
      RedisApiTokenRepository redisRepo,
      PermissionService permissionService,
      ApiTokenProperties properties) {
    this.redisRepo = redisRepo;
    this.permissionService = permissionService;
    this.properties = properties;
  }

  /**
   * Resolve a SHA-256 hex hash to a {@link TokenRecord}. Returns empty if the hash is unknown in
   * Redis, or if the principal no longer has Fiat permissions (when {@code
   * reject-if-no-principal-permissions} is enabled and the check interval has elapsed).
   *
   * @param tokenHash SHA-256 hex of the raw token value
   */
  public Optional<TokenRecord> resolveByHash(String tokenHash) {
    Optional<TokenRecord> opt = redisRepo.findByHash(tokenHash);
    if (opt.isEmpty()) {
      return Optional.empty();
    }

    TokenRecord record = opt.get();

    if (properties.isRejectIfNoPrincipalPermissions()) {
      boolean checkNeeded = isFiatCheckNeeded(record);
      if (checkNeeded) {
        if (!principalHasPermissions(record.getPrincipalId())) {
          log.info(
              "Rejecting API token id={} — principal '{}' has no Fiat permissions",
              record.getId(),
              record.getPrincipalId());
          return Optional.empty();
        }
        Instant now = Instant.now();
        try {
          redisRepo.updateLastFiatCheck(record.getId(), tokenHash, now);
        } catch (RedisApiTokenRepository.TokenOperationFailedException e) {
          log.debug("Fiat-check timestamp update lost WATCH race; skipping — request proceeds", e);
        }
        record.setLastFiatCheckAt(now.toString());
      }
    }

    return opt;
  }

  /**
   * Returns {@code true} if the principal has at least one Fiat permission, or if Fiat is disabled.
   *
   * <ul>
   *   <li><b>404</b> — user definitively absent from Fiat; returns {@code false}.
   *   <li><b>Any other error</b> — Fiat temporarily unavailable; fails open, returns {@code true}.
   * </ul>
   */
  public boolean principalHasPermissions(String principalId) {
    if (!permissionService.isEnabled()) {
      return true;
    }
    try {
      Set<Role.View> roles = permissionService.getRolesForTokenAuth(principalId);
      return roles != null && !roles.isEmpty();
    } catch (SpinnakerHttpException e) {
      if (e.getResponseCode() == 404) {
        log.info("Principal '{}' not found in Fiat (404) — treating as departed", principalId);
        return false;
      }
      log.warn(
          "Fiat returned HTTP {} for principal '{}' — failing open: {}",
          e.getResponseCode(),
          principalId,
          e.getMessage());
      return true;
    } catch (Exception e) {
      log.warn(
          "Could not reach Fiat for principal '{}' — failing open: {}",
          principalId,
          e.getMessage());
      return true;
    }
  }

  /** Whether this user may mint personal tokens at all. See {@link #mintingPolicyFor}. */
  public boolean canMintApiTokens(String username) {
    return mintingPolicyFor(username).canMint();
  }

  /**
   * Single source of truth for what a user may mint as a personal token — used by both {@code
   * AuthController.user} (UI) and {@code ApiTokenController} (POST enforcement) so the two views
   * can't drift.
   *
   * <ol>
   *   <li>Subsystem disabled, or this Gate doesn't manage tokens ({@link ApiTokenMode#AUTH}) →
   *       none.
   *   <li>Fiat admin → unrestricted.
   *   <li>Holds a role in {@code allowed-minting-roles} → unrestricted.
   *   <li>Holds a role in any {@code scoped-minting-rules} entry → restricted to the union of those
   *       entries' pipelines and scopes.
   *   <li>Otherwise → none.
   * </ol>
   */
  public MintingPolicy mintingPolicyFor(String username) {
    if (!properties.isEnabled() || !properties.getMode().isManagementEnabled()) {
      return MintingPolicy.NONE;
    }
    if (permissionService.isAdmin(username)) {
      return MintingPolicy.UNRESTRICTED;
    }
    List<String> unrestrictedRoles = nullToEmpty(properties.getAllowedMintingRoles());
    List<ApiTokenProperties.ScopedMintingRule> scopedRules =
        nullToEmpty(properties.getScopedMintingRules());
    if (unrestrictedRoles.isEmpty() && scopedRules.isEmpty()) {
      return MintingPolicy.NONE;
    }
    Collection<Role.View> userRoles = permissionService.getRoles(username);
    if (userRoles == null || userRoles.isEmpty()) {
      return MintingPolicy.NONE;
    }
    Set<String> roleNames = userRoles.stream().map(Role.View::getName).collect(Collectors.toSet());
    if (unrestrictedRoles.stream().anyMatch(roleNames::contains)) {
      return MintingPolicy.UNRESTRICTED;
    }
    Set<String> pipelines = new LinkedHashSet<>();
    Set<String> scopes = new LinkedHashSet<>();
    for (ApiTokenProperties.ScopedMintingRule rule : scopedRules) {
      if (nullToEmpty(rule.getRoles()).stream().anyMatch(roleNames::contains)) {
        pipelines.addAll(nullToEmpty(rule.getAllowedPipelines()));
        scopes.addAll(nullToEmpty(rule.getAllowedScopes()));
      }
    }
    return pipelines.isEmpty() && scopes.isEmpty()
        ? MintingPolicy.NONE
        : MintingPolicy.restrictedTo(new ArrayList<>(pipelines), new ArrayList<>(scopes));
  }

  /**
   * What access a token minted for this service account may have. The caller must separately check
   * that the user may mint service-account tokens.
   *
   * <ol>
   *   <li>Named in a {@code match-user-permissions} rule → unrestricted.
   *   <li>Named in any other {@code service-account-minting-rules} entry → restricted to the union
   *       of those entries' pipelines and scopes.
   *   <li>Not named → none if {@code require-service-account-minting-rule} is set, otherwise
   *       unrestricted.
   * </ol>
   */
  public MintingPolicy mintingPolicyForServiceAccount(String serviceAccount) {
    boolean matched = false;
    Set<String> pipelines = new LinkedHashSet<>();
    Set<String> scopes = new LinkedHashSet<>();
    for (ApiTokenProperties.ServiceAccountMintingRule rule :
        nullToEmpty(properties.getServiceAccountMintingRules())) {
      if (nullToEmpty(rule.getServiceAccounts()).stream()
          .anyMatch(name -> name.equalsIgnoreCase(serviceAccount))) {
        if (rule.isMatchUserPermissions()) {
          return MintingPolicy.UNRESTRICTED;
        }
        matched = true;
        pipelines.addAll(nullToEmpty(rule.getAllowedPipelines()));
        scopes.addAll(nullToEmpty(rule.getAllowedScopes()));
      }
    }
    if (matched) {
      return MintingPolicy.restrictedTo(new ArrayList<>(pipelines), new ArrayList<>(scopes));
    }
    return properties.isRequireServiceAccountMintingRule()
        ? MintingPolicy.NONE
        : MintingPolicy.UNRESTRICTED;
  }

  private static <T> List<T> nullToEmpty(List<T> list) {
    return list == null ? List.of() : list;
  }

  /**
   * Asynchronously update {@code lastUsedAt}. Best-effort; failures are swallowed. The task
   * propagates the originating request's MDC so async logs carry the same context.
   */
  public void touchLastUsedAsync(String tokenId, String sha256Hex) {
    asyncPool.submit(
        AuthenticatedRequest.propagate(
            () -> {
              try {
                redisRepo.updateLastUsed(tokenId, sha256Hex, Instant.now());
              } catch (Exception e) {
                log.debug("Failed to update lastUsedAt for token {}: {}", tokenId, e.getMessage());
              }
              return null;
            }));
  }

  /** Drain {@link #asyncPool} on bean destruction; best-effort with a short timeout. */
  @PreDestroy
  void shutdownAsyncPool() {
    asyncPool.shutdown();
    try {
      if (!asyncPool.awaitTermination(2, TimeUnit.SECONDS)) {
        log.warn("api-token-lastused-updater did not terminate in 2s; forcing shutdownNow()");
        asyncPool.shutdownNow();
      }
    } catch (InterruptedException e) {
      asyncPool.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private boolean isFiatCheckNeeded(TokenRecord record) {
    String lastCheck = record.getLastFiatCheckAt();
    if (lastCheck == null || lastCheck.isBlank()) {
      return true;
    }
    try {
      Instant last = Instant.parse(lastCheck);
      return Instant.now().isAfter(last.plusSeconds(properties.getRejectCheckIntervalSeconds()));
    } catch (Exception e) {
      return true;
    }
  }
}
