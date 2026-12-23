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
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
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
 *   rate-limit:
 *     enabled: false
 *     learning: true
 *     users:
 *       read: { capacity: 300, rate-seconds: 60 }
 *       write: { capacity: 10, rate-seconds: 60 }
 *     service-accounts:
 *       enabled: true
 *       read: { capacity: 1200, rate-seconds: 60 }
 *       write: { capacity: 60, rate-seconds: 60 }
 *     overrides:
 *       - principal: ci-reader@example.com
 *         read: { capacity: 3000, rate-seconds: 60 }
 *       - principal: deployer@example.com
 *         exempt: true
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

  /** Request limits for API tokens. See {@link ApiTokenRateLimiter}. */
  private RateLimit rateLimit = new RateLimit();

  @Data
  public static class RateLimit {
    /** When {@code false}, no limits are checked and Redis is not consulted for them. */
    private boolean enabled = false;

    /** When {@code true}, requests over a limit are counted and logged but still allowed. */
    private boolean learning = true;

    /** Limits for each user, shared by all of their tokens. */
    private PrincipalLimits users = new PrincipalLimits(new Limit(300, 60), new Limit(10, 60));

    /**
     * Limits for each service account, shared by all of its tokens. Set {@code enabled: false} to
     * exempt every service account.
     */
    private PrincipalLimits serviceAccounts =
        new PrincipalLimits(new Limit(1200, 60), new Limit(60, 60));

    /**
     * Different limits for named principals. Ignored for principals whose type has limits disabled.
     */
    private List<RateLimitOverride> overrides = new ArrayList<>();
  }

  @Data
  @NoArgsConstructor
  public static class PrincipalLimits {
    private boolean enabled = true;

    /** Applies to GET, HEAD and OPTIONS requests. */
    private Limit read;

    /** Applies to all other requests, such as pipeline triggers. */
    private Limit write;

    PrincipalLimits(Limit read, Limit write) {
      this.read = read;
      this.write = write;
    }
  }

  @Data
  @NoArgsConstructor
  @AllArgsConstructor
  public static class Limit {
    /** Requests allowed per window. */
    private int capacity;

    /** Length of the fixed window. */
    private int rateSeconds = 60;
  }

  @Data
  public static class RateLimitOverride {
    /** User or service account name, matched case-insensitively. */
    private String principal;

    /** Removes the principal's limits. Cannot be combined with {@code read} or {@code write}. */
    private boolean exempt = false;

    /** Replaces the principal's read limit. Unset keeps the limit for its type. */
    private Limit read;

    /** Replaces the principal's write limit. Unset keeps the limit for its type. */
    private Limit write;
  }
}
