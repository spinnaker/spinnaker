/*
 * Copyright 2022 Armory, Inc.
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

package com.netflix.spinnaker.orca.front50.tasks;

import static com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.orca.api.pipeline.OverridableTimeoutRetryableTask;
import com.netflix.spinnaker.orca.api.pipeline.TaskResult;
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus;
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution;
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution;
import com.netflix.spinnaker.orca.config.ExecutionConfigurationProperties;
import com.netflix.spinnaker.orca.front50.multiplepipelines.RunMultiplePipelinesOutputs;
import com.netflix.spinnaker.orca.front50.pipeline.MonitorPipelineStage;
import com.netflix.spinnaker.orca.front50.pipeline.RunMultiplePipelinesStage;
import com.netflix.spinnaker.orca.pipeline.model.PipelineTrigger;
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.annotation.Nonnull;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * This started as a copy of {@link MonitorPipelineTask} with these changes:
 *
 * <p>monitors a list of executions only for the runMultiplePipelines stage type
 *
 * <p>get and update PipelinesExecutions list to refer to it in outputs
 *
 * <p>Originally contributed as part of the Armory.RunMultiplePipelines plugin
 * (https://github.com/armory-plugins/spinnaker-multiple-pipelines).
 */
@Component
public class MonitorMultiplePipelinesTask implements OverridableTimeoutRetryableTask {

  // DeployManifestStage.PIPELINE_CONFIG_TYPE and RunJobManifestStage.PIPELINE_CONFIG_TYPE in
  // orca-clouddriver, which this module cannot depend on
  private static final Set<String> DEPLOY_STAGE_TYPES = Set.of("deployManifest", "runJobManifest");

  private static final Set<String> DEPLOYED_KINDS =
      Set.of("DaemonSet", "Deployment", "StatefulSet");

  private final Logger logger = LoggerFactory.getLogger(MonitorMultiplePipelinesTask.class);

  private final ExecutionRepository executionRepository;
  private final ObjectMapper objectMapper;
  private final ExecutionConfigurationProperties executionConfigurationProperties;

  public MonitorMultiplePipelinesTask(
      ExecutionRepository executionRepository,
      ObjectMapper objectMapper,
      ExecutionConfigurationProperties executionConfigurationProperties) {
    this.executionRepository = executionRepository;
    this.objectMapper = objectMapper;
    this.executionConfigurationProperties = executionConfigurationProperties;
  }

  @Override
  public long getBackoffPeriod() {
    return TimeUnit.SECONDS.toMillis(
        executionConfigurationProperties.getMultipleExecutions().getMonitorBackoffPeriodSeconds());
  }

  @Override
  public long getTimeout() {
    return TimeUnit.HOURS.toMillis(24);
  }

