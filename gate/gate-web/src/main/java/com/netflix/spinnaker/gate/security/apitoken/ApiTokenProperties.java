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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the Spinnaker API token subsystem.
 *
 * <pre>
 * api-tokens:
 *   enabled: false
 *   mode: both
 *   token-prefix: spk_
 *   redis-key-prefix: api-token
 *   reject-check-interval-seconds: 60
 *   max-user-token-lifetime-days: 90
 *   max-service-account-token-lifetime-days: 365
 *   allowed-minting-roles:
 *     - spinnaker-api-users
 *   scoped-minting-rules:
 *     - roles: [engineering]
 *       allowed-scopes: [app-reader]
 *   require-service-account-minting-rule: true
 *   service-account-minting-rules:
 *     - service-accounts: [ci-reader@example.com]
 *       allowed-scopes: [app-reader]
 *     - service-accounts: [deployer@example.com]
 *       match-user-permissions: true
 *   scopes:
 *     staging-deploy:
 *       description: Trigger deployToStaging and check its status
 *       allow:
 *         - { method: GET, path: "/pipelines/{executionId}" }
 *         - { method: POST, path: "/pipelines/v2/{application}/deployToStaging" }
 *     app-reader:
 *       description: Read application metadata and pipeline configs
 *       allow:
 *         - { method: GET, path: "/applications" }
 *         - { method: GET, path: "/applications/{application}/pipelineConfigs" }
 * </pre>
 */
@Data
@ConfigurationProperties("api-tokens")
public class ApiTokenProperties {

  /**
   * Master switch for the API-token subsystem. When {@code false}, no beans are registered at all
   * (no token management, no token authentication). When {@code true}, {@link #mode} decides which
   * halves of the subsystem this Gate turns on.
   */
  private boolean enabled = false;

  /**
   * Which halves of the subsystem this Gate turns on — managing tokens, authenticating them, or
   * both. Only consulted when {@link #enabled} is {@code true}.
   *
   * <ul>
   *   <li>{@link ApiTokenMode#BOTH both} (default) — tokens are managed and authenticated here, so
   *       existing single-Gate deployments are unaffected.
   *   <li>{@link ApiTokenMode#AUTH auth} — API Gate; tokens authenticate here but are minted
   *       elsewhere.
   *   <li>{@link ApiTokenMode#UI ui} — UI Gate; tokens are minted here but only honoured elsewhere.
   * </ul>
   */
  private ApiTokenMode mode = ApiTokenMode.BOTH;

  /** Expected prefix for all API token values (used to distinguish from OAuth2 Bearer tokens). */
  private String tokenPrefix = "spk_";

  /**
   * Random bytes used for the token's hex suffix at mint time. 30 bytes = 240 bits of entropy. Only
   * affects newly minted tokens.
   */
  private int tokenRandomBytes = 30;

  /**
   * Redis key namespace prefix (so Gate can share a Redis instance with other services without
   * collisions).
   */
  private String redisKeyPrefix = "api-token";

  /**
   * How often (seconds) Gate re-checks a token's principal against Fiat when {@code
   * reject-if-no-principal-permissions} is enabled. Last-check timestamp is stored on the token so
   * all Gate replicas share the throttle.
   */
  private int rejectCheckIntervalSeconds = 60;

  /** Maximum lifetime for user-owned tokens. Enforced on create; tokens cannot be extended. */
  private int maxUserTokenLifetimeDays = 90;

  /** Maximum lifetime for service-account tokens (typically longer than user tokens). */
  private int maxServiceAccountTokenLifetimeDays = 365;

  /**
   * Fiat roles permitted to mint personal tokens with any access, full or limited. Admins always
   * bypass this check. To limit what a role can mint, list it in {@link #scopedMintingRules}
   * instead.
   */
  private List<String> allowedMintingRoles = new ArrayList<>();

  /**
   * Grants users outside {@link #allowedMintingRoles} the ability to mint personal tokens, each
   * limited to one or more of the scopes from the rules matching their roles. See {@link
   * ApiTokenMintingRules} for what is rejected at startup.
   */
  private List<ScopedMintingRule> scopedMintingRules = new ArrayList<>();

  @Data
  public static class ScopedMintingRule {
    private List<String> roles = new ArrayList<>();

    /** Names from {@link #scopes}. */
    private List<String> allowedScopes = new ArrayList<>();
  }

  /**
   * Limits the tokens that can be minted for the named service accounts, including by admins. Each
   * token must be limited to one or more of the scopes from the rules naming the account, unless
   * the rule sets {@code match-user-permissions}. {@link #requireServiceAccountMintingRule} decides
   * what happens to accounts no rule names. Checked only when a token is created, so existing
   * tokens are unaffected.
   */
  private List<ServiceAccountMintingRule> serviceAccountMintingRules = new ArrayList<>();

  /**
   * When {@code true}, tokens can only be minted for service accounts named in {@link
   * #serviceAccountMintingRules}. When {@code false}, accounts no rule names can have tokens with
   * all of the account's permissions.
   */
  private boolean requireServiceAccountMintingRule = false;

  @Data
  public static class ServiceAccountMintingRule {
    /** Service account names, matched case-insensitively. */
    private List<String> serviceAccounts = new ArrayList<>();

    /**
     * Allows tokens with no limit of their own, which can do whatever Fiat permits the account to
     * do. Cannot be combined with limits, in this rule or another rule naming the same account.
     */
    private boolean matchUserPermissions = false;

    /** Names from {@link #scopes}. */
    private List<String> allowedScopes = new ArrayList<>();
  }

  /**
   * Named request allowlists a token can be limited to at creation time. None are defined by
   * default. A scoped token may only make requests matching a rule in at least one of its scopes;
   * Fiat still applies to its principal. Rules are looked up by name on every request, so a scope
   * removed from configuration no longer allows anything. See {@link ApiTokenScopes} for the
   * accepted rule syntax.
   */
  private Map<String, ScopeDefinition> scopes = new LinkedHashMap<>();

  @Data
  public static class ScopeDefinition {
    /** Shown to users choosing a scope when they create a token. */
    private String description;

    private List<ScopeRule> allow = new ArrayList<>();
  }

  @Data
  public static class ScopeRule {
    /** HTTP method, e.g. {@code GET}. */
    private String method;

    /**
     * Full path within the servlet context, e.g. {@code /applications/{application}}. Each {@code
     * {variable}} matches exactly one path segment.
     */
    private String path;
  }

  /**
   * When {@code true} (and Fiat is enabled), reject tokens whose principal has been deprovisioned
   * (no Fiat roles). Throttled by {@link #rejectCheckIntervalSeconds}.
   */
  private boolean rejectIfNoPrincipalPermissions = false;
}
