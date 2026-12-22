/*
 * Copyright 2026 DoorDash, Inc.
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

package com.netflix.spinnaker.gate.controllers;

import com.netflix.spinnaker.gate.security.apitoken.ApiTokenHashing;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenMode;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenScopes;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenService;
import com.netflix.spinnaker.gate.security.apitoken.MintingPolicy;
import com.netflix.spinnaker.gate.security.apitoken.RedisApiTokenRepository;
import com.netflix.spinnaker.gate.security.apitoken.RedisApiTokenRepository.DuplicateTokenNameException;
import com.netflix.spinnaker.gate.security.apitoken.RedisApiTokenRepository.TokenOperationFailedException;
import com.netflix.spinnaker.gate.security.apitoken.TokenRecord;
import com.netflix.spinnaker.gate.services.PermissionService;
import com.netflix.spinnaker.gate.services.internal.Front50Service;
import com.netflix.spinnaker.kork.retrofit.Retrofit2SyncCall;
import com.netflix.spinnaker.security.SpinnakerAuthorities;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.CurrentSecurityContext;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * API token CRUD controller backed by Redis (via {@link RedisApiTokenRepository}). Authorization is
 * enforced here; the repository performs no authz of its own.
 *
 * <p>Enabled only when {@code api-tokens.enabled=true} and this Gate manages tokens — an {@link
 * ApiTokenMode#AUTH} Gate authenticates tokens minted elsewhere and so does not expose these
 * endpoints.
 */
@Slf4j
@RestController
@RequestMapping("/auth/apiTokens")
@ConditionalOnProperty("api-tokens.enabled")
@ConditionalOnExpression(ApiTokenMode.MANAGEMENT_ENABLED_EXPRESSION)
@RequiredArgsConstructor
public class ApiTokenController {

  /** Hard cap on token name length. Mirrors the UI cap in CreateApiTokenModal.tsx. */
  static final int MAX_TOKEN_NAME_LENGTH = 64;

  static final int MAX_ALLOWED_PIPELINES = 50;

  private final RedisApiTokenRepository redisRepo;
  private final PermissionService permissionService;
  private final ApiTokenProperties properties;
  private final Front50Service front50Service;
  private final ApiTokenService apiTokenService;
  private final ApiTokenScopes apiTokenScopes;

  // ---------------------------------------------------------------------------
  // GET /auth/apiTokens/scopes
  // ---------------------------------------------------------------------------

  @Operation(summary = "List the scopes a token can be limited to")
  @GetMapping("/scopes")
  public List<Map<String, String>> listScopes(@Parameter(hidden = true) @SpinnakerUser User user) {
    requireAuthenticated(user);
    return apiTokenScopes.all().stream()
        .map(scope -> Map.of("name", scope.name(), "description", scope.description()))
        .collect(Collectors.toList());
  }

  // ---------------------------------------------------------------------------
  // GET /auth/apiTokens
  // ---------------------------------------------------------------------------

  @Operation(summary = "List API tokens visible to the caller")
  @GetMapping
  public List<Map<String, Object>> list(
      @Parameter(hidden = true) @CurrentSecurityContext(expression = "authentication")
          Authentication authentication) {
    requireAuthenticated(authentication);
    boolean isAdmin = permissionService.isAdmin(authentication.getName());

    List<TokenRecord> userTokens = redisRepo.findByPrincipal("USER", authentication.getName());

    // Admins also see all service-account tokens so they can manage and revoke them.
    if (isAdmin) {
      List<TokenRecord> saTokens = redisRepo.findAllByPrincipalType("SERVICE_ACCOUNT");
      List<TokenRecord> merged = new ArrayList<>(userTokens);
      merged.addAll(saTokens);
      return merged.stream().map(this::toPublicMap).collect(Collectors.toList());
    }

    return userTokens.stream().map(this::toPublicMap).collect(Collectors.toList());
  }

  // ---------------------------------------------------------------------------
  // GET /auth/apiTokens/admin/users
  // ---------------------------------------------------------------------------

  @Operation(summary = "List all user tokens across all principals (admin only)")
  @GetMapping("/admin/users")
  public List<Map<String, Object>> listAllUserTokens(
      @Parameter(hidden = true) @CurrentSecurityContext(expression = "authentication")
          Authentication authentication) {
    requireAuthenticated(authentication);
    if (!permissionService.isAdmin(authentication.getName())) {
      throw new AccessDeniedException("Only admins may list all user tokens");
    }
    return redisRepo.findAllByPrincipalType("USER").stream()
        .map(this::toPublicMap)
        .collect(Collectors.toList());
  }

