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

package com.netflix.spinnaker.orca.pipeline.summary;

import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus;
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution;
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution;
import com.netflix.spinnaker.orca.api.pipeline.models.Trigger;
import com.netflix.spinnaker.orca.pipeline.model.BuildInfo;
import com.netflix.spinnaker.orca.pipeline.model.ConcourseTrigger;
import com.netflix.spinnaker.orca.pipeline.model.JenkinsTrigger;
import com.netflix.spinnaker.orca.pipeline.model.PipelineTrigger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Computes an {@link ExecutionSummary} from a fully loaded execution. This is the "projection
 * fallback": it does not make Orca read less, it makes what leaves Orca small and bounded. Limits
 * are enforced here, once, so no value in a summary can exceed them.
 */
public final class ExecutionSummaryProjector {
  static final int MAX_FAILURE_MESSAGE_CHARS = 256;
  static final int MAX_LABEL_LINES = 3;
  static final int MAX_LABEL_LINE_CHARS = 120;
  static final int MAX_ACCOUNTS = 10;
  static final int MAX_SERVER_GROUPS = 10;
  static final int MAX_TRIGGER_TEXT_CHARS = 200;
  static final int MAX_ANCESTOR_HOPS = 10;
  static final String ELLIPSIS = "…";

  private ExecutionSummaryProjector() {}

  public static ExecutionSummary project(PipelineExecution execution) {
    return project(execution, application -> true);
  }

  /**
   * @param canReadApplication whether the caller may read an application's executions; the parent
   *     and root are named only for applications it accepts, so a summary does not disclose
   *     executions of applications the caller cannot see
   */
  public static ExecutionSummary project(
      PipelineExecution execution, Predicate<String> canReadApplication) {
    List<StageSummary> stages =
        execution.getStages().stream()
            .map(ExecutionSummaryProjector::project)
            .collect(Collectors.toList());

    // TODO: also include STOPPED stages that caused the failure (execution summary plan, 3.1)
    List<String> failedStageIds =
        execution.getStages().stream()
            .filter(
                s ->
                    s.getStatus() == ExecutionStatus.TERMINAL
                        || s.getStatus() == ExecutionStatus.FAILED_CONTINUE)
            .map(StageExecution::getId)
            .collect(Collectors.toList());

    Trigger trigger = execution.getTrigger();
    String user =
        execution.getAuthentication() != null
            ? execution.getAuthentication().getUser()
            : trigger == null ? null : trigger.getUser();
    return ExecutionSummary.builder()
        .id(execution.getId())
        .application(execution.getApplication())
        .name(execution.getName())
        .pipelineConfigId(execution.getPipelineConfigId())
        .status(execution.getStatus())
        .buildTime(execution.getBuildTime())
        .startTime(execution.getStartTime())
        .endTime(execution.getEndTime())
        .failedStageIds(failedStageIds)
        .parent(parent(trigger, canReadApplication))
        .rootExecutionId(rootExecutionId(execution, canReadApplication))
        .canceledBy(execution.getCanceledBy())
        .cancellationReason(execution.getCancellationReason())
        .limitConcurrent(execution.isLimitConcurrent())
        .keepWaitingPipelines(execution.isKeepWaitingPipelines())
        .user(user)
        .trigger(trigger == null ? null : project(trigger))
        .stages(stages)
        .build();
  }

  static StageSummary project(StageExecution stage) {
    Map<String, Object> context = stage.getContext();
    Object cloudProvider =
        context.get("cloudProvider") != null
            ? context.get("cloudProvider")
            : context.get("cloudProviderType");
    return StageSummary.builder()
        .id(stage.getId())
        .refId(stage.getRefId())
        .name(stage.getName())
        .type(stage.getType())
        .status(stage.getStatus())
        .startTime(stage.getStartTime())
        .endTime(stage.getEndTime())
        .requisiteStageRefIds(stage.getRequisiteStageRefIds())
        .parentStageId(stage.getParentStageId())
        .syntheticStageOwner(stage.getSyntheticStageOwner())
        .group(text(context.get("group")))
        .comments(text(context.get("comments")))
        .alias(text(context.get("alias")))
        .cloudProvider(text(cloudProvider))
        .hints(hints(stage))
        .build();
  }

