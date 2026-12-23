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

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.fiat.model.resources.Role.View;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenScopes;
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenService;
import com.netflix.spinnaker.gate.security.apitoken.RedisApiTokenRepository;
import com.netflix.spinnaker.gate.security.apitoken.RedisApiTokenRepository.DuplicateTokenNameException;
import com.netflix.spinnaker.gate.security.apitoken.RedisApiTokenRepository.TokenOperationFailedException;
import com.netflix.spinnaker.gate.security.apitoken.TokenRecord;
import com.netflix.spinnaker.gate.services.PermissionService;
import com.netflix.spinnaker.gate.services.internal.Front50Service;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.CurrentSecurityContextArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import retrofit2.mock.Calls;

@ExtendWith(MockitoExtension.class)
class ApiTokenControllerTest {

  @Mock RedisApiTokenRepository redisRepo;
  @Mock PermissionService permissionService;
  @Mock Front50Service front50Service;

  ApiTokenProperties properties;
  ApiTokenController controller;
  MockMvc mockMvc;
  ObjectMapper objectMapper = new ObjectMapper();

  private static final String USER_EMAIL = "alice@doordash.com";
  private static final String ADMIN_EMAIL = "admin@doordash.com";
  private static final String TOKEN_ID = "tok-uuid-abc";
  private static final String HASH_REF = "sha256-hex-of-token";
  private static final String FUTURE_EXPIRY = Instant.now().plus(30, ChronoUnit.DAYS).toString();

  @BeforeEach
  void setUp() {
    properties = new ApiTokenProperties();
    properties.setEnabled(true);
    properties.setAllowedMintingRoles(List.of("api-minters"));
    properties.setMaxUserTokenLifetimeDays(90);
    properties.setMaxServiceAccountTokenLifetimeDays(365);
    properties.setTokenPrefix("spk_");

    // Real ApiTokenService so the minting-role check is driven by the mocked PermissionService —
    // preserves end-to-end coverage now that the policy lives in canMintApiTokens.
    ApiTokenService apiTokenService = new ApiTokenService(redisRepo, permissionService, properties);
    ApiTokenProperties.ScopeRule rule = new ApiTokenProperties.ScopeRule();
    rule.setMethod("GET");
    rule.setPath("/applications");
    ApiTokenProperties.ScopeDefinition appReader = new ApiTokenProperties.ScopeDefinition();
    appReader.setDescription("Read applications");
    appReader.setAllow(List.of(rule));
    ApiTokenProperties.ScopeRule writeRule = new ApiTokenProperties.ScopeRule();
    writeRule.setMethod("POST");
    writeRule.setPath("/applications");
    ApiTokenProperties.ScopeDefinition appWriter = new ApiTokenProperties.ScopeDefinition();
    appWriter.setAllow(List.of(writeRule));
    ApiTokenScopes scopes =
        new ApiTokenScopes(Map.of("app-reader", appReader, "app-writer", appWriter));
    controller =
        new ApiTokenController(
            redisRepo, permissionService, properties, front50Service, apiTokenService, scopes);
    mockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .setCustomArgumentResolvers(new CurrentSecurityContextArgumentResolver())
            // standaloneSetup omits Spring Security's ExceptionTranslationFilter (which maps
            // AccessDeniedException → 403), so we add a tiny ControllerAdvice instead.
            .setControllerAdvice(new AccessDeniedTo403Advice())
            .build();
  }

