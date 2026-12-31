/*
 * Copyright 2020 Google, LLC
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

package com.netflix.spinnaker.orca.clouddriver.tasks.manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.netflix.spinnaker.kork.core.RetrySupport;
import com.netflix.spinnaker.kork.exceptions.ConfigurationException;
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerHttpException;
import com.netflix.spinnaker.orca.api.pipeline.TaskResult;
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus;
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType;
import com.netflix.spinnaker.orca.clouddriver.KatoRestService;
import com.netflix.spinnaker.orca.clouddriver.OortService;
import com.netflix.spinnaker.orca.clouddriver.config.TaskConfigurationProperties;
import com.netflix.spinnaker.orca.clouddriver.config.tasks.RetryConfig;
import com.netflix.spinnaker.orca.clouddriver.model.Manifest;
import com.netflix.spinnaker.orca.clouddriver.tasks.job.KubernetesJobLogCapturer;
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl;
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import okhttp3.MediaType;
import okhttp3.ResponseBody;
import org.assertj.core.api.AssertionsForClassTypes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import retrofit2.Response;
import retrofit2.Retrofit;
import retrofit2.converter.jackson.JacksonConverterFactory;
import retrofit2.mock.Calls;

final class WaitForManifestStableTaskTest {
  private static final String UNSTABLE_MESSAGE = "manifest is unstable";
  private static final String FAILED_MESSAGE = "manifest failed";

  private static final String ACCOUNT = "my-account";
  private static final String NAMESPACE = "my-namespace";
  private static final String MANIFEST_1 = "my-manifest-1";
  private static final String MANIFEST_2 = "my-manifest-2";

  /** Capture is gated on {@code propertyFile} in stage context, so the mock helper is never hit. */
  private WaitForManifestStableTask newTask(OortService oortService) {
    return newTask(oortService, mock(KubernetesJobLogCapturer.class));
  }

  private static WaitForManifestStableTask newTask(
      OortService oortService, KubernetesJobLogCapturer capturer) {
    return new WaitForManifestStableTask(oortService, capturer, new TaskConfigurationProperties());
  }

  @Test
  void terminalWhenFailedStable() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl myStage =
        createStageWithManifests(ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1)));

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false))
        .thenReturn(Calls.response(manifestBuilder().stable(true).failed(true).build()));

    TaskResult result = task.execute(myStage);
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.TERMINAL);
    assertThat(getMessages(result)).containsExactly(failedMessage(MANIFEST_1));
    assertThat(getErrors(result)).containsExactly(failedMessage(MANIFEST_1));
  }

  @Test
  void terminalWhenFailedUnstable() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl myStage =
        createStageWithManifests(ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1)));

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false))
        .thenReturn(Calls.response(manifestBuilder().stable(false).failed(true).build()));

    TaskResult result = task.execute(myStage);
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.TERMINAL);
    assertThat(getMessages(result)).containsExactly(failedMessage(MANIFEST_1));
    assertThat(getErrors(result)).containsExactly(failedMessage(MANIFEST_1));
  }

  @Test
  void runningWhenUnstable() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl myStage =
        createStageWithManifests(ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1)));

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false))
        .thenReturn(Calls.response(manifestBuilder().stable(false).failed(false).build()));

    TaskResult result = task.execute(myStage);
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.RUNNING);
    assertThat(getMessages(result)).containsExactly(waitingToStabilizeMessage(MANIFEST_1));
    assertThat(getErrors(result)).isEmpty();
  }

  @Test
  void succeededWhenStable() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl myStage =
        createStageWithManifests(ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1)));

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false))
        .thenReturn(Calls.response(manifestBuilder().stable(true).failed(false).build()));

    TaskResult result = task.execute(myStage);
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.SUCCEEDED);
    assertThat(getMessages(result)).isEmpty();
    assertThat(getErrors(result)).isEmpty();
  }

  @Test
  void runningWhenUnknown() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl myStage =
        createStageWithManifests(ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1)));

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false))
        .thenReturn(Calls.response(manifestBuilder().build()));

    TaskResult result = task.execute(myStage);
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.RUNNING);
    assertThat(getMessages(result)).containsExactly(waitingToStabilizeMessage(MANIFEST_1));
    assertThat(getErrors(result)).isEmpty();
  }

  @Test
  void doesNotRecheckManifests() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl myStage =
        createStageWithManifests(
            ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1, MANIFEST_2)));

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false))
        .thenReturn(Calls.response(manifestBuilder().stable(true).failed(false).build()));
    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_2, false))
        .thenReturn(Calls.response(manifestBuilder().stable(false).failed(false).build()));

    TaskResult result = task.execute(myStage);
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.RUNNING);

    reset(oortService);

    verify(oortService, times(0)).getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false);
    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_2, false))
        .thenReturn(Calls.response(manifestBuilder().stable(true).failed(false).build()));

    result =
        task.execute(
            createStageWithContext(
                ImmutableMap.<String, Object>builder()
                    .putAll(myStage.getContext())
                    .putAll(result.getContext())
                    .build()));
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.SUCCEEDED);
  }

  @Test
  void waitsForMultipleManifests() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl myStage =
        createStageWithManifests(
            ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1, MANIFEST_2)));

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false))
        .thenReturn(Calls.response(manifestBuilder().stable(true).failed(false).build()));
    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_2, false))
        .thenReturn(Calls.response(manifestBuilder().stable(false).failed(false).build()));

    TaskResult result = task.execute(myStage);
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.RUNNING);
    assertThat(getMessages(result)).containsExactly(waitingToStabilizeMessage(MANIFEST_2));
    assertThat(getErrors(result)).isEmpty();

    reset(oortService);

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_2, false))
        .thenReturn(Calls.response(manifestBuilder().stable(true).failed(false).build()));

    result =
        task.execute(
            createStageWithContext(
                ImmutableMap.<String, Object>builder()
                    .putAll(myStage.getContext())
                    .putAll(result.getContext())
                    .build()));
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.SUCCEEDED);
    assertThat(getMessages(result)).containsExactly(waitingToStabilizeMessage(MANIFEST_2));
    assertThat(getErrors(result)).isEmpty();
  }

  @Test
  void waitsForAllManifestsWhenOneFailed() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl myStage =
        createStageWithManifests(
            ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1, MANIFEST_2)));

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false))
        .thenReturn(Calls.response(manifestBuilder().stable(false).failed(true).build()));
    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_2, false))
        .thenReturn(Calls.response(manifestBuilder().stable(false).failed(false).build()));

    TaskResult result = task.execute(myStage);
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.RUNNING);
    assertThat(getMessages(result))
        .containsExactly(failedMessage(MANIFEST_1), waitingToStabilizeMessage(MANIFEST_2));
    assertThat(getErrors(result)).containsExactly(failedMessage(MANIFEST_1));

    reset(oortService);

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_2, false))
        .thenReturn(Calls.response(manifestBuilder().stable(true).failed(false).build()));

    result =
        task.execute(
            createStageWithContext(
                ImmutableMap.<String, Object>builder()
                    .putAll(myStage.getContext())
                    .putAll(result.getContext())
                    .build()));

    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.TERMINAL);
    assertThat(getMessages(result))
        .containsExactly(failedMessage(MANIFEST_1), waitingToStabilizeMessage(MANIFEST_2));
    assertThat(getErrors(result)).containsExactly(failedMessage(MANIFEST_1));
  }

  @Test
  void waitsForAllManifestsWhenOneFailedAndOneUnknown() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl myStage =
        createStageWithManifests(
            ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1, MANIFEST_2)));

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false))
        .thenReturn(Calls.response(manifestBuilder().stable(false).failed(true).build()));
    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_2, false))
        .thenReturn(Calls.response(manifestBuilder().build()));

    TaskResult result = task.execute(myStage);
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.RUNNING);
    assertThat(getMessages(result))
        .containsExactly(failedMessage(MANIFEST_1), waitingToStabilizeMessage(MANIFEST_2));

    reset(oortService);

    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_2, false))
        .thenReturn(Calls.response(manifestBuilder().stable(true).failed(false).build()));

    result =
        task.execute(
            createStageWithContext(
                ImmutableMap.<String, Object>builder()
                    .putAll(myStage.getContext())
                    .putAll(result.getContext())
                    .build()));
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.TERMINAL);
    assertThat(getMessages(result))
        .containsExactly(failedMessage(MANIFEST_1), waitingToStabilizeMessage(MANIFEST_2));
  }

  @Test
  void defaultTimeoutIs30Minutes() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl stage =
        createStageWithManifests(ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1)));

    assertThat(task.getDynamicTimeout(stage)).isEqualTo(TimeUnit.MINUTES.toMillis(30));
  }

  @Test
  void dynamicTimeoutReadsStableManifestTimeoutMinutes() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl stage =
        createStageWithContext(
            ImmutableMap.<String, Object>builder()
                .put("account.name", ACCOUNT)
                .put(
                    "outputs.manifestNamesByNamespace",
                    ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1)))
                .put("stableManifestTimeoutMinutes", 60)
                .build());

    assertThat(task.getDynamicTimeout(stage)).isEqualTo(TimeUnit.MINUTES.toMillis(60));
  }

  @Test
  void dynamicTimeoutFallsBackToDefaultWhenFieldAbsent() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl stage =
        createStageWithManifests(ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1)));

    assertThat(task.getDynamicTimeout(stage)).isEqualTo(TimeUnit.MINUTES.toMillis(30));
  }

  @Test
  void dynamicTimeoutAcceptsStringValue() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl stage =
        createStageWithContext(
            ImmutableMap.<String, Object>builder()
                .put("account.name", ACCOUNT)
                .put(
                    "outputs.manifestNamesByNamespace",
                    ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1)))
                .put("stableManifestTimeoutMinutes", "45")
                .build());

    assertThat(task.getDynamicTimeout(stage)).isEqualTo(TimeUnit.MINUTES.toMillis(45));
  }

  @Test
  void failureMessageFromTheClusterIsRenderedLiterally() {
    OortService oortService = mock(OortService.class);
    WaitForManifestStableTask task = newTask(oortService);

    StageExecutionImpl myStage =
        createStageWithManifests(ImmutableMap.of(NAMESPACE, ImmutableList.of(MANIFEST_1)));

    String clusterMessage =
        "Degraded: [details](https://example.com)\n\n![x](https://example.com/x.png)";
    Manifest.Status status =
        Manifest.Status.builder()
            .stable(Manifest.Condition.emptyFalse())
            .failed(new Manifest.Condition(true, clusterMessage))
            .build();
    when(oortService.getManifest(ACCOUNT, NAMESPACE, MANIFEST_1, false))
        .thenReturn(Calls.response(Manifest.builder().status(status).build()));

    TaskResult result = task.execute(myStage);

    String expected =
        String.format(
            "'%s' in '%s' for account %s: `Degraded: [details](https://example.com) ![x](https://example.com/x.png)`",
            MANIFEST_1, NAMESPACE, ACCOUNT);
    AssertionsForClassTypes.assertThat(result.getStatus()).isEqualTo(ExecutionStatus.TERMINAL);
    assertThat(getMessages(result)).containsExactly(expected);
    assertThat(getErrors(result)).containsExactly(expected);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "plain text | `plain text`",
        "uses `kubectl` here | ``uses `kubectl` here``",
        "```fenced``` and `one` | ```` ```fenced``` and `one` ````",
        "`starts with a tick | `` `starts with a tick ``",
        "ends with a tick` | `` ends with a tick` ``",
        "<b>html</b> & *emphasis* | `<b>html</b> & *emphasis*`",
      })
  void asInlineCodeProducesALiteralCodeSpan(String message, String expected) {
    assertThat(WaitForManifestStableTask.asInlineCode(message)).isEqualTo(expected);
  }

  @Test
  void asInlineCodeFlattensLineBreaksAndLeavesEmptyMessagesAlone() {
    assertThat(WaitForManifestStableTask.asInlineCode("first\r\n\nsecond"))
        .isEqualTo("`first second`");
    assertThat(WaitForManifestStableTask.asInlineCode(null)).isNull();
    assertThat(WaitForManifestStableTask.asInlineCode("  ")).isEqualTo("  ");
  }

  private static String waitingToStabilizeMessage(String manifest) {
    return String.format(
        "'%s' in '%s' for account %s: waiting for manifest to stabilize",
        manifest, NAMESPACE, ACCOUNT);
  }

  private static String failedMessage(String manifest) {
    return String.format(
        "'%s' in '%s' for account %s: `manifest failed`", manifest, NAMESPACE, ACCOUNT);
  }

  private StageExecutionImpl createStageWithManifests(
      ImmutableMap<String, ImmutableList<String>> manifestsByNamespace) {
    return new StageExecutionImpl(
        new PipelineExecutionImpl(ExecutionType.PIPELINE, "test"),
        "test",
        new HashMap<>(
            ImmutableMap.of(
                "account.name",
                ACCOUNT,
                "outputs.manifestNamesByNamespace",
                manifestsByNamespace)));
  }

  @SuppressWarnings("unchecked")
  private static List<String> getMessages(TaskResult result) {
    Map<String, ?> context = result.getContext();
    return Optional.ofNullable(context)
        .map(c -> (List<String>) c.get("messages"))
        .orElse(ImmutableList.of());
  }

  @SuppressWarnings("unchecked")
  private static List<String> getErrors(TaskResult result) {
    Map<String, ?> context = result.getContext();
    return Optional.ofNullable(context)
        .map(c -> (Map<String, Object>) c.get("exception"))
        .map(e -> (Map<String, Object>) e.get("details"))
        .map(d -> (List<String>) d.get("errors"))
        .orElse(ImmutableList.of());
  }

  private StageExecutionImpl createStageWithContext(Map<String, ?> context) {
    return new StageExecutionImpl(
        new PipelineExecutionImpl(ExecutionType.PIPELINE, "test"), "test", new HashMap<>(context));
  }

  private static ManifestBuilder manifestBuilder() {
    return new ManifestBuilder();
  }

  // --- Job propertyFile capture --------------------------------------------------------------

  private static final String CAPTURE_APP = "test-app";
  private static final String CAPTURE_ACCOUNT = "test-account";
  private static final String CAPTURE_NAMESPACE = "test-namespace";
  private static final String CAPTURE_JOB_NAME = "test-job-1";
  private static final String CAPTURE_JOB_MIGRATION = "migration-job-1";
  private static final String CAPTURE_CONTAINER = "test";
  private static final String CAPTURE_JOB_ID = "job " + CAPTURE_JOB_NAME;
  private static final String CAPTURE_JOB_ID_MIGRATION = "job " + CAPTURE_JOB_MIGRATION;
  // Namespace-prefixed key used in propertyFileContents / propertyFileCaptureErrors maps.
  private static final String CAPTURE_JOB_KEY = CAPTURE_NAMESPACE + "/" + CAPTURE_JOB_NAME;

  private static final KubernetesJobLogCapturer.FetchResult FETCH_EMPTY =
      new KubernetesJobLogCapturer.FetchResult(Map.of(), null, null);

  @Test
  void capture_noPropertyFile_doesNotCallCapturer() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(/* propertyFile= */ null, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    verifyNoInteractions(capturer);
  }

  @Test
  void capture_noJobInManifests_doesNotCallCapturer() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, "deployment my-deployment");
    stubStableManifest(oortService, "deployment my-deployment");

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    verifyNoInteractions(capturer);
  }

  @Test
  void capture_singleJob_withProperties_writesFlattenedAndKeyedOutputs() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);

    Map<String, Object> properties = Map.of("imageTag", "1.2.3", "buildSha", "abc123");
    when(capturer.capture(
            eq(CAPTURE_APP),
            eq(CAPTURE_ACCOUNT),
            eq(CAPTURE_NAMESPACE),
            eq(CAPTURE_JOB_ID),
            eq(CAPTURE_CONTAINER),
            any(),
            anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(properties, null, null));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    // propertyFileContents is keyed under context AND outputs.
    @SuppressWarnings("unchecked")
    Map<String, Object> ctxPerJob =
        (Map<String, Object>) result.getContext().get("propertyFileContents");
    assertEquals(1, ctxPerJob.size());
    assertEquals(properties, ctxPerJob.get(CAPTURE_JOB_KEY));
    @SuppressWarnings("unchecked")
    Map<String, Object> outPerJob =
        (Map<String, Object>) result.getOutputs().get("propertyFileContents");
    assertEquals(properties, outPerJob.get(CAPTURE_JOB_KEY));
    // Flattened single-Job keys go to outputs only — never to context (would collide with
    // the task's own bookkeeping keys like stableManifests/failedManifests/exception).
    assertEquals("1.2.3", result.getOutputs().get("imageTag"));
    assertEquals("abc123", result.getOutputs().get("buildSha"));
    assertNull(result.getContext().get("imageTag"));
    assertNull(result.getContext().get("buildSha"));
    assertThat(result.getContext().get("propertyFileFlattenedKeys"))
        .asList()
        .containsExactlyInAnyOrder("imageTag", "buildSha");
    assertNull(result.getOutputs().get("propertyFileFlattenedKeys"));
    // Production passes the prefixed jobId, null knownJobStatus, and tryPodFallback=true
    // (SUCCEEDED).
    verify(capturer)
        .capture(
            eq(CAPTURE_APP),
            eq(CAPTURE_ACCOUNT),
            eq(CAPTURE_NAMESPACE),
            eq(CAPTURE_JOB_ID),
            eq(CAPTURE_CONTAINER),
            eq(null),
            eq(true));
    assertNull(result.getContext().get("propertyFileCaptureErrors"));
    assertNull(result.getOutputs().get("propertyFileCaptureErrors"));
  }

  @Test
  void capture_singleJob_emptyOutput_defaultLenient_succeedsWithNoProperties() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);

    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(FETCH_EMPTY);

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    assertNull(result.getContext().get("propertyFileContents"));
    assertNull(result.getOutputs().get("propertyFileContents"));
    // A wrong container name looks exactly like this, so the stage must not be silently green.
    Map<String, Object> expectedErrors =
        Map.of(
            CAPTURE_JOB_KEY, "No properties captured from container '" + CAPTURE_CONTAINER + "'");
    assertEquals(expectedErrors, result.getContext().get("propertyFileCaptureErrors"));
    assertEquals(expectedErrors, result.getOutputs().get("propertyFileCaptureErrors"));
  }

  @Test
  void capture_singleJob_emptyOutput_strict_throwsConfigurationException() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);

    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(FETCH_EMPTY);

    ConfigurationException ex =
        assertThrows(ConfigurationException.class, () -> task.execute(stage));
    assertTrue(
        ex.getMessage().contains("Expected properties file"),
        "Message should contain the expected text. Got: " + ex.getMessage());
    assertTrue(ex.getMessage().contains(CAPTURE_JOB_NAME));
    // CONTAINER prefixes CAPTURE_JOB_NAME — bare-substring assert would false-positive.
    assertTrue(
        ex.getMessage().contains("properties file: " + CAPTURE_CONTAINER),
        "Message should reference the propertyFile in the canonical format. Got: "
            + ex.getMessage());
  }

  @Test
  void capture_failOnEmpty_acceptsStringTrue() {
    // Stage context can deliver booleans as Strings (SpEL, certain JSON paths). Strict mode must
    // engage for the String "true" the same way it does for Boolean.TRUE.
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);

    Map<String, Object> context = new HashMap<>();
    context.put("account", CAPTURE_ACCOUNT);
    context.put("application", CAPTURE_APP);
    context.put("cloudProvider", "kubernetes");
    context.put("propertyFile", CAPTURE_CONTAINER);
    context.put("failOnEmptyOutput", "true"); // String, not Boolean
    context.put(
        "outputs.manifestNamesByNamespace",
        ImmutableMap.of(CAPTURE_NAMESPACE, ImmutableList.of(CAPTURE_JOB_ID)));
    StageExecutionImpl stage =
        new StageExecutionImpl(
            new PipelineExecutionImpl(ExecutionType.PIPELINE, CAPTURE_APP),
            "deployManifest",
            context);
    stubStableManifest(oortService, CAPTURE_JOB_ID);

    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(FETCH_EMPTY);

    assertThrows(ConfigurationException.class, () -> task.execute(stage));
  }

  @Test
  void capture_singleJob_strict_emptyWithFetchError_includesUnderlyingErrorInMessage() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);

    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(
            new KubernetesJobLogCapturer.FetchResult(
                Map.of(), "SpinnakerHttpException status=404: not found", null));

    ConfigurationException ex =
        assertThrows(ConfigurationException.class, () -> task.execute(stage));
    assertTrue(
        ex.getMessage().contains(". Error: SpinnakerHttpException status=404"),
        "Strict-mode message should append the underlying fetch error. Got: " + ex.getMessage());
  }

  @Test
  void capture_multiJob_mixedOutput_defaultLenient_capturesOnlyJobsWithProperties() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(
            CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID, CAPTURE_JOB_ID_MIGRATION);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID_MIGRATION);

    when(capturer.capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean()))
        .thenReturn(
            new KubernetesJobLogCapturer.FetchResult(Map.of("imageTag", "1.2.3"), null, null));
    when(capturer.capture(
            any(), any(), any(), eq(CAPTURE_JOB_ID_MIGRATION), any(), any(), anyBoolean()))
        .thenReturn(FETCH_EMPTY);

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    @SuppressWarnings("unchecked")
    Map<String, Object> perJob =
        (Map<String, Object>) result.getOutputs().get("propertyFileContents");
    assertEquals(1, perJob.size(), "Only the job with properties should be present");
    assertTrue(perJob.containsKey(CAPTURE_JOB_KEY));
    assertEquals(
        Map.of(
            CAPTURE_NAMESPACE + "/" + CAPTURE_JOB_MIGRATION,
            "No properties captured from container '" + CAPTURE_CONTAINER + "'"),
        result.getOutputs().get("propertyFileCaptureErrors"));
    // N > 1 → no flattening into top-level outputs.
    assertNull(result.getOutputs().get("imageTag"));
    assertNull(result.getContext().get("imageTag"));
    assertNull(result.getContext().get("propertyFileFlattenedKeys"));
    assertNull(result.getOutputs().get("propertyFileFlattenedKeys"));
  }

  @Test
  void capture_multiJob_emptyOnFirst_strict_throwsNamingTheFirstEmptyJob() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(
            CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID, CAPTURE_JOB_ID_MIGRATION);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID_MIGRATION);

    when(capturer.capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean()))
        .thenReturn(FETCH_EMPTY);
    when(capturer.capture(
            any(), any(), any(), eq(CAPTURE_JOB_ID_MIGRATION), any(), any(), anyBoolean()))
        .thenReturn(FETCH_EMPTY);

    ConfigurationException ex =
        assertThrows(ConfigurationException.class, () -> task.execute(stage));

    assertTrue(ex.getMessage().contains("job: " + CAPTURE_JOB_NAME + ","), ex.getMessage());
  }

  @Test
  void capture_realFetchFailure_lenient_surfacesPropertyFileCaptureErrors() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);

    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(
            new KubernetesJobLogCapturer.FetchResult(
                Map.of(), "RuntimeException: kubectl logs job/xyz: not found", null));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    assertNull(result.getContext().get("propertyFileContents"));
    assertNull(result.getOutputs().get("propertyFileContents"));
    // captureErrors is keyed under both context and outputs so downstream stages can also see it.
    @SuppressWarnings("unchecked")
    Map<String, Object> ctxErrors =
        (Map<String, Object>) result.getContext().get("propertyFileCaptureErrors");
    assertNotNull(ctxErrors, "captureErrors should surface real fetch failures in context");
    assertTrue(ctxErrors.containsKey(CAPTURE_JOB_KEY));
    assertTrue(((String) ctxErrors.get(CAPTURE_JOB_KEY)).contains("RuntimeException"));
    @SuppressWarnings("unchecked")
    Map<String, Object> outErrors =
        (Map<String, Object>) result.getOutputs().get("propertyFileCaptureErrors");
    assertNotNull(outErrors, "captureErrors should surface in outputs for downstream visibility");
    assertTrue(outErrors.containsKey(CAPTURE_JOB_KEY));
  }

  @Test
  void capture_multiJob_sameNameDifferentNamespaces_disambiguatedByKey() {
    // Same Job name in two namespaces within one stage → propertyFileContents keys must include
    // the namespace so we don't lose one under the other.
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);

    Map<String, Object> context = new HashMap<>();
    context.put("account", CAPTURE_ACCOUNT);
    context.put("application", CAPTURE_APP);
    context.put("cloudProvider", "kubernetes");
    context.put("propertyFile", CAPTURE_CONTAINER);
    // Two namespaces, both containing a Job with the same name.
    context.put(
        "outputs.manifestNamesByNamespace",
        ImmutableMap.of(
            "ns-a", ImmutableList.of(CAPTURE_JOB_ID),
            "ns-b", ImmutableList.of(CAPTURE_JOB_ID)));
    StageExecutionImpl stage =
        new StageExecutionImpl(
            new PipelineExecutionImpl(ExecutionType.PIPELINE, CAPTURE_APP),
            "deployManifest",
            context);
    when(oortService.getManifest(CAPTURE_ACCOUNT, "ns-a", CAPTURE_JOB_ID, false))
        .thenReturn(
            Calls.response(
                Manifest.builder()
                    .name(CAPTURE_JOB_ID)
                    .manifest(ImmutableMap.of("kind", "Job"))
                    .status(
                        Manifest.Status.builder()
                            .stable(Manifest.Condition.emptyTrue())
                            .failed(Manifest.Condition.emptyFalse())
                            .build())
                    .build()));
    when(oortService.getManifest(CAPTURE_ACCOUNT, "ns-b", CAPTURE_JOB_ID, false))
        .thenReturn(
            Calls.response(
                Manifest.builder()
                    .name(CAPTURE_JOB_ID)
                    .manifest(ImmutableMap.of("kind", "Job"))
                    .status(
                        Manifest.Status.builder()
                            .stable(Manifest.Condition.emptyTrue())
                            .failed(Manifest.Condition.emptyFalse())
                            .build())
                    .build()));

    when(capturer.capture(any(), any(), eq("ns-a"), any(), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(Map.of("k", "from-ns-a"), null, null));
    when(capturer.capture(any(), any(), eq("ns-b"), any(), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(Map.of("k", "from-ns-b"), null, null));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    @SuppressWarnings("unchecked")
    Map<String, Object> perJob =
        (Map<String, Object>) result.getOutputs().get("propertyFileContents");
    assertEquals(2, perJob.size(), "Both same-named Jobs must be present under distinct keys");
    assertEquals(Map.of("k", "from-ns-a"), perJob.get("ns-a/" + CAPTURE_JOB_NAME));
    assertEquals(Map.of("k", "from-ns-b"), perJob.get("ns-b/" + CAPTURE_JOB_NAME));
  }

  @Test
  void capture_appNameResolution_blankMonikerAndApplicationFallsBackToExecutionApp() {
    // Mirrors WaitOnJobCompletion.groovy: moniker.app / context.application present-but-blank
    // must not shadow the execution's application (Groovy truthiness treats "" as falsy).
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);

    Map<String, Object> context = new HashMap<>();
    context.put("account", CAPTURE_ACCOUNT);
    context.put("moniker", ImmutableMap.of("app", "  ")); // blank string, not null
    context.put("application", ""); // empty string, not null
    context.put("cloudProvider", "kubernetes");
    context.put("propertyFile", CAPTURE_CONTAINER);
    context.put(
        "outputs.manifestNamesByNamespace",
        ImmutableMap.of(CAPTURE_NAMESPACE, ImmutableList.of(CAPTURE_JOB_ID)));
    StageExecutionImpl stage =
        new StageExecutionImpl(
            new PipelineExecutionImpl(ExecutionType.PIPELINE, "execution-app"),
            "deployManifest",
            context);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(Map.of("k", "v"), null, null));

    task.execute(stage);

    verify(capturer)
        .capture(
            eq("execution-app"),
            eq(CAPTURE_ACCOUNT),
            eq(CAPTURE_NAMESPACE),
            eq(CAPTURE_JOB_ID),
            eq(CAPTURE_CONTAINER),
            any(),
            anyBoolean());
  }

  @Test
  void capture_singleJob_reservedKeysFromJobAreSkipped() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);

    // Job emits SPINNAKER_PROPERTY_* keys that collide with reserved diagnostic outputs.
    Map<String, Object> hostileProps = new java.util.LinkedHashMap<>();
    hostileProps.put("propertyFileContents", "hijacked");
    hostileProps.put("includeEventsError", "hijacked");
    hostileProps.put("propertyFileCaptureErrors", "hijacked");
    hostileProps.put("imageTag", "1.2.3");
    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(hostileProps, null, null));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    // Real property (not reserved) is promoted.
    assertEquals("1.2.3", result.getOutputs().get("imageTag"));
    // propertyFileContents stays a Map of our per-job entries — NOT the hostile "hijacked" String.
    @SuppressWarnings("unchecked")
    Map<String, Object> perJob =
        (Map<String, Object>) result.getOutputs().get("propertyFileContents");
    assertNotNull(perJob, "Reserved key 'propertyFileContents' must not be overwritten");
    assertTrue(perJob.containsKey(CAPTURE_JOB_KEY));
    // includeEventsError stays absent (the task didn't set it).
    assertNull(result.getOutputs().get("includeEventsError"));
    assertThat(result.getContext().get("propertyFileFlattenedKeys"))
        .asList()
        .containsExactly("imageTag");
  }

  @Test
  void capture_excludeKeysFromOutputs_dropsKeysFromOutputsButKeepsContext() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    TaskConfigurationProperties config = new TaskConfigurationProperties();
    config
        .getWaitOnJobCompletionTask()
        .setExcludeKeysFromOutputs(Set.of("propertyFileContents", "buildSha"));
    WaitForManifestStableTask task = new WaitForManifestStableTask(oortService, capturer, config);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);

    Map<String, Object> properties = Map.of("imageTag", "1.2.3", "buildSha", "abc123");
    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(properties, null, null));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    assertEquals("1.2.3", result.getOutputs().get("imageTag"));
    assertNull(result.getOutputs().get("buildSha"));
    assertNull(result.getOutputs().get("propertyFileContents"));
    @SuppressWarnings("unchecked")
    Map<String, Object> ctxPerJob =
        (Map<String, Object>) result.getContext().get("propertyFileContents");
    assertEquals(properties, ctxPerJob.get(CAPTURE_JOB_KEY));
  }

  @Test
  void capture_singleJob_nullPropertyValue_succeedsAndKeepsOtherOutputs() {
    OortService oortService = mock(OortService.class);
    KatoRestService kato = mock(KatoRestService.class);
    TaskConfigurationProperties configProperties = new TaskConfigurationProperties();
    RetryConfig retry = new RetryConfig();
    retry.setMaxAttempts(1);
    retry.setBackOffInMs(1);
    configProperties.getWaitOnJobCompletionTask().setFileContentRetry(retry);
    KubernetesJobLogCapturer capturer =
        new KubernetesJobLogCapturer(
            kato, new RetrySupport(), new ObjectMapper(), configProperties);
    WaitForManifestStableTask task =
        new WaitForManifestStableTask(oortService, capturer, configProperties);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    Map<String, Object> raw = new HashMap<>();
    raw.put("tag", "v1");
    raw.put("note", null);
    when(kato.getFileContents(
            CAPTURE_APP, CAPTURE_ACCOUNT, CAPTURE_NAMESPACE, CAPTURE_JOB_ID, CAPTURE_CONTAINER))
        .thenReturn(Calls.response(raw));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    assertEquals("v1", result.getOutputs().get("tag"));
    assertTrue(!result.getOutputs().containsKey("note"));
  }

  // --- failure-path capture (also runs on TERMINAL) ----------------------------------------

  @Test
  void capture_runsOnTerminal_passesTryPodFallbackFalse() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stubFailedManifest(oortService, CAPTURE_JOB_ID);

    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(Map.of(), null, null));

    task.execute(stage);

    // On TERMINAL, pod fallback must be suppressed — otherwise a multi-pod failed Job with a
    // Succeeded pod would surface that pod's properties into a TERMINAL stage's outputs.
    verify(capturer)
        .capture(
            eq(CAPTURE_APP),
            eq(CAPTURE_ACCOUNT),
            eq(CAPTURE_NAMESPACE),
            eq(CAPTURE_JOB_ID),
            eq(CAPTURE_CONTAINER),
            eq(null),
            eq(false));
  }

  @Test
  void capture_runsOnTerminal_whenAJobFailed_capturesItsProperties() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    // Stable-wait sees the Job as Failed -> status = TERMINAL.
    stubFailedManifest(oortService, CAPTURE_JOB_ID);

    Map<String, Object> properties =
        Map.of("testFailures", "5", "failureSummary", "test.foo broke");
    when(capturer.capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(properties, null, null));

    TaskResult result = task.execute(stage);

    assertEquals(
        ExecutionStatus.TERMINAL,
        result.getStatus(),
        "Stage status stays TERMINAL — capture doesn't change the outcome");
    @SuppressWarnings("unchecked")
    Map<String, Object> perJob =
        (Map<String, Object>) result.getOutputs().get("propertyFileContents");
    assertNotNull(perJob, "Failed-Job properties should still be captured for diagnostics");
    assertEquals(properties, perJob.get(CAPTURE_JOB_KEY));
    // Single-Job flatten lands in outputs.
    assertEquals("5", result.getOutputs().get("testFailures"));
  }

  @Test
  void capture_runsOnTerminal_strictMode_doesNotThrowOnEmpty() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID);
    stubFailedManifest(oortService, CAPTURE_JOB_ID);

    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(
            new KubernetesJobLogCapturer.FetchResult(
                Map.of(), "RuntimeException: kubectl logs job/xyz: not found", null));

    // No ConfigurationException — TERMINAL stage must not be compounded with a capture-side throw.
    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.TERMINAL, result.getStatus());
    @SuppressWarnings("unchecked")
    Map<String, Object> errors =
        (Map<String, Object>) result.getOutputs().get("propertyFileCaptureErrors");
    assertNotNull(errors);
    assertTrue(errors.containsKey(CAPTURE_JOB_KEY));
  }

  // --- capture timing and retryable errors -------------------------------------------------

  private static final String CAPTURE_DEPLOYMENT_ID = "deployment my-deployment";

  private static void stubUnstableManifest(OortService oortService, String kindAndName) {
    when(oortService.getManifest(CAPTURE_ACCOUNT, CAPTURE_NAMESPACE, kindAndName, false))
        .thenAnswer(invocation -> Calls.response(manifestBuilder().build()));
  }

  /** Feeds a task result's context back into the stage, as Orca does between polls. */
  private static void applyContext(StageExecutionImpl stage, TaskResult result) {
    stage.getContext().putAll(result.getContext());
  }

  private static SpinnakerHttpException httpException(int status) {
    Response<?> resp =
        Response.error(
            status,
            ResponseBody.create(MediaType.parse("application/json"), "{\"message\":\"x\"}"));
    Retrofit retrofit =
        new Retrofit.Builder()
            .baseUrl("https://example.invalid/")
            .addConverterFactory(JacksonConverterFactory.create())
            .build();
    return new SpinnakerHttpException(resp, retrofit);
  }

  private static KubernetesJobLogCapturer.FetchResult failedFetch(int status) {
    SpinnakerHttpException e = httpException(status);
    return new KubernetesJobLogCapturer.FetchResult(Map.of(), "status=" + status + ": " + e, e);
  }

  @Test
  void capture_jobCompletesBeforeOtherManifests_capturedOnceAndSurvivesReaping() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(
            CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID, CAPTURE_DEPLOYMENT_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    stubUnstableManifest(oortService, CAPTURE_DEPLOYMENT_ID);
    Map<String, Object> properties = Map.of("tag", "v1");
    when(capturer.capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(properties, null, null));

    TaskResult first = task.execute(stage);

    assertEquals(ExecutionStatus.RUNNING, first.getStatus());
    assertTrue(first.getOutputs().isEmpty());
    @SuppressWarnings("unchecked")
    Map<String, Object> stored =
        (Map<String, Object>) first.getContext().get("propertyFileContents");
    assertEquals(properties, stored.get(CAPTURE_JOB_KEY));
    verify(capturer).capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), eq(true));

    // The Job is reaped before the Deployment stabilizes; a second read would now fail.
    applyContext(stage, first);
    stubStableManifest(oortService, CAPTURE_DEPLOYMENT_ID);
    when(capturer.capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean()))
        .thenReturn(failedFetch(404));

    TaskResult second = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, second.getStatus());
    assertEquals("v1", second.getOutputs().get("tag"));
    assertNull(second.getContext().get("propertyFileCaptureErrors"));
    verify(capturer, times(1))
        .capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean());
  }

  /** Makes {@code stage} depend on an earlier stage that produced {@code outputs}. */
  private static void addUpstreamStage(StageExecutionImpl stage, Map<String, Object> outputs) {
    StageExecutionImpl upstream =
        new StageExecutionImpl(stage.getExecution(), "deployManifest", new HashMap<>());
    upstream.setRefId("1");
    upstream.setOutputs(new HashMap<>(outputs));
    stage.setRefId("2");
    stage.setRequisiteStageRefIds(List.of("1"));
    stage.getExecution().getStages().add(upstream);
    stage.getExecution().getStages().add(stage);
  }

  @Test
  void capture_upstreamDeployManifestOutputs_areNotTreatedAsStoredState() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    addUpstreamStage(
        stage,
        Map.of(
            "propertyFileContents", Map.of(CAPTURE_JOB_KEY, Map.of("tag", "old")),
            "propertyFileCaptureErrors", Map.of(CAPTURE_NAMESPACE + "/other-job", "old error")));
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    when(capturer.capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(Map.of("tag", "v1"), null, null));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    assertEquals("v1", result.getOutputs().get("tag"));
    assertEquals(
        Map.of(CAPTURE_JOB_KEY, Map.of("tag", "v1")),
        result.getOutputs().get("propertyFileContents"));
    assertNull(result.getOutputs().get("propertyFileCaptureErrors"));
    assertNull(result.getContext().get("propertyFileCaptureErrors"));
    verify(capturer, times(1))
        .capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean());
  }

  @Test
  void capture_upstreamRunJobOutputs_areNotTreatedAsStoredState() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    // Run Job writes a flat property map under the same key.
    addUpstreamStage(stage, Map.of("propertyFileContents", Map.of("tag", "old")));
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    when(capturer.capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(Map.of("tag", "v1"), null, null));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    assertEquals("v1", result.getOutputs().get("tag"));
    assertEquals(
        Map.of(CAPTURE_JOB_KEY, Map.of("tag", "v1")),
        result.getOutputs().get("propertyFileContents"));
  }

  @Test
  void capture_retryableErrorMidStage_isNotRecordedAndIsRetriedOnNextPoll() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(
            CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID, CAPTURE_DEPLOYMENT_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    stubUnstableManifest(oortService, CAPTURE_DEPLOYMENT_ID);
    when(capturer.capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean()))
        .thenReturn(failedFetch(503))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(Map.of("tag", "v1"), null, null));

    TaskResult first = task.execute(stage);

    assertEquals(ExecutionStatus.RUNNING, first.getStatus());
    assertNull(first.getContext().get("propertyFileContents"));
    assertNull(first.getContext().get("propertyFileCaptureErrors"));

    applyContext(stage, first);
    stubStableManifest(oortService, CAPTURE_DEPLOYMENT_ID);

    TaskResult second = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, second.getStatus());
    assertEquals("v1", second.getOutputs().get("tag"));
    verify(capturer, times(2))
        .capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean());
  }

  @Test
  void capture_retryableErrorWhenStageSucceeds_keepsRunningAndRetriesOnNextPoll() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(failedFetch(503))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(Map.of("tag", "v1"), null, null));

    TaskResult first = task.execute(stage);

    assertEquals(ExecutionStatus.RUNNING, first.getStatus());
    assertTrue(first.getOutputs().isEmpty());
    assertNull(first.getContext().get("propertyFileContents"));
    assertNull(first.getContext().get("propertyFileCaptureErrors"));

    applyContext(stage, first);

    TaskResult second = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, second.getStatus());
    assertEquals("v1", second.getOutputs().get("tag"));
    verify(capturer, times(2))
        .capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean());
  }

  @Test
  void capture_retryableErrorWhenStageSucceeds_showsRetryMessage() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(failedFetch(503));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.RUNNING, result.getStatus());
    @SuppressWarnings("unchecked")
    List<String> messages = (List<String>) result.getContext().get("messages");
    assertTrue(
        messages.stream()
            .anyMatch(
                m ->
                    m.startsWith(
                        CAPTURE_JOB_KEY + ": retrying property file capture after status=503")),
        messages.toString());
  }

  @Test
  void capture_retryableErrorPersistsLenient_recordsErrorAfterRetryLimit() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(failedFetch(503));

    TaskResult result = task.execute(stage);
    int polls = 1;
    while (result.getStatus() == ExecutionStatus.RUNNING) {
      assertTrue(polls < 20, "retries are not bounded");
      applyContext(stage, result);
      result = task.execute(stage);
      polls++;
    }

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    @SuppressWarnings("unchecked")
    Map<String, Object> errors =
        (Map<String, Object>) result.getOutputs().get("propertyFileCaptureErrors");
    assertTrue(((String) errors.get(CAPTURE_JOB_KEY)).startsWith("status=503"));
  }

  @Test
  void capture_retryableErrorPersistsStrict_throwsAfterRetryLimit() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(failedFetch(503));

    for (int poll = 0; poll < 20; poll++) {
      try {
        TaskResult result = task.execute(stage);
        assertEquals(ExecutionStatus.RUNNING, result.getStatus());
        applyContext(stage, result);
      } catch (ConfigurationException e) {
        assertTrue(e.getMessage().contains("Error: status=503"), e.getMessage());
        return;
      }
    }
    fail("retries are not bounded");
  }

  @Test
  void clearPropertyFileCapture_removesRetryCounter() {
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stage.getContext().put("propertyFileCaptureRetries", 3);

    WaitForManifestStableTask.clearPropertyFileCapture(stage);

    assertFalse(stage.getContext().containsKey("propertyFileCaptureRetries"));
  }

  @Test
  void capture_retryableErrorWhenStageSucceeds_keepsJobsCapturedInTheSamePoll() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(
            CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID, CAPTURE_JOB_ID_MIGRATION);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID_MIGRATION);
    when(capturer.capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean()))
        .thenReturn(new KubernetesJobLogCapturer.FetchResult(Map.of("tag", "v1"), null, null))
        // Reaped after the first read; a second read would fail the strict stage.
        .thenReturn(failedFetch(404));
    when(capturer.capture(
            any(), any(), any(), eq(CAPTURE_JOB_ID_MIGRATION), any(), any(), anyBoolean()))
        .thenReturn(failedFetch(503))
        .thenReturn(
            new KubernetesJobLogCapturer.FetchResult(Map.of("migrated", "true"), null, null));

    TaskResult first = task.execute(stage);

    assertEquals(ExecutionStatus.RUNNING, first.getStatus());
    assertTrue(first.getOutputs().isEmpty());
    assertEquals(
        Map.of(CAPTURE_JOB_KEY, Map.of("tag", "v1")),
        first.getContext().get("propertyFileContents"));
    assertNull(first.getContext().get("propertyFileCaptureErrors"));

    applyContext(stage, first);

    TaskResult second = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, second.getStatus());
    assertEquals(
        Map.of(
            CAPTURE_JOB_KEY,
            Map.of("tag", "v1"),
            CAPTURE_NAMESPACE + "/" + CAPTURE_JOB_MIGRATION,
            Map.of("migrated", "true")),
        second.getOutputs().get("propertyFileContents"));
    assertNull(second.getOutputs().get("propertyFileCaptureErrors"));
    verify(capturer, times(1))
        .capture(any(), any(), any(), eq(CAPTURE_JOB_ID), any(), any(), anyBoolean());
    verify(capturer, times(2))
        .capture(any(), any(), any(), eq(CAPTURE_JOB_ID_MIGRATION), any(), any(), anyBoolean());
  }

  @Test
  void capture_nonRetryableErrorStrict_throwsConfigurationException() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(failedFetch(500));

    ConfigurationException ex =
        assertThrows(ConfigurationException.class, () -> task.execute(stage));

    assertTrue(ex.getMessage().contains("Error: status=500"), ex.getMessage());
  }

  @Test
  void capture_nonRetryableErrorLenient_recordsCaptureError() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ false, CAPTURE_JOB_ID);
    stubStableManifest(oortService, CAPTURE_JOB_ID);
    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(failedFetch(500));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    @SuppressWarnings("unchecked")
    Map<String, Object> errors =
        (Map<String, Object>) result.getOutputs().get("propertyFileCaptureErrors");
    assertTrue(((String) errors.get(CAPTURE_JOB_KEY)).startsWith("status=500"));
  }

  @Test
  void capture_retryableErrorOnTerminalStage_doesNotThrowAndRecordsError() {
    OortService oortService = mock(OortService.class);
    KubernetesJobLogCapturer capturer = mock(KubernetesJobLogCapturer.class);
    WaitForManifestStableTask task = newTask(oortService, capturer);
    StageExecutionImpl stage =
        captureStage(CAPTURE_CONTAINER, /* failOnEmpty= */ true, CAPTURE_JOB_ID);
    stubFailedManifest(oortService, CAPTURE_JOB_ID);
    when(capturer.capture(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(failedFetch(503));

    TaskResult result = task.execute(stage);

    assertEquals(ExecutionStatus.TERMINAL, result.getStatus());
    @SuppressWarnings("unchecked")
    Map<String, Object> errors =
        (Map<String, Object>) result.getOutputs().get("propertyFileCaptureErrors");
    assertTrue(((String) errors.get(CAPTURE_JOB_KEY)).startsWith("status=503"));
  }

  // --- capture helpers ---------------------------------------------------------------------

  private static StageExecutionImpl captureStage(
      String propertyFile, boolean failOnEmpty, String... manifestKindAndNames) {
    Map<String, Object> context = new HashMap<>();
    context.put("account", CAPTURE_ACCOUNT);
    context.put("application", CAPTURE_APP);
    context.put("cloudProvider", "kubernetes");
    if (propertyFile != null) {
      context.put("propertyFile", propertyFile);
    }
    if (failOnEmpty) {
      context.put("failOnEmptyOutput", true);
    }
    context.put(
        "outputs.manifestNamesByNamespace",
        ImmutableMap.of(CAPTURE_NAMESPACE, ImmutableList.copyOf(manifestKindAndNames)));
    return new StageExecutionImpl(
        new PipelineExecutionImpl(ExecutionType.PIPELINE, CAPTURE_APP), "deployManifest", context);
  }

  private static void stubStableManifest(OortService oortService, String kindAndName) {
    when(oortService.getManifest(CAPTURE_ACCOUNT, CAPTURE_NAMESPACE, kindAndName, false))
        .thenReturn(
            Calls.response(
                Manifest.builder()
                    .name(kindAndName)
                    .manifest(ImmutableMap.of("kind", "Job"))
                    .status(
                        Manifest.Status.builder()
                            .stable(Manifest.Condition.emptyTrue())
                            .failed(Manifest.Condition.emptyFalse())
                            .build())
                    .build()));
  }

  private static void stubFailedManifest(OortService oortService, String kindAndName) {
    when(oortService.getManifest(CAPTURE_ACCOUNT, CAPTURE_NAMESPACE, kindAndName, false))
        .thenReturn(
            Calls.response(
                Manifest.builder()
                    .name(kindAndName)
                    .manifest(ImmutableMap.of("kind", "Job"))
                    .status(
                        Manifest.Status.builder()
                            .stable(Manifest.Condition.emptyFalse())
                            .failed(new Manifest.Condition(true, "job failed"))
                            .build())
                    .build()));
  }

  private static class ManifestBuilder {
    private static final Manifest.Condition UNSTABLE =
        new Manifest.Condition(false, UNSTABLE_MESSAGE);
    private static final Manifest.Condition FAILED = new Manifest.Condition(true, FAILED_MESSAGE);

    private boolean stable;
    private boolean failed;

    ManifestBuilder stable(boolean state) {
      stable = state;
      return this;
    }

    ManifestBuilder failed(boolean state) {
      failed = state;
      return this;
    }

    private Manifest.Status getStatus() {
      Manifest.Condition stableCondition = stable ? Manifest.Condition.emptyTrue() : UNSTABLE;
      Manifest.Condition failedCondition = failed ? FAILED : Manifest.Condition.emptyFalse();
      return Manifest.Status.builder().stable(stableCondition).failed(failedCondition).build();
    }

    public Manifest build() {
      return Manifest.builder().status(getStatus()).build();
    }
  }
}
