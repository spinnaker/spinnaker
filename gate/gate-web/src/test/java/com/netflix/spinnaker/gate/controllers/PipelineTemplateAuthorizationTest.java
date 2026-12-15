/*
 * Copyright 2026 Wise, plc.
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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.fiat.shared.FiatPermissionEvaluator;
import com.netflix.spinnaker.fiat.shared.FiatStatus;
import com.netflix.spinnaker.gate.services.PipelineTemplateService;
import com.netflix.spinnaker.gate.services.TaskService;
import com.netflix.spinnaker.gate.services.V2PipelineTemplateService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

@SpringJUnitConfig(PipelineTemplateAuthorizationTest.Config.class)
@WithMockUser
class PipelineTemplateAuthorizationTest {
  @MockitoBean private FiatPermissionEvaluator fiatPermissionEvaluator;

  @MockitoBean private FiatStatus fiatStatus;

  @MockitoBean private PipelineTemplateService pipelineTemplateService;
  @MockitoBean private V2PipelineTemplateService v2PipelineTemplateService;
  @MockitoBean private TaskService taskService;
  @Autowired private PipelineTemplatesController v1;
  @Autowired private V2PipelineTemplatesController v2;

  @ParameterizedTest
  @CsvSource({"true,false", "false,true"})
  void deniesAllWritesWithoutEnabledFiatAndAdminAccess(boolean fiatEnabled, boolean admin) {
    when(fiatStatus.isEnabled()).thenReturn(fiatEnabled);
    when(fiatPermissionEvaluator.isAdmin(any(Authentication.class))).thenReturn(admin);
    assertWritesDenied();
  }

  @Test
  @WithAnonymousUser
  void deniesAnonymousWritesWithoutMethodSecurity() {
    when(fiatStatus.isEnabled()).thenReturn(true);
    when(fiatPermissionEvaluator.isAdmin(any(Authentication.class))).thenReturn(true);
    assertWritesDenied();
  }

  private void assertWritesDenied() {
    List<Executable> writes =
        List.of(
            () -> v1.create(globalTemplate()),
            () -> v1.update("example", globalTemplate()),
            () -> v1.delete("example", "some-application"),
            () -> v2.create(null, globalTemplate()),
            () -> v2.update("example", null, globalTemplate()),
            () -> v2.delete("example", null, null, "some-application"));
    writes.forEach(write -> assertThrows(AccessDeniedException.class, write));
    verifyNoInteractions(taskService);
  }

  @Test
  void submitsTasksForAnAdministrator() {
    when(fiatStatus.isEnabled()).thenReturn(true);
    when(fiatPermissionEvaluator.isAdmin(any(Authentication.class))).thenReturn(true);
    v1.create(globalTemplate());
    v1.update("example", globalTemplate());
    v1.delete("example", "some-application");
    v2.create(null, globalTemplate());
    v2.update("example", null, globalTemplate());
    v2.delete("example", null, null, "some-application");

    verify(taskService, times(3)).create(anyMap());
    verify(taskService, times(3)).createAndWaitForCompletion(anyMap());
  }

  @Nested
  @TestPropertySource(properties = "pipeline-templates.write.require-admin=false")
  class AdminRequirementDisabled {
    @Autowired private PipelineTemplatesController v1;
    @Autowired private V2PipelineTemplatesController v2;
    @Autowired private TaskService taskService;

    @Test
    @WithAnonymousUser
    void allowsAnonymousWrites() {
      v1.create(globalTemplate());
      v1.update("example", globalTemplate());
      v1.delete("example", "some-application");
      v2.create(null, globalTemplate());
      v2.update("example", null, globalTemplate());
      v2.delete("example", null, null, "some-application");

      verify(taskService, times(3)).create(anyMap());
      verify(taskService, times(3)).createAndWaitForCompletion(anyMap());
    }
  }

  private static Map<String, Object> globalTemplate() {
    return new HashMap<>(Map.of("id", "example", "metadata", Map.of("scopes", List.of("global"))));
  }

  @Import({
    PipelineTemplatesController.class,
    V2PipelineTemplatesController.class,
    PipelineTemplateWriteAuthorizer.class
  })
  static class Config {
    @Bean
    ObjectMapper objectMapper() {
      return new ObjectMapper();
    }
  }
}