  @ControllerAdvice
  static class AccessDeniedTo403Advice {
    @ExceptionHandler(AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    void handle() {}
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private void setCurrentUser(String username) {
    UsernamePasswordAuthenticationToken auth =
        new UsernamePasswordAuthenticationToken(username, null, List.of());
    SecurityContextHolder.getContext().setAuthentication(auth);
  }

  private TokenRecord makeRecord(
      String id, String principalId, String principalType, String expiresAt) {
    TokenRecord r = new TokenRecord();
    r.setId(id);
    r.setName("test-token");
    r.setPrincipalId(principalId);
    r.setPrincipalType(principalType);
    r.setExpiresAt(expiresAt);
    r.setHashRef(HASH_REF);
    r.setCreatedAt(Instant.now().toString());
    return r;
  }

  @Test
  @DisplayName("GET /auth/apiTokens/scopes lists configured scopes with descriptions")
  void listScopes() throws Exception {
    setCurrentUser(USER_EMAIL);

    mockMvc
        .perform(get("/auth/apiTokens/scopes"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[*].name", containsInAnyOrder("app-reader", "app-writer")))
        .andExpect(jsonPath("$[?(@.name == 'app-reader')].description").value("Read applications"))
        .andExpect(jsonPath("$[0].allow").doesNotExist());
  }

  // ---------------------------------------------------------------------------
  // GET /auth/apiTokens
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("GET /auth/apiTokens")
  class ListTokens {

    @Test
    @DisplayName("user sees only their own USER tokens from Redis")
    void userSeesOwnTokens() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      when(redisRepo.findByPrincipal("USER", USER_EMAIL))
          .thenReturn(List.of(makeRecord(TOKEN_ID, USER_EMAIL, "USER", FUTURE_EXPIRY)));

      mockMvc
          .perform(get("/auth/apiTokens"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.length()").value(1))
          .andExpect(jsonPath("$[0].id").value(TOKEN_ID))
          .andExpect(jsonPath("$[0].hashRef").doesNotExist());
    }

    @Test
    @DisplayName("returns 401 when user is not authenticated")
    void unauthenticatedReturns401() throws Exception {
      mockMvc.perform(get("/auth/apiTokens")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("empty list returned when user has no tokens")
    void emptyListWhenNoTokens() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      when(redisRepo.findByPrincipal("USER", USER_EMAIL)).thenReturn(List.of());

      mockMvc
          .perform(get("/auth/apiTokens"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.length()").value(0));
    }
  }

  // ---------------------------------------------------------------------------
  // POST /auth/apiTokens
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("POST /auth/apiTokens")
  class CreateToken {

    @Test
    @DisplayName("user in minting role creates a USER token saved to Redis")
    void mintingRoleUserCreatesToken() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      View roleView = new View();
      roleView.setName("api-minters");
      when(permissionService.getRoles(USER_EMAIL)).thenReturn(java.util.Set.of(roleView));
      when(redisRepo.findByPrincipal("USER", USER_EMAIL)).thenReturn(List.of());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", "my-ci-token"))))
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.token").exists())
          .andExpect(jsonPath("$.hashRef").doesNotExist());

      verify(redisRepo).save(any(TokenRecord.class), anyString());
    }

    @Test
    @DisplayName("user without minting role is denied — 403")
    void noRoleUserIsDenied() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      when(permissionService.getRoles(USER_EMAIL)).thenReturn(java.util.Set.of());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", "bad-token"))))
          .andExpect(status().isForbidden());

      verify(redisRepo, never()).save(any(), any());
    }

    @Test
    @DisplayName("admin bypasses minting role check")
    void adminBypassesMintingRole() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      when(redisRepo.findByPrincipal("USER", ADMIN_EMAIL)).thenReturn(List.of());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", "admin-token"))))
          .andExpect(status().isCreated());

      verify(permissionService, never()).getRoles(ADMIN_EMAIL);
    }

    @Test
    @DisplayName("admin creates SERVICE_ACCOUNT token for a valid SA")
    void adminCreatesServiceAccountToken() throws Exception {
      String saName = "ci-pipeline-bot";
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      when(front50Service.getTokenEligibleServiceAccounts())
          .thenReturn(Calls.response(List.of(Map.of("name", saName))));
      when(redisRepo.findByPrincipal("SERVICE_ACCOUNT", saName)).thenReturn(List.of());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      objectMapper.writeValueAsString(
                          Map.of(
                              "name", "ci-token",
                              "principalType", "SERVICE_ACCOUNT",
                              "principalId", saName))))
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.token").exists());
    }

    @Test
    @DisplayName("non-admin cannot create SERVICE_ACCOUNT token — 403")
    void nonAdminCannotCreateSaToken() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      objectMapper.writeValueAsString(
                          Map.of(
                              "name", "bad",
                              "principalType", "SERVICE_ACCOUNT",
                              "principalId", "ci-bot"))))
          .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("token name is required — 400 if blank")
    void missingNameIsBadRequest() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", ""))))
          .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("token name longer than 64 chars is rejected — 400")
    void overlongNameIsBadRequest() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);