  @Nonnull
  @Override
  public TaskResult execute(@Nonnull StageExecution stage) {
    stage.getContext().putIfAbsent("runMultiplePipelinesOutputs", new LinkedList<>());
    stage
        .getContext()
        .put("monitorBehavior", MonitorPipelineStage.MonitorBehavior.WaitForAllToComplete);
    MonitorPipelineStage.StageParameters stageData =
        stage.mapTo(MonitorPipelineStage.StageParameters.class);

    boolean isLegacyStage = !RunMultiplePipelinesStage.PIPELINE_CONFIG_TYPE.equals(stage.getType());
    List<String> pipelineIds =
        isLegacyStage ? List.of(stageData.executionId) : stageData.executionIds;

    Map<String, MonitorPipelineStage.ChildPipelineStatusDetails> pipelineStatuses =
        new LinkedHashMap<>();
    List<PipelineExecution> childPipelines = new ArrayList<>();
    for (String pipelineId : pipelineIds) {
      PipelineExecution childPipeline = executionRepository.retrieve(PIPELINE, pipelineId);
      childPipelines.add(childPipeline);
      pipelineStatuses.put(pipelineId, getStatusDetails(childPipeline));
    }

    boolean allPipelinesSucceeded =
        childPipelines.stream().allMatch(p -> p.getStatus() == ExecutionStatus.SUCCEEDED);
    // a child that has not started yet is not complete, so it keeps this task running
    boolean allPipelinesCompleted =
        childPipelines.stream().allMatch(p -> p.getStatus().isComplete());
    boolean anyPipelinesFailed =
        childPipelines.stream()
            .anyMatch(p -> effectiveStatus(p.getStatus()) == ExecutionStatus.TERMINAL);

    MonitorPipelineStage.StageResult result = new MonitorPipelineStage.StageResult();
    Map<String, Object> context = new HashMap<>();
    if (isLegacyStage) {
      context.put("status", childPipelines.get(0).getStatus());
    } else {
      result.executionStatuses = pipelineStatuses;
    }

    if (allPipelinesSucceeded) {
      logger.info("All child pipelines SUCCEEDED");
      addOutputs(stage, childPipelines);
      if (hasMoreLevels(stage)) {
        return redirectToNextLevel(stage);
      }
      return buildTaskResult(ExecutionStatus.SUCCEEDED, context, result);
    }

    if (anyPipelinesFailed
        && (allPipelinesCompleted
            || stageData.monitorBehavior == MonitorPipelineStage.MonitorBehavior.FailFast)) {
      logger.info("Some child pipelines FAILED");
      stage.appendErrorMessage(
          "At least one monitored pipeline failed, look for errors in failed pipelines");
      return finishUnsuccessfulLevel(ExecutionStatus.TERMINAL, stage, childPipelines);
    }

    // Finally, if all pipelines completed and we didn't catch that case above it means at least one
    // of those pipelines was CANCELED and we should propagate that result up
    if (allPipelinesCompleted) {
      logger.info("Some child pipelines were CANCELED");
      stage.appendErrorMessage("At least one monitored pipeline was cancelled");
      return finishUnsuccessfulLevel(ExecutionStatus.CANCELED, stage, childPipelines);
    }

    return buildTaskResult(ExecutionStatus.RUNNING, context, result);
  }

  private MonitorPipelineStage.ChildPipelineStatusDetails getStatusDetails(
      PipelineExecution childPipeline) {
    MonitorPipelineStage.ChildPipelineStatusDetails details =
        new MonitorPipelineStage.ChildPipelineStatusDetails();
    details.status = childPipeline.getStatus();
    details.application = childPipeline.getApplication();

    if (childPipeline.getStatus().isHalt()) {
      // indicates a failure of some sort
      List<StageExecution> terminalStages =
          childPipeline.getStages().stream()
              .filter(s -> s.getStatus() == ExecutionStatus.TERMINAL)
              .collect(Collectors.toList());

      details.exception = new MonitorPipelineStage.ChildPipelineException();
      details.exception.details.errors =
          terminalStages.stream()
              .flatMap(
                  s ->
                      getErrorMessages(s)
                          .map(e -> buildExceptionMessage(childPipeline.getName(), e, s)))
              .collect(Collectors.toList());

      if (!terminalStages.isEmpty()) {
        StageExecution haltingStage = terminalStages.get(0);
        details.exception.source.executionId = childPipeline.getId();
        details.exception.source.stageId = haltingStage.getId();
        details.exception.source.stageName = haltingStage.getName();
        details.exception.source.stageIndex = childPipeline.getStages().indexOf(haltingStage);
      }
    }
    return details;
  }

  private static Stream<String> getErrorMessages(StageExecution stage) {
    Object exceptionDetails = getValue(stage.getContext().get("exception"), "details");
    if (ObjectUtils.isNotEmpty(exceptionDetails)) {
      Object errors = getValue(exceptionDetails, "errors");
      return flatten(ObjectUtils.isNotEmpty(errors) ? errors : getValue(exceptionDetails, "error"))
          .map(String::valueOf);
    }

    if (stage.getContext().get("kato.tasks") instanceof Collection<?> katoTasks) {
      return katoTasks.stream()
          .filter(task -> Boolean.TRUE.equals(getValue(getValue(task, "status"), "failed")))
          .map(MonitorMultiplePipelinesTask::getKatoTaskError)
          .filter(StringUtils::isNotEmpty);
    }
    return Stream.empty();
  }

