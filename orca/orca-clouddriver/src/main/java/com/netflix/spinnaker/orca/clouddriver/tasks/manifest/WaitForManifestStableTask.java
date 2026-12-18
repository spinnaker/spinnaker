/*
 * Copyright 2017 Google, Inc.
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
 *
 */

package com.netflix.spinnaker.orca.clouddriver.tasks.manifest;

import com.google.common.collect.ImmutableMap;
import com.netflix.spinnaker.kork.exceptions.ConfigurationException;
import com.netflix.spinnaker.kork.retrofit.Retrofit2SyncCall;
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerServerException;
import com.netflix.spinnaker.orca.api.pipeline.OverridableTimeoutRetryableTask;
import com.netflix.spinnaker.orca.api.pipeline.TaskResult;
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus;
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution;
import com.netflix.spinnaker.orca.clouddriver.OortService;
import com.netflix.spinnaker.orca.clouddriver.config.TaskConfigurationProperties;
import com.netflix.spinnaker.orca.clouddriver.model.Manifest;
import com.netflix.spinnaker.orca.clouddriver.model.Manifest.Status;
import com.netflix.spinnaker.orca.clouddriver.tasks.job.KubernetesJobLogCapturer;
import com.netflix.spinnaker.orca.clouddriver.utils.CloudProviderAware;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nonnull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class WaitForManifestStableTask
    implements OverridableTimeoutRetryableTask, CloudProviderAware, ManifestAware {
  public static final String TASK_NAME = "waitForManifestToStabilize";

  private static final Pattern BACKTICK_RUN = Pattern.compile("`+");

  private final OortService oortService;

  // Opt-in Job propertyFile capture: set `propertyFile` on the stage to capture pod logs from any
  // Job manifests the stage deploys. No-op (zero kubectl calls) when unset or no Job is present.
  private final KubernetesJobLogCapturer jobLogCapturer;

  private final TaskConfigurationProperties taskConfigurationProperties;

  private static final String JOB_KIND_PREFIX = "job ";
  private static final String OUTPUT_KEY_PROPERTY_FILE_CONTENTS = "propertyFileContents";
  private static final String OUTPUT_KEY_CAPTURE_ERRORS = "propertyFileCaptureErrors";
  private static final String CONTEXT_KEY_FLATTENED_KEYS = "propertyFileFlattenedKeys";
  private static final String CONTEXT_KEY_CAPTURE_RETRIES = "propertyFileCaptureRetries";
  // Output keys this task uses for diagnostics; protect them from being clobbered by a Job-
  // emitted SPINNAKER_PROPERTY_* with the same name.
  private static final Set<String> RESERVED_OUTPUT_KEYS =
      Set.of("includeEventsError", OUTPUT_KEY_PROPERTY_FILE_CONTENTS, OUTPUT_KEY_CAPTURE_ERRORS);

  /**
   * Removes Job property capture state from a previous run so a stage restart cannot surface stale
   * values; only the flattened output keys recorded at capture time are removed.
   */
  public static void clearPropertyFileCapture(StageExecution stage) {
    Map<String, Object> context = stage.getContext();
    Map<String, Object> outputs = stage.getOutputs();
    if (context != null && outputs != null) {
      Object flattenedKeys = context.get(CONTEXT_KEY_FLATTENED_KEYS);
      if (flattenedKeys instanceof Collection) {
        ((Collection<?>) flattenedKeys).forEach(outputs::remove);
      }
    }
    for (Map<String, Object> map : Arrays.asList(context, outputs)) {
      if (map != null) {
        map.remove(OUTPUT_KEY_PROPERTY_FILE_CONTENTS);
        map.remove(OUTPUT_KEY_CAPTURE_ERRORS);
      }
    }
    if (context != null) {
      context.remove(CONTEXT_KEY_FLATTENED_KEYS);
      context.remove(CONTEXT_KEY_CAPTURE_RETRIES);
    }
  }

  @Override
  public long getBackoffPeriod() {
    return TimeUnit.SECONDS.toMillis(5);
  }

  @Override
  public long getTimeout() {
    return TimeUnit.MINUTES.toMillis(30);
  }

  @Override
  public long getDynamicTimeout(@Nonnull StageExecution stage) {
    return Optional.ofNullable(stage.getContext().get("stableManifestTimeoutMinutes"))
        .map(v -> Long.parseLong(v.toString()))
        .map(TimeUnit.MINUTES::toMillis)
        .orElseGet(this::getTimeout);
  }

  @Nonnull
  @Override
  public TaskResult execute(@Nonnull StageExecution stage) {
    String account = getCredentials(stage);
    Map<String, List<String>> deployedManifests = manifestNamesByNamespace(stage);

    WaitForManifestStableContext context = stage.mapTo(WaitForManifestStableContext.class);

    List<String> messages = context.getMessages();
    List<String> failureMessages = context.getFailureMessages();
    List<Map<String, String>> stableManifests = context.getStableManifests();
    List<Map<String, String>> failedManifests = context.getFailedManifests();
    List warnings = context.getWarnings();
    List events = context.getEvents();
    boolean includeEvents = context.isIncludeEvents();

    boolean anyIncomplete = false;
    for (Map.Entry<String, List<String>> entry : deployedManifests.entrySet()) {
      String location = entry.getKey();
      for (String name : entry.getValue()) {

        String identifier = readableIdentifier(account, location, name);

        if (context.getCompletedManifests().stream()
            .anyMatch(
                completedManifest ->
                    location.equals(completedManifest.get("location"))
                        && name.equals(completedManifest.get("manifestName")))) {
          continue;
        }

        Manifest manifest;
        try {
          manifest =
              Retrofit2SyncCall.execute(
                  oortService.getManifest(account, location, name, includeEvents));
        } catch (SpinnakerServerException e) {
          log.warn("Unable to read manifest {}", identifier, e);
          return TaskResult.builder(ExecutionStatus.RUNNING)
              .context(new HashMap<>())
              .outputs(new HashMap<>())
              .build();
        } catch (Exception e) {
          throw new RuntimeException(
              "Execution '"
                  + stage.getExecution().getId()
                  + "' failed with unexpected reason: "
                  + e.getMessage(),
              e);
        }

        Map<String, String> manifestNameAndLocation =
            ImmutableMap.<String, String>builder()
                .put("manifestName", name)
                .put("location", location)
                .build();

        Status status = manifest.getStatus();
        if (status.getFailed().isState()) {
          failedManifests.add(manifestNameAndLocation);
          String failureMessage = identifier + ": " + asInlineCode(status.getFailed().getMessage());
          messages.add(failureMessage);
          failureMessages.add(failureMessage);
        } else if (status.getStable().isState()) {
          stableManifests.add(manifestNameAndLocation);
        } else {
          anyIncomplete = true;
          messages.add(identifier + ": waiting for manifest to stabilize");
        }

        if (!manifest.getWarnings().isEmpty()) {
          warnings.addAll(manifest.getWarnings());
        }

        if (!manifest.getEvents().isEmpty()) {
          events.addAll(manifest.getEvents());
        }
      }
    }

    // Jobs can be reaped (e.g. ttlSecondsAfterFinished) before every other manifest is stable, so
    // each Job is read as soon as its own manifest completes rather than at the end of the stage.
    CaptureState capture =
        captureCompletedJobs(
            stage, context, deployedManifests, account, stableManifests, failedManifests);

    ExecutionStatus finalStatus =
        failedManifests.isEmpty() ? ExecutionStatus.SUCCEEDED : ExecutionStatus.TERMINAL;

    // Poll again rather than throw for a retryable capture error on an otherwise succeeded stage:
    // returning RUNNING persists the Jobs already captured in this poll, which may be reaped next.
    // After KubernetesJobLogCapturer.MAX_CAPTURE_RETRIES polls the error is recorded like a
    // non-retryable one.
    int captureRetries = readCaptureRetries(stage);
    boolean retryCapture =
        finalStatus == ExecutionStatus.SUCCEEDED
            && !anyIncomplete
            && !capture.retryable.isEmpty()
            && captureRetries < KubernetesJobLogCapturer.MAX_CAPTURE_RETRIES;
    if (retryCapture) {
      capture.retryable.forEach(
          (jobKey, fetched) ->
              messages.add(jobKey + ": retrying property file capture after " + fetched.error()));
      log.info(
          "Retrying property file capture for jobs {} in account {} after a retryable error.",
          capture.retryable.keySet(),
          account);
    }

    ImmutableMap.Builder<String, Object> builder =
        ImmutableMap.<String, Object>builder()
            .put("messages", messages)
            .put("stableManifests", stableManifests)
            .put("failedManifests", failedManifests);

    if (!failureMessages.isEmpty()) {
      builder.put("exception", buildExceptions(failureMessages));
    }
    if (!warnings.isEmpty()) {
      builder.put("warnings", warnings);
    }
    if (!events.isEmpty()) {
      builder.put("events", events);
    }

    Map<String, Object> newContext = builder.build();

    if (anyIncomplete || retryCapture) {
      Map<String, Object> runningContext = new HashMap<>(newContext);
      capture.putStateInto(runningContext);
      if (retryCapture) {
        runningContext.put(CONTEXT_KEY_CAPTURE_RETRIES, captureRetries + 1);
      }
      return TaskResult.builder(ExecutionStatus.RUNNING)
          .context(runningContext)
          .outputs(new HashMap<>())
          .build();
    }

    Map<String, Object> contextMap = new HashMap<>(newContext);
    Map<String, Object> outputs = new HashMap<>();
    assembleCaptureOutputs(capture, context, account, finalStatus, contextMap, outputs);
    // Same exclusion list as Run Job, since both expose Job-emitted properties as outputs.
    Map<String, Object> filteredOutputs =
        filterContextOutputs(
            outputs,
            taskConfigurationProperties.getWaitOnJobCompletionTask().getExcludeKeysFromOutputs());
    return TaskResult.builder(finalStatus).context(contextMap).outputs(filteredOutputs).build();
  }

  private String readableIdentifier(String account, String location, String name) {
    return String.format("'%s' in '%s' for account %s", name, location, account);
  }

  /**
   * Status messages can be written by any controller that manages the resource, and Deck renders
   * failure messages as Markdown. Wrapping the message in a CommonMark code span makes it render
   * literally: the fence is one backtick longer than the longest backtick run in the message, line
   * breaks are flattened (a blank line would otherwise end the span), and padding keeps a leading
   * or trailing backtick from joining the fence.
   */
  static String asInlineCode(String message) {
    if (message == null || message.isBlank()) {
      return message;
    }
    String text = message.replaceAll("\\R+", " ");
    int longestRun = 0;
    Matcher runs = BACKTICK_RUN.matcher(text);
    while (runs.find()) {
      longestRun = Math.max(longestRun, runs.group().length());
    }
    String fence = "`".repeat(longestRun + 1);
    String padding = text.startsWith("`") || text.endsWith("`") ? " " : "";
    return fence + padding + text + padding + fence;
  }

  private static Map<String, Object> buildExceptions(List<String> failureMessages) {
    return new ImmutableMap.Builder<String, Object>()
        .put(
            "details",
            new ImmutableMap.Builder<String, List<String>>().put("errors", failureMessages).build())
        .build();
  }

  /**
   * Reads the logs of every Job whose manifest has completed (stable or failed) and has no result
   * yet. Results persist in the stage context between polls, so a Job reaped after its capture is
   * never read again. A retryable clouddriver failure leaves the Job without a result so the next
   * poll tries again.
   *
   * <p>{@code WaitForManifestStableTask} is the stabilize task for several stage types
   * (DeployManifest, DeployCloudrunManifest, Disable/Enable/Patch/Scale/ResumeRollout/UndoRollout).
   * Capture is gated on {@code propertyFile} and on the presence of a {@code "job <name>"} entry in
   * {@code manifestNamesByNamespace}; for non-Job stages this short-circuits with zero kubectl
   * calls.
   */
  private CaptureState captureCompletedJobs(
      StageExecution stage,
      WaitForManifestStableContext context,
      Map<String, List<String>> deployedManifests,
      String account,
      List<Map<String, String>> stableManifests,
      List<Map<String, String>> failedManifests) {
    CaptureState state = new CaptureState();
    String propertyFile = context.getPropertyFile();
    if (propertyFile == null || propertyFile.isEmpty()) {
      return state;
    }

    for (Map.Entry<String, List<String>> entry : deployedManifests.entrySet()) {
      String namespace = entry.getKey();
      if (namespace == null || namespace.isBlank() || entry.getValue() == null) {
        continue;
      }
      for (String fullName : entry.getValue()) {
        if (fullName == null || !fullName.startsWith(JOB_KIND_PREFIX)) {
          continue;
        }
        String jobName = fullName.substring(JOB_KIND_PREFIX.length()).trim();
        if (jobName.isEmpty()) {
          continue;
        }
        state.jobs.add(new JobRef(namespace, jobName));
      }
    }
    if (state.jobs.isEmpty()) {
      return state;
    }

    state.appName = resolveAppNameForCapture(stage);
    state.perJob.putAll(readStoredMap(stage, OUTPUT_KEY_PROPERTY_FILE_CONTENTS));
    state.errors.putAll(readStoredMap(stage, OUTPUT_KEY_CAPTURE_ERRORS));

    for (JobRef job : state.jobs) {
      // Namespace-prefixed key disambiguates the rare case of same-named Jobs in different
      // namespaces within a single stage. Format: "<namespace>/<jobName>".
      String jobKey = job.namespace() + "/" + job.jobName();
      if (state.perJob.containsKey(jobKey) || state.errors.containsKey(jobKey)) {
        continue;
      }
      boolean failed = containsManifest(failedManifests, job);
      if (!failed && !containsManifest(stableManifests, job)) {
        continue;
      }

      KubernetesJobLogCapturer.FetchResult fetched =
          jobLogCapturer.capture(
              state.appName,
              account,
              job.namespace(),
              // Re-prefix the bare jobName with "job " — kubernetes is the only provider that
              // surfaces manifests here, and KubernetesCoordinates expects "<kind> <name>".
              JOB_KIND_PREFIX + job.jobName(),
              propertyFile,
              /* knownJobStatus= */ null,
              // Match the capturer's documented stable-only pod-fallback rationale. Primary
              // fetch still runs for failed Jobs, preserving failure-path diagnostics.
              /* tryPodFallback= */ !failed);

      if (!fetched.properties().isEmpty()) {
        state.perJob.put(jobKey, fetched.properties());
      } else if (KubernetesJobLogCapturer.isRetryableClouddriverError(fetched.failure())) {
        state.retryable.put(jobKey, fetched);
      } else {
        state.errors.put(
            jobKey, fetched.error() != null ? fetched.error() : noPropertiesMessage(propertyFile));
        log.warn(
            "No property file contents captured for job {} in namespace {}, account {} "
                + "(propertyFile={}).",
            job.jobName(),
            job.namespace(),
            account,
            propertyFile);
      }
    }
    return state;
  }

  /**
   * Final-poll handling of captured property-file contents. Writes {@code propertyFileContents}
   * (keyed by namespace/Job name; single-Job stages also flatten to top-level outputs for SpEL
   * convenience). Every Job that yields no properties has an entry in {@code
   * propertyFileCaptureErrors} — the fetch error when there was one, otherwise a "no properties
   * captured" note — so a misconfigured {@code propertyFile} is visible even when {@code
   * failOnEmptyOutput} is off.
   */
  private void assembleCaptureOutputs(
      CaptureState state,
      WaitForManifestStableContext context,
      String account,
      ExecutionStatus status,
      Map<String, Object> contextMap,
      Map<String, Object> outputs) {
    if (state.jobs.isEmpty()) {
      return;
    }
    String propertyFile = context.getPropertyFile();

    // Reached with retryable errors only once retries are exhausted or the stage is TERMINAL.
    state.retryable.forEach((jobKey, fetched) -> state.errors.put(jobKey, fetched.error()));

    if (context.isFailOnEmptyOutput() && status == ExecutionStatus.SUCCEEDED) {
      // Strict mode throws only when the stage is otherwise SUCCEEDED — never compound a
      // TERMINAL outcome with a capture-side exception.
      for (JobRef job : state.jobs) {
        String error = state.errors.get(job.namespace() + "/" + job.jobName());
        if (error == null) {
          continue;
        }
        // Append the captured fetch error (when present) so operators see the underlying cause
        // rather than just the generic missing/empty/invalid message.
        String errorSuffix =
            error.equals(noPropertiesMessage(propertyFile)) ? "" : ". Error: " + error;
        throw new ConfigurationException(
            String.format(
                "Expected properties file: %s in job: %s, application: %s, location: %s, "
                    + "account: %s but it was either missing, empty or contained invalid syntax%s",
                propertyFile, job.jobName(), state.appName, job.namespace(), account, errorSuffix));
      }
    }

    Map<String, Map<String, Object>> perJob = state.perJob;
    if (!perJob.isEmpty()) {
      // propertyFileContents goes into context (for #stage().context.propertyFileContents.X SpEL)
      // AND into outputs (for ${outputs.X} SpEL, matching runJobManifest's contract).
      contextMap.put(OUTPUT_KEY_PROPERTY_FILE_CONTENTS, perJob);
      outputs.put(OUTPUT_KEY_PROPERTY_FILE_CONTENTS, perJob);
      // Flatten single-Job properties to top-level outputs only. Never flatten into contextMap —
      // it carries the task's own bookkeeping keys (stableManifests, failedManifests, exception,
      // warnings, replicaSetPerDeployment, manifestsMetadataByNamespace) that a colliding Job
      // property name could silently overwrite.
      if (state.jobs.size() == 1) {
        Map<String, Object> singleJobProps = perJob.values().iterator().next();
        List<String> flattenedKeys = new ArrayList<>();
        for (Map.Entry<String, Object> e : singleJobProps.entrySet()) {
          // Skip the task's own diagnostic output keys so a Job emitting a SPINNAKER_PROPERTY_*
          // with one of those names doesn't silently clobber them (e.g. wiping out the
          // propertyFileContents map we just wrote).
          if (RESERVED_OUTPUT_KEYS.contains(e.getKey())) {
            log.warn(
                "Job property '{}' collides with a reserved output key and was skipped to "
                    + "preserve task diagnostics.",
                e.getKey());
            continue;
          }
          outputs.put(e.getKey(), e.getValue());
          flattenedKeys.add(e.getKey());
        }
        contextMap.put(CONTEXT_KEY_FLATTENED_KEYS, flattenedKeys);
      }
    }
    if (!state.errors.isEmpty()) {
      contextMap.put(OUTPUT_KEY_CAPTURE_ERRORS, state.errors);
      outputs.put(OUTPUT_KEY_CAPTURE_ERRORS, state.errors);
    }
  }

  private static String noPropertiesMessage(String propertyFile) {
    return "No properties captured from container '" + propertyFile + "'";
  }

  private static boolean containsManifest(List<Map<String, String>> manifests, JobRef job) {
    return manifests.stream()
        .anyMatch(
            m ->
                job.namespace().equals(m.get("location"))
                    && (JOB_KIND_PREFIX + job.jobName()).equals(m.get("manifestName")));
  }

  private static int readCaptureRetries(StageExecution stage) {
    Map<String, Object> stageContext = stage.getContext();
    Object stored =
        stageContext.containsKey(CONTEXT_KEY_CAPTURE_RETRIES)
            ? stageContext.get(CONTEXT_KEY_CAPTURE_RETRIES)
            : null;
    return stored instanceof Number ? ((Number) stored).intValue() : 0;
  }

  @SuppressWarnings("unchecked")
  private static <V> Map<String, V> readStoredMap(StageExecution stage, String key) {
    // StageContext.get and getCurrentOnly both fall back to ancestor stages' outputs, which use
    // these same keys; containsKey checks only this stage's own context.
    Map<String, Object> stageContext = stage.getContext();
    Object stored = stageContext.containsKey(key) ? stageContext.get(key) : null;
    return stored instanceof Map ? new LinkedHashMap<>((Map<String, V>) stored) : Map.of();
  }

  /** Capture results accumulated across polls; inactive (no jobs) unless a Job is captured. */
  private static class CaptureState {
    final List<JobRef> jobs = new ArrayList<>();
    final Map<String, Map<String, Object>> perJob = new LinkedHashMap<>();
    final Map<String, String> errors = new LinkedHashMap<>();
    // Jobs whose capture hit a retryable error; deliberately not persisted so the next poll
    // retries.
    final Map<String, KubernetesJobLogCapturer.FetchResult> retryable = new LinkedHashMap<>();
    String appName;

    void putStateInto(Map<String, Object> contextMap) {
      if (!perJob.isEmpty()) {
        contextMap.put(OUTPUT_KEY_PROPERTY_FILE_CONTENTS, perJob);
      }
      if (!errors.isEmpty()) {
        contextMap.put(OUTPUT_KEY_CAPTURE_ERRORS, errors);
      }
    }
  }

  private static String resolveAppNameForCapture(StageExecution stage) {
    // Mirror WaitOnJobCompletion.groovy's Groovy-truthy chain: skip blank strings, not just null.
    Object moniker = stage.getContext().get("moniker");
    if (moniker instanceof Map) {
      String app = trimToNull(((Map<?, ?>) moniker).get("app"));
      if (app != null) {
        return app;
      }
    }
    String stageApp = trimToNull(stage.getContext().get("application"));
    if (stageApp != null) {
      return stageApp;
    }
    return stage.getExecution().getApplication();
  }

  private static String trimToNull(Object value) {
    if (value == null) return null;
    String s = value.toString().trim();
    return s.isEmpty() ? null : s;
  }

  /** Holds the (namespace, jobName) pair extracted from a "<kind> <name>" manifest entry. */
  private record JobRef(String namespace, String jobName) {}
}