  // ---------------------------------------------------------------------------
  // POST /auth/apiTokens
  // ---------------------------------------------------------------------------

  @Operation(summary = "Create an API token")
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public Map<String, Object> create(
      @Parameter(hidden = true) @CurrentSecurityContext(expression = "authentication")
          Authentication authentication,
      @RequestBody CreateApiTokenRequest request) {
    requireAuthenticated(authentication);

    boolean isAdmin = permissionService.isAdmin(authentication.getName());
    String principalType = request.principalType() == null ? "USER" : request.principalType();

    String effectivePrincipalId;
    MintingPolicy mintingPolicy;
    if ("SERVICE_ACCOUNT".equalsIgnoreCase(principalType)) {
      if (!isAdmin) {
        throw new AccessDeniedException("Only admins may create service account tokens");
      }
      effectivePrincipalId = request.principalId();
      validateServiceAccountPrincipal(effectivePrincipalId);
      mintingPolicy = apiTokenService.mintingPolicyForServiceAccount(effectivePrincipalId);
      if (!mintingPolicy.canMint()) {
        throw new AccessDeniedException(
            "No service-account-minting-rules entry names '" + effectivePrincipalId + "'");
      }
    } else {
      mintingPolicy = requireMintingRole(authentication);
      effectivePrincipalId = authentication.getName();
      principalType = "USER";
    }

    String tokenName = validateTokenName(request.name());

    rejectDuplicateName(tokenName, effectivePrincipalId, principalType);

    String resolvedExpiry = resolveExpiry(request.expiresAt(), principalType);
    String scope = validateScope(request.scope(), request.allowedPipelines());
    List<String> allowedPipelines = validateAllowedPipelines(request.allowedPipelines());
    enforceMintingPolicy(mintingPolicy, scope, allowedPipelines);

    String plaintext = generateToken();
    String tokenHash = ApiTokenHashing.sha256Hex(plaintext);

    TokenRecord record = new TokenRecord();
    record.setId(UUID.randomUUID().toString());
    record.setName(tokenName);
    record.setPrincipalId(effectivePrincipalId);
    record.setPrincipalType(principalType.toUpperCase());
    record.setCreatedByUserId(authentication.getName());
    record.setCreatedAt(Instant.now().toString());
    record.setExpiresAt(resolvedExpiry);
    record.setAllowedPipelines(allowedPipelines);
    record.setScope(scope);

    try {
      redisRepo.save(record, tokenHash);
    } catch (DuplicateTokenNameException e) {
      // Lost the SETNX race against a concurrent create — pre-flight rejectDuplicateName above is
      // only a fast-path UX optimisation; the repository SETNX is the source of truth.
      throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
    }
    log.info(
        "Created API token id={} name='{}' principal={}/{} allowedPipelines={} scope={}",
        record.getId(),
        tokenName,
        principalType,
        effectivePrincipalId,
        allowedPipelines,
        scope);

    Map<String, Object> response = toPublicMap(record);
    // Return plaintext once — it will never be recoverable again
    response.put("token", plaintext);
    return response;
  }

  // ---------------------------------------------------------------------------
  // DELETE /auth/apiTokens/{id}
  // ---------------------------------------------------------------------------

  @Operation(summary = "Revoke an API token")
  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void revoke(
      @Parameter(hidden = true) @CurrentSecurityContext(expression = "authentication")
          Authentication authentication,
      @PathVariable String id) {
    requireAuthenticated(authentication);

    Optional<TokenRecord> opt = redisRepo.findById(id);
    if (opt.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Token not found: " + id);
    }

    TokenRecord record = opt.get();
    boolean isAdmin = permissionService.isAdmin(authentication.getName());

    if (!isAdmin
        && !("USER".equalsIgnoreCase(record.getPrincipalType())
            && authentication.getName().equals(record.getPrincipalId()))) {
      throw new AccessDeniedException("You do not own this token");
    }

    String hashRef = record.getHashRef();
    if (hashRef == null || hashRef.isBlank()) {
      // Defensive: save() requires a non-blank tokenHash, so this only happens for legacy or
      // out-of-band Redis writes. Refuse rather than leak an un-revoked hash key.
      throw new ResponseStatusException(
          HttpStatus.INTERNAL_SERVER_ERROR,
          "Token id=" + record.getId() + " is missing hashRef; cannot guarantee revocation");
    }
    redisRepo.delete(
        record.getId(),
        hashRef,
        record.getName(),
        record.getPrincipalType(),
        record.getPrincipalId());
  }