      String tooLong = "a".repeat(ApiTokenController.MAX_TOKEN_NAME_LENGTH + 1);
      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", tooLong))))
          .andExpect(status().isBadRequest());

      verify(redisRepo, never()).save(any(), any());
    }

    @Test
    @DisplayName("allowedPipelines is trimmed, de-duplicated, persisted, and returned")
    void allowedPipelinesPersisted() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      when(redisRepo.findByPrincipal("USER", ADMIN_EMAIL)).thenReturn(List.of());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      objectMapper.writeValueAsString(
                          Map.of(
                              "name",
                              "sandbox-token",
                              "allowedPipelines",
                              List.of(" sandboxBundleDeploy ", "sandboxBundleDeploy")))))
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.allowedPipelines.length()").value(1))
          .andExpect(jsonPath("$.allowedPipelines[0]").value("sandboxBundleDeploy"));

      ArgumentCaptor<TokenRecord> saved = ArgumentCaptor.forClass(TokenRecord.class);
      verify(redisRepo).save(saved.capture(), anyString());
      assertThat(saved.getValue().getAllowedPipelines()).containsExactly("sandboxBundleDeploy");
    }

    @Test
    @DisplayName("omitting allowedPipelines mints an unrestricted token")
    void omittedAllowedPipelinesIsUnrestricted() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      when(redisRepo.findByPrincipal("USER", ADMIN_EMAIL)).thenReturn(List.of());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", "open-token"))))
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.allowedPipelines").doesNotExist());

      ArgumentCaptor<TokenRecord> saved = ArgumentCaptor.forClass(TokenRecord.class);
      verify(redisRepo).save(saved.capture(), anyString());
      assertThat(saved.getValue().getAllowedPipelines()).isNull();
    }

    @Test
    @DisplayName("empty allowedPipelines is rejected — 400")
    void emptyAllowedPipelinesIsBadRequest() throws Exception {
      assertAllowedPipelinesRejected(List.of());
    }

    @Test
    @DisplayName("blank allowedPipelines entry is rejected — 400")
    void blankAllowedPipelineIsBadRequest() throws Exception {
      assertAllowedPipelinesRejected(List.of("sandboxBundleDeploy", " "));
    }

    @Test
    @DisplayName("allowedPipelines entry containing '/' is rejected — 400")
    void slashInAllowedPipelineIsBadRequest() throws Exception {
      assertAllowedPipelinesRejected(List.of("app/sandboxBundleDeploy"));
    }

    private void setCurrentScopedUser() {
      ApiTokenProperties.ScopedMintingRule rule = new ApiTokenProperties.ScopedMintingRule();
      rule.setRoles(List.of("engineering"));
      rule.setAllowedPipelines(List.of("sandboxBundleDeploy", "SandboxBundleCleanup"));
      properties.setScopedMintingRules(List.of(rule));

      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      View roleView = new View();
      roleView.setName("engineering");
      when(permissionService.getRoles(USER_EMAIL)).thenReturn(java.util.Set.of(roleView));
      lenient().when(redisRepo.findByPrincipal("USER", USER_EMAIL)).thenReturn(List.of());
    }

    private org.springframework.test.web.servlet.ResultActions createWith(Map<String, ?> body)
        throws Exception {
      return mockMvc.perform(
          post("/auth/apiTokens")
              .contentType(MediaType.APPLICATION_JSON)
              .content(objectMapper.writeValueAsString(body)));
    }

    @Test
    @DisplayName("scoped-rule user may mint a token limited to their permitted pipelines")
    void scopedUserMintsPermittedPipelines() throws Exception {
      setCurrentScopedUser();

      createWith(Map.of("name", "sandbox", "allowedPipelines", List.of("sandboxBundleDeploy")))
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.allowedPipelines[0]").value("sandboxBundleDeploy"));

      verify(redisRepo).save(any(TokenRecord.class), anyString());
    }

    @Test
    @DisplayName("scoped-rule user may not mint an unrestricted token — 403")
    void scopedUserCannotMintFullAccess() throws Exception {
      setCurrentScopedUser();

      createWith(Map.of("name", "full")).andExpect(status().isForbidden());

      verify(redisRepo, never()).save(any(), any());
    }

    @Test
    @DisplayName("scoped-rule user may not add a pipeline outside their rules — 403")
    void scopedUserCannotAddOtherPipelines() throws Exception {
      setCurrentScopedUser();

      createWith(
              Map.of(
                  "name",
                  "sneaky",
                  "allowedPipelines",
                  List.of("sandboxBundleDeploy", "MultiEnvironmentPromote")))
          .andExpect(status().isForbidden());

      verify(redisRepo, never()).save(any(), any());
    }

    @Test
    @DisplayName("user in allowed-minting-roles may scope a token to any pipeline")
    void unrestrictedUserMayScopeAnyPipeline() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      View roleView = new View();
      roleView.setName("api-minters");
      when(permissionService.getRoles(USER_EMAIL)).thenReturn(java.util.Set.of(roleView));
      when(redisRepo.findByPrincipal("USER", USER_EMAIL)).thenReturn(List.of());

      createWith(Map.of("name", "promote", "allowedPipelines", List.of("MultiEnvironmentPromote")))
          .andExpect(status().isCreated());
    }

    private void setCurrentAdmin() {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      lenient().when(redisRepo.findByPrincipal("USER", ADMIN_EMAIL)).thenReturn(List.of());
    }

    @Test
    @DisplayName("a configured scope is persisted and returned")
    void configuredScopeIsPersisted() throws Exception {
      setCurrentAdmin();

      createWith(Map.of("name", "reader", "scope", "app-reader"))
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.scope").value("app-reader"))
          .andExpect(jsonPath("$.allowedPipelines").doesNotExist());

      ArgumentCaptor<TokenRecord> saved = ArgumentCaptor.forClass(TokenRecord.class);
      verify(redisRepo).save(saved.capture(), anyString());
      assertThat(saved.getValue().getScope()).isEqualTo("app-reader");
      assertThat(saved.getValue().getAllowedPipelines()).isNull();
    }

    @Test
    @DisplayName("omitting scope leaves it out of the record and response")
    void omittedScopeIsAbsent() throws Exception {
      setCurrentAdmin();

      createWith(Map.of("name", "open"))
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.scope").doesNotExist());

      ArgumentCaptor<TokenRecord> saved = ArgumentCaptor.forClass(TokenRecord.class);
      verify(redisRepo).save(saved.capture(), anyString());
      assertThat(saved.getValue().getScope()).isNull();
    }

    @ParameterizedTest(name = "scope=\"{0}\"")
    @ValueSource(strings = {"unknown", "", " app-reader", "APP-READER"})
    @DisplayName("an unknown scope is rejected — 400")
    void unknownScopeIsBadRequest(String scope) throws Exception {
      setCurrentAdmin();

      createWith(Map.of("name", "reader", "scope", scope)).andExpect(status().isBadRequest());

      verify(redisRepo, never()).save(any(), any());
    }

    @Test
    @DisplayName("scope combined with allowedPipelines is rejected — 400")
    void scopeWithAllowedPipelinesIsBadRequest() throws Exception {
      setCurrentAdmin();

      createWith(
              Map.of(
                  "name",
                  "both",
                  "scope",
                  "app-reader",
                  "allowedPipelines",
                  List.of("deployToStaging")))
          .andExpect(status().isBadRequest());

      verify(redisRepo, never()).save(any(), any());
    }

    @Test
    @DisplayName("a role limited to one scope can mint only that scope")
    void scopeRuleUserMintsOnlyPermittedScope() throws Exception {
      setCurrentScopedUser();
      ApiTokenProperties.ScopedMintingRule rule = new ApiTokenProperties.ScopedMintingRule();
      rule.setRoles(List.of("engineering"));
      rule.setAllowedScopes(List.of("app-reader"));
      properties.setScopedMintingRules(List.of(rule));

      createWith(Map.of("name", "reader", "scope", "app-reader"))
          .andExpect(status().isCreated())
          .andExpect(jsonPath("$.scope").value("app-reader"));
      createWith(Map.of("name", "full")).andExpect(status().isForbidden());
      createWith(Map.of("name", "other", "scope", "app-writer")).andExpect(status().isForbidden());
      createWith(Map.of("name", "deploy", "allowedPipelines", List.of("sandboxBundleDeploy")))
          .andExpect(status().isForbidden());

      verify(redisRepo, times(1)).save(any(), any());
    }

    private void setCurrentAdminWithLimitedServiceAccount() {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      when(front50Service.getTokenEligibleServiceAccounts())
          .thenAnswer(
              i -> Calls.response(List.of(Map.of("name", "svc-ci"), Map.of("name", "svc-open"))));
      ApiTokenProperties.ServiceAccountMintingRule rule =
          new ApiTokenProperties.ServiceAccountMintingRule();
      rule.setServiceAccounts(List.of("svc-ci"));
      rule.setAllowedScopes(List.of("app-reader"));
      rule.setAllowedPipelines(List.of("sandboxBundleDeploy"));
      properties.setServiceAccountMintingRules(List.of(rule));
    }

    private Map<String, Object> serviceAccountToken(String account, Map<String, ?> access) {
      Map<String, Object> body = new java.util.HashMap<>(access);
      body.put("name", "ci");
      body.put("principalType", "SERVICE_ACCOUNT");
      body.put("principalId", account);
      return body;
    }

    @Test
    @DisplayName("an admin cannot exceed a service account's minting rule")
    void adminIsBoundByServiceAccountRule() throws Exception {
      setCurrentAdminWithLimitedServiceAccount();

      createWith(serviceAccountToken("svc-ci", Map.of())).andExpect(status().isForbidden());
      createWith(serviceAccountToken("svc-ci", Map.of("scope", "app-writer")))
          .andExpect(status().isForbidden());
      createWith(
              serviceAccountToken(
                  "svc-ci", Map.of("allowedPipelines", List.of("MultiEnvironmentPromote"))))
          .andExpect(status().isForbidden());

      verify(redisRepo, never()).save(any(), any());
    }

    @Test
    @DisplayName("an admin can mint within a service account's minting rule")
    void adminMintsWithinServiceAccountRule() throws Exception {
      setCurrentAdminWithLimitedServiceAccount();

      createWith(serviceAccountToken("svc-ci", Map.of("scope", "app-reader")))
          .andExpect(status().isCreated());
      createWith(
              serviceAccountToken(
                  "svc-ci", Map.of("allowedPipelines", List.of("sandboxBundleDeploy"))))
          .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("a service account no rule names can still have an unrestricted token")
    void unnamedServiceAccountIsUnrestricted() throws Exception {
      setCurrentAdminWithLimitedServiceAccount();

      createWith(serviceAccountToken("svc-open", Map.of())).andExpect(status().isCreated());
    }

    @Test
    @DisplayName("the service account list includes limits only for accounts with a rule")
    void serviceAccountListIncludesLimits() throws Exception {
      setCurrentAdminWithLimitedServiceAccount();

      mockMvc
          .perform(get("/auth/apiTokens/serviceAccounts"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$[0].apiTokenAllowedScopes[0]").value("app-reader"))
          .andExpect(jsonPath("$[0].apiTokenAllowedPipelines[0]").value("sandboxBundleDeploy"))
          .andExpect(jsonPath("$[1].name").value("svc-open"))
          .andExpect(jsonPath("$[1].apiTokenAllowedScopes").doesNotExist());
    }

    @Test
    @DisplayName("when a rule is required, accounts without one can't be minted for or listed")
    void unnamedServiceAccountIsRejectedWhenRuleRequired() throws Exception {
      setCurrentAdminWithLimitedServiceAccount();
      properties.setRequireServiceAccountMintingRule(true);

      createWith(serviceAccountToken("svc-open", Map.of())).andExpect(status().isForbidden());
      createWith(serviceAccountToken("svc-open", Map.of("scope", "app-reader")))
          .andExpect(status().isForbidden());
      mockMvc
          .perform(get("/auth/apiTokens/serviceAccounts"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.length()").value(1))
          .andExpect(jsonPath("$[0].name").value("svc-ci"));

      verify(redisRepo, never()).save(any(), any());
    }

    @Test
    @DisplayName("a match-user-permissions account can have a token with no limit")
    void matchUserPermissionsAllowsUnlimitedToken() throws Exception {
      setCurrentAdminWithLimitedServiceAccount();
      ApiTokenProperties.ServiceAccountMintingRule rule =
          new ApiTokenProperties.ServiceAccountMintingRule();
      rule.setServiceAccounts(List.of("svc-open"));
      rule.setMatchUserPermissions(true);
      properties.setServiceAccountMintingRules(List.of(rule));
      properties.setRequireServiceAccountMintingRule(true);

      createWith(serviceAccountToken("svc-open", Map.of())).andExpect(status().isCreated());
    }

    @Test
    @DisplayName("scoped-rule user may not mint a scope token — 403")
    void scopedMinterCannotUseScope() throws Exception {
      setCurrentScopedUser();

      createWith(Map.of("name", "reader", "scope", "app-reader")).andExpect(status().isForbidden());

      verify(redisRepo, never()).save(any(), any());
    }

    private void assertAllowedPipelinesRejected(List<String> allowedPipelines) throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      lenient().when(redisRepo.findByPrincipal("USER", ADMIN_EMAIL)).thenReturn(List.of());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      objectMapper.writeValueAsString(
                          Map.of("name", "scoped", "allowedPipelines", allowedPipelines))))
          .andExpect(status().isBadRequest());

      verify(redisRepo, never()).save(any(), any());
    }

    @Test
    @DisplayName("token name containing control characters is rejected — 400")
    void controlCharsInNameIsBadRequest() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);

      // Embedded newline — would otherwise survive into Redis JSON and log output.
      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", "evil\nname"))))
          .andExpect(status().isBadRequest());

      verify(redisRepo, never()).save(any(), any());
    }

    @Test
    @DisplayName("token name is trimmed before persistence")
    void nameIsTrimmedBeforePersistence() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      when(redisRepo.findByPrincipal("USER", ADMIN_EMAIL)).thenReturn(List.of());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", "  padded  "))))
          .andExpect(status().isCreated());

      ArgumentCaptor<TokenRecord> captor = ArgumentCaptor.forClass(TokenRecord.class);
      verify(redisRepo).save(captor.capture(), anyString());
      assertThat(captor.getValue().getName()).isEqualTo("padded");
    }

    @Test
    @DisplayName("duplicate name for same principal — 409 Conflict")
    void duplicateNameIsConflict() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      TokenRecord existing = makeRecord("existing-id", ADMIN_EMAIL, "USER", FUTURE_EXPIRY);
      existing.setName("duplicate-name");
      when(redisRepo.findByPrincipal("USER", ADMIN_EMAIL)).thenReturn(List.of(existing));

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", "duplicate-name"))))
          .andExpect(status().isConflict());
    }

    @Test
    @DisplayName(
        "save throws DuplicateTokenNameException after pre-flight check passes — 409 Conflict")
    void raceLostInRepositorySaveIsConflict() throws Exception {
      // Simulates the race between the pre-flight rejectDuplicateName read and the repository's
      // atomic SETNX. Must surface as 409, not 500.
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      when(redisRepo.findByPrincipal("USER", ADMIN_EMAIL)).thenReturn(List.of());
      doThrow(new DuplicateTokenNameException("race-loser-name already taken"))
          .when(redisRepo)
          .save(any(TokenRecord.class), anyString());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", "race-loser-name"))))
          .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("user token with no expiresAt gets default max lifetime applied")
    void userTokenDefaultExpiryApplied() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      View roleView = new View();
      roleView.setName("api-minters");
      when(permissionService.getRoles(USER_EMAIL)).thenReturn(java.util.Set.of(roleView));
      when(redisRepo.findByPrincipal("USER", USER_EMAIL)).thenReturn(List.of());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(objectMapper.writeValueAsString(Map.of("name", "t"))))
          .andExpect(status().isCreated());

      ArgumentCaptor<TokenRecord> captor = ArgumentCaptor.forClass(TokenRecord.class);
      verify(redisRepo).save(captor.capture(), anyString());
      String expiresAt = captor.getValue().getExpiresAt();
      assertThat(expiresAt).isNotNull();
      Instant expiry = Instant.parse(expiresAt);
      assertThat(expiry).isBefore(Instant.now().plus(91, ChronoUnit.DAYS));
      assertThat(expiry).isAfter(Instant.now().plus(89, ChronoUnit.DAYS));
    }

    @Test
    @DisplayName("SA token with no expiresAt is non-expiring (expiresAt null)")
    void saTokenNoExpiryIsNonExpiring() throws Exception {
      String saName = "ci-bot";
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      when(front50Service.getTokenEligibleServiceAccounts())
          .thenReturn(Calls.response(List.of(Map.of("name", saName))));
      when(redisRepo.findByPrincipal("SERVICE_ACCOUNT", saName)).thenReturn(List.of());

      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      objectMapper.writeValueAsString(
                          Map.of(
                              "name", "t",
                              "principalType", "SERVICE_ACCOUNT",
                              "principalId", saName))))
          .andExpect(status().isCreated());

      ArgumentCaptor<TokenRecord> captor = ArgumentCaptor.forClass(TokenRecord.class);
      verify(redisRepo).save(captor.capture(), anyString());
      assertThat(captor.getValue().getExpiresAt()).isNull();
    }

    @Test
    @DisplayName("user token with expiresAt beyond max — 400")
    void userTokenExceedingMaxExpiryIsBadRequest() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      View roleView = new View();
      roleView.setName("api-minters");
      when(permissionService.getRoles(USER_EMAIL)).thenReturn(java.util.Set.of(roleView));
      when(redisRepo.findByPrincipal("USER", USER_EMAIL)).thenReturn(List.of());

      String tooFar = Instant.now().plus(200, ChronoUnit.DAYS).toString();
      mockMvc
          .perform(
              post("/auth/apiTokens")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      objectMapper.writeValueAsString(Map.of("name", "t", "expiresAt", tooFar))))
          .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName(
        "returned token contains single-use plaintext in 'token' field starting with prefix")
    void returnedTokenContainsPlaintext() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      when(redisRepo.findByPrincipal("USER", ADMIN_EMAIL)).thenReturn(List.of());

      String body =
          mockMvc
              .perform(
                  post("/auth/apiTokens")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(objectMapper.writeValueAsString(Map.of("name", "t"))))
              .andExpect(status().isCreated())
              .andReturn()
              .getResponse()
              .getContentAsString();

      Map<?, ?> result = objectMapper.readValue(body, Map.class);
      String plaintext = (String) result.get("token");
      assertThat(plaintext).startsWith("spk_");
    }
  }

  // ---------------------------------------------------------------------------
  // DELETE /auth/apiTokens/{id}
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("DELETE /auth/apiTokens/{id}")
  class RevokeToken {

    @Test
    @DisplayName("owner can revoke their own token — 204")
    void ownerCanRevoke() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      TokenRecord record = makeRecord(TOKEN_ID, USER_EMAIL, "USER", FUTURE_EXPIRY);
      when(redisRepo.findById(TOKEN_ID)).thenReturn(Optional.of(record));

      mockMvc.perform(delete("/auth/apiTokens/" + TOKEN_ID)).andExpect(status().isNoContent());

      verify(redisRepo).delete(TOKEN_ID, HASH_REF, record.getName(), "USER", USER_EMAIL);
    }

    @Test
    @DisplayName("non-owner cannot revoke another user's token — 403")
    void nonOwnerCannotRevoke() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      TokenRecord record = makeRecord("other-id", "bob@doordash.com", "USER", FUTURE_EXPIRY);
      when(redisRepo.findById("other-id")).thenReturn(Optional.of(record));

      mockMvc.perform(delete("/auth/apiTokens/other-id")).andExpect(status().isForbidden());

      verify(redisRepo, never()).delete(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("admin can revoke any token — 204")
    void adminCanRevokeAnyToken() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      TokenRecord record = makeRecord(TOKEN_ID, USER_EMAIL, "USER", FUTURE_EXPIRY);
      when(redisRepo.findById(TOKEN_ID)).thenReturn(Optional.of(record));

      mockMvc.perform(delete("/auth/apiTokens/" + TOKEN_ID)).andExpect(status().isNoContent());

      verify(redisRepo).delete(TOKEN_ID, HASH_REF, record.getName(), "USER", USER_EMAIL);
    }

    @Test
    @DisplayName("revoke of non-existent token — 404")
    void revokeNonExistentToken() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      // 404 fires from findById before isAdmin is consulted; stubbing isAdmin would violate
      // strict stubbing.
      when(redisRepo.findById("gone")).thenReturn(Optional.empty());

      mockMvc.perform(delete("/auth/apiTokens/gone")).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("repository TokenOperationFailedException is mapped to 503 with error body")
    void deleteFailureMapsToServiceUnavailable() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);
      TokenRecord record = makeRecord(TOKEN_ID, USER_EMAIL, "USER", FUTURE_EXPIRY);
      when(redisRepo.findById(TOKEN_ID)).thenReturn(Optional.of(record));
      doThrow(
              new TokenOperationFailedException(
                  "Token deletion failed for id "
                      + TOKEN_ID
                      + "; Redis EXEC returned no results. Retry the revocation."))
          .when(redisRepo)
          .delete(any(), any(), any(), any(), any());

      mockMvc
          .perform(delete("/auth/apiTokens/" + TOKEN_ID))
          .andExpect(status().isServiceUnavailable())
          .andExpect(jsonPath("$.error").value(containsString(TOKEN_ID)))
          .andExpect(jsonPath("$.error").value(containsString("Retry the revocation")));
    }
  }

  // ---------------------------------------------------------------------------
  // GET /auth/apiTokens/serviceAccounts
  // ---------------------------------------------------------------------------

  @Nested
  @DisplayName("GET /auth/apiTokens/serviceAccounts")
  class ListServiceAccounts {

    @Test
    @DisplayName("admin can list token-eligible service accounts")
    void adminListsSAs() throws Exception {
      setCurrentUser(ADMIN_EMAIL);
      when(permissionService.isAdmin(ADMIN_EMAIL)).thenReturn(true);
      when(front50Service.getTokenEligibleServiceAccounts())
          .thenReturn(Calls.response(List.of(Map.of("name", "ci-bot"))));

      mockMvc
          .perform(get("/auth/apiTokens/serviceAccounts"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.length()").value(1))
          .andExpect(jsonPath("$[0].name").value("ci-bot"));
    }

    @Test
    @DisplayName("non-admin is denied — 403")
    void nonAdminDenied() throws Exception {
      setCurrentUser(USER_EMAIL);
      when(permissionService.isAdmin(USER_EMAIL)).thenReturn(false);

      mockMvc.perform(get("/auth/apiTokens/serviceAccounts")).andExpect(status().isForbidden());
    }
  }
}
