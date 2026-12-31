/*
 * Copyright 2016 Google, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License")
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

package com.netflix.spinnaker.gate.controllers

import com.netflix.spinnaker.gate.security.LogoutRedirectPolicy
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenProperties
import com.netflix.spinnaker.gate.security.apitoken.ApiTokenService
import com.netflix.spinnaker.gate.services.PermissionService
import com.netflix.spinnaker.gate.services.SessionService
import com.netflix.spinnaker.security.AuthenticatedRequest
import com.netflix.spinnaker.security.SpinnakerAuthorities
import groovy.util.logging.Slf4j
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter;
import org.apache.commons.lang3.exception.ExceptionUtils
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.Authentication
import org.springframework.security.core.annotation.CurrentSecurityContext
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

import jakarta.servlet.http.HttpServletResponse
import java.util.regex.Pattern

@Slf4j
@RestController
@RequestMapping("/auth")
class AuthController {

  static List LOGOUT_MESSAGES = [
      "Hasta la vista, baby.",
      "Frankly, my dear, I don't give a damn.",
      "For the Watch.",
      "Go ahead, make my day.",
      "Louis, I think this is the beginning of a beautiful friendship.",
      "Roads? Where we're going we don't need roads!",
      "Say hello to my little friend!",
      "I do wish we could chat longer, but... I'm having an old friend for dinner. Bye.",
      "Hodor. :(",
  ]
  private final Random r = new Random()
  private final URL deckBaseUrl
  private final Pattern redirectHostPattern

  @Autowired
  PermissionService permissionService

  SessionService sessionService

  @Autowired(required = false)
  LogoutRedirectPolicy logoutRedirectPolicy

  @Autowired(required = false)
  ApiTokenProperties apiTokenProperties

  @Autowired(required = false)
  ApiTokenService apiTokenService

  @Autowired
  AuthController(@Value('${services.deck.base-url:}') URL deckBaseUrl,
                 @Value('${services.deck.redirect-host-pattern:#{null}}') String redirectHostPattern,
                 @Autowired SessionService sessionService) {
    this.deckBaseUrl = deckBaseUrl
    this.sessionService = sessionService

    if (redirectHostPattern) {
      this.redirectHostPattern = Pattern.compile(redirectHostPattern)
    }
  }

  @Operation(summary = "Get user")
  @RequestMapping(value = "/user", method = RequestMethod.GET)
  AuthUserResponse user(@Parameter(hidden = true) @CurrentSecurityContext(expression = "authentication") Authentication authentication) {
    if (!SpinnakerAuthorities.hasIdentity(authentication)) {
      return null
    }

    String username = authentication.name
    def fiatRoles = permissionService.getRoles(username)?.collect{ it.name }
    Collection<String> roles = fiatRoles ?: SpinnakerAuthorities.getRoleNames(authentication)

    boolean isAdmin = permissionService.isAdmin(username)
    boolean canMintApiTokens = apiTokenService?.canMintApiTokens(username) ?: false

    Integer maxUserTokenLifetimeDays = apiTokenProperties?.enabled ? apiTokenProperties.maxUserTokenLifetimeDays : null
    Integer maxServiceAccountTokenLifetimeDays = apiTokenProperties?.enabled ? apiTokenProperties.maxServiceAccountTokenLifetimeDays : null

    return AuthUserResponse.from(
        authentication,
        roles,
        isAdmin,
        canMintApiTokens,
        logoutRedirectPolicy?.requiresRedirect(authentication) ?: false,
        maxUserTokenLifetimeDays,
        maxServiceAccountTokenLifetimeDays)
  }

  @Operation(summary = "Get service accounts", hidden=true)
  @RequestMapping(value = "/user/serviceAccounts", method = RequestMethod.GET)
  List<String> getServiceAccounts(@Parameter(hidden = true) @CurrentSecurityContext(expression = "authentication") Authentication authentication,
                                  @RequestParam(name = "application", required = false) String application) {

    String appName = Optional.ofNullable(application)
      .map({ s -> s.trim() })
      .filter({ s -> !s.isEmpty()})
      .orElse(null);


    if (appName == null) {
      return permissionService.getServiceAccounts(authentication?.name)
    }

    return permissionService.getServiceAccountsForApplication(authentication?.name, appName)
  }

  @Operation(summary = "Show login failure", hidden = true)
  @RequestMapping(value = "/denied", method = RequestMethod.GET)
  ResponseEntity<String> denied(@RequestParam(name = "reason", required = false) String reason) {
    String message = reason == "denied" ?
        "This account is not authorized to access Spinnaker. Sign out of your identity provider to switch accounts, or contact your administrator." :
        "Spinnaker could not complete sign-in. Please try again or contact your administrator."
    return ResponseEntity.status(403).contentType(MediaType.TEXT_HTML).body(
        """<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Spinnaker sign-in</title></head>
        <body><h1>Sign-in failed</h1><p>${message}</p></body></html>""".toString())
  }

  @Operation(summary = "Get logged out message")
  @RequestMapping(value = "/loggedOut", method = RequestMethod.GET)
  ResponseEntity<String> loggedOut() {
    return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(LOGOUT_MESSAGES[r.nextInt(LOGOUT_MESSAGES.size())])
  }

  /**
   * On-demand endpoint to sync the user roles, in case
   * waiting for the periodic refresh won't work.
   */
  @Operation(summary = "Sync user roles")
  @RequestMapping(value = "/roles/sync", method = RequestMethod.POST)
  @PreAuthorize("@authController.isAdmin()")
  void sync() {
    permissionService.sync()
  }

  /**
   * On-demand endpoint to purge the session tokens cache
   */
  @Operation(summary = "Delete session cache")
  @RequestMapping(value = "/deleteSessionCache", method = RequestMethod.POST)
  @PreAuthorize("@authController.isAdmin()")
  void deleteSessionCache() {
    sessionService.deleteSpringSessions()
  }

  @Operation(summary = "Redirect to Deck")
  @RequestMapping(value = "/redirect", method = RequestMethod.GET)
  void redirect(HttpServletResponse response, @RequestParam String to) {
    validDeckRedirect(to) ?
        response.sendRedirect(to) :
        response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Requested redirect address not recognized.")
  }

  boolean validDeckRedirect(String to) {
    URL toURL
    try {
      toURL = new URL(to)
    } catch (MalformedURLException e) {
      log.warn("Malformed redirect URL {}", to, e)
      return false
    }

    log.debug([
      "validateDeckRedirect(${to})",
      "toUrl(host: ${toURL.host}, port: ${toURL.port})",
      "deckBaseUrl(host: ${deckBaseUrl.host}, port: ${deckBaseUrl.port})",
      "redirectHostPattern(${redirectHostPattern?.pattern()})"
      ].join(" - ")
    )

    if (redirectHostPattern) {
      def matcher = redirectHostPattern.matcher(toURL.host)
      return matcher.matches()
    }

    def toURLPort = (toURL.port == -1 && toURL.protocol == 'https') ? 443 : toURL.port
    def deckBaseUrlPort = (deckBaseUrl.port == -1 && deckBaseUrl.protocol == 'https') ? 443 : deckBaseUrl.port

    return toURL.host == deckBaseUrl.host &&
        toURLPort == deckBaseUrlPort
  }

  boolean isAdmin() {
    return permissionService.isAdmin(
        AuthenticatedRequest.getSpinnakerUser().orElse("anonymous")
    )
  }
}
