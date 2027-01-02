package com.netflix.spinnaker.orca.front50.pipeline;

import static com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.orca.api.pipeline.graph.TaskNode;
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus;
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution;
import com.netflix.spinnaker.orca.front50.tasks.MonitorMultiplePipelinesTask;
import com.netflix.spinnaker.orca.front50.tasks.ParsePipelinesYamlTask;
import com.netflix.spinnaker.orca.front50.tasks.RunMultiplePipelinesTask;
import com.netflix.spinnaker.orca.front50.tasks.SaveOutputsForDetailsTask;
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl;
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl;
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionNotFoundException;
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class RunMultiplePipelinesStageTest {

  @Mock private StageExecution stage;
  @Mock private ExecutionRepository executionRepository;
  private RunMultiplePipelinesStage runMultiplePipelinesStage;

  @BeforeEach
  void setup() {
    runMultiplePipelinesStage = new RunMultiplePipelinesStage(executionRepository);
  }

  @Test
  public void shouldBuildTaskGraphCorrectly() {
    var taskGraph = runMultiplePipelinesStage.buildTaskGraph(stage);
    var taskGraphIterator = taskGraph.iterator();

    var taskDefinition = (TaskNode.TaskDefinition) taskGraphIterator.next();

    assertEquals("parsePipelinesYamlTask", taskDefinition.getName());
    assertEquals(ParsePipelinesYamlTask.class, taskDefinition.getImplementingClass());

    var subTaskGraph = (TaskNode.TaskGraph) taskGraphIterator.next();
    var subTaskGraphIterator = subTaskGraph.iterator();

    var subTaskDefinition = (TaskNode.TaskDefinition) subTaskGraphIterator.next();
    assertEquals("runMultiplePipelines", subTaskDefinition.getName());
    assertEquals(RunMultiplePipelinesTask.class, subTaskDefinition.getImplementingClass());

    subTaskDefinition = (TaskNode.TaskDefinition) subTaskGraphIterator.next();
    assertEquals("monitorMultiplePipelinesTask", subTaskDefinition.getName());
    assertEquals(MonitorMultiplePipelinesTask.class, subTaskDefinition.getImplementingClass());

    taskDefinition = (TaskNode.TaskDefinition) taskGraphIterator.next();

    assertEquals("saveOutputsForDetailsTask", taskDefinition.getName());
    assertEquals(SaveOutputsForDetailsTask.class, taskDefinition.getImplementingClass());
  }

  @Test
  public void shouldCancelOnlyChildrenThatAreStillActive() {
    child("running", ExecutionStatus.RUNNING);
    child("not-started", ExecutionStatus.NOT_STARTED);
    child("succeeded", ExecutionStatus.SUCCEEDED);
    child("already-canceled", ExecutionStatus.RUNNING).setCanceled(true);

    var result =
        runMultiplePipelinesStage.cancel(
            stageWithContext(
                Map.of(
                    "executionIds",
                    List.of("running", "not-started", "succeeded", "already-canceled"))));

    assertEquals("stage-id", result.getStageId());
    verify(executionRepository).cancel(PIPELINE, "running", "parent pipeline", null);
    verify(executionRepository).cancel(PIPELINE, "not-started", "parent pipeline", null);
    for (var id : List.of("running", "not-started", "succeeded", "already-canceled")) {
      verify(executionRepository).retrieve(PIPELINE, id);
    }
    verifyNoMoreInteractions(executionRepository);
  }

  @Test
  public void shouldCancelRemainingChildrenWhenOneFails() {
    when(executionRepository.retrieve(PIPELINE, "missing"))
        .thenThrow(new ExecutionNotFoundException("missing"));
    child("running", ExecutionStatus.RUNNING);

    runMultiplePipelinesStage.cancel(
        stageWithContext(Map.of("executionIds", List.of("missing", "running"))));

    verify(executionRepository).cancel(PIPELINE, "running", "parent pipeline", null);
  }

  @Test
  public void shouldNotCancelAnythingBeforeChildrenAreTriggered() {
    runMultiplePipelinesStage.cancel(stageWithContext(Map.of()));

    verifyNoInteractions(executionRepository);
  }

  private PipelineExecutionImpl child(String id, ExecutionStatus status) {
    var child = new PipelineExecutionImpl(PIPELINE, id, "test_app");
    child.setStatus(status);
    when(executionRepository.retrieve(PIPELINE, id)).thenReturn(child);
    return child;
  }

  private static StageExecution stageWithContext(Map<String, Object> context) {
    var stage =
        new StageExecutionImpl(
            new PipelineExecutionImpl(PIPELINE, "test_app"),
            RunMultiplePipelinesStage.PIPELINE_CONFIG_TYPE,
            new HashMap<>(context));
    stage.setId("stage-id");
    return stage;
  }
}
