/*
 * Copyright 2026 Harness, Inc.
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

package com.netflix.spinnaker.gate.security.iap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableSet;
import com.netflix.spinnaker.fiat.model.Authorization;
import com.netflix.spinnaker.fiat.model.UserPermission;
import com.netflix.spinnaker.fiat.model.resources.Account;
import com.netflix.spinnaker.fiat.model.resources.Role;
import com.netflix.spinnaker.fiat.shared.FiatPermissionEvaluator;
import com.netflix.spinnaker.fiat.shared.FiatService;
import com.netflix.spinnaker.gate.Main;
import com.netflix.spinnaker.gate.health.DownstreamServicesHealthIndicator;
import com.netflix.spinnaker.gate.services.internal.ClouddriverService;
import com.netflix.spinnaker.gate.services.internal.Front50Service;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.CookieManager;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import retrofit2.mock.Calls;

/**
 * Integration test for IAP authentication that verifies the full security filter chain properly
 * authenticates users and maintains authentication context across requests with cached JWT
 * signatures. The IAP public keys are served as a JWK set from a local HTTP server.
 */
@SpringBootTest(classes = Main.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
    properties = {
      "google.iap.enabled=true",
      "google.iap.audience=test_audience",
      "google.iap.jwtHeader=x-goog-iap-jwt-assertion",
      "google.iap.issuerId=https://cloud.google.com/iap",
      "spring.config.location=classpath:gate-test.yml",
      "services.front50.applicationRefreshInitialDelayMs=3600000",
      "services.fiat.enabled=true",
      "logging.level.com.netflix.spinnaker.gate.security.iap=DEBUG",
      "management.health.redis.enabled=false",
      "management.endpoints.web.exposure.include=beans"
    })
class IapAuthIntegrationTest {

  private static final String TEST_EMAIL = "test@example.com";
  private static final TypeReference<Map<String, Object>> mapType = new TypeReference<>() {};

  @LocalServerPort private int port;

  @Autowired ObjectMapper objectMapper;

  @MockitoBean ClouddriverService clouddriverService;

  @MockitoBean DownstreamServicesHealthIndicator downstreamServicesHealthIndicator;

  @MockitoBean FiatService fiatService;

  @MockitoSpyBean FiatPermissionEvaluator fiatPermissionEvaluator;

  @MockitoBean Front50Service front50Service;

  private static final String PUBLIC_KEY_ID = "test-key-id";
  private static final KeyPair testKeyPair = generateKeyPair();
  private static final HttpServer jwksServer = startJwksServer();

  @DynamicPropertySource
  static void iapVerifyKeyUrl(DynamicPropertyRegistry registry) {
    registry.add(
        "google.iap.iapVerifyKeyUrl",
        () -> "http://localhost:" + jwksServer.getAddress().getPort() + "/jwks");
  }

  @AfterAll
  static void stopJwksServer() {
    jwksServer.stop(0);
  }

