/*
 * Copyright 2026 Harness, Inc.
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

package com.netflix.spinnaker.orca.controllers;

import static com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus;
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution;
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution;
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl;
import com.netflix.spinnaker.orca.pipeline.model.PipelineTrigger;
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl;
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionNotFoundException;
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository;
import java.io.Serializable;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.security.access.PermissionEvaluator;
import org.springframework.security.access.expression.method.DefaultMethodSecurityExpressionHandler;
import org.springframework.security.access.expression.method.MethodSecurityExpressionHandler;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

@SpringBootTest(
    classes = {
      ExecutionSummaryController.class,
      ExecutionSummaryControllerTest.SecurityConfig.class
    },
    properties = "pipelines.execution-summary.enabled=true",
    webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@EnableWebMvc
@WithMockUser("jane")
class ExecutionSummaryControllerTest {

  /**
   * Grants READ on "myapp" only, through the same expression the controller uses. Deliberately not
   * annotated as a configuration: WebConfiguration scans this package without the test type filter,
   * so a configuration here would leak into every other test's application context.
   */
  @EnableMethodSecurity
  static class SecurityConfig {
    @Bean
    PermissionEvaluator permissionEvaluator() {
      return new PermissionEvaluator() {
        @Override
        public boolean hasPermission(Authentication a, Object target, Object permission) {
          return false;
        }

        @Override
        public boolean hasPermission(
            Authentication a, Serializable id, String type, Object permission) {
          return "myapp".equals(id) && "APPLICATION".equals(type) && "READ".equals(permission);
        }
      };
    }

    @Bean
    MethodSecurityExpressionHandler methodSecurityExpressionHandler(
        PermissionEvaluator permissionEvaluator) {
      DefaultMethodSecurityExpressionHandler handler = new DefaultMethodSecurityExpressionHandler();
      handler.setPermissionEvaluator(permissionEvaluator);
      return handler;
    }
  }

  @MockitoBean TaskController taskController;
  @MockitoBean ExecutionRepository executionRepository;
  @Autowired MockMvc mvc;

  private static PipelineExecution execution(String application, ExecutionStatus status) {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, application);
    execution.setStatus(status);
    return execution;
  }

  private static PipelineExecution childOf(PipelineExecution parent, String application) {
    StageExecution parentStage =
        new StageExecutionImpl(parent, "pipeline", "pipeline", new HashMap<>());
    parent.getStages().add(parentStage);
    PipelineExecution child = new PipelineExecutionImpl(PIPELINE, application);
    child.setTrigger(
        new PipelineTrigger(
            "pipeline",
            null,
            "u",
            new HashMap<>(),
            new ArrayList<>(),
            new ArrayList<>(),
            false,
            false,
            false,
            parent,
            parentStage.getId()));
    return child;
  }

  @Test
  void parentInAnUnreadableApplicationIsRedacted() throws Exception {
    PipelineExecution secretParent = execution("secret", ExecutionStatus.SUCCEEDED);
    PipelineExecution readableParent = execution("myapp", ExecutionStatus.SUCCEEDED);
    PipelineExecution hidden = childOf(secretParent, "myapp");
    PipelineExecution visible = childOf(readableParent, "myapp");
    hidden.setBuildTime(2L);
    visible.setBuildTime(1L);
    when(taskController.getPipelinesForApplication(
            eq("myapp"), eq(5), any(), eq(true), any(), any(), eq(false)))
        .thenReturn(List.of(hidden, visible));

    String body =
        mvc.perform(get("/v2/applications/myapp/pipelines/summary"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(body).doesNotContain(secretParent.getId());
    assertThat(JsonPath.<Boolean>read(body, "$.items[0].parent.denied")).isTrue();
    assertThat(JsonPath.<String>read(body, "$.items[0].parent.executionId")).isNull();
    assertThat(JsonPath.<String>read(body, "$.items[0].rootExecutionId")).isNull();
    assertThat(JsonPath.<String>read(body, "$.items[1].parent.executionId"))
        .isEqualTo(readableParent.getId());
    assertThat(JsonPath.<String>read(body, "$.items[1].rootExecutionId"))
        .isEqualTo(readableParent.getId());
  }

  @Test
  void everyEndpointRequiresApplicationRead() {
    List<Method> endpoints =
        Arrays.stream(ExecutionSummaryController.class.getDeclaredMethods())
            .filter(m -> m.isAnnotationPresent(GetMapping.class))
            .toList();

    assertThat(endpoints).isNotEmpty();
    assertThat(endpoints)
        .allSatisfy(
            m ->
                assertThat(m.getAnnotation(PreAuthorize.class).value())
                    .isEqualTo("hasPermission(#application, 'APPLICATION', 'READ')"));
  }

  @Test
  void deniedWithoutApplicationReadPermission() throws Exception {
    assertThatThrownBy(() -> mvc.perform(get("/v2/applications/secret/pipelines/summary")))
        .hasRootCauseInstanceOf(AuthorizationDeniedException.class);

    verifyNoInteractions(taskController, executionRepository);
  }

  @Test
  void returnsSummariesForPermittedApplication() throws Exception {
    PipelineExecution execution = execution("myapp", ExecutionStatus.RUNNING);
    when(taskController.getPipelinesForApplication(
            eq("myapp"), eq(5), any(), eq(true), any(), any(), eq(false)))
        .thenReturn(List.of(execution));

    mvc.perform(get("/v2/applications/myapp/pipelines/summary"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").value(execution.getId()))
        .andExpect(jsonPath("$.items[0].status").value("RUNNING"))
        .andExpect(jsonPath("$.serverTime").isNumber());
  }

  @Test
  void idsFromAnotherApplicationAreOmitted() throws Exception {
    PipelineExecution mine = execution("myapp", ExecutionStatus.SUCCEEDED);
    PipelineExecution theirs = execution("secret", ExecutionStatus.SUCCEEDED);
    when(executionRepository.retrieve(PIPELINE, mine.getId())).thenReturn(mine);
    when(executionRepository.retrieve(PIPELINE, theirs.getId())).thenReturn(theirs);
    when(executionRepository.retrieve(PIPELINE, "missing"))
        .thenThrow(new ExecutionNotFoundException("missing"));

    mvc.perform(
            get("/v2/applications/myapp/pipelines/summary")
                .param("ids", mine.getId() + "," + theirs.getId() + ",missing"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].id").value(mine.getId()));

    verify(taskController, never())
        .getPipelinesForApplication(
            any(), anyInt(), any(), anyBoolean(), any(), any(), anyBoolean());
  }

  @Test
  void rejectsTooManyIdsAndExcessiveLimit() throws Exception {
    String ids = IntStream.range(0, 101).mapToObj(i -> "id" + i).collect(Collectors.joining(","));

    mvc.perform(get("/v2/applications/myapp/pipelines/summary").param("ids", ids))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/v2/applications/myapp/pipelines/summary").param("limit", "1000"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void pagesNewestFirstWithCursor() throws Exception {
    List<PipelineExecution> all = new ArrayList<>();
    for (long time = 1; time <= 5; time++) {
      PipelineExecution execution = execution("myapp", ExecutionStatus.SUCCEEDED);
      execution.setBuildTime(time);
      all.add(execution);
    }
    when(taskController.getPipelinesForApplication(
            eq("myapp"), eq(5), any(), eq(true), any(), any(), eq(false)))
        .thenReturn(all);

    String body =
        mvc.perform(get("/v2/applications/myapp/pipelines/summary").param("pageSize", "2"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(2))
            .andExpect(jsonPath("$.items[0].id").value(all.get(4).getId()))
            .andExpect(jsonPath("$.items[1].id").value(all.get(3).getId()))
            .andReturn()
            .getResponse()
            .getContentAsString();
    String cursor = JsonPath.read(body, "$.nextCursor");

    String last =
        mvc.perform(
                get("/v2/applications/myapp/pipelines/summary")
                    .param("pageSize", "2")
                    .param("cursor", cursor))
            .andExpect(jsonPath("$.items[0].id").value(all.get(2).getId()))
            .andExpect(jsonPath("$.items[1].id").value(all.get(1).getId()))
            .andReturn()
            .getResponse()
            .getContentAsString();
    mvc.perform(
            get("/v2/applications/myapp/pipelines/summary")
                .param("pageSize", "2")
                .param("cursor", JsonPath.<String>read(last, "$.nextCursor")))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].id").value(all.get(0).getId()))
        .andExpect(jsonPath("$.nextCursor").doesNotExist());
  }

  @Test
  void rejectsBadCursorAndPageSize() throws Exception {
    mvc.perform(get("/v2/applications/myapp/pipelines/summary").param("cursor", "!!"))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/v2/applications/myapp/pipelines/summary").param("pageSize", "0"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void sinceKeepsActiveExecutionsAndDropsOldCompletedOnes() throws Exception {
    PipelineExecution active = execution("myapp", ExecutionStatus.RUNNING);
    active.setStartTime(1L);
    PipelineExecution oldDone = execution("myapp", ExecutionStatus.SUCCEEDED);
    oldDone.setStartTime(1L);
    oldDone.setEndTime(2L);
    when(taskController.getPipelinesForApplication(
            eq("myapp"), eq(5), any(), eq(true), any(), any(), eq(false)))
        .thenReturn(List.of(active, oldDone));

    mvc.perform(get("/v2/applications/myapp/pipelines/summary").param("since", "1000"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].id").value(active.getId()));
  }
}
