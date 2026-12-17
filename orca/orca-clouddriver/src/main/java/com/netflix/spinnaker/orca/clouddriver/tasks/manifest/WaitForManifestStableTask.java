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

  private static final String JOB_KIND_PREFIX = "job ";
  private static final String OUTPUT_KEY_PROPERTY_FILE_CONTENTS = "propertyFileContents";
  private static final String OUTPUT_KEY_CAPTURE_ERRORS = "propertyFileCaptureErrors";
  private static final String CONTEXT_KEY_FLATTENED_KEYS = "propertyFileFlattenedKeys";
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

    if (anyIncomplete) {
      return TaskResult.builder(ExecutionStatus.RUNNING)
          .context(newContext)
          .outputs(new HashMap<>())
          .build();
    }

    ExecutionStatus finalStatus =
        failedManifests.isEmpty() ? ExecutionStatus.SUCCEEDED : ExecutionStatus.TERMINAL;

    // Capture on both SUCCEEDED and TERMINAL; pod logs from a failed Job are valuable diagnostics.
    Map<String, Object> contextMap = new HashMap<>(newContext);
    Map<String, Object> outputs = new HashMap<>();
    captureJobLogsIfRequested(
        stage, context, deployedManifests, account, finalStatus, contextMap, outputs);
    return TaskResult.builder(finalStatus).context(contextMap).outputs(outputs).build();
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
   * Writes captured property-file contents into {@code propertyFileContents} (keyed by Job name;
   * single-Job stages also flatten to top-level for SpEL convenience). Per-Job fetch failures land
   * in {@code propertyFileCaptureErrors} so operators can distinguish "Job emitted no properties"
   * from "log capture failed".
   *
   * <p>{@code WaitForManifestStableTask} is the stabilize task for several stage types
   * (DeployManifest, DeployCloudrunManifest, Disable/Enable/Patch/Scale/ResumeRollout/UndoRollout).
   * Capture is gated on {@code propertyFile} and on the presence of a {@code "job <name>"} entry in
   * {@code manifestNamesByNamespace}; for non-Job stages this short-circuits with zero kubectl
   * calls.
   */
  private void captureJobLogsIfRequested(
      StageExecution stage,
      WaitForManifestStableContext context,
      Map<String, List<String>> deployedManifests,
      String account,
      ExecutionStatus status,
      Map<String, Object> contextMap,
      Map<String, Object> outputs) {
    String propertyFile = context.getPropertyFile();
    if (propertyFile == null || propertyFile.isEmpty()) {
      return;
    }

    // Collect (namespace, jobName) pairs for all Job manifests in the stage.
    List<JobRef> jobs = new ArrayList<>();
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
        jobs.add(new JobRef(namespace, jobName));
      }
    }
    if (jobs.isEmpty()) {
      return;
    }

    boolean failOnEmpty = context.isFailOnEmptyOutput();
    String appName = resolveAppNameForCapture(stage);

    Map<String, Map<String, Object>> perJob = new LinkedHashMap<>();
    Map<String, String> captureErrors = new LinkedHashMap<>();

    for (JobRef job : jobs) {
      KubernetesJobLogCapturer.FetchResult fetched =
          jobLogCapturer.capture(
              appName,
              account,
              job.namespace(),
              // Re-prefix the bare jobName with "job " — kubernetes is the only provider that
              // surfaces manifests here, and KubernetesCoordinates expects "<kind> <name>".
              JOB_KIND_PREFIX + job.jobName(),
              propertyFile,
              /* knownJobStatus= */ null,
              // Match the capturer's documented SUCCEEDED-only pod-fallback rationale. Primary
              // fetch still runs on TERMINAL, preserving failure-path diagnostics.
              /* tryPodFallback= */ status == ExecutionStatus.SUCCEEDED);

      // Namespace-prefixed key disambiguates the rare case of same-named Jobs in different
      // namespaces within a single stage. Format: "<namespace>/<jobName>".
      String jobKey = job.namespace() + "/" + job.jobName();
      if (fetched.properties().isEmpty()) {
        if (fetched.error() != null) {
          captureErrors.put(jobKey, fetched.error());
        }
        if (failOnEmpty && status == ExecutionStatus.SUCCEEDED) {
          // If strict-mode (fail on empty output) throw only when the stage is otherwise SUCCEEDED
          // - never compound a
          // TERMINAL outcome with a capture-side exception. Append the captured fetch error
          // (when present) so operators see the underlying cause rather than just the generic
          // missing/empty/invalid message.
          String errorSuffix = fetched.error() != null ? ". Error: " + fetched.error() : "";
          throw new ConfigurationException(
              String.format(
                  "Expected properties file: %s in job: %s, application: %s, location: %s, "
                      + "account: %s but it was either missing, empty or contained invalid syntax%s",
                  propertyFile, job.jobName(), appName, job.namespace(), account, errorSuffix));
        }
        log.warn(
            "No property file contents captured for job {} in namespace {}, account {} "
                + "(propertyFile={}). Continuing because failOnEmptyOutput is not set.",
            job.jobName(),
            job.namespace(),
            account,
            propertyFile);
        continue;
      }
      perJob.put(jobKey, fetched.properties());
    }

    if (!perJob.isEmpty()) {
      // propertyFileContents goes into context (for #stage().context.propertyFileContents.X SpEL)
      // AND into outputs (for ${outputs.X} SpEL, matching runJobManifest's contract).
      contextMap.put(OUTPUT_KEY_PROPERTY_FILE_CONTENTS, perJob);
      outputs.put(OUTPUT_KEY_PROPERTY_FILE_CONTENTS, perJob);
      // Flatten single-Job properties to top-level outputs only. Never flatten into contextMap —
      // it carries the task's own bookkeeping keys (stableManifests, failedManifests, exception,
      // warnings, replicaSetPerDeployment, manifestsMetadataByNamespace) that a colliding Job
      // property name could silently overwrite.
      if (jobs.size() == 1) {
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
    if (!captureErrors.isEmpty()) {
      contextMap.put(OUTPUT_KEY_CAPTURE_ERRORS, captureErrors);
      outputs.put(OUTPUT_KEY_CAPTURE_ERRORS, captureErrors);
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
