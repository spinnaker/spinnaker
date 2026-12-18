/*
 * Copyright 2026 DoorDash, Inc.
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

package com.netflix.spinnaker.orca.clouddriver.tasks.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.kork.core.RetrySupport;
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerHttpException;
import com.netflix.spinnaker.orca.clouddriver.KatoRestService;
import com.netflix.spinnaker.orca.clouddriver.config.TaskConfigurationProperties;
import com.netflix.spinnaker.orca.clouddriver.config.tasks.RetryConfig;
import java.util.HashMap;
import java.util.Map;
import okhttp3.MediaType;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import retrofit2.Retrofit;
import retrofit2.converter.jackson.JacksonConverterFactory;
import retrofit2.mock.Calls;

@ExtendWith(MockitoExtension.class)
class KubernetesJobLogCapturerTest {

  private static final String APP = "test-app";
  private static final String ACCOUNT = "test-account";
  private static final String NAMESPACE = "test-namespace";
  private static final String JOB_NAME = "test-job-1";
  private static final String CONTAINER = "test";
  // Clouddriver routes the id through KubernetesCoordinates.fullResourceName which requires
  // "<kind> <name>". This pin guards against regressing to a bare name.
  private static final String JOB_ID = "job " + JOB_NAME;

  @Mock private KatoRestService kato;

  private KubernetesJobLogCapturer capturer;
  private TaskConfigurationProperties configProperties;

  @BeforeEach
  void setUp() {
    configProperties = new TaskConfigurationProperties();
    RetryConfig retry = new RetryConfig();
    retry.setMaxAttempts(2);
    retry.setBackOffInMs(1);
    retry.setExponentialBackoffEnabled(false);
    configProperties.getWaitOnJobCompletionTask().setFileContentRetry(retry);
    capturer =
        new KubernetesJobLogCapturer(
            kato, new RetrySupport(), new ObjectMapper(), configProperties);
  }

  @Test
  void primaryReturnsProperties_skipsPodFallback() {
    Map<String, Object> properties = Map.of("imageTag", "1.2.3", "buildSha", "abc123");
    when(kato.getFileContents(eq(APP), eq(ACCOUNT), eq(NAMESPACE), eq(JOB_ID), eq(CONTAINER)))
        .thenReturn(Calls.response(properties));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertEquals(properties, result.properties());
    assertNull(result.error());
    verify(kato).getFileContents(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);
    verify(kato, never()).collectJob(any(), any(), any(), any());
    verify(kato, never()).getFileContentsFromKubernetesPod(any(), any(), any(), any(), any());
  }

  @Test
  void primaryResultWithNullValue_dropsNullEntry() {
    Map<String, Object> raw = new HashMap<>();
    raw.put("tag", "v1");
    raw.put("note", null);
    when(kato.getFileContents(eq(APP), eq(ACCOUNT), eq(NAMESPACE), eq(JOB_ID), eq(CONTAINER)))
        .thenReturn(Calls.response(raw));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertEquals(Map.of("tag", "v1"), result.properties());
  }

  @Test
  void podFallbackResultWithNullValue_dropsNullEntry() {
    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenReturn(Calls.response(Map.of()));
    String jobJson =
        "{\"provider\":\"kubernetes\",\"pods\":[{\"name\":\"test-pod-xyz\","
            + "\"status\":{\"phase\":\"Succeeded\"}}]}";
    when(kato.collectJob(eq(APP), eq(ACCOUNT), eq(NAMESPACE), eq(JOB_ID)))
        .thenReturn(Calls.response(jsonResponseBody(jobJson)));
    Map<String, Object> raw = new HashMap<>();
    raw.put("tag", "v1");
    raw.put("note", null);
    when(kato.getFileContentsFromKubernetesPod(
            eq(APP), eq(ACCOUNT), eq(NAMESPACE), eq("test-pod-xyz"), eq(CONTAINER)))
        .thenReturn(Calls.response(raw));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertEquals(Map.of("tag", "v1"), result.properties());
  }

  @Test
  void primaryEmpty_podFallbackSucceeds_returnsProperties() {
    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenReturn(Calls.response(Map.of()));
    String jobJson =
        "{\"provider\":\"kubernetes\",\"pods\":[{\"name\":\"test-pod-xyz\","
            + "\"status\":{\"phase\":\"Succeeded\"}}]}";
    when(kato.collectJob(eq(APP), eq(ACCOUNT), eq(NAMESPACE), eq(JOB_ID)))
        .thenReturn(Calls.response(jsonResponseBody(jobJson)));
    Map<String, Object> properties = Map.of("imageTag", "1.2.3");
    when(kato.getFileContentsFromKubernetesPod(
            eq(APP), eq(ACCOUNT), eq(NAMESPACE), eq("test-pod-xyz"), eq(CONTAINER)))
        .thenReturn(Calls.response(properties));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertEquals(properties, result.properties());
    assertNull(result.error(), "Fallback success should clear any primary error indication");
  }

  @Test
  void primaryAndFallbackBothEmpty_returnsEmptyWithNoError() {
    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenReturn(Calls.response(Map.of()));
    when(kato.collectJob(any(), any(), any(), any()))
        .thenReturn(Calls.response(jsonResponseBody("{\"provider\":\"kubernetes\",\"pods\":[]}")));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertTrue(result.properties().isEmpty());
    // No real fetch failure — just a Job that emitted nothing. error stays null.
    assertNull(result.error());
    assertNull(result.failure());
  }

  @Test
  void primaryThrows_fallbackAttempted_returnsErrorWhenBothFail() {
    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenThrow(new RuntimeException("kubectl logs job/xyz: not found"));
    when(kato.collectJob(any(), any(), any(), any()))
        .thenThrow(new RuntimeException("kubectl get job/xyz: not found"));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertTrue(result.properties().isEmpty());
    assertNotNull(result.error(), "Real fetch failure must surface in error");
    assertTrue(result.error().contains("RuntimeException"));
    assertNotNull(result.failure());
  }

  @Test
  void podFallbackThrows_failureCarriesFallbackException() {
    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenReturn(Calls.response(Map.of()));
    String jobJson =
        "{\"provider\":\"kubernetes\",\"pods\":[{\"name\":\"test-pod-xyz\","
            + "\"status\":{\"phase\":\"Succeeded\"}}]}";
    when(kato.collectJob(any(), any(), any(), any()))
        .thenReturn(Calls.response(jsonResponseBody(jobJson)));
    SpinnakerHttpException unavailable = makeSpinnakerHttpException(503);
    when(kato.getFileContentsFromKubernetesPod(any(), any(), any(), any(), any()))
        .thenThrow(unavailable);

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertTrue(result.properties().isEmpty());
    assertTrue(result.error().contains("503"), "Got: " + result.error());
    assertSame(unavailable, result.failure());
  }

  @Test
  void primaryAndPodFallbackThrow_errorDescribesPrimary_failureIsFallback() {
    SpinnakerHttpException badRequest = makeSpinnakerHttpException(400);
    when(kato.getFileContents(any(), any(), any(), any(), any())).thenThrow(badRequest);
    String jobJson =
        "{\"provider\":\"kubernetes\",\"pods\":[{\"name\":\"test-pod-xyz\","
            + "\"status\":{\"phase\":\"Succeeded\"}}]}";
    when(kato.collectJob(any(), any(), any(), any()))
        .thenReturn(Calls.response(jsonResponseBody(jobJson)));
    SpinnakerHttpException unavailable = makeSpinnakerHttpException(503);
    when(kato.getFileContentsFromKubernetesPod(any(), any(), any(), any(), any()))
        .thenThrow(unavailable);

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertTrue(result.error().contains("400"), "Got: " + result.error());
    assertSame(unavailable, result.failure());
  }

  @Test
  void primaryThrows_podFallbackSucceeds_clearsFailure() {
    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenThrow(makeSpinnakerHttpException(400));
    String jobJson =
        "{\"provider\":\"kubernetes\",\"pods\":[{\"name\":\"test-pod-xyz\","
            + "\"status\":{\"phase\":\"Succeeded\"}}]}";
    when(kato.collectJob(any(), any(), any(), any()))
        .thenReturn(Calls.response(jsonResponseBody(jobJson)));
    when(kato.getFileContentsFromKubernetesPod(any(), any(), any(), any(), any()))
        .thenReturn(Calls.response(Map.of("imageTag", "1.2.3")));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertEquals(Map.of("imageTag", "1.2.3"), result.properties());
    assertNull(result.error());
    assertNull(result.failure());
  }

  @Test
  void http404_isRecordedAsErrorWithStatus() {
    SpinnakerHttpException notFound = makeSpinnakerHttpException(404);
    when(kato.getFileContents(any(), any(), any(), any(), any())).thenThrow(notFound);
    when(kato.collectJob(any(), any(), any(), any())).thenThrow(notFound);

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertNotNull(result.error());
    assertTrue(
        result.error().contains("404"),
        "Error description should include HTTP status. Got: " + result.error());
  }

  @Test
  void retryConfig_honored_attemptsRunBeforeGivingUp() {
    RetryConfig retry = new RetryConfig();
    retry.setMaxAttempts(4);
    retry.setBackOffInMs(1);
    retry.setExponentialBackoffEnabled(false);
    configProperties.getWaitOnJobCompletionTask().setFileContentRetry(retry);

    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenThrow(new RuntimeException("transient"));
    when(kato.collectJob(any(), any(), any(), any())).thenThrow(new RuntimeException("transient"));

    capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    verify(kato, times(4)).getFileContents(any(), any(), any(), any(), any());
    verify(kato, times(4)).collectJob(any(), any(), any(), any());
    verify(kato, never()).getFileContentsFromKubernetesPod(any(), any(), any(), any(), any());
  }

  @Test
  void nonKubernetesProvider_skipsPodFallback() {
    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenReturn(Calls.response(Map.of()));
    when(kato.collectJob(any(), any(), any(), any()))
        .thenReturn(Calls.response(jsonResponseBody("{\"provider\":\"titus\",\"pods\":[]}")));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertTrue(result.properties().isEmpty());
    verify(kato, never()).getFileContentsFromKubernetesPod(any(), any(), any(), any(), any());
  }

  @Test
  void tryPodFallbackFalse_primaryEmpty_skipsFallbackEntirely() {
    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenReturn(Calls.response(Map.of()));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(
            APP,
            ACCOUNT,
            NAMESPACE,
            JOB_ID,
            CONTAINER,
            /* knownJobStatus= */ null,
            /* tryPodFallback= */ false);

    assertTrue(result.properties().isEmpty());
    assertNull(result.error(), "Empty primary is not an error; no fallback was attempted");
    verify(kato, never()).collectJob(any(), any(), any(), any());
    verify(kato, never()).getFileContentsFromKubernetesPod(any(), any(), any(), any(), any());
  }

  @Test
  void tryPodFallbackFalse_primaryThrows_surfacesPrimaryErrorAndSkipsFallback() {
    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenThrow(new RuntimeException("transient"));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(
            APP,
            ACCOUNT,
            NAMESPACE,
            JOB_ID,
            CONTAINER,
            /* knownJobStatus= */ null,
            /* tryPodFallback= */ false);

    assertTrue(result.properties().isEmpty());
    assertNotNull(result.error());
    assertTrue(result.error().contains("RuntimeException"));
    assertNotNull(result.failure());
    verify(kato, never()).collectJob(any(), any(), any(), any());
    verify(kato, never()).getFileContentsFromKubernetesPod(any(), any(), any(), any(), any());
  }

  @Test
  void noSucceededPod_skipsGetFileContentsFromKubernetesPod() {
    when(kato.getFileContents(any(), any(), any(), any(), any()))
        .thenReturn(Calls.response(Map.of()));
    String jobJson =
        "{\"provider\":\"kubernetes\",\"pods\":["
            + "{\"name\":\"failed-pod\",\"status\":{\"phase\":\"Failed\"}},"
            + "{\"name\":\"running-pod\",\"status\":{\"phase\":\"Running\"}}]}";
    when(kato.collectJob(any(), any(), any(), any()))
        .thenReturn(Calls.response(jsonResponseBody(jobJson)));

    KubernetesJobLogCapturer.FetchResult result =
        capturer.capture(APP, ACCOUNT, NAMESPACE, JOB_ID, CONTAINER);

    assertTrue(result.properties().isEmpty());
    verify(kato, never()).getFileContentsFromKubernetesPod(any(), any(), any(), any(), any());
  }

  // --- helpers -------------------------------------------------------------------------------

  private static ResponseBody jsonResponseBody(String json) {
    return ResponseBody.create(MediaType.parse("application/json"), json);
  }

  private static SpinnakerHttpException makeSpinnakerHttpException(int status) {
    retrofit2.Response<?> resp =
        retrofit2.Response.error(
            status,
            ResponseBody.create(
                MediaType.parse("application/json"), "{\"message\":\"arbitrary\"}"));
    Retrofit retrofit =
        new Retrofit.Builder()
            .baseUrl("https://example.invalid/")
            .addConverterFactory(JacksonConverterFactory.create())
            .build();
    return new SpinnakerHttpException(resp, retrofit);
  }
}
