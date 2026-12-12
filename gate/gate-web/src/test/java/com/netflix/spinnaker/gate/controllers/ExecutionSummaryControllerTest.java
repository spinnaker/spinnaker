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

package com.netflix.spinnaker.gate.controllers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.fiat.shared.FiatPermissionEvaluator;
import com.netflix.spinnaker.gate.GateBootAuthIntegrationTest;
import com.netflix.spinnaker.gate.Main;
import com.netflix.spinnaker.gate.services.internal.OrcaService;
import com.netflix.spinnaker.gate.services.internal.OrcaServiceSelector;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import okhttp3.Request;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.Authentication;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import retrofit2.Call;
import retrofit2.Response;

/** Runs requests through Spring method security: summaries require READ on the application. */
@SpringBootTest(
    classes = {Main.class, ExecutionSummaryController.class},
    properties = "pipelines.execution-summary.enabled=true",
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExecutionSummaryControllerTest extends GateBootAuthIntegrationTest {

  @MockitoBean FiatPermissionEvaluator fiatPermissionEvaluator;
  @MockitoBean OrcaServiceSelector orcaServiceSelector;

  @Test
  void isRejectedWithoutReadAndNeverCallsOrca() throws Exception {
    when(fiatPermissionEvaluator.hasPermission(
            any(Authentication.class), eq("my-app"), eq("APPLICATION"), eq("READ")))
        .thenReturn(false);

    HttpResponse<String> response =
        callGateWithPath("/applications/my-app/pipelines/summary", "GET");

    assertThat(response.statusCode()).isEqualTo(403);
    verify(orcaServiceSelector, never()).select();
  }

  @Test
  @SuppressWarnings("unchecked")
  void passesOrcasSummaryThroughWithReadAndForwardsParameters() throws Exception {
    when(fiatPermissionEvaluator.hasPermission(
            any(Authentication.class), eq("my-app"), eq("APPLICATION"), eq("READ")))
        .thenReturn(true);
    OrcaService orca = mock(OrcaService.class);
    Call<Map<String, Object>> call = mock(Call.class);
    when(orcaServiceSelector.select()).thenReturn(orca);
    when(orca.getExecutionSummaries("my-app", 5, "RUNNING", null, null, null, 10, "abc"))
        .thenReturn(call);
    when(call.request()).thenReturn(new Request.Builder().url("http://orca").build());
    when(call.execute()).thenReturn(Response.success(Map.of("items", List.of(), "serverTime", 1)));

    HttpResponse<String> response =
        callGateWithPath(
            "/applications/my-app/pipelines/summary?limit=5&statuses=RUNNING&pageSize=10&cursor=abc",
            "GET");

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).contains("\"serverTime\":1");
  }
}
