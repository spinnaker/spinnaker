/*
 * Copyright 2026 Wise PLC.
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

package com.netflix.spinnaker.orca.clouddriver.tasks.artifacts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.kork.artifacts.model.Artifact;
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerHttpException;
import com.netflix.spinnaker.orca.api.pipeline.TaskResult;
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus;
import com.netflix.spinnaker.orca.clouddriver.OortService;
import com.netflix.spinnaker.orca.clouddriver.model.Manifest;
import com.netflix.spinnaker.orca.clouddriver.pipeline.manifest.FindArtifactsFromResourceStage;
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl;
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import retrofit2.mock.Calls;

class FindArtifactsFromResourceTaskTest {
  private static final String ACCOUNT = "test-account";
  private static final String NAMESPACE = "test-namespace";
  private static final String MANIFEST_NAME = "deployment example";

  private final OortService oortService = mock(OortService.class);
  private final FindArtifactsFromResourceTask task = new FindArtifactsFromResourceTask();

  @BeforeEach
  void setUp() {
    task.oortService = oortService;
  }

  @Test
  void returnsManifestAndArtifactsWhenFound() {
    Manifest manifest =
        Manifest.builder()
            .manifest(Map.of("kind", "Deployment"))
            .artifacts(List.of(Artifact.builder().type("docker/image").name("image").build()))
            .build();
    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_NAME, false))
        .thenReturn(Calls.response(manifest));

    TaskResult result = task.execute(lookupStage(true));

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    assertEquals(true, result.getOutputs().get("manifestFound"));
    assertEquals(manifest.getManifest(), result.getOutputs().get("manifest"));
    assertEquals(manifest.getArtifacts(), result.getOutputs().get("artifacts"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void optionalMissingManifestSucceeds(boolean returns404) {
    if (returns404) {
      stubHttpError(404);
    } else {
      when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_NAME, false))
          .thenReturn(Calls.response((Manifest) null));
    }

    TaskResult result = task.execute(lookupStage(true));

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    assertThat(result.getOutputs()).isEqualTo(Map.of("manifestFound", false));
    assertThat(result.getContext()).isEqualTo(Map.of("manifestFound", false));
  }

  @ParameterizedTest
  @CsvSource({"404, false", "401, true", "403, true", "500, true", "503, true"})
  void rejectsHttpErrorsOutsideTheOptIn(int status, boolean allowNotFound) {
    SpinnakerHttpException error = stubHttpError(status);
    assertThatThrownBy(() -> task.execute(lookupStage(allowNotFound))).isSameAs(error);
  }

  @Test
  void nullManifestStillFailsByDefault() {
    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_NAME, false))
        .thenReturn(Calls.response((Manifest) null));
    assertThatThrownBy(() -> task.execute(lookupStage(false)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private SpinnakerHttpException stubHttpError(int status) {
    SpinnakerHttpException error = mock(SpinnakerHttpException.class);
    when(error.getResponseCode()).thenReturn(status);
    when(error.getRetryable()).thenReturn(false);
    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_NAME, false))
        .thenReturn(Calls.failure(error));
    return error;
  }

  private StageExecutionImpl lookupStage(boolean allowNotFound) {
    Map<String, Object> context =
        new HashMap<>(
            Map.of("account", ACCOUNT, "location", NAMESPACE, "manifestName", MANIFEST_NAME));
    if (allowNotFound) {
      context.put("allowNotFound", true);
    }
    return new StageExecutionImpl(
        PipelineExecutionImpl.newPipeline("test-app"),
        FindArtifactsFromResourceStage.PIPELINE_CONFIG_TYPE,
        context);
  }
}
