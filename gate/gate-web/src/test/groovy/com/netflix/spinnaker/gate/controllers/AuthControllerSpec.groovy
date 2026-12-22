/*
 * Copyright 2016 Netflix, Inc.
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


package com.netflix.spinnaker.gate.controllers

import com.netflix.spinnaker.gate.security.apitoken.ApiTokenMode
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenService
import com.netflix.spinnaker.gate.security.apitoken.MintingPolicy
import com.netflix.spinnaker.gate.services.PermissionService
import com.netflix.spinnaker.gate.services.SessionService
import com.netflix.spinnaker.security.User
import spock.lang.Specification
import spock.lang.Unroll

class AuthControllerSpec extends Specification {
  @Unroll
  def "should validate redirectUrl against deckBaseUrl or redirectHostPattern"() {
    given:
    def autoController = new AuthController(deckBaseUrl, redirectHostPattern, null)

    expect:
    autoController.validDeckRedirect(to) == isValid

    where:
    deckBaseUrl                      | redirectHostPattern | to                               || isValid
    new URL("http://localhost:9000") | null                | "http://localhost:9000"          || true
    new URL("http://localhost:9000") | null                | "http://localhost:8000"          || false
    new URL("http://localhost:9000") | "localhost"         | "http://localhost:8000"          || true     // favor redirectHostPattern if specified
    new URL("http://localhost:9000") | "spinnaker"         | "http://localhost:8000"          || false
    new URL("http://localhost:9000") | "root.net"          | "http://spinnaker.root.net:8000" || false
    new URL("http://localhost:9000") | ".*\\.root\\.net"   | "http://spinnaker.root.net:8000" || true     // redirectHostPattern supports regex
  }

  @Unroll
  def "should delete session tokens cache"() {
    given:
    def sessionServiceMock = Mock(SessionService)
    sessionServiceMock.deleteSpringSessions() >> null

    def authController = new AuthController(null, null, sessionServiceMock)

    when:
    authController.deleteSessionCache()

    then:
    1 * sessionServiceMock.deleteSpringSessions()
  }

  @Unroll
  def "user() reports token lifetime caps only where tokens can be minted (mode=#mode)"() {
    given:
    def properties = new ApiTokenProperties()
    properties.enabled = true
    properties.mode = mode
    properties.maxUserTokenLifetimeDays = 30
    properties.maxServiceAccountTokenLifetimeDays = 180

    def controller = new AuthController(null, null, Mock(SessionService))
    controller.permissionService = Stub(PermissionService) {
      getRoles(_) >> []
      isAdmin(_) >> false
    }
    controller.apiTokenProperties = properties

    when:
    def response = controller.user(new User(username: "alice@example.com"))

    then:
    response.maxUserTokenLifetimeDays() == expectedUserCap
    response.maxServiceAccountTokenLifetimeDays() == expectedServiceAccountCap

    where:
    mode              || expectedUserCap | expectedServiceAccountCap
    ApiTokenMode.BOTH || 30              | 180
    ApiTokenMode.UI   || 30              | 180
    // An AUTH Gate cannot mint, so advertising caps alongside canMintApiTokens=false would contradict itself.
    ApiTokenMode.AUTH || null            | null
  }

  def "user() reports no token lifetime caps when the subsystem is disabled entirely"() {
    given:
    def controller = new AuthController(null, null, Mock(SessionService))
    controller.permissionService = Stub(PermissionService) {
      getRoles(_) >> []
      isAdmin(_) >> false
    }
    controller.apiTokenProperties = null

    when:
    def response = controller.user(new User(username: "alice@example.com"))

    then:
    response.maxUserTokenLifetimeDays() == null
    response.maxServiceAccountTokenLifetimeDays() == null
    !response.canMintApiTokens()
    response.apiTokenAllowedPipelines() == null
  }

  @Unroll
  def "user() reports minting limits only for restricted minters (#description)"() {
    given:
    def controller = new AuthController(null, null, Mock(SessionService))
    controller.permissionService = Stub(PermissionService) {
      getRoles(_) >> []
      isAdmin(_) >> false
    }
    controller.apiTokenService = Stub(ApiTokenService) {
      mintingPolicyFor(_) >> policy
    }

    when:
    def response = controller.user(new User(username: "alice@example.com"))

    then:
    response.canMintApiTokens() == expectedCanMint
    response.apiTokenAllowedPipelines() == expectedPipelines
    response.apiTokenAllowedScopes() == expectedScopes

    where:
    description    | policy                                                              || expectedCanMint | expectedPipelines       | expectedScopes
    "restricted"   | MintingPolicy.restrictedTo(["sandboxBundleDeploy"], ["app-reader"]) || true            | ["sandboxBundleDeploy"] | ["app-reader"]
    "scope only"   | MintingPolicy.restrictedTo([], ["app-reader"])                      || true            | []                      | ["app-reader"]
    "unrestricted" | MintingPolicy.UNRESTRICTED                                          || true            | null                    | null
    "none"         | MintingPolicy.NONE                                                  || false           | null                    | null
  }
}
