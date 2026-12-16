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

package com.netflix.spinnaker.front50.controllers;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.fiat.shared.FiatPermissionEvaluator;
import com.netflix.spinnaker.fiat.shared.FiatStatus;
import com.netflix.spinnaker.front50.config.controllers.PipelineTemplateWriteConfig;
import com.netflix.spinnaker.front50.model.pipeline.PipelineDAO;
import com.netflix.spinnaker.front50.model.pipeline.PipelineTemplate;
import com.netflix.spinnaker.front50.model.pipeline.PipelineTemplateDAO;
import com.netflix.spinnaker.kork.web.exceptions.NotFoundException;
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
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

@SpringJUnitConfig(PipelineTemplateAuthorizationTest.Config.class)
@WithMockUser
class PipelineTemplateAuthorizationTest {
  @MockitoBean(name = "fiatPermissionEvaluator")
  private FiatPermissionEvaluator fiatPermissionEvaluator;

  @MockitoBean(name = "fiatStatus")
  private FiatStatus fiatStatus;

  @MockitoBean private PipelineTemplateDAO pipelineTemplateDAO;
  @MockitoBean private PipelineDAO pipelineDAO;
  @Autowired private PipelineTemplateController v1;
  @Autowired private V2PipelineTemplateController v2;

  @ParameterizedTest
  @CsvSource({"true,false", "false,true"})
  void deniesAllWritesWithoutEnabledFiatAndAdminAccess(boolean fiatEnabled, boolean admin) {
    when(fiatStatus.isEnabled()).thenReturn(fiatEnabled);
    when(fiatPermissionEvaluator.isAdmin()).thenReturn(admin);
    PipelineTemplate template = globalTemplate();
    List<Executable> writes =
        List.of(
            () -> v1.save(template),
            () -> v1.update("example", template),
            () -> v1.delete("example"),
            () -> v2.save(null, template),
            () -> v2.update("example", null, template),
            () -> v2.delete("example", null, null));
    writes.forEach(write -> assertThrows(AccessDeniedException.class, write));
    verifyNoInteractions(pipelineTemplateDAO, pipelineDAO);
  }

  @Test
  void allowsAnAdministratorToCreateEitherVersion() {
    when(fiatStatus.isEnabled()).thenReturn(true);
    when(fiatPermissionEvaluator.isAdmin()).thenReturn(true);
    when(pipelineTemplateDAO.findById(anyString())).thenThrow(new NotFoundException());
    when(pipelineTemplateDAO.storageKey(anyString())).thenCallRealMethod();
    PipelineTemplate v1Template = globalTemplate();
    PipelineTemplate v2Template = globalTemplate();

    v1.save(v1Template);
    v2.save(null, v2Template);

    verify(pipelineTemplateDAO).create(eq("example"), same(v1Template));
    verify(pipelineTemplateDAO).create(eq("example"), same(v2Template));
  }

  @Test
  void allowsAnAdministratorToUpdateAndDeleteTemplatesWithoutDependents() {
    when(fiatStatus.isEnabled()).thenReturn(true);
    when(fiatPermissionEvaluator.isAdmin()).thenReturn(true);
    PipelineTemplate existingV1 = globalTemplate();
    PipelineTemplate v1Template = globalTemplate();
    PipelineTemplate v2Template = globalTemplate();
    v2Template.setId("example-v2");
    when(pipelineTemplateDAO.findById(anyString())).thenThrow(new NotFoundException());
    doReturn(existingV1).when(pipelineTemplateDAO).findById("example");
    when(pipelineTemplateDAO.all()).thenReturn(List.of(existingV1, v2Template));
    when(pipelineDAO.all()).thenReturn(List.of());
    when(pipelineTemplateDAO.storageKey(anyString())).thenCallRealMethod();

    v1.update("example", v1Template);
    v1.delete("example");
    v2.update("example-v2", null, v2Template);
    v2.delete("example-v2", null, null);

    verify(pipelineTemplateDAO).update(eq("example"), same(v1Template));
    verify(pipelineTemplateDAO).delete("example");
    verify(pipelineTemplateDAO).update(eq("example-v2"), same(v2Template));
    verify(pipelineTemplateDAO).delete("example-v2");
  }

  @Nested
  @TestPropertySource(properties = "pipeline-templates.write.require-admin=false")
  class AdminRequirementDisabled {
    @Autowired private PipelineTemplateController v1;
    @Autowired private V2PipelineTemplateController v2;
    @Autowired private PipelineTemplateDAO pipelineTemplateDAO;

    @Test
    @WithAnonymousUser
    void allowsAnonymousWrites() {
      PipelineTemplate v1Template = globalTemplate();
      PipelineTemplate v2Template = globalTemplate();
      v2Template.setId("example-v2");
      when(pipelineTemplateDAO.findById(anyString())).thenThrow(new NotFoundException());
      when(pipelineTemplateDAO.storageKey(anyString())).thenCallRealMethod();

      v1.save(v1Template);
      doReturn(v1Template).when(pipelineTemplateDAO).findById("example");
      v1.update("example", v1Template);
      v1.delete("example");
      v2.save(null, v2Template);
      v2.update("example-v2", null, v2Template);
      v2.delete("example-v2", null, null);

      verify(pipelineTemplateDAO).create(eq("example"), same(v1Template));
      verify(pipelineTemplateDAO).update(eq("example"), same(v1Template));
      verify(pipelineTemplateDAO).delete("example");
      verify(pipelineTemplateDAO).create(eq("example-v2"), same(v2Template));
      verify(pipelineTemplateDAO).update(eq("example-v2"), same(v2Template));
      verify(pipelineTemplateDAO).delete("example-v2");
    }
  }

  private static PipelineTemplate globalTemplate() {
    PipelineTemplate template = new PipelineTemplate();
    template.setId("example");
    template.put("metadata", Map.of("scopes", List.of("global")));
    return template;
  }

  @EnableMethodSecurity
  @Import({
    PipelineTemplateController.class,
    V2PipelineTemplateController.class,
    PipelineTemplateWriteConfig.class
  })
  static class Config {
    @Bean
    ObjectMapper objectMapper() {
      return new ObjectMapper();
    }
  }
}