  static StageHints hints(StageExecution stage) {
    Map<String, Object> context = stage.getContext();
    List<String> accounts = accounts(context);

    String failureMessage = failureMessage(stage);
    boolean truncated = false;
    if (failureMessage != null) {
      String firstLine = firstLine(failureMessage);
      truncated =
          firstLine.length() < failureMessage.trim().length()
              || firstLine.length() > MAX_FAILURE_MESSAGE_CHARS;
      failureMessage = clamp(firstLine, MAX_FAILURE_MESSAGE_CHARS);
    }

    List<String> serverGroups = serverGroups(context);
    Set<String> required = requiredArtifactIds(context);
    Set<String> bound = required.isEmpty() ? Set.of() : boundArtifactIds(stage.getExecution());
    return StageHints.builder()
        .requiredArtifactCount(required.size())
        .unresolvedArtifactCount((int) required.stream().filter(id -> !bound.contains(id)).count())
        .serverGroups(
            new ArrayList<>(
                serverGroups.subList(0, Math.min(serverGroups.size(), MAX_SERVER_GROUPS))))
        .serverGroupCount(serverGroups.size())
        .waitSeconds("wait".equalsIgnoreCase(stage.getType()) ? waitSeconds(context) : null)
        .accounts(new ArrayList<>(accounts.subList(0, Math.min(accounts.size(), MAX_ACCOUNTS))))
        .accountCount(accounts.size())
        .labelLines(labelLines(context))
        .failureMessage(failureMessage)
        .failureMessageTruncated(truncated)
        .childExecutionId(
            "pipeline".equalsIgnoreCase(stage.getType()) ? text(context.get("executionId")) : null)
        .artifactCount(size(context.get("artifacts")))
        .manifestCount(size(context.get("manifests")))
        .build();
  }

  /**
   * Ids of the expected artifacts a stage refers to: values of keys such as requiredArtifactIds,
   * manifestArtifactId and the ids inside inputArtifacts. Only the top level of the context is
   * read.
   */
  static Set<String> requiredArtifactIds(Map<String, Object> context) {
    Set<String> ids = new LinkedHashSet<>();
    for (Map.Entry<String, Object> entry : context.entrySet()) {
      String key = entry.getKey().toLowerCase();
      Object value = entry.getValue();
      if (key.endsWith("artifactid") || key.endsWith("artifactids")) {
        if (value instanceof Collection<?> values) {
          values.forEach(v -> addIfPresent(ids, v));
        } else {
          addIfPresent(ids, value);
        }
      } else if (key.equals("inputartifacts") && value instanceof Collection<?> inputs) {
        for (Object input : inputs) {
          if (input instanceof Map<?, ?> map) {
            addIfPresent(ids, map.get("id"));
          }
        }
      }
    }
    return ids;
  }

  /** Expected artifacts that resolved to an artifact, from the trigger and stage outputs. */
  private static Set<String> boundArtifactIds(PipelineExecution execution) {
    Set<String> bound = new HashSet<>();
    if (execution == null) {
      return bound;
    }
    Trigger trigger = execution.getTrigger();
    if (trigger != null && trigger.getResolvedExpectedArtifacts() != null) {
      trigger.getResolvedExpectedArtifacts().stream()
          .filter(e -> e.getBoundArtifact() != null)
          .forEach(e -> bound.add(e.getId()));
    }
    for (StageExecution other : execution.getStages()) {
      if (other.getOutputs().get("resolvedExpectedArtifacts") instanceof Collection<?> resolved) {
        for (Object item : resolved) {
          if (item instanceof Map<?, ?> map && map.get("boundArtifact") != null) {
            addIfPresent(bound, map.get("id"));
          }
        }
      }
    }
    return bound;
  }

  /** deploy.server.groups is a map of region to server group names. */
  private static List<String> serverGroups(Map<String, Object> context) {
    List<String> groups = new ArrayList<>();
    if (context.get("deploy.server.groups") instanceof Map<?, ?> byRegion) {
      for (Map.Entry<?, ?> entry : byRegion.entrySet()) {
        if (entry.getValue() instanceof Collection<?> names) {
          for (Object name : names) {
            String text = text(name);
            if (text != null && !text.isEmpty()) {
              groups.add(clamp(entry.getKey() + "/" + text, MAX_LABEL_LINE_CHARS));
            }
          }
        }
      }
    }
    return groups;
  }

  private static Long waitSeconds(Map<String, Object> context) {
    return context.get("waitTime") instanceof Number number ? number.longValue() : null;
  }

  private static List<String> accounts(Map<String, Object> context) {
    Set<String> accounts = new LinkedHashSet<>();
    for (String key : List.of("account", "credentials", "targetAccount")) {
      addIfPresent(accounts, context.get(key));
    }
    if (context.get("clusters") instanceof Collection<?> clusters) {
      for (Object cluster : clusters) {
        if (cluster instanceof Map<?, ?> map) {
          addIfPresent(accounts, map.get("account"));
        }
      }
    }
    return new ArrayList<>(accounts);
  }

  private static void addIfPresent(Set<String> values, Object value) {
    String text = text(value);
    if (text != null && !text.isEmpty()) {
      values.add(text);
    }
  }

