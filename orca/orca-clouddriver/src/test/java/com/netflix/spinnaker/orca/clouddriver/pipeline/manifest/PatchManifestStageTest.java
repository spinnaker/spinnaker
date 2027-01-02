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

package com.netflix.spinnaker.orca.clouddriver.pipeline.manifest;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Streams;
import com.netflix.spinnaker.orca.api.pipeline.graph.TaskNode;
import com.netflix.spinnaker.orca.clouddriver.tasks.manifest.WaitForManifestStableTask;
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

final class PatchManifestStageTest {

  private final PatchManifestStage stage = new PatchManifestStage();

  @Test
  void includesWaitForManifestStableByDefault() {
    List<String> taskNames = taskNamesFor(Map.of());
    assertThat(taskNames).contains(WaitForManifestStableTask.TASK_NAME);
  }

  @Test
  void includesWaitForManifestStableWhenSkipFlagIsFalse() {
    List<String> taskNames = taskNamesFor(Map.of("skipWaitForStable", false));
    assertThat(taskNames).contains(WaitForManifestStableTask.TASK_NAME);
  }

  @Test
  void omitsWaitForManifestStableWhenSkipFlagIsTrue() {
    List<String> taskNames = taskNamesFor(Map.of("skipWaitForStable", true));
    assertThat(taskNames).doesNotContain(WaitForManifestStableTask.TASK_NAME);
  }

  @Test
  void omitsOnlyWaitForManifestStableWhenSkipFlagIsTrue() {
    List<String> defaultTasks = taskNamesFor(Map.of());
    List<String> skippedTasks = taskNamesFor(Map.of("skipWaitForStable", true));

    List<String> expected =
        defaultTasks.stream()
            .filter(name -> !WaitForManifestStableTask.TASK_NAME.equals(name))
            .collect(Collectors.toList());

    assertThat(skippedTasks).containsExactlyElementsOf(expected);
  }

  private List<String> taskNamesFor(Map<String, Object> context) {
    StageExecutionImpl execution = new StageExecutionImpl();
    execution.setType(PatchManifestStage.PIPELINE_CONFIG_TYPE);
    execution.getContext().putAll(context);

    TaskNode.TaskGraph graph = stage.buildTaskGraph(execution);

    return ImmutableList.copyOf(
        Streams.stream(graph)
            .filter(node -> node instanceof TaskNode.TaskDefinition)
            .map(node -> ((TaskNode.TaskDefinition) node).getName())
            .collect(Collectors.toList()));
  }
}