  private static String getKatoTaskError(Object katoTask) {
    Object message = getValue(getValue(katoTask, "exception"), "message");
    if (ObjectUtils.isNotEmpty(message)) {
      return message.toString();
    }
    if (getValue(katoTask, "history") instanceof List<?> history && !history.isEmpty()) {
      return Objects.toString(history.get(history.size() - 1), null);
    }
    return null;
  }

  private static Object getValue(Object map, String key) {
    return map instanceof Map<?, ?> m ? m.get(key) : null;
  }

  private static Stream<Object> flatten(Object value) {
    return value instanceof Collection<?> values
        ? values.stream().flatMap(MonitorMultiplePipelinesTask::flatten)
        : Stream.of(value).map(Object.class::cast);
  }

  private TaskResult finishUnsuccessfulLevel(
      ExecutionStatus status, StageExecution stage, List<PipelineExecution> childPipelines) {
    addOutputs(stage, childPipelines);
    if (Boolean.TRUE.equals(stage.getContext().get("ignoreUncompleted")) && hasMoreLevels(stage)) {
      return redirectToNextLevel(stage);
    }

    // the stage stops here without running SaveOutputsForDetailsTask, so save the outputs now
    stage.getOutputs().clear();
    stage.getContext().remove("orderOfExecutions");
    stage
        .getOutputs()
        .put("executionsList", stage.getContext().remove("runMultiplePipelinesOutputs"));
    return TaskResult.builder(status)
        .context(stage.getContext())
        .outputs(stage.getOutputs())
        .build();
  }

  private static boolean hasMoreLevels(StageExecution stage) {
    return getInt(stage, "levelNumber") < getInt(stage, "orderOfExecutionsSize") - 1;
  }

  private static TaskResult redirectToNextLevel(StageExecution stage) {
    stage.getContext().put("levelNumber", getInt(stage, "levelNumber") + 1);
    return TaskResult.builder(ExecutionStatus.REDIRECT).context(stage.getContext()).build();
  }

  private static int getInt(StageExecution stage, String key) {
    return ((Number) stage.getContext().get(key)).intValue();
  }

  /** Appends a summary of each child to the outputs collected from the previous levels. */
  @SuppressWarnings("unchecked")
  private void addOutputs(StageExecution stage, List<PipelineExecution> childPipelines) {
    // summaries saved by an earlier level are plain maps after the stage is reloaded
    List<Object> outputs = (List<Object>) stage.getContext().get("runMultiplePipelinesOutputs");
    for (PipelineExecution childPipeline : childPipelines) {
      RunMultiplePipelinesOutputs output = new RunMultiplePipelinesOutputs();
      output.setId(childPipeline.getId());
      output.setExecutionIdentifier(getExecutionIdentifier(stage, childPipeline));
      output.setStartTime(childPipeline.getStartTime());
      output.setEndTime(childPipeline.getEndTime());
      output.setStatus(childPipeline.getStatus().toString());
      output.setArtifactCreated(getCreatedArtifact(childPipeline));
      outputs.add(output);
    }
  }

  /**
   * Returns the name that the child has in the YAML document, or null if it can't be determined.
   */
  private String getExecutionIdentifier(StageExecution stage, PipelineExecution childPipeline) {
    Object identifier =
        getValue(stage.getContext().get("executionIdToIdentifier"), childPipeline.getId());
    if (identifier != null) {
      return identifier.toString();
    }

    // Stages that triggered their children before executionIdToIdentifier was introduced only have
    // the identifier in the child's parent trigger
    try {
      PipelineTrigger trigger = (PipelineTrigger) childPipeline.getTrigger();
      Map<String, Object> parentTrigger =
          objectMapper.convertValue(
              trigger.getParentExecution().getTrigger(), new TypeReference<>() {});
      return Objects.toString(parentTrigger.get("executionIdentifier"), null);
    } catch (RuntimeException e) {
      logger.warn(
          "Unable to read the executionIdentifier of child pipeline {}", childPipeline.getId(), e);
      return null;
    }
  }

