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

import static com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE;
import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.spinnaker.kork.artifacts.model.Artifact;
import com.netflix.spinnaker.kork.artifacts.model.ExpectedArtifact;
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus;
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution;
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution;
import com.netflix.spinnaker.orca.pipeline.model.DefaultTrigger;
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl;
import com.netflix.spinnaker.orca.pipeline.model.PipelineTrigger;
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ExecutionSummaryProjectorTest {

  private static StageExecution stage(
      PipelineExecution execution, String type, ExecutionStatus status, Map<String, Object> ctx) {
    StageExecution stage = new StageExecutionImpl(execution, type, type, new HashMap<>(ctx));
    stage.setStatus(status);
    execution.getStages().add(stage);
    return stage;
  }

  @Test
  void summaryDoesNotCarryStageContextOrTriggerValues() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    DefaultTrigger trigger = new DefaultTrigger("manual");
    trigger.getParameters().put("huge", "x".repeat(100_000));
    execution.setTrigger(trigger);
    stage(execution, "wait", ExecutionStatus.SUCCEEDED, Map.of("secret", "x".repeat(100_000)));

    ExecutionSummary summary = ExecutionSummaryProjector.project(execution);

    assertThat(summary.getTrigger().getParameterCount()).isEqualTo(1);
    assertThat(summary.getStages()).hasSize(1);
    assertThat(summary.toString()).doesNotContain("xxxxxxxxxx");
  }

  @Test
  void failedStageIdsIncludeTerminalAndFailedContinueInOrder() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    StageExecution first = stage(execution, "a", ExecutionStatus.FAILED_CONTINUE, Map.of());
    stage(execution, "b", ExecutionStatus.SUCCEEDED, Map.of());
    StageExecution third = stage(execution, "c", ExecutionStatus.TERMINAL, Map.of());

    assertThat(ExecutionSummaryProjector.project(execution).getFailedStageIds())
        .containsExactly(first.getId(), third.getId());
  }

  @Test
  void failureMessageIsFirstLineClampedWithTruncationFlag() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    String longLine = "e".repeat(500);
    StageExecution stage =
        stage(
            execution,
            "deploy",
            ExecutionStatus.TERMINAL,
            Map.of("exception", Map.of("details", Map.of("error", longLine + "\nsecond line"))));

    StageHints hints = ExecutionSummaryProjector.hints(stage);

    assertThat(hints.getFailureMessage())
        .hasSize(ExecutionSummaryProjector.MAX_FAILURE_MESSAGE_CHARS);
    assertThat(hints.getFailureMessage()).endsWith(ExecutionSummaryProjector.ELLIPSIS);
    assertThat(hints.isFailureMessageTruncated()).isTrue();
  }

  @Test
  void shortSingleLineFailureMessageIsNotTruncated() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    StageExecution stage =
        stage(
            execution,
            "deploy",
            ExecutionStatus.TERMINAL,
            Map.of("exception", Map.of("details", Map.of("error", "quota exceeded"))));

    StageHints hints = ExecutionSummaryProjector.hints(stage);

    assertThat(hints.getFailureMessage()).isEqualTo("quota exceeded");
    assertThat(hints.isFailureMessageTruncated()).isFalse();
  }

  @Test
  void failureMessageFallsBackToFailedKatoTaskException() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    StageExecution stage =
        stage(
            execution,
            "deploy",
            ExecutionStatus.TERMINAL,
            Map.of("kato.tasks", List.of(Map.of("exception", Map.of("message", "no capacity")))));

    assertThat(ExecutionSummaryProjector.hints(stage).getFailureMessage()).isEqualTo("no capacity");
  }

  @Test
  void accountsAreCappedAndCounted() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    List<Map<String, Object>> clusters =
        IntStream.range(0, 25)
            .mapToObj(i -> Map.<String, Object>of("account", "acct" + i))
            .toList();
    StageExecution stage =
        stage(execution, "deploy", ExecutionStatus.RUNNING, Map.of("clusters", clusters));

    StageHints hints = ExecutionSummaryProjector.hints(stage);

    assertThat(hints.getAccounts()).hasSize(ExecutionSummaryProjector.MAX_ACCOUNTS);
    assertThat(hints.getAccountCount()).isEqualTo(25);
  }

  @Test
  void countsRequiredArtifactsAndThoseNothingResolved() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    DefaultTrigger trigger = new DefaultTrigger("manual");
    trigger.setResolvedExpectedArtifacts(
        List.of(
            ExpectedArtifact.builder()
                .id("image")
                .matchArtifact(Artifact.builder().type("docker/image").build())
                .boundArtifact(Artifact.builder().type("docker/image").name("web").build())
                .build(),
            ExpectedArtifact.builder()
                .id("config")
                .matchArtifact(Artifact.builder().type("github/file").build())
                .build()));
    execution.setTrigger(trigger);
    StageExecution stage =
        stage(
            execution,
            "deployManifest",
            ExecutionStatus.RUNNING,
            Map.of(
                "requiredArtifactIds", List.of("image", "config"), "manifestArtifactId", "image"));

    StageHints hints = ExecutionSummaryProjector.hints(stage);

    assertThat(hints.getRequiredArtifactCount()).isEqualTo(2);
    assertThat(hints.getUnresolvedArtifactCount()).isEqualTo(1);
  }

  @Test
  void stageWithoutArtifactRequirementsHasNone() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    StageHints hints =
        ExecutionSummaryProjector.hints(
            stage(execution, "wait", ExecutionStatus.RUNNING, Map.of()));

    assertThat(hints.getRequiredArtifactCount()).isZero();
    assertThat(hints.getUnresolvedArtifactCount()).isZero();
  }

  @Test
  void serverGroupsAreFlattenedCappedAndCounted() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    List<String> names = IntStream.range(0, 25).mapToObj(i -> "app-v" + i).toList();
    StageExecution stage =
        stage(
            execution,
            "createServerGroup",
            ExecutionStatus.SUCCEEDED,
            Map.of("deploy.server.groups", Map.of("us-east-1", names)));

    StageHints hints = ExecutionSummaryProjector.hints(stage);

    assertThat(hints.getServerGroups()).hasSize(ExecutionSummaryProjector.MAX_SERVER_GROUPS);
    assertThat(hints.getServerGroups().get(0)).isEqualTo("us-east-1/app-v0");
    assertThat(hints.getServerGroupCount()).isEqualTo(25);
  }

  @Test
  void waitStageHintCarriesConfiguredSeconds() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    StageExecution wait = stage(execution, "wait", ExecutionStatus.RUNNING, Map.of("waitTime", 90));
    StageExecution other =
        stage(execution, "deploy", ExecutionStatus.RUNNING, Map.of("waitTime", 90));

    assertThat(ExecutionSummaryProjector.hints(wait).getWaitSeconds()).isEqualTo(90L);
    assertThat(ExecutionSummaryProjector.hints(other).getWaitSeconds()).isNull();
  }

  @Test
  void pipelineStageHintNamesTheChildExecution() {
    PipelineExecution execution = new PipelineExecutionImpl(PIPELINE, "myapp");
    StageExecution stage =
        stage(execution, "pipeline", ExecutionStatus.RUNNING, Map.of("executionId", "01CHILD"));

    assertThat(ExecutionSummaryProjector.hints(stage).getChildExecutionId()).isEqualTo("01CHILD");
  }

  @Test
  void parentIsDerivedFromPipelineTrigger() {
    PipelineExecution parent = new PipelineExecutionImpl(PIPELINE, "other");
    StageExecution parentStage = stage(parent, "pipeline", ExecutionStatus.RUNNING, Map.of());
    PipelineExecution child = new PipelineExecutionImpl(PIPELINE, "myapp");
    child.setTrigger(
        new PipelineTrigger(
            "pipeline",
            null,
            "u",
            new HashMap<>(),
            new ArrayList<>(),
            new ArrayList<>(),
            false,
            false,
            false,
            parent,
            parentStage.getId()));

    ParentSummary summary = ExecutionSummaryProjector.project(child).getParent();

    assertThat(summary.getExecutionId()).isEqualTo(parent.getId());
    assertThat(summary.getApplication()).isEqualTo("other");
    assertThat(summary.getStageId()).isEqualTo(parentStage.getId());
    assertThat(summary.getRelation()).isEqualTo("stage");
  }

  private static PipelineExecution childOf(PipelineExecution parent, String application) {
    StageExecution parentStage = stage(parent, "pipeline", ExecutionStatus.RUNNING, Map.of());
    PipelineExecution child = new PipelineExecutionImpl(PIPELINE, application);
    child.setTrigger(
        new PipelineTrigger(
            "pipeline",
            null,
            "u",
            new HashMap<>(),
            new ArrayList<>(),
            new ArrayList<>(),
            false,
            false,
            false,
            parent,
            parentStage.getId()));
    return child;
  }

  @Test
  void rootExecutionIdIsTheTopmostAncestorOrSelf() {
    PipelineExecution root = new PipelineExecutionImpl(PIPELINE, "a");
    PipelineExecution middle = childOf(root, "b");
    PipelineExecution leaf = childOf(middle, "c");

    assertThat(ExecutionSummaryProjector.project(leaf).getRootExecutionId())
        .isEqualTo(root.getId());
    assertThat(ExecutionSummaryProjector.project(middle).getRootExecutionId())
        .isEqualTo(root.getId());
    assertThat(ExecutionSummaryProjector.project(root).getRootExecutionId())
        .isEqualTo(root.getId());
  }

  @Test
  void rootExecutionIdWalkIsBounded() {
    PipelineExecution current = new PipelineExecutionImpl(PIPELINE, "a");
    PipelineExecution top = current;
    for (int i = 0; i < ExecutionSummaryProjector.MAX_ANCESTOR_HOPS + 5; i++) {
      current = childOf(current, "a");
    }

    String root = ExecutionSummaryProjector.project(current).getRootExecutionId();

    assertThat(root).isNotNull().isNotEqualTo(top.getId());
  }

  @Test
  void parentAndRootInAnUnreadableApplicationAreRedacted() {
    PipelineExecution root = new PipelineExecutionImpl(PIPELINE, "secret");
    PipelineExecution middle = childOf(root, "myapp");
    PipelineExecution leaf = childOf(middle, "myapp");

    ExecutionSummary summary =
        ExecutionSummaryProjector.project(leaf, application -> "myapp".equals(application));

    assertThat(summary.getParent().getExecutionId()).isEqualTo(middle.getId());
    assertThat(summary.getRootExecutionId()).isNull();

    ExecutionSummary child =
        ExecutionSummaryProjector.project(middle, application -> "myapp".equals(application));
    assertThat(child.getParent().isDenied()).isTrue();
    assertThat(child.getParent().getExecutionId()).isNull();
    assertThat(child.getParent().getApplication()).isNull();
    assertThat(child.getParent().getStageId()).isNull();
    assertThat(child.getParent().getRelation()).isEqualTo("stage");
    assertThat(child.getRootExecutionId()).isNull();
  }

  @Test
  void pipelineCompletionTriggerHasNoStage() {
    PipelineExecution parent = new PipelineExecutionImpl(PIPELINE, "myapp");
    PipelineExecution child = new PipelineExecutionImpl(PIPELINE, "myapp");
    child.setTrigger(
        new PipelineTrigger(
            "pipeline",
            null,
            "u",
            new HashMap<>(),
            new ArrayList<>(),
            new ArrayList<>(),
            false,
            false,
            false,
            parent,
            null));

    assertThat(ExecutionSummaryProjector.project(child).getParent().getRelation())
        .isEqualTo("trigger");
  }
}
