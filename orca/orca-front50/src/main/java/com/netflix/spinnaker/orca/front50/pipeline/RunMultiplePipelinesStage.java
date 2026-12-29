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

package com.netflix.spinnaker.orca.front50.pipeline;

import static com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE;
import static java.util.Collections.emptyMap;

import com.netflix.spinnaker.orca.api.pipeline.CancellableStage;
import com.netflix.spinnaker.orca.api.pipeline.graph.StageDefinitionBuilder;
import com.netflix.spinnaker.orca.api.pipeline.graph.TaskNode;
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution;
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution;
import com.netflix.spinnaker.orca.front50.tasks.MonitorMultiplePipelinesTask;
import com.netflix.spinnaker.orca.front50.tasks.ParsePipelinesYamlTask;
import com.netflix.spinnaker.orca.front50.tasks.RunMultiplePipelinesTask;
import com.netflix.spinnaker.orca.front50.tasks.SaveOutputsForDetailsTask;
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository;
import java.util.List;
import javax.annotation.Nonnull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Triggers a set of child pipelines described by a YAML document, honoring their declared
 * dependency ordering. Originally contributed as the Armory.RunMultiplePipelines plugin
 * (https://github.com/armory-plugins/spinnaker-multiple-pipelines).
 */
@Component
public class RunMultiplePipelinesStage implements StageDefinitionBuilder, CancellableStage {

  public static final String PIPELINE_CONFIG_TYPE = "runMultiplePipelines";

  private final Logger log = LoggerFactory.getLogger(getClass());

  private final ExecutionRepository executionRepository;

  public RunMultiplePipelinesStage(ExecutionRepository executionRepository) {
    this.executionRepository = executionRepository;
  }

  @Override
  public void taskGraph(@Nonnull StageExecution stage, @Nonnull TaskNode.Builder builder) {
    builder.withTask("parsePipelinesYamlTask", ParsePipelinesYamlTask.class);
    builder.withLoop(
        sub -> {
          sub.withTask("runMultiplePipelines", RunMultiplePipelinesTask.class);
          sub.withTask("monitorMultiplePipelinesTask", MonitorMultiplePipelinesTask.class);
        });
    builder.withTask("saveOutputsForDetailsTask", SaveOutputsForDetailsTask.class);
  }

  /**
   * Cancels the children of the current level. The children of earlier levels have already
   * completed, and later levels are never triggered once the stage is canceled.
   */
  @Override
  public CancellableStage.Result cancel(StageExecution stage) {
    log.info(
        "Cancelling stage (stageId: {}, executionId: {})",
        stage.getId(),
        stage.getExecution().getId());

    if (stage.getContext().get("executionIds") instanceof List<?> executionIds) {
      executionIds.stream()
          .filter(String.class::isInstance)
          .map(String.class::cast)
          .forEach(executionId -> cancelChild(stage, executionId));
    }

    return new CancellableStage.Result(stage, emptyMap());
  }

  private void cancelChild(StageExecution stage, String executionId) {
    try {
      PipelineExecution childPipeline = executionRepository.retrieve(PIPELINE, executionId);
      // This is also called when the stage has failed, so leave children that finished untouched
      if (!childPipeline.isCanceled() && !childPipeline.getStatus().isComplete()) {
        // flag the child pipeline as canceled (actual cancellation will happen asynchronously)
        executionRepository.cancel(PIPELINE, executionId, "parent pipeline", null);
      }
    } catch (Exception e) {
      // keep going, so that one failure doesn't leave the other children running
      log.error("Failed to cancel child pipeline {} of stage {}", executionId, stage.getId(), e);
    }
  }
}
