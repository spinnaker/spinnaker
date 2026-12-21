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

package com.netflix.spinnaker.fiat.controllers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spectator.api.Id;
import com.netflix.spectator.api.Registry;
import com.netflix.spinnaker.fiat.config.FiatAdminConfig;
import com.netflix.spinnaker.fiat.config.FiatServerConfigurationProperties;
import com.netflix.spinnaker.fiat.config.UnrestrictedResourceConfig;
import com.netflix.spinnaker.fiat.model.Authorization;
import com.netflix.spinnaker.fiat.model.UserPermission;
import com.netflix.spinnaker.fiat.model.resources.*;
import com.netflix.spinnaker.fiat.permissions.PermissionsRepository;
import com.netflix.spinnaker.fiat.permissions.PermissionsResolver;
import com.netflix.spinnaker.fiat.providers.ResourcePermissionProvider;
import com.netflix.spinnaker.fiat.providers.ResourceProvider;
import com.netflix.spinnaker.kork.web.exceptions.InvalidRequestException;
import com.netflix.spinnaker.kork.web.exceptions.NotFoundException;
import com.netflix.spinnaker.security.AuthenticatedRequest;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Slf4j
@RestController
@RequestMapping("/authorize")
public class AuthorizeController {

  private final Registry registry;
  private final PermissionsRepository permissionsRepository;
  private final PermissionsResolver permissionsResolver;
  private final FiatServerConfigurationProperties configProps;
  private final FiatAdminConfig fiatAdminConfig;
  private final ResourceProvider<Application> applicationProvider;
  private final ResourcePermissionProvider<Application> applicationResourcePermissionProvider;
  private final ObjectMapper objectMapper;
  private final List<Resource> resources;

  private final Id getUserPermissionCounterId;

  @Autowired
  public AuthorizeController(
      Registry registry,
      PermissionsRepository permissionsRepository,
      PermissionsResolver permissionsResolver,
      FiatServerConfigurationProperties configProps,
      FiatAdminConfig fiatAdminConfig,
      ResourceProvider<Application> applicationProvider,
      ResourcePermissionProvider<Application> applicationResourcePermissionProvider,
      List<Resource> resources,
      ObjectMapper objectMapper) {
    this.registry = registry;
    this.permissionsRepository = permissionsRepository;
    this.permissionsResolver = permissionsResolver;
    this.configProps = configProps;
    this.fiatAdminConfig = fiatAdminConfig;
    this.applicationProvider = applicationProvider;
    this.applicationResourcePermissionProvider = applicationResourcePermissionProvider;
    this.resources = resources;
    this.objectMapper = objectMapper;

    this.getUserPermissionCounterId = registry.createId("fiat.getUserPermission");
  }

  @Operation(
      summary =
          "Used mostly for testing. Not really any real value to the rest of "
              + "the system. Disabled by default.")
  @RequestMapping(method = RequestMethod.GET)
  public Set<UserPermission.View> getAll(HttpServletResponse response) throws IOException {
    if (!configProps.isGetAllEnabled()) {
      response.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED, "/authorize is disabled");
      return null;
    }

