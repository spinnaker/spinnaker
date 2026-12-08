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

import com.netflix.spinnaker.gate.GateBootAuthIntegrationTest;
import com.netflix.spinnaker.gate.Main;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** The summary endpoint does not exist unless pipelines.execution-summary.enabled is true. */
@SpringBootTest(
    classes = {Main.class, ExecutionSummaryController.class},
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExecutionSummaryControllerDisabledTest extends GateBootAuthIntegrationTest {

  @Test
  void isNotFoundWhenTheFlagIsOff() throws Exception {
    HttpResponse<String> response =
        callGateWithPath("/applications/my-app/pipelines/summary", "GET");

    assertThat(response.statusCode()).isEqualTo(404);
  }
}