  /**
   * Describes the manifest deployed by the child, which the rollback actions in the UI need.
   *
   * @return null if the child has no matching deploy stage, or that stage created no artifact
   */
  private RunMultiplePipelinesOutputs.ArtifactCreated getCreatedArtifact(
      PipelineExecution childPipeline) {
    StageExecution deployStage =
        childPipeline.getStages().stream()
            .filter(s -> isDeployStage(childPipeline, s))
            // the last stage wins if several have the same end time
            .reduce(
                (previous, current) ->
                    Comparator.nullsFirst(Comparator.<Long>naturalOrder())
                                .compare(previous.getEndTime(), current.getEndTime())
                            > 0
                        ? previous
                        : current)
            .orElse(null);
    if (deployStage == null) {
      return null;
    }

    List<Map<String, Object>> createdArtifacts =
        toListOfMaps(deployStage.getOutputs().get("outputs.createdArtifacts"));
    List<Map<String, Object>> manifests = toListOfMaps(deployStage.getOutputs().get("manifests"));
    if (createdArtifacts.isEmpty() || manifests.isEmpty()) {
      return null;
    }

    RunMultiplePipelinesOutputs.ArtifactCreated artifactCreated =
        new RunMultiplePipelinesOutputs.ArtifactCreated();
    artifactCreated.setAccount(
        Objects.toString(deployStage.getContext().get("deploy.account.name"), null));
    artifactCreated.setManifestName(
        manifests.get(0).get("kind") + " " + createdArtifacts.get(0).get("name"));
    artifactCreated.setLocation(Objects.toString(createdArtifacts.get(0).get("location"), null));
    return artifactCreated;
  }

  /** Matches the stages that deployed the workload named after the child's "app" parameter. */
  private boolean isDeployStage(PipelineExecution childPipeline, StageExecution stage) {
    if (!DEPLOY_STAGE_TYPES.contains(stage.getType())
        || !StringUtils.startsWith(stage.getName(), "Deploy")
        || stage.getStatus() == ExecutionStatus.SKIPPED) {
      return false;
    }

    Map<String, Object> outputs = stage.getOutputs();
    List<Map<String, Object>> manifests =
        toListOfMaps(outputs.getOrDefault("manifests", outputs.get("outputs.manifests")));
    if (manifests.isEmpty()) {
      return false;
    }

    Object kind = manifests.get(0).get("kind");
    Object name = getValue(manifests.get(0).get("metadata"), "name");
    Object app = childPipeline.getTrigger().getParameters().get("app");
    return kind != null
        && DEPLOYED_KINDS.contains(kind.toString())
        && name != null
        && ObjectUtils.isNotEmpty(app)
        && name.toString().contains(app.toString());
  }

  private List<Map<String, Object>> toListOfMaps(Object value) {
    return value == null
        ? List.of()
        : objectMapper.convertValue(value, new TypeReference<List<Map<String, Object>>>() {});
  }

  private TaskResult buildTaskResult(
      ExecutionStatus status,
      Map<String, Object> context,
      MonitorPipelineStage.StageResult result) {
    return TaskResult.builder(status)
        .context(context)
        .outputs(objectMapper.convertValue(result, new TypeReference<Map<String, Object>>() {}))
        .build();
  }

  private static ExecutionStatus effectiveStatus(ExecutionStatus status) {
    if (!status.isHalt() || status == ExecutionStatus.CANCELED) {
      return status;
    }
    return ExecutionStatus.TERMINAL;
  }

  private static String buildExceptionMessage(
      String pipelineName, String message, StageExecution stage) {
    return String.format(
        "Exception in child pipeline stage (%s: %s): %s",
        pipelineName, StringUtils.defaultIfEmpty(stage.getName(), stage.getType()), message);
  }
}