    log.debug("UserPermissions requested for all users");
    return permissionsRepository.getAllById().keySet().stream()
        .map(permissionsRepository::get)
        .filter(Optional::isPresent)
        .map(Optional::get)
        .map(UserPermission::getView)
        .map(
            u ->
                u.setAllowAccessToUnknownApplications(
                    configProps.isAllowAccessToUnknownApplications()))
        .collect(Collectors.toSet());
  }

  @RequestMapping(value = "/{userId:.+}", method = RequestMethod.GET)
  public UserPermission.View getUserPermission(@PathVariable String userId) {
    return getUserPermissionView(userId);
  }

  @RequestMapping(value = "/{userId:.+}/accounts", method = RequestMethod.GET)
  public Set<Account.View> getUserAccounts(@PathVariable String userId) {
    return new HashSet<>(getUserPermissionView(userId).getAccounts());
  }

  @RequestMapping(value = "/{userId:.+}/roles", method = RequestMethod.GET)
  public Set<Role.View> getUserRoles(@PathVariable String userId) {
    return new HashSet<>(getUserPermissionView(userId).getRoles());
  }

  @RequestMapping(value = "/{userId:.+}/accounts/{accountName:.+}", method = RequestMethod.GET)
  public Account.View getUserAccount(
      @PathVariable String userId, @PathVariable String accountName) {
    return getUserPermissionView(userId).getAccounts().stream()
        .filter(account -> accountName.equalsIgnoreCase(account.getName()))
        .findFirst()
        .orElseThrow(userNotFound(userId));
  }

  @RequestMapping(value = "/{userId:.+}/applications", method = RequestMethod.GET)
  public Set<Application.View> getUserApplications(@PathVariable String userId) {
    UserPermission.View view = getUserPermissionView(userId);
    if (isCompactAdmin(view)) {
      // Admins are not stored with applications, they can access all of them.
      return applicationProvider.getAll().stream()
          .map(application -> application.getView(Collections.emptySet(), true))
          .collect(Collectors.toSet());
    }
    return new HashSet<>(view.getApplications());
  }

  @RequestMapping(
      value = "/{userId:.+}/applications/{applicationName:.+}",
      method = RequestMethod.GET)
  public Application.View getUserApplication(
      @PathVariable String userId, @PathVariable String applicationName) {
    UserPermission.View view = getUserPermissionView(userId);
    if (isCompactAdmin(view)) {
      // Unlike non-admins, this does not check that the application exists.
      return new Application().setName(applicationName).getView(Collections.emptySet(), true);
    }
    return view.getApplications().stream()
        .filter(application -> applicationName.equalsIgnoreCase(application.getName()))
        .findFirst()
        .orElseThrow(userNotFound(userId));
  }

  @RequestMapping(value = "/{userId:.+}/serviceAccounts", method = RequestMethod.GET)
  public Set<? extends Viewable.BaseView> getServiceAccounts(
      @PathVariable String userId,
      @RequestParam(name = "expand", defaultValue = "false") boolean expand) {
    Set<ServiceAccount.View> serviceAccounts = getUserPermissionView(userId).getServiceAccounts();
    if (!expand) {
      return serviceAccounts;
    }

    if (serviceAccounts.size() > configProps.getMaxExpandedServiceAccounts()) {
      throw new InvalidRequestException(
          String.format(
              "Unable to expand service accounts for user %s. User has %s service accounts. Maximum expandable service accounts is %s.",
              userId, serviceAccounts.size(), configProps.getMaxExpandedServiceAccounts()));
    }

    return serviceAccounts.stream()
        .map(ServiceAccount.View::getName)
        .map(this::getUserPermissionView)
        .collect(Collectors.toSet());
  }

  @RequestMapping(
      value = "/{userId:.+}/serviceAccounts/{serviceAccountName:.+}",
      method = RequestMethod.GET)
  public ServiceAccount.View getServiceAccount(
      @PathVariable String userId, @PathVariable String serviceAccountName) {
    return getUserPermissionOrDefault(userId)
        .orElseThrow(userNotFound(userId))
        .getView()
        .getServiceAccounts()
        .stream()
        .filter(
            serviceAccount ->
                serviceAccount
                    .getName()
                    .equalsIgnoreCase(ControllerSupport.convert(serviceAccountName)))
        .findFirst()
        .orElseThrow(serviceAccountNotFound(userId, serviceAccountName));
  }

  @RequestMapping(
      value = "/{userId:.+}/{resourceType:.+}/{resourceName:.+}/{authorization:.+}",
      method = RequestMethod.GET)
  public void getUserAuthorization(
      @PathVariable String userId,
      @PathVariable String resourceType,
      @PathVariable String resourceName,
      @PathVariable String authorization,
      HttpServletResponse response)
      throws IOException {
    Authorization a = Authorization.valueOf(authorization.toUpperCase());
    ResourceType r = ResourceType.parse(resourceType);
    Set<Authorization> authorizations = new HashSet<>(0);

    try {
      if (r.equals(ResourceType.ACCOUNT)) {
        authorizations = getUserAccount(userId, resourceName).getAuthorizations();
      } else if (r.equals(ResourceType.APPLICATION)) {
        authorizations = getUserApplication(userId, resourceName).getAuthorizations();
      } else {
        response.sendError(
            HttpServletResponse.SC_BAD_REQUEST,
            "Resource type " + resourceType + " does not contain authorizations");
        return;
      }
    } catch (NotFoundException nfe) {
      // Ignore. Will return 404 below.
    }

    if (authorizations.contains(a)) {
      response.setStatus(HttpServletResponse.SC_OK);
      return;
    }

    response.setStatus(HttpServletResponse.SC_NOT_FOUND);
  }

  @RequestMapping(value = "/{userId:.+}/{resourceType:.+}/create", method = RequestMethod.POST)
  public void canCreate(
      @PathVariable String userId,
      @PathVariable String resourceType,
      @RequestBody @Nonnull Object resource,
      HttpServletResponse response)
      throws IOException {
    ResourceType rt = ResourceType.parse(resourceType);
    if (!rt.equals(ResourceType.APPLICATION)) {
      response.sendError(
          HttpServletResponse.SC_BAD_REQUEST,
          "Resource type " + resourceType + " does not support creation");
      return;
    }

    if (!configProps.isRestrictApplicationCreation()) {
      response.setStatus(HttpServletResponse.SC_OK);
      return;
    }

    UserPermission.View userPermissionView = getUserPermissionView(userId);
    var userRoles =
        userPermissionView.getRoles().stream().map(Role.View::getName).collect(Collectors.toSet());

    val modelClazz =
        resources.stream()
            .filter(r -> r.getResourceType().equals(rt))
            .findFirst()
            .orElseThrow(IllegalArgumentException::new)
            .getClass();
    Resource r = objectMapper.convertValue(resource, modelClazz);

    // can easily implement options other than APPLICATION, but it is not currently needed.
    if (userPermissionView.isAdmin()
        || applicationResourcePermissionProvider
            .getPermissions((Application) r)
            .getAuthorizationsForRoleNames(userRoles)
            .contains(Authorization.CREATE)) {
      response.setStatus(HttpServletResponse.SC_OK);
    } else {
      response.setStatus(HttpServletResponse.SC_NOT_FOUND);
    }
  }

  private Optional<UserPermission> getUserPermissionOrDefault(String userId) {
    String authenticatedUserId = AuthenticatedRequest.getSpinnakerUser().orElse(null);

    UserPermission userPermission =
        permissionsRepository.get(ControllerSupport.convert(userId)).orElse(null);

    if (userPermission != null) {
      registry
          .counter(getUserPermissionCounterId.withTag("success", true).withTag("fallback", false))
          .increment();
      return Optional.of(userPermission);
    }

    // Empty repo likely means a purge (e.g. accidental Redis flush). Return 503 so callers fail
    // open instead of treating every principal as departed.
    if (permissionsRepository.isEmpty()) {
      log.warn(
          "Permissions repository is empty — returning 503 for user '{}'. "
              + "This may indicate an accidental data loss (e.g. Redis flush).",
          userId);
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Fiat permissions repository is empty");
    }

    /*
     * User does not have any stored permissions but the requested userId matches the
     * X-SPINNAKER-USER header value, likely a request that has not transited gate.
     */
    if (userId.equalsIgnoreCase(authenticatedUserId)
        && (configProps.isAllowPermissionResolverFallback()
            || configProps.isDefaultToUnrestrictedUser())) {

      Optional<UserPermission> unrestricted =
          permissionsRepository.get(UnrestrictedResourceConfig.UNRESTRICTED_USERNAME);
      if (!unrestricted.isPresent()) {
        log.error(
            "Error resolving fallback permissions: lookup of unrestricted user failed. Access to anonymous resources will fail");
      }

      /*
       * First, attempt to resolve via the permissionsResolver.
       */
      if (configProps.isAllowPermissionResolverFallback()) {
        UserPermission resolvedUserPermission =
            permissionsResolver.resolve(ControllerSupport.convert(authenticatedUserId));
        if (resolvedUserPermission.getAllResources().stream().anyMatch(Objects::nonNull)) {
          log.debug("Resolved fallback permissions for user {}", authenticatedUserId);
          userPermission = resolvedUserPermission;
          unrestricted.ifPresent(userPermission::merge);
        }
      }

      /*
       * If user permissions are not resolved, default to those of the unrestricted user.
       */
      if (userPermission == null && configProps.isDefaultToUnrestrictedUser()) {
        if (unrestricted.isPresent()) {
          log.debug(
              "Falling back to unrestricted user permissions for user {}", authenticatedUserId);
          userPermission =
              new UserPermission().setId(authenticatedUserId).merge(unrestricted.get());
        }
      }
      log.debug(
          "Returning fallback permissions (user: {}, accounts: {}, roles: {})",
          userId,
          (userPermission != null) ? userPermission.getAccounts() : Collections.emptyList(),
          (userPermission != null)
              ? userPermission.getRoles().stream().map(Role::getName).collect(Collectors.toList())
              : Collections.emptyList());
    } else {
      log.debug(
          "Not populating fallback. userId: {}, authenticatedUserId: {}, allowPermissionResolverFallback: {}, defaultToUnrestrictedUser: {}",
          userId,
          authenticatedUserId,
          configProps.isAllowPermissionResolverFallback(),
          configProps.isDefaultToUnrestrictedUser());
    }

    registry
        .counter(
            getUserPermissionCounterId
                .withTag("success", userPermission != null)
                .withTag("fallback", true))
        .increment();

    return Optional.ofNullable(userPermission);
  }

  private UserPermission.View getUserPermissionView(String userId) {
    UserPermission userPermission =
        getUserPermissionOrDefault(userId).orElseThrow(userNotFound(userId));
    boolean compact = userPermission.isAdmin() && fiatAdminConfig.getAdmin().isCompactView();
    return userPermission
        .getView(!compact)
        .setAllowAccessToUnknownApplications(configProps.isAllowAccessToUnknownApplications());
  }

  /** Compact admin views have no applications, see {@code fiat.admin.compactView}. */
  private boolean isCompactAdmin(UserPermission.View view) {
    return view.isAdmin() && fiatAdminConfig.getAdmin().isCompactView();
  }

  private Supplier<NotFoundException> userNotFound(String userId) {
    return () -> new NotFoundException(String.format("user not found: %s", userId));
  }

  private Supplier<NotFoundException> serviceAccountNotFound(String userId, String serviceAccount) {
    return () ->
        new NotFoundException(
            String.format("service account not found: %s, for user: %s", serviceAccount, userId));
  }
}
