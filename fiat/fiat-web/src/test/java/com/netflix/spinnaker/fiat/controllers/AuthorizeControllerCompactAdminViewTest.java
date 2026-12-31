/*
 * Copyright 2026 Harness, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.fiat.controllers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.fiat.config.FiatAdminConfig;
import com.netflix.spinnaker.fiat.config.FiatServerConfigurationProperties;
import com.netflix.spinnaker.fiat.model.Authorization;
import com.netflix.spinnaker.fiat.model.UserPermission;
import com.netflix.spinnaker.fiat.model.resources.Application;
import com.netflix.spinnaker.fiat.permissions.PermissionsRepository;
import com.netflix.spinnaker.fiat.permissions.PermissionsResolver;
import com.netflix.spinnaker.fiat.providers.ResourcePermissionProvider;
import com.netflix.spinnaker.fiat.providers.ResourceProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletResponse;

class AuthorizeControllerCompactAdminViewTest {

  private final PermissionsRepository repository = mock(PermissionsRepository.class);
  private final ResourceProvider<Application> applicationProvider = mockApplicationProvider();

  @SuppressWarnings("unchecked")
  private static ResourceProvider<Application> mockApplicationProvider() {
    return mock(ResourceProvider.class);
  }

  private AuthorizeController controller(boolean compactView) {
    FiatAdminConfig fiatAdminConfig = new FiatAdminConfig();
    fiatAdminConfig.getAdmin().setCompactView(compactView);
    return new AuthorizeController(
        new SimpleMeterRegistry(),
        repository,
        mock(PermissionsResolver.class),
        new FiatServerConfigurationProperties(),
        fiatAdminConfig,
        applicationProvider,
        mockApplicationPermissionProvider(),
        List.of(new Application()),
        new ObjectMapper());
  }

  @SuppressWarnings("unchecked")
  private static ResourcePermissionProvider<Application> mockApplicationPermissionProvider() {
    return mock(ResourcePermissionProvider.class);
  }

  private void givenUser(String id, boolean admin) {
    UserPermission permission =
        new UserPermission()
            .setId(id)
            .setAdmin(admin)
            .setApplications(Set.of(new Application().setName("app1")));
    when(repository.get(id)).thenReturn(Optional.of(permission));
  }

  @ParameterizedTest
  @CsvSource({"true,true,0", "true,false,1", "false,true,1"})
  void viewOmitsApplicationsOnlyForAdminsWhenCompactViewIsEnabled(
      boolean admin, boolean compactView, int expectedApplications) {
    givenUser("someone", admin);

    UserPermission.View view = controller(compactView).getUserPermission("someone");

    assertThat(view.isAdmin()).isEqualTo(admin);
    assertThat(view.getApplications()).hasSize(expectedApplications);
  }

  @Test
  void compactAdminIsAuthorizedForAnyApplication() throws Exception {
    givenUser("admin", true);
    AuthorizeController controller = controller(true);
    MockHttpServletResponse response = new MockHttpServletResponse();

    Application.View application = controller.getUserApplication("admin", "any-app");
    controller.getUserAuthorization("admin", "applications", "any-app", "WRITE", response);

    assertThat(application.getName()).isEqualTo("any-app");
    assertThat(application.getAuthorizations()).isEqualTo(Authorization.ALL);
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
  }

  @Test
  void compactAdminApplicationsAreListedFromTheProvider() {
    givenUser("admin", true);
    when(applicationProvider.getAll())
        .thenReturn(Set.of(new Application().setName("app1"), new Application().setName("app2")));

    Set<Application.View> applications = controller(true).getUserApplications("admin");

    assertThat(applications.stream().map(Application.View::getName).collect(Collectors.toSet()))
        .containsExactlyInAnyOrder("app1", "app2");
    assertThat(applications)
        .allSatisfy(a -> assertThat(a.getAuthorizations()).isEqualTo(Authorization.ALL));
  }

  @Test
  void nonAdminIsNotAuthorizedForAnUnlistedApplicationWhenCompactViewIsEnabled() throws Exception {
    when(repository.get("user")).thenReturn(Optional.of(new UserPermission().setId("user")));
    MockHttpServletResponse response = new MockHttpServletResponse();

    controller(true).getUserAuthorization("user", "applications", "any-app", "WRITE", response);

    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_NOT_FOUND);
  }
}
