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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.kork.core.RetrySupport;
import com.netflix.spinnaker.kork.retrofit.Retrofit2SyncCall;
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerHttpException;
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerNetworkException;
import com.netflix.spinnaker.orca.clouddriver.KatoRestService;
import com.netflix.spinnaker.orca.clouddriver.config.TaskConfigurationProperties;
import com.netflix.spinnaker.orca.clouddriver.config.tasks.RetryConfig;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Captures Spinnaker {@code SPINNAKER_PROPERTY_*} / {@code SPINNAKER_CONFIG_JSON} property-file
 * contents from a Kubernetes Job's pod logs. One-shot, single-Job; callers handle iteration and
 * empty-result policy. Never throws on empty output.
 *
 * <p>Primary: {@code katoRestService.getFileContents(app, account, namespace, "job <name>",
 * propertyFile)} — clouddriver runs {@code kubectl logs job/<name>} and parses {@code
 * SPINNAKER_PROPERTY_*} lines via PropertyParser. Retried per {@code
 * tasks.clouddriver.waitOnJobCompletionTask.fileContentRetry}.
 *
 * <p>Pod-level fallback (only if primary returned empty): {@code katoRestService.collectJob(...)}
 * to find a Succeeded pod, then {@code katoRestService.getFileContentsFromKubernetesPod(...)}.
 * Handles the race where the Job parent has been reaped but pods linger long enough to read
 * directly.
 *
 * <p>HTTP 404 errors are logged at DEBUG; other exceptions at WARN. {@link FetchResult#error()} is
 * non-null only when a real fetch failure occurred.
 */
@Component
public class KubernetesJobLogCapturer {
  /** Max polls a stage re-attempts a property file capture after a retryable clouddriver error. */
  public static final int MAX_CAPTURE_RETRIES = 6;

  private static final Set<Integer> RETRYABLE_HTTP_STATUSES = Set.of(429, 502, 503, 504);

  private final Logger log = LoggerFactory.getLogger(getClass());

  private final KatoRestService katoRestService;
  private final RetrySupport retrySupport;
  private final ObjectMapper objectMapper;
  private final TaskConfigurationProperties taskConfigurationProperties;

  @Autowired
  public KubernetesJobLogCapturer(
      KatoRestService katoRestService,
      RetrySupport retrySupport,
      ObjectMapper objectMapper,
      TaskConfigurationProperties taskConfigurationProperties) {
    this.katoRestService = katoRestService;
    this.retrySupport = retrySupport;
    this.objectMapper = objectMapper;
    this.taskConfigurationProperties = taskConfigurationProperties;
  }

  /** No pre-polled job status; the fallback path calls {@code collectJob} itself if needed. */
  public FetchResult capture(
      String appName, String account, String location, String jobId, String propertyFile) {
    return capture(appName, account, location, jobId, propertyFile, null, true);
  }

  /**
   * @param appName Spinnaker application name (used to route the kato call).
   * @param account clouddriver account name.
   * @param location Kubernetes namespace (or provider-specific location for non-Kubernetes jobs).
   * @param jobId the provider-canonical job identifier passed verbatim to clouddriver. For the
   *     Kubernetes provider this is {@code "<kind> <name>"} (e.g. {@code "job foo"}) because
   *     clouddriver routes it through {@code KubernetesCoordinates.fullResourceName}. For other
   *     providers (e.g. Titus) it is the raw provider id with no kind prefix. The capturer does not
   *     transform this value.
   * @param propertyFile container name to read logs from; also the conceptual file name in the
   *     getFileContents URL.
   * @param knownJobStatus pre-polled clouddriver job status; when non-null the pod-fallback path
   *     uses it directly and skips a redundant {@code collectJob} call.
   * @param tryPodFallback whether to attempt the pod-level fallback when the primary fetch yields
   *     no properties. Pass {@code false} when the caller wants capture limited to the job-level
   *     {@code kubectl logs job/<name>} read — e.g. on a terminally-failed Job, where pulling
   *     properties from a still-Succeeded pod would conflate "what succeeded" with "what failed",
   *     and where multiple Failed pods can each emit conflicting values for the same property key
   *     with no principled way to choose between them.
   */
  public FetchResult capture(
      String appName,
      String account,
      String location,
      String jobId,
      String propertyFile,
      @Nullable Map<String, Object> knownJobStatus,
      boolean tryPodFallback) {
    RetryConfig retry =
        taskConfigurationProperties.getWaitOnJobCompletionTask().getFileContentRetry();

    Map<String, Object> properties = new HashMap<>();
    Exception primaryFailure = null;
    try {
      retrySupport.retry(
          () -> {
            Map<String, Object> result =
                Retrofit2SyncCall.execute(
                    katoRestService.getFileContents(
                        appName, account, location, jobId, propertyFile));
            putNonNull(properties, result);
            return null;
          },
          retry.getMaxAttempts(),
          Duration.ofMillis(retry.getBackOffInMs()),
          retry.isExponentialBackoffEnabled());
    } catch (Exception e) {
      primaryFailure = e;
      logFetchError(e, "getFileContents", jobId, account, location, propertyFile);
    }

    if (!properties.isEmpty()) {
      return new FetchResult(properties, null, null);
    }

    if (!tryPodFallback) {
      return failed(properties, primaryFailure, null);
    }

    Exception fallbackFailure =
        tryPodFallback(
            appName, account, location, jobId, propertyFile, retry, properties, knownJobStatus);
    if (!properties.isEmpty()) {
      return new FetchResult(properties, null, null);
    }

    return failed(properties, primaryFailure, fallbackFailure);
  }

  /**
   * {@code error} keeps the primary failure (the more user-relevant message); {@code failure} keeps
   * the most recent one, since that is the call whose transient error is worth retrying.
   */
  private static FetchResult failed(
      Map<String, Object> properties,
      @Nullable Exception primaryFailure,
      @Nullable Exception fallbackFailure) {
    Exception describedFailure = primaryFailure != null ? primaryFailure : fallbackFailure;
    Exception lastFailure = fallbackFailure != null ? fallbackFailure : primaryFailure;
    return new FetchResult(
        properties, describedFailure != null ? describeError(describedFailure) : null, lastFailure);
  }

  // --- pod-level fallback --------------------------------------------------------------------

  /**
   * Read property-file contents directly from a Succeeded pod when the job-level fetch returned
   * nothing or threw.
   *
   * <p>The primary path runs {@code kubectl logs job/<name>}, which picks <em>one</em> of the job's
   * pods to read from. When a Job spec has {@code restartPolicy=Never} with {@code
   * completions==parallelism==1}, Kubernetes can still create more than one pod (see <a
   * href="https://kubernetes.io/docs/concepts/workloads/controllers/job/#handling-pod-and-container-failures">handling
   * pod and container failures</a>): the first pod may still exist in {@code PodInitializing} while
   * a second one completes. kubectl can end up selecting the still-initializing pod, even though
   * Kubernetes/clouddriver have already marked the Job as Succeeded:
   *
   * <pre>
   *   $ kubectl -n test logs job/test-run-job-5j2vl -c parser
   *   Found 2 pods, using pod/test-run-job-5j2vl-fj8hd
   *   Error from server (BadRequest): container "parser" in pod "test-run-job-5j2vl-fj8hd" is PodInitializing
   * </pre>
   *
   * <p>To sidestep that, we look at the Job's pod list, pick the first one with {@code
   * phase=Succeeded}, and call {@code getFileContentsFromKubernetesPod} against that pod by name.
   *
   * <p>This is intentionally limited to a single Succeeded pod. Reconciling property files across
   * multiple succeeded pods would require an arbitrary policy (which pod wins on key collisions?)
   * and the multi-Succeeded-pod case isn't expected in practice for the configurations this
   * fallback was designed to rescue.
   */
  @Nullable
  private Exception tryPodFallback(
      String appName,
      String account,
      String namespace,
      String jobId,
      String propertyFile,
      RetryConfig retry,
      Map<String, Object> propertiesOut,
      @Nullable Map<String, Object> knownJobStatus) {
    Map<String, Object> jobStatus = knownJobStatus;
    if (jobStatus == null) {
      try {
        jobStatus = collectJobStatus(appName, account, namespace, jobId, retry);
      } catch (Exception e) {
        logFetchError(e, "collectJob (pod fallback)", jobId, account, namespace, propertyFile);
        return e;
      }
    }
    if (jobStatus == null || !"kubernetes".equals(jobStatus.getOrDefault("provider", "unknown"))) {
      return null;
    }
    String podName = firstSucceededPodName(jobStatus);
    if (podName == null) {
      return null;
    }

    try {
      retrySupport.retry(
          () -> {
            Map<String, Object> result =
                Retrofit2SyncCall.execute(
                    katoRestService.getFileContentsFromKubernetesPod(
                        appName, account, namespace, podName, propertyFile));
            putNonNull(propertiesOut, result);
            return null;
          },
          retry.getMaxAttempts(),
          Duration.ofMillis(retry.getBackOffInMs()),
          retry.isExponentialBackoffEnabled());
      return null;
    } catch (Exception e) {
      logFetchError(e, "getFileContentsFromKubernetesPod", jobId, account, namespace, propertyFile);
      return e;
    }
  }

  // Task.filterContextOutputs collects into a Collectors.toMap, which throws on null values.
  private static void putNonNull(Map<String, Object> target, @Nullable Map<String, Object> source) {
    if (source == null) {
      return;
    }
    source.forEach(
        (key, value) -> {
          if (value != null) {
            target.put(key, value);
          }
        });
  }

  private Map<String, Object> collectJobStatus(
      String appName, String account, String location, String jobId, RetryConfig retry) {
    Map<String, Object> jobStatus = new HashMap<>();
    retrySupport.retry(
        () -> {
          try (ResponseBody body =
              Retrofit2SyncCall.execute(
                  katoRestService.collectJob(appName, account, location, jobId))) {
            if (body == null) {
              return null;
            }
            try (InputStream in = body.byteStream()) {
              Map<String, Object> parsed =
                  objectMapper.readValue(in, new TypeReference<Map<String, Object>>() {});
              if (parsed != null) {
                jobStatus.putAll(parsed);
              }
            }
          } catch (IOException ioe) {
            throw new RuntimeException(ioe);
          }
          return null;
        },
        retry.getMaxAttempts(),
        Duration.ofMillis(retry.getBackOffInMs()),
        retry.isExponentialBackoffEnabled());
    return jobStatus.isEmpty() ? null : jobStatus;
  }

  /**
   * First pod with {@code status.phase=Succeeded}. See {@link #tryPodFallback} for the rationale.
   */
  @SuppressWarnings("unchecked")
  private static String firstSucceededPodName(Map<String, Object> jobStatus) {
    Object pods = jobStatus.get("pods");
    if (!(pods instanceof List)) {
      return null;
    }
    for (Object podObj : (List<?>) pods) {
      if (!(podObj instanceof Map)) continue;
      Map<String, Object> pod = (Map<String, Object>) podObj;
      Object status = pod.get("status");
      if (!(status instanceof Map)) continue;
      // String.equals(Object) is type-safe — returns false for null or non-String values without
      // needing an instanceof guard or cast.
      if (!"Succeeded".equals(((Map<String, Object>) status).get("phase"))) continue;
      Object name = pod.get("name");
      if (name instanceof String) {
        return (String) name;
      }
    }
    return null;
  }

  // --- error formatting ----------------------------------------------------------------------

  private void logFetchError(
      Exception e,
      String operation,
      String jobId,
      String account,
      String location,
      String propertyFile) {
    if (e instanceof SpinnakerHttpException
        && ((SpinnakerHttpException) e).getResponseCode() == 404) {
      log.debug(
          "{} returned 404 for job {} (location {}, account {}, propertyFile {})",
          operation,
          jobId,
          location,
          account,
          propertyFile);
      return;
    }
    log.warn(
        "{} failed for job {} (location {}, account {}, propertyFile {}): ",
        operation,
        jobId,
        location,
        account,
        propertyFile,
        e);
  }

  /**
   * Uses {@code toString()} (FQN + message) so callers can interpolate the result directly into
   * user-facing error text without losing exception-class context.
   */
  private static String describeError(Throwable e) {
    if (e instanceof SpinnakerHttpException) {
      return String.format("status=%d: %s", ((SpinnakerHttpException) e).getResponseCode(), e);
    }
    return e.toString();
  }

  // Mirrors what SpinnakerServerExceptionHandler retries for GETs; anything else would just fail
  // the task with a raw clouddriver error instead of an actionable one.
  public static boolean isRetryableClouddriverError(@Nullable Throwable e) {
    if (e instanceof SpinnakerNetworkException) {
      return true;
    }
    return e instanceof SpinnakerHttpException
        && RETRYABLE_HTTP_STATUSES.contains(((SpinnakerHttpException) e).getResponseCode());
  }

  /**
   * @param error non-null only on a real fetch failure (not on a Job that legitimately emitted no
   *     properties).
   * @param failure the exception behind a real fetch failure; non-null exactly when {@code error}
   *     is. Lets callers rethrow transient errors so the task can be retried.
   */
  public record FetchResult(
      Map<String, Object> properties, @Nullable String error, @Nullable Throwable failure) {}
}