  /** Maps repository EXEC-null / exhausted-retry failures to a retriable {@code 503}. */
  @ExceptionHandler(TokenOperationFailedException.class)
  public ResponseEntity<Map<String, Object>> handleTokenOperationFailed(
      TokenOperationFailedException e) {
    log.warn("API token operation failed: {}", e.getMessage());
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(Map.of("error", e.getMessage()));
  }

  // ---------------------------------------------------------------------------
  // GET /auth/apiTokens/serviceAccounts
  // ---------------------------------------------------------------------------

  @Operation(summary = "List token-eligible service accounts (admin only)")
  @GetMapping("/serviceAccounts")
  public List<Map> getApiServiceAccounts(
      @Parameter(hidden = true) @CurrentSecurityContext(expression = "authentication")
          Authentication authentication) {
    requireAuthenticated(authentication);
    if (!permissionService.isAdmin(authentication.getName())) {
      throw new AccessDeniedException("Only admins may list token-eligible service accounts");
    }
    List<Map> result = Retrofit2SyncCall.execute(front50Service.getTokenEligibleServiceAccounts());
    if (result == null) {
      return List.of();
    }
    return result.stream().flatMap(this::withMintingLimits).collect(Collectors.toList());
  }

  /**
   * Adds what a token for this account must be limited to, so the UI offers only valid choices.
   * Empty if no token can be minted for the account.
   */
  private Stream<Map> withMintingLimits(Map<?, ?> serviceAccount) {
    MintingPolicy policy =
        apiTokenService.mintingPolicyForServiceAccount((String) serviceAccount.get("name"));
    if (!policy.canMint()) {
      return Stream.empty();
    }
    if (!policy.isRestricted()) {
      return Stream.of(serviceAccount);
    }
    Map<Object, Object> limited = new HashMap<>(serviceAccount);
    limited.put("apiTokenAllowedPipelines", policy.allowedPipelines());
    limited.put("apiTokenAllowedScopes", policy.allowedScopes());
    return Stream.of(limited);
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private void requireAuthenticated(Authentication authentication) {
    if (!SpinnakerAuthorities.hasIdentity(authentication)) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not authenticated");
    }
  }

  private MintingPolicy requireMintingRole(Authentication authentication) {
    MintingPolicy policy = apiTokenService.mintingPolicyFor(authentication.getName());
    if (policy.canMint()) {
      return policy;
    }
    // Distinguish "no roles configured" from "user not in any configured role" for a useful error.
    if (properties.getAllowedMintingRoles().isEmpty()
        && properties.getScopedMintingRules().isEmpty()) {
      throw new AccessDeniedException("API token minting is not configured for any role");
    }
    throw new AccessDeniedException("User is not in any role permitted to mint API tokens");
  }

  private void enforceMintingPolicy(
      MintingPolicy policy, String scope, List<String> allowedPipelines) {
    if (!policy.isRestricted()) {
      return;
    }
    if (scope != null) {
      if (!policy.allowedScopes().contains(scope)) {
        throw new AccessDeniedException(
            "This token may not use scope '" + scope + "'; " + describeLimits(policy));
      }
      return;
    }
    if (allowedPipelines == null) {
      throw new AccessDeniedException(
          "This token may not have full access; " + describeLimits(policy));
    }
    List<String> disallowed =
        allowedPipelines.stream()
            .filter(p -> !policy.allowedPipelines().contains(p))
            .collect(Collectors.toList());
    if (!disallowed.isEmpty()) {
      throw new AccessDeniedException(
          "This token may not trigger " + disallowed + "; " + describeLimits(policy));
    }
  }

  private static String describeLimits(MintingPolicy policy) {
    return "permitted scopes: "
        + policy.allowedScopes()
        + ", permitted pipelines: "
        + policy.allowedPipelines();
  }