  private static List<String> labelLines(Map<String, Object> context) {
    List<String> lines = new ArrayList<>();
    String job = text(context.get("job"));
    if (job != null) {
      String number = text(context.get("buildNumber"));
      lines.add(number == null ? job : job + " #" + number);
    }
    String image = text(context.get("ami"));
    if (image != null) {
      lines.add(image);
    }
    return lines.stream()
        .limit(MAX_LABEL_LINES)
        .map(line -> clamp(firstLine(line), MAX_LABEL_LINE_CHARS))
        .collect(Collectors.toList());
  }

  /** The first failure text found: the stage exception, then the first failed Clouddriver task. */
  private static String failureMessage(StageExecution stage) {
    Map<String, Object> context = stage.getContext();
    if (context.get("exception") instanceof Map<?, ?> exception
        && exception.get("details") instanceof Map<?, ?> details) {
      String error = text(details.get("error"));
      if (error != null && !error.isBlank()) {
        return error;
      }
      if (details.get("errors") instanceof List<?> errors && !errors.isEmpty()) {
        String first = text(errors.get(0));
        if (first != null && !first.isBlank()) {
          return first;
        }
      }
    }
    if (context.get("kato.tasks") instanceof List<?> katoTasks) {
      for (Object task : katoTasks) {
        if (task instanceof Map<?, ?> map && map.get("exception") instanceof Map<?, ?> exception) {
          String message = text(exception.get("message"));
          if (message != null && !message.isBlank()) {
            return message;
          }
        }
      }
    }
    return null;
  }

  static TriggerSummary project(Trigger trigger) {
    BuildInfo<?> buildInfo = null;
    if (trigger instanceof JenkinsTrigger jenkins) {
      buildInfo = jenkins.getBuildInfo();
    } else if (trigger instanceof ConcourseTrigger concourse) {
      buildInfo = concourse.getBuildInfo();
    }
    Map<String, Object> other = trigger.getOther();
    int expectedArtifacts =
        other != null && other.get("expectedArtifacts") instanceof Collection<?> declared
            ? declared.size()
            : size(trigger.getResolvedExpectedArtifacts());
    return TriggerSummary.builder()
        .type(trigger.getType())
        .user(trigger.getUser())
        .dryRun(trigger.isDryRun())
        .buildInfo(
            buildInfo == null
                ? null
                : TriggerSummary.BuildInfoSummary.builder()
                    .name(clamp(buildInfo.getName(), MAX_TRIGGER_TEXT_CHARS))
                    .number(buildInfo.getNumber())
                    .url(clamp(buildInfo.getUrl(), MAX_TRIGGER_TEXT_CHARS))
                    .build())
        .parameterCount(size(trigger.getParameters()))
        .artifactCount(size(trigger.getArtifacts()))
        .expectedArtifactCount(expectedArtifacts)
        .build();
  }

  private static ParentSummary parent(Trigger trigger, Predicate<String> canReadApplication) {
    if (trigger instanceof PipelineTrigger pipelineTrigger) {
      PipelineExecution parent = pipelineTrigger.getParentExecution();
      String stageId = pipelineTrigger.getParentPipelineStageId();
      String relation = stageId == null ? "trigger" : "stage";
      if (!canReadApplication.test(parent.getApplication())) {
        return ParentSummary.builder().relation(relation).denied(true).build();
      }
      return ParentSummary.builder()
          .executionId(parent.getId())
          .application(parent.getApplication())
          .stageId(stageId)
          .relation(relation)
          .build();
    }
    return null;
  }

  private static String rootExecutionId(
      PipelineExecution execution, Predicate<String> canReadApplication) {
    Set<String> seen = new HashSet<>();
    PipelineExecution current = execution;
    seen.add(current.getId());
    for (int hop = 0; hop < MAX_ANCESTOR_HOPS; hop++) {
      if (!(current.getTrigger() instanceof PipelineTrigger pipelineTrigger)) {
        break;
      }
      PipelineExecution parent = pipelineTrigger.getParentExecution();
      if (parent == null || !seen.add(parent.getId())) {
        break;
      }
      current = parent;
    }
    return canReadApplication.test(current.getApplication()) ? current.getId() : null;
  }

  private static String firstLine(String value) {
    String trimmed = value.trim();
    int newline = trimmed.indexOf('\n');
    return (newline < 0 ? trimmed : trimmed.substring(0, newline)).trim();
  }

  static String clamp(String value, int max) {
    if (value == null || value.length() <= max) {
      return value;
    }
    return value.substring(0, max - ELLIPSIS.length()) + ELLIPSIS;
  }

  private static String text(Object value) {
    return value instanceof CharSequence || value instanceof Number || value instanceof Boolean
        ? String.valueOf(value)
        : null;
  }

  private static int size(Object value) {
    if (value instanceof Collection<?> collection) {
      return collection.size();
    }
    return value instanceof Map<?, ?> map ? map.size() : 0;
  }
}