  private static KeyPair generateKeyPair() {
    try {
      KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
      gen.initialize(Curve.P_256.toECParameterSpec());
      return gen.generateKeyPair();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static HttpServer startJwksServer() {
    try {
      ECKey key =
          new ECKey.Builder(Curve.P_256, (ECPublicKey) testKeyPair.getPublic())
              .algorithm(JWSAlgorithm.ES256)
              .keyID(PUBLIC_KEY_ID)
              .build();
      byte[] jwks = new JWKSet(key).toString().getBytes(StandardCharsets.UTF_8);
      HttpServer server =
          HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      server.createContext(
          "/jwks",
          exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, jwks.length);
            exchange.getResponseBody().write(jwks);
            exchange.close();
          });
      server.start();
      return server;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @BeforeEach
  void init(TestInfo testInfo) {
    System.out.println("--------------- Test " + testInfo.getDisplayName());

    when(clouddriverService.getAccountDetails()).thenReturn(Calls.response(List.of()));
    when(front50Service.getServiceAccounts()).thenReturn(Calls.response(List.of()));
  }

  @AfterEach
  void cleanup() {
    fiatPermissionEvaluator.invalidatePermission(TEST_EMAIL);
  }

  @Test
  void testAuthUserWithValidJWT() throws Exception {

    String jwtToken = createValidJWT(TEST_EMAIL);

    when(fiatService.loginUser(TEST_EMAIL)).thenReturn(Calls.response((Void) null));
    when(fiatService.getUserPermission(TEST_EMAIL))
        .thenReturn(
            Calls.response(
                new UserPermission.View()
                    .setName(TEST_EMAIL)
                    .setAdmin(false)
                    .setAccounts(
                        Set.of(
                            new Account.View()
                                .setName("test-account")
                                .setAuthorizations(ImmutableSet.of(Authorization.WRITE))))
                    .setRoles(
                        Set.of(new Role.View().setName("testRole").setSource(Role.Source.LDAP)))));

    // Use sessions as ... we don't want to re-auth on this
    HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    assertThat(callGate(client, "http://localhost:" + port + "/auth/user", jwtToken))
        .containsEntry("email", TEST_EMAIL)
        .containsEntry("username", TEST_EMAIL);
    verify(fiatService).loginUser(TEST_EMAIL);
    verify(fiatService).getUserPermission(TEST_EMAIL);

    // Let's test a bean endpoint that's auth restricted normally that ALSO doesn't do a lot of
    // calls
    assertThat(callGate(client, "http://localhost:" + port + "/beans", jwtToken))
        .containsKey("contexts");
  }

  private Map<String, Object> callGate(HttpClient client, String url, String jwtToken)
      throws Exception {

    HttpRequest request =
        HttpRequest.newBuilder(new URI(url))
            .GET()
            .header("x-goog-iap-jwt-assertion", jwtToken)
            .header("Accept", "application/json")
            .build();
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    return objectMapper.readValue(response.body(), mapType);
  }

  @Test
  void testSecondRequestWithSessionStillAuthenticates() throws Exception {
    String jwtToken = createValidJWT(TEST_EMAIL);

    when(fiatService.loginUser(TEST_EMAIL)).thenReturn(Calls.response((Void) null));
    when(fiatService.getUserPermission(TEST_EMAIL))
        .thenReturn(
            Calls.response(
                new UserPermission.View()
                    .setName(TEST_EMAIL)
                    .setAdmin(false)
                    .setAccounts(
                        Set.of(
                            new Account.View()
                                .setName("test-account")
                                .setAuthorizations(ImmutableSet.of(Authorization.WRITE))))
                    .setRoles(
                        Set.of(new Role.View().setName("testRole").setSource(Role.Source.LDAP)))));

    HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    // First request - should authenticate and log in to Fiat
    assertThat(callGate(client, "http://localhost:" + port + "/auth/user", jwtToken))
        .containsEntry("email", TEST_EMAIL);

    // Second request with same JWT and session (cookies) - the session keeps the user
    assertThat(callGate(client, "http://localhost:" + port + "/auth/user", jwtToken))
        .as("Second request with the session should still authenticate the user")
        .containsEntry("email", TEST_EMAIL)
        .containsEntry("username", TEST_EMAIL);

    // With the session, login is only called once (first request)
    // But getUserPermission may be called multiple times by FiatPermissionEvaluator
    verify(fiatService, times(1)).loginUser(TEST_EMAIL);
  }

  @Test
  void testRequestWithoutJWTReturnsUnauthorized() throws Exception {

    HttpRequest request =
        HttpRequest.newBuilder(new URI("http://localhost:" + port + "/auth/user")).GET().build();
    HttpClient client = HttpClient.newBuilder().build();
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
    // Spinnaker has /auth/user return a blank 200 for non-auth'd request to trigger gate's auth
    // flow
    assertThat(response.body()).isEmpty();
    assertThat(response.statusCode()).isEqualTo(200); // Just verify it doesn't crash
  }

  @Test
  void testRequestWithExpiredJWTDoesNotAuthenticate() throws Exception {
    URI uri = new URI("http://localhost:" + port + "/auth/user");

    String expiredJWT = createExpiredJWT(TEST_EMAIL);
    HttpRequest request =
        HttpRequest.newBuilder(uri).GET().header("x-goog-iap-jwt-assertion", expiredJWT).build();

    HttpClient client = HttpClient.newBuilder().build();
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

    // A token the resource server rejects is challenged, not treated as anonymous
    assertThat(response.statusCode()).isEqualTo(401);
  }

  @Test
  void testExpiredJWTOnAuthenticatedSessionIsChallengedAndSessionRecovers() throws Exception {
    when(fiatService.loginUser(TEST_EMAIL)).thenReturn(Calls.response((Void) null));
    when(fiatService.getUserPermission(TEST_EMAIL))
        .thenReturn(Calls.response(new UserPermission.View().setName(TEST_EMAIL).setAdmin(false)));

    String url = "http://localhost:" + port + "/auth/user";
    HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    assertThat(callGate(client, url, createValidJWT(TEST_EMAIL)))
        .containsEntry("email", TEST_EMAIL);

    // The session must not mask a token that is no longer valid: Deck's IAP session refresh
    // reacts to this 401 by refreshing the IAP session and retrying.
    HttpRequest expired =
        HttpRequest.newBuilder(new URI(url))
            .GET()
            .header("x-goog-iap-jwt-assertion", createExpiredJWT(TEST_EMAIL))
            .header("Accept", "application/json")
            .build();
    assertThat(client.send(expired, HttpResponse.BodyHandlers.ofString()).statusCode())
        .isEqualTo(401);

    // The retry with a fresh token succeeds on the same session, without another Fiat login
    assertThat(callGate(client, url, createValidJWT(TEST_EMAIL)))
        .containsEntry("email", TEST_EMAIL)
        .containsEntry("username", TEST_EMAIL);
    verify(fiatService, times(1)).loginUser(TEST_EMAIL);
  }

  private String createValidJWT(String email) throws Exception {
    JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(PUBLIC_KEY_ID).build();

    JWTClaimsSet claims =
        new JWTClaimsSet.Builder()
            .issueTime(Date.from(Instant.now().minusSeconds(10)))
            .expirationTime(Date.from(Instant.now().plusSeconds(300)))
            .audience("test_audience")
            .issuer("https://cloud.google.com/iap")
            .subject("subject-" + email)
            .claim("email", email)
            .build();

    SignedJWT jwt = new SignedJWT(header, claims);
    jwt.sign(new ECDSASigner((ECPrivateKey) testKeyPair.getPrivate()));

    return jwt.serialize();
  }

  private String createExpiredJWT(String email) throws Exception {
    JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(PUBLIC_KEY_ID).build();

    JWTClaimsSet claims =
        new JWTClaimsSet.Builder()
            .issueTime(Date.from(Instant.now().minusSeconds(400)))
            .expirationTime(Date.from(Instant.now().minusSeconds(100)))
            .audience("test_audience")
            .issuer("https://cloud.google.com/iap")
            .subject("subject-" + email)
            .claim("email", email)
            .build();

    SignedJWT jwt = new SignedJWT(header, claims);
    jwt.sign(new ECDSASigner((ECPrivateKey) testKeyPair.getPrivate()));

    return jwt.serialize();
  }
}