  /**
   * Validates and normalizes the requested token name. The returned value is the trimmed name that
   * should be persisted; callers must not use {@code request.name()} directly after this point.
   */
  private String validateTokenName(String rawName) {
    if (rawName == null || rawName.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Token name is required");
    }
    String name = rawName.trim();
    if (name.length() > MAX_TOKEN_NAME_LENGTH) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Token name must be at most " + MAX_TOKEN_NAME_LENGTH + " characters");
    }
    // Reject ISO control characters (NUL, \t, \n, \r, ANSI escapes, etc.) — log-injection and
    // display-spoofing risk once the name is echoed in API responses and UI lists.
    for (int i = 0; i < name.length(); i++) {
      if (Character.isISOControl(name.charAt(i))) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST, "Token name must not contain control characters");
      }
    }
    return name;
  }

  /**
   * Validates the optional pipeline scope. {@code null} means unrestricted; an explicit list must
   * be non-empty since an empty scope would mint a token that can trigger nothing.
   */
  private String validateScope(String scope, List<String> allowedPipelines) {
    if (scope == null) {
      return null;
    }
    if (allowedPipelines != null) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "scope and allowedPipelines cannot be combined");
    }
    if (apiTokenScopes.find(scope).isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown scope: " + scope);
    }
    return scope;
  }

  private List<String> validateAllowedPipelines(List<String> rawPipelines) {
    if (rawPipelines == null) {
      return null;
    }
    if (rawPipelines.isEmpty()) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "allowedPipelines must not be empty; omit it for no restriction");
    }
    if (rawPipelines.size() > MAX_ALLOWED_PIPELINES) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "allowedPipelines may contain at most " + MAX_ALLOWED_PIPELINES + " entries");
    }
    List<String> pipelines = new ArrayList<>();
    for (String raw : rawPipelines) {
      if (raw == null || raw.isBlank()) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST, "allowedPipelines entries must not be blank");
      }
      String pipeline = raw.trim();
      if (pipeline.contains("/") || pipeline.chars().anyMatch(Character::isISOControl)) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST,
            "allowedPipelines entries must not contain '/' or control characters");
      }
      if (!pipelines.contains(pipeline)) {
        pipelines.add(pipeline);
      }
    }
    return pipelines;
  }

  private void rejectDuplicateName(String name, String principalId, String principalType) {
    List<TokenRecord> existing = redisRepo.findByPrincipal(principalType, principalId);
    boolean taken = existing.stream().anyMatch(t -> name.equals(t.getName()));
    if (taken) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT,
          "A token named '"
              + name
              + "' already exists for this principal. Choose a different name.");
    }
  }

  private void validateServiceAccountPrincipal(String principalId) {
    if (principalId == null || principalId.isBlank()) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "principalId is required for SERVICE_ACCOUNT tokens");
    }
    List<Map> eligibleSAs =
        Retrofit2SyncCall.execute(front50Service.getTokenEligibleServiceAccounts());
    boolean valid =
        eligibleSAs != null
            && eligibleSAs.stream().anyMatch(sa -> principalId.equals(sa.get("name")));
    if (!valid) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Service account '"
              + principalId
              + "' is not declared as a token-eligible service account");
    }
  }

  private String resolveExpiry(String requestedExpiry, String principalType) {
    boolean isSA = "SERVICE_ACCOUNT".equalsIgnoreCase(principalType);

    if (requestedExpiry == null || requestedExpiry.isBlank()) {
      if (isSA) return null;
      return Instant.now()
          .plus(properties.getMaxUserTokenLifetimeDays(), ChronoUnit.DAYS)
          .toString();
    }

    int maxDays =
        isSA
            ? properties.getMaxServiceAccountTokenLifetimeDays()
            : properties.getMaxUserTokenLifetimeDays();
    Instant ceiling = Instant.now().plus(maxDays, ChronoUnit.DAYS);
    Instant requested;
    try {
      requested = Instant.parse(requestedExpiry);
    } catch (Exception e) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Invalid expiresAt: " + requestedExpiry);
    }
    if (requested.isAfter(ceiling)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "expiresAt exceeds max token lifetime of "
              + maxDays
              + " days for "
              + principalType
              + " tokens");
    }
    return requested.toString();
  }

  private String generateToken() {
    byte[] bytes = new byte[properties.getTokenRandomBytes()];
    new SecureRandom().nextBytes(bytes);
    return properties.getTokenPrefix() + HexFormat.of().formatHex(bytes);
  }

  private Map<String, Object> toPublicMap(TokenRecord record) {
    Map<String, Object> m = new HashMap<>();
    m.put("id", record.getId());
    m.put("name", record.getName());
    m.put("principalId", record.getPrincipalId());
    m.put("principalType", record.getPrincipalType());
    m.put("createdByUserId", record.getCreatedByUserId());
    m.put("createdAt", record.getCreatedAt());
    if (record.getExpiresAt() != null) m.put("expiresAt", record.getExpiresAt());
    if (record.getLastUsedAt() != null) m.put("lastUsedAt", record.getLastUsedAt());
    if (record.getAllowedPipelines() != null) {
      m.put("allowedPipelines", record.getAllowedPipelines());
    }
    if (record.getScope() != null) {
      m.put("scope", record.getScope());
    }
    return m;
  }
}
