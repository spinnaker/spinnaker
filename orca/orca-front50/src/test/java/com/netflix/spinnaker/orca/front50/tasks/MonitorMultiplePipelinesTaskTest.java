package com.netflix.spinnaker.orca.front50.tasks;

import static com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus;
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution;
import com.netflix.spinnaker.orca.config.ExecutionConfigurationProperties;
import com.netflix.spinnaker.orca.front50.multiplepipelines.RunMultiplePipelinesOutputs;
import com.netflix.spinnaker.orca.front50.pipeline.MonitorPipelineStage;
import com.netflix.spinnaker.orca.jackson.OrcaObjectMapper;
import com.netflix.spinnaker.orca.pipeline.model.DefaultTrigger;
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl;
import com.netflix.spinnaker.orca.pipeline.model.PipelineTrigger;
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl;
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

@ExtendWith(MockitoExtension.class)
public class MonitorMultiplePipelinesTaskTest {

  private final ObjectMapper objectMapper = new ObjectMapper();

  private PipelineExecutionImpl pipeline;

  private ExecutionRepository executionRepository;

  private final ExecutionConfigurationProperties executionConfigurationProperties =
      new ExecutionConfigurationProperties();

  private static final String testApplication = "test_app";
  private static final String testUser = "test_user";

  @BeforeEach
  public void setup() {
    pipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    pipeline.setAuthentication(new PipelineExecution.AuthenticationDetails(testUser));

    executionRepository = mock(ExecutionRepository.class);
  }

  @Test
  public void shouldMonitorMultiplePipelinesTaskFinishSuccessfully() {
    var task =
        new MonitorMultiplePipelinesTask(
            executionRepository, objectMapper, executionConfigurationProperties);

    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put("orderOfExecutionsSize", 0);
    context.put("executionIds", List.of());

    var stageExecution = new StageExecutionImpl(pipeline, "runMultiplePipelines", context);

    pipeline.getStages().add(stageExecution);

    var result = task.execute(stageExecution);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
  }

  @Test
  public void shouldMonitorMultiplePipelinesTaskFinishSuccessfullyWhenDeployManifestAndArtifact() {
    var testPipelineId = "test_pipeline_id";

    var task =
        new MonitorMultiplePipelinesTask(
            executionRepository, objectMapper, executionConfigurationProperties);

    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put("orderOfExecutionsSize", 0);
    context.put("executionId", testPipelineId);

    var stageExecution = new StageExecutionImpl(pipeline, "runJobManifest", context);

    var testParentPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testParentPipeline.setStatus(ExecutionStatus.RUNNING);

    var testPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline.setStatus(ExecutionStatus.SUCCEEDED);

    var testTrigger = new PipelineTrigger(testParentPipeline);
    testTrigger.getParameters().put("app", "test_app");
    testPipeline.setTrigger(testTrigger);

    when(executionRepository.retrieve(PIPELINE, testPipelineId)).thenReturn(testPipeline);

    var testDeployManifestStage = new StageExecutionImpl(testPipeline, "runJobManifest", context);
    testDeployManifestStage.setName("Deploy");
    testDeployManifestStage.setStatus(ExecutionStatus.SUCCEEDED);
    testDeployManifestStage.setOutputs(
        new HashMap<>() {
          {
            put(
                "manifests",
                List.of(
                    new HashMap<>() {
                      {
                        put(
                            "metadata",
                            new HashMap<>() {
                              {
                                put("name", "test_app");
                              }
                            });
                        put("kind", "DaemonSet");
                      }
                    }));
            put("deploy.account.name", "test_account");
            put(
                "outputs.createdArtifacts",
                List.of(
                    new HashMap<>() {
                      {
                        put("name", "test_artifact");
                        put("location", "us-west2");
                      }
                    }));
          }
        });

    testPipeline.getStages().add(testDeployManifestStage);

    var result = task.execute(stageExecution);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
  }

  @Test
  public void shouldMonitorMultiplePipelinesTaskFinishSuccessfullyWhenDeployManifest() {
    var testPipelineId = "test_pipeline_id";

    var task =
        new MonitorMultiplePipelinesTask(
            executionRepository, objectMapper, executionConfigurationProperties);

    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put("orderOfExecutionsSize", 0);
    context.put("executionId", testPipelineId);

    var stageExecution = new StageExecutionImpl(pipeline, "runJobManifest", context);

    var testParentPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testParentPipeline.setStatus(ExecutionStatus.RUNNING);

    var testPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline.setStatus(ExecutionStatus.SUCCEEDED);

    var testTrigger = new PipelineTrigger(testParentPipeline);
    testTrigger.getParameters().put("app", "test_app");
    testPipeline.setTrigger(testTrigger);

    when(executionRepository.retrieve(PIPELINE, testPipelineId)).thenReturn(testPipeline);

    var testDeployManifestStage1 = new StageExecutionImpl(testPipeline, "runJobManifest", context);
    testDeployManifestStage1.setName("Deploy");
    testDeployManifestStage1.setStatus(ExecutionStatus.SUCCEEDED);
    testDeployManifestStage1.setOutputs(
        new HashMap<>() {
          {
            put(
                "manifests",
                List.of(
                    new HashMap<>() {
                      {
                        put(
                            "metadata",
                            new HashMap<>() {
                              {
                                put("name", "test_app");
                              }
                            });
                        put("kind", "DaemonSet");
                      }
                    }));
          }
        });

    var testDeployManifestStage2 = new StageExecutionImpl(testPipeline, "runJobManifest", context);
    testDeployManifestStage2.setName("Deploy");
    testDeployManifestStage2.setStatus(ExecutionStatus.SUCCEEDED);
    testDeployManifestStage2.setOutputs(
        new HashMap<>() {
          {
            put(
                "manifests",
                List.of(
                    new HashMap<>() {
                      {
                        put(
                            "metadata",
                            new HashMap<>() {
                              {
                                put("name", "test_app");
                              }
                            });
                        put("kind", "Deployment");
                      }
                    }));
          }
        });

    var testDeployManifestStage3 = new StageExecutionImpl(testPipeline, "runJobManifest", context);
    testDeployManifestStage3.setName("Deploy");
    testDeployManifestStage3.setStatus(ExecutionStatus.SUCCEEDED);
    testDeployManifestStage3.setOutputs(
        new HashMap<>() {
          {
            put(
                "manifests",
                List.of(
                    new HashMap<>() {
                      {
                        put(
                            "metadata",
                            new HashMap<>() {
                              {
                                put("name", "test_app");
                              }
                            });
                        put("kind", "StatefulSet");
                      }
                    }));
          }
        });

    var testDeployManifestStage4 = new StageExecutionImpl(testPipeline, "runJobManifest", context);
    testDeployManifestStage4.setName("Deploy");
    testDeployManifestStage4.setStatus(ExecutionStatus.SUCCEEDED);
    testDeployManifestStage4.setOutputs(
        new HashMap<>() {
          {
            put(
                "manifests",
                List.of(
                    new HashMap<>() {
                      {
                        put(
                            "metadata",
                            new HashMap<>() {
                              {
                                put("name", "unknown");
                              }
                            });
                        put("kind", "DaemonSet");
                      }
                    }));
          }
        });

    var testDeployManifestStage5 = new StageExecutionImpl(testPipeline, "runJobManifest", context);
    testDeployManifestStage5.setName("Deploy");
    testDeployManifestStage5.setStatus(ExecutionStatus.SUCCEEDED);
    testDeployManifestStage5.setOutputs(
        new HashMap<>() {
          {
            put(
                "manifests",
                List.of(
                    new HashMap<>() {
                      {
                        put(
                            "metadata",
                            new HashMap<>() {
                              {
                                put("name", "unknown");
                              }
                            });
                        put("kind", "Deployment");
                      }
                    }));
          }
        });

    var testDeployManifestStage6 = new StageExecutionImpl(testPipeline, "runJobManifest", context);
    testDeployManifestStage6.setName("Deploy");
    testDeployManifestStage6.setStatus(ExecutionStatus.SUCCEEDED);
    testDeployManifestStage6.setOutputs(
        new HashMap<>() {
          {
            put(
                "manifests",
                List.of(
                    new HashMap<>() {
                      {
                        put(
                            "metadata",
                            new HashMap<>() {
                              {
                                put("name", "unknown");
                              }
                            });
                        put("kind", "StatefulSet");
                      }
                    }));
          }
        });

    var testDeployManifestStage7 = new StageExecutionImpl(testPipeline, "runJobManifest", context);
    testDeployManifestStage7.setName("Deploy");
    testDeployManifestStage7.setStatus(ExecutionStatus.SUCCEEDED);
    testDeployManifestStage7.setOutputs(
        new HashMap<>() {
          {
            put("manifests", List.of());
          }
        });

    var testDeployManifestStage8 = new StageExecutionImpl(testPipeline, "deployManifest", context);
    testDeployManifestStage8.setName("Deploy");
    testDeployManifestStage8.setStatus(ExecutionStatus.SUCCEEDED);
    testDeployManifestStage8.setOutputs(
        new HashMap<>() {
          {
            put("manifests", List.of(new HashMap<>()));
          }
        });

    var testDeployManifestStage9 = new StageExecutionImpl(testPipeline, "runJobManifest", context);
    testDeployManifestStage9.setName("Deploy");
    testDeployManifestStage9.setStatus(ExecutionStatus.SUCCEEDED);
    testDeployManifestStage9.setOutputs(
        new HashMap<>() {
          {
            put(
                "manifests",
                List.of(
                    new HashMap<>() {
                      {
                        put(
                            "metadata",
                            new HashMap<>() {
                              {
                                put("name", "test_app");
                              }
                            });
                        put("kind", "Unknown");
                      }
                    }));
          }
        });

    var testDeployManifestStage10 = new StageExecutionImpl(testPipeline, "runJobManifest", context);
    testDeployManifestStage10.setName("Deploy");
    testDeployManifestStage10.setStatus(ExecutionStatus.SUCCEEDED);

    testPipeline.getStages().add(testDeployManifestStage1);
    testPipeline.getStages().add(testDeployManifestStage2);
    testPipeline.getStages().add(testDeployManifestStage3);
    testPipeline.getStages().add(testDeployManifestStage4);
    testPipeline.getStages().add(testDeployManifestStage5);
    testPipeline.getStages().add(testDeployManifestStage6);
    testPipeline.getStages().add(testDeployManifestStage7);
    testPipeline.getStages().add(testDeployManifestStage8);
    testPipeline.getStages().add(testDeployManifestStage9);
    testPipeline.getStages().add(testDeployManifestStage10);

    var result = task.execute(stageExecution);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
  }

  @Test
  public void shouldFinishWithRedirectWhenAllChildPipelinesSucceeded() {
    var testPipelineId1 = "test_child_1";
    var testPipelineId2 = "test_child_2";

    var task =
        new MonitorMultiplePipelinesTask(
            executionRepository, objectMapper, executionConfigurationProperties);

    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put(
        "orderOfExecutions",
        List.of(
            List.of(
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId1);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId1);
                  }
                },
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId2);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId2);
                  }
                })));
    context.put("orderOfExecutionsSize", 2);
    context.put("executionIds", List.of(testPipelineId1, testPipelineId2));

    var stageExecution = new StageExecutionImpl(pipeline, "runMultiplePipelines", context);

    pipeline.getStages().add(stageExecution);

    var testParentPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testParentPipeline.setStatus(ExecutionStatus.RUNNING);

    var testPipeline1 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline1.setStatus(ExecutionStatus.SUCCEEDED);
    testPipeline1.setTrigger(new PipelineTrigger(testParentPipeline));

    var testPipeline2 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline2.setStatus(ExecutionStatus.SUCCEEDED);
    testPipeline2.setTrigger(new PipelineTrigger(testParentPipeline));

    when(executionRepository.retrieve(PIPELINE, testPipelineId1)).thenReturn(testPipeline1);
    when(executionRepository.retrieve(PIPELINE, testPipelineId2)).thenReturn(testPipeline2);

    var result = task.execute(stageExecution);

    assertEquals(ExecutionStatus.REDIRECT, result.getStatus());
  }

  @Test
  public void shouldFinishWithRedirectWhenAnyChildPipelinesFailed() {
    var testPipelineId1 = "test_child_1";
    var testPipelineId2 = "test_child_2";

    var task =
        new MonitorMultiplePipelinesTask(
            executionRepository, objectMapper, executionConfigurationProperties);

    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put(
        "orderOfExecutions",
        List.of(
            List.of(
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId1);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId1);
                  }
                },
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId2);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId2);
                  }
                })));
    context.put("orderOfExecutionsSize", 2);
    context.put("executionIds", List.of(testPipelineId1, testPipelineId2));

    var stageExecution = new StageExecutionImpl(pipeline, "runMultiplePipelines", context);
    stageExecution.getContext().put("ignoreUncompleted", true);

    pipeline.getStages().add(stageExecution);

    var testParentPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testParentPipeline.setStatus(ExecutionStatus.RUNNING);

    var testPipeline1 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline1.setStatus(ExecutionStatus.SUCCEEDED);
    testPipeline1.setTrigger(new PipelineTrigger(testParentPipeline));

    var testPipeline2 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline2.setStatus(ExecutionStatus.TERMINAL);
    testPipeline2.setTrigger(new PipelineTrigger(testParentPipeline));

    when(executionRepository.retrieve(PIPELINE, testPipelineId1)).thenReturn(testPipeline1);
    when(executionRepository.retrieve(PIPELINE, testPipelineId2)).thenReturn(testPipeline2);

    var result = task.execute(stageExecution);

    assertEquals(ExecutionStatus.REDIRECT, result.getStatus());
  }

  @Test
  public void shouldFinishWithRedirectWhenAllChildPipelinesCompleted() {
    var testPipelineId1 = "test_child_1";
    var testPipelineId2 = "test_child_2";

    var task =
        new MonitorMultiplePipelinesTask(
            executionRepository, objectMapper, executionConfigurationProperties);

    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put(
        "orderOfExecutions",
        List.of(
            List.of(
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId1);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId1);
                  }
                },
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId2);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId2);
                  }
                })));
    context.put("orderOfExecutionsSize", 2);
    context.put("executionIds", List.of(testPipelineId1, testPipelineId2));

    var stageExecution = new StageExecutionImpl(pipeline, "runMultiplePipelines", context);
    stageExecution.getContext().put("ignoreUncompleted", true);

    pipeline.getStages().add(stageExecution);

    var testParentPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testParentPipeline.setStatus(ExecutionStatus.RUNNING);

    var testPipeline1 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline1.setStatus(ExecutionStatus.SUCCEEDED);
    testPipeline1.setTrigger(new PipelineTrigger(testParentPipeline));

    var testPipeline2 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline2.setStatus(ExecutionStatus.CANCELED);
    testPipeline2.setTrigger(new PipelineTrigger(testParentPipeline));

    when(executionRepository.retrieve(PIPELINE, testPipelineId1)).thenReturn(testPipeline1);
    when(executionRepository.retrieve(PIPELINE, testPipelineId2)).thenReturn(testPipeline2);

    var result = task.execute(stageExecution);

    assertEquals(ExecutionStatus.REDIRECT, result.getStatus());
  }

  @Test
  public void shouldMonitorMultiplePipelinesTaskFinishSuccessfullyWithTerminal() {
    var testPipelineId1 = "test_child_1";
    var testPipelineId2 = "test_child_2";

    var task =
        new MonitorMultiplePipelinesTask(
            executionRepository, objectMapper, executionConfigurationProperties);

    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put(
        "orderOfExecutions",
        List.of(
            List.of(
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId1);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId1);
                  }
                },
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId2);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId2);
                  }
                })));
    context.put("orderOfExecutionsSize", 2);
    context.put("executionIds", List.of(testPipelineId1, testPipelineId2));

    var stageExecution = new StageExecutionImpl(pipeline, "runMultiplePipelines", context);

    pipeline.getStages().add(stageExecution);

    var testParentPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testParentPipeline.setName("testParentPipeline");
    testParentPipeline.setStatus(ExecutionStatus.RUNNING);

    var testPipeline1 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline1.setName("testPipeline1");
    testPipeline1.setStatus(ExecutionStatus.SUCCEEDED);
    testPipeline1.setTrigger(new PipelineTrigger(testParentPipeline));

    var testPipeline2 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline2.setName("testPipeline2");
    testPipeline2.setStatus(ExecutionStatus.TERMINAL);
    testPipeline2.setTrigger(new PipelineTrigger(testParentPipeline));

    var testStageWithTerminalStatus1 =
        new StageExecutionImpl(testPipeline2, "testStageWithTerminalStatus1");
    testStageWithTerminalStatus1.setStatus(ExecutionStatus.TERMINAL);
    testStageWithTerminalStatus1.setContext(
        new HashMap<>() {
          {
            put(
                "exception",
                new HashMap<>() {
                  {
                    put(
                        "details",
                        new HashMap<>() {
                          {
                            put("error", "Something went wrong 1.");
                          }
                        });
                  }
                });
          }
        });

    var testStageWithTerminalStatus2 =
        new StageExecutionImpl(testPipeline2, "testStageWithTerminalStatus2");
    testStageWithTerminalStatus2.setStatus(ExecutionStatus.TERMINAL);
    testStageWithTerminalStatus2.setContext(
        new HashMap<>() {
          {
            put(
                "exception",
                new HashMap<>() {
                  {
                    put(
                        "details",
                        new HashMap<>() {
                          {
                            put("errors", "Something went wrong 2.");
                          }
                        });
                  }
                });
          }
        });

    var testStageWithTerminalStatus3 =
        new StageExecutionImpl(testPipeline2, "testStageWithTerminalStatus3");
    testStageWithTerminalStatus3.setStatus(ExecutionStatus.TERMINAL);
    testStageWithTerminalStatus3.setContext(
        new HashMap<>() {
          {
            put(
                "kato.tasks",
                List.of(
                    new HashMap<>() {
                      {
                        put(
                            "status",
                            new HashMap<>() {
                              {
                                put("failed", true);
                              }
                            });
                        put(
                            "exception",
                            new HashMap<>() {
                              {
                                put("message", "Something went wrong 3.");
                              }
                            });
                      }
                    },
                    new HashMap<>() {
                      {
                        put(
                            "status",
                            new HashMap<>() {
                              {
                                put("failed", true);
                              }
                            });
                        put("history", List.of("Something went wrong 4."));
                      }
                    },
                    new HashMap<>() {
                      {
                        put(
                            "status",
                            new HashMap<>() {
                              {
                                put("failed", true);
                              }
                            });
                      }
                    }));
          }
        });

    var testStageWithTerminalStatus4 =
        new StageExecutionImpl(testPipeline2, "testStageWithTerminalStatus4");
    testStageWithTerminalStatus4.setStatus(ExecutionStatus.TERMINAL);
    testStageWithTerminalStatus4.setContext(new HashMap<>());

    testPipeline2.getStages().add(testStageWithTerminalStatus1);
    testPipeline2.getStages().add(testStageWithTerminalStatus2);
    testPipeline2.getStages().add(testStageWithTerminalStatus3);
    testPipeline2.getStages().add(testStageWithTerminalStatus4);

    when(executionRepository.retrieve(PIPELINE, testPipelineId1)).thenReturn(testPipeline1);
    when(executionRepository.retrieve(PIPELINE, testPipelineId2)).thenReturn(testPipeline2);

    var result = task.execute(stageExecution);

    assertEquals(ExecutionStatus.TERMINAL, result.getStatus());
  }

  @Test
  public void shouldMonitorMultiplePipelinesTaskFinishSuccessfullyWithTerminalAndLegacyStage() {
    var testPipelineId = "test_child";

    var task =
        new MonitorMultiplePipelinesTask(
            executionRepository, objectMapper, executionConfigurationProperties);

    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put(
        "orderOfExecutions",
        List.of(
            List.of(
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId);
                  }
                })));
    context.put("orderOfExecutionsSize", 1);
    context.put("executionId", testPipelineId);

    var stageExecution = new StageExecutionImpl(pipeline, "runJobManifest", context);

    pipeline.getStages().add(stageExecution);

    var testParentPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testParentPipeline.setName("testParentPipeline");
    testParentPipeline.setStatus(ExecutionStatus.RUNNING);

    var testPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline.setName("testPipeline");
    testPipeline.setStatus(ExecutionStatus.TERMINAL);
    testPipeline.setTrigger(new PipelineTrigger(testParentPipeline));

    when(executionRepository.retrieve(PIPELINE, testPipelineId)).thenReturn(testPipeline);

    var result = task.execute(stageExecution);

    assertEquals(ExecutionStatus.TERMINAL, result.getStatus());
  }

  @Test
  public void shouldMonitorMultiplePipelinesTaskFinishSuccessfullyWithCanceled() {
    var testPipelineId1 = "test_child_1";
    var testPipelineId2 = "test_child_2";

    var task =
        new MonitorMultiplePipelinesTask(
            executionRepository, objectMapper, executionConfigurationProperties);

    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put(
        "orderOfExecutions",
        List.of(
            List.of(
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId1);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId1);
                  }
                },
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId2);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId2);
                  }
                })));
    context.put("orderOfExecutionsSize", 2);
    context.put("executionIds", List.of(testPipelineId1, testPipelineId2));

    var stageExecution = new StageExecutionImpl(pipeline, "runMultiplePipelines", context);

    pipeline.getStages().add(stageExecution);

    var testParentPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testParentPipeline.setStatus(ExecutionStatus.RUNNING);

    var testPipeline1 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline1.setStatus(ExecutionStatus.SUCCEEDED);
    testPipeline1.setTrigger(new PipelineTrigger(testParentPipeline));

    var testPipeline2 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline2.setStatus(ExecutionStatus.CANCELED);
    testPipeline2.setTrigger(new PipelineTrigger(testParentPipeline));

    when(executionRepository.retrieve(PIPELINE, testPipelineId1)).thenReturn(testPipeline1);
    when(executionRepository.retrieve(PIPELINE, testPipelineId2)).thenReturn(testPipeline2);

    var result = task.execute(stageExecution);

    assertEquals(ExecutionStatus.CANCELED, result.getStatus());
  }

  @Test
  public void shouldMonitorMultiplePipelinesTaskFinishSuccessfullyWithRunning() {
    var testPipelineId1 = "test_child_1";
    var testPipelineId2 = "test_child_2";

    var task =
        new MonitorMultiplePipelinesTask(
            executionRepository, objectMapper, executionConfigurationProperties);

    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put(
        "orderOfExecutions",
        List.of(
            List.of(
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId1);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId1);
                  }
                },
                new HashMap<String, Object>() {
                  {
                    put("yamlIdentifier", testPipelineId2);
                    put("arguments", new HashMap<>());
                    put("child_pipeline", testPipelineId2);
                  }
                })));
    context.put("orderOfExecutionsSize", 2);
    context.put("executionIds", List.of(testPipelineId1, testPipelineId2));

    var stageExecution = new StageExecutionImpl(pipeline, "runMultiplePipelines", context);

    pipeline.getStages().add(stageExecution);

    var testParentPipeline = new PipelineExecutionImpl(PIPELINE, testApplication);
    testParentPipeline.setStatus(ExecutionStatus.RUNNING);

    var testPipeline1 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline1.setStatus(ExecutionStatus.SUCCEEDED);
    testPipeline1.setTrigger(new PipelineTrigger(testParentPipeline));

    var testPipeline2 = new PipelineExecutionImpl(PIPELINE, testApplication);
    testPipeline2.setStatus(ExecutionStatus.RUNNING);
    testPipeline2.setTrigger(new PipelineTrigger(testParentPipeline));

    when(executionRepository.retrieve(PIPELINE, testPipelineId1)).thenReturn(testPipeline1);
    when(executionRepository.retrieve(PIPELINE, testPipelineId2)).thenReturn(testPipeline2);

    var result = task.execute(stageExecution);

    assertEquals(ExecutionStatus.RUNNING, result.getStatus());
  }

  @Test
  public void shouldIncludeCreatedArtifactOfLatestDeployStageInOutputs() {
    var child = childPipeline("child-1", ExecutionStatus.SUCCEEDED, "my-app");
    addDeployStage(child, "deployManifest", "Deploy old", "my-app-old", 100L);
    addDeployStage(child, "deployManifest", "Deploy new", "my-app-new", 200L);
    addDeployStage(child, "deployManifest", "Bake", "my-app-bake", 300L);
    addDeployStage(child, "deployManifest", "Deploy other", "unrelated", 400L);
    var stage = monitorStage(1, child);

    var result = newTask().execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    var output = outputsFrom(stage.getContext().get("runMultiplePipelinesOutputs")).get(0);
    assertEquals("child-1", output.getId());
    assertEquals("SUCCEEDED", output.getStatus());
    assertEquals("test_account", output.getArtifactCreated().getAccount());
    assertEquals("Deployment my-app-new", output.getArtifactCreated().getManifestName());
    assertEquals("test-namespace", output.getArtifactCreated().getLocation());
  }

  @Test
  public void shouldNotReportCreatedArtifactWithoutMatchingDeployStage() {
    var child = childPipeline("child-1", ExecutionStatus.SUCCEEDED, "my-app");
    addDeployStage(child, "deployManifest", "Deploy", "unrelated", 100L);
    var stage = monitorStage(1, child);

    newTask().execute(stage);

    var output = outputsFrom(stage.getContext().get("runMultiplePipelinesOutputs")).get(0);
    assertNull(output.getArtifactCreated());
  }

  @Test
  public void shouldReportExecutionsListWithCreatedArtifactsWhenAChildFails() {
    var succeeded = childPipeline("child-1", ExecutionStatus.SUCCEEDED, "my-app");
    addDeployStage(succeeded, "deployManifest", "Deploy", "my-app", 100L);
    var failed = childPipeline("child-2", ExecutionStatus.TERMINAL, "other-app");
    var canceled = childPipeline("child-3", ExecutionStatus.CANCELED, "third-app");
    var stage = monitorStage(1, succeeded, failed, canceled);

    var result = newTask().execute(stage);

    assertEquals(ExecutionStatus.TERMINAL, result.getStatus());
    assertEquals(Set.of("executionsList"), result.getOutputs().keySet());
    var outputs = outputsFrom(result.getOutputs().get("executionsList"));
    assertEquals(
        List.of("child-1", "child-2", "child-3"),
        outputs.stream().map(RunMultiplePipelinesOutputs::getId).collect(Collectors.toList()));
    assertEquals("Deployment my-app", outputs.get(0).getArtifactCreated().getManifestName());
    assertFalse(result.getContext().containsKey("orderOfExecutions"));
    assertFalse(result.getContext().containsKey("runMultiplePipelinesOutputs"));
    assertTrue(
        stage
            .getContext()
            .get("exception")
            .toString()
            .contains(
                "At least one monitored pipeline failed, look for errors in failed pipelines"));
  }

  @Test
  public void shouldReportCanceledMessageWhenAChildIsCanceled() {
    var stage =
        monitorStage(
            1,
            childPipeline("child-1", ExecutionStatus.SUCCEEDED, "my-app"),
            childPipeline("child-2", ExecutionStatus.CANCELED, "other-app"));

    var result = newTask().execute(stage);

    assertEquals(ExecutionStatus.CANCELED, result.getStatus());
    assertEquals(2, outputsFrom(result.getOutputs().get("executionsList")).size());
    assertTrue(
        stage
            .getContext()
            .get("exception")
            .toString()
            .contains("At least one monitored pipeline was cancelled"));
  }

  @Test
  public void shouldAccumulateOutputsAcrossLevelsAndAdvanceWhenRedirecting() {
    var stage = monitorStage(2, childPipeline("child-1", ExecutionStatus.SUCCEEDED, "my-app"));
    var earlierOutput = new RunMultiplePipelinesOutputs();
    earlierOutput.setId("earlier-child");
    stage.getContext().put("runMultiplePipelinesOutputs", new ArrayList<>(List.of(earlierOutput)));

    var result = newTask().execute(stage);

    assertEquals(ExecutionStatus.REDIRECT, result.getStatus());
    assertEquals(1, result.getContext().get("levelNumber"));
    assertEquals(
        List.of("earlier-child", "child-1"),
        outputsFrom(result.getContext().get("runMultiplePipelinesOutputs")).stream()
            .map(RunMultiplePipelinesOutputs::getId)
            .collect(Collectors.toList()));
  }

  @Test
  public void shouldReportChildStatusesAndErrorsWhileOtherChildrenAreRunning() {
    var failed = childPipeline("child-1", ExecutionStatus.TERMINAL, "my-app");
    failed.setName("child pipeline");
    addStage(failed, "first", ExecutionStatus.SUCCEEDED, Map.of());
    addStage(
        failed,
        "single error",
        ExecutionStatus.TERMINAL,
        Map.of("exception", Map.of("details", Map.of("error", "one", "errors", List.of()))));
    addStage(
        failed,
        "many errors",
        ExecutionStatus.TERMINAL,
        Map.of("exception", Map.of("details", Map.of("errors", List.of("two", "three")))));
    addStage(
        failed,
        "kato",
        ExecutionStatus.TERMINAL,
        Map.of(
            "kato.tasks",
            List.of(
                Map.of("status", Map.of("failed", false), "history", List.of("ignored")),
                Map.of("status", Map.of("failed", true), "exception", Map.of("message", "four")),
                Map.of("status", Map.of("failed", true), "history", List.of("ignored", "five")),
                Map.of("status", Map.of("failed", true)))));
    var running = childPipeline("child-2", ExecutionStatus.RUNNING, "other-app");

    var result = newTask().execute(monitorStage(1, failed, running));

    assertEquals(ExecutionStatus.RUNNING, result.getStatus());
    assertFalse(result.getOutputs().containsKey("executionsList"));
    Map<String, Map<String, Object>> statuses =
        objectMapper.convertValue(
            result.getOutputs().get("executionStatuses"), new TypeReference<>() {});
    assertEquals("RUNNING", statuses.get("child-2").get("status"));
    assertEquals("TERMINAL", statuses.get("child-1").get("status"));
    assertEquals(testApplication, statuses.get("child-1").get("application"));

    var exception =
        objectMapper.convertValue(
            statuses.get("child-1").get("exception"),
            MonitorPipelineStage.ChildPipelineException.class);
    assertEquals(
        List.of(
            "Exception in child pipeline stage (child pipeline: single error): one",
            "Exception in child pipeline stage (child pipeline: many errors): two",
            "Exception in child pipeline stage (child pipeline: many errors): three",
            "Exception in child pipeline stage (child pipeline: kato): four",
            "Exception in child pipeline stage (child pipeline: kato): five"),
        exception.details.errors);
    assertEquals("child-1", exception.source.executionId);
    assertEquals("single error", exception.source.stageName);
    assertEquals(failed.getStages().get(1).getId(), exception.source.stageId);
    assertEquals(1, exception.source.stageIndex);
  }

  @ParameterizedTest
  @EnumSource(
      value = ExecutionStatus.class,
      names = {"SUCCEEDED", "TERMINAL", "CANCELED"})
  public void shouldKeepRunningWhenAChildIsNotStarted(ExecutionStatus siblingStatus) {
    var result =
        newTask()
            .execute(
                monitorStage(
                    2,
                    childPipeline("child-1", siblingStatus, "my-app"),
                    childPipeline("child-2", ExecutionStatus.NOT_STARTED, "other-app")));

    assertEquals(ExecutionStatus.RUNNING, result.getStatus());
  }

  @Test
  public void shouldReadExecutionIdentifierFromParentTrigger() {
    var stage = monitorStage(1, childPipeline("child-1", ExecutionStatus.SUCCEEDED, "my-app"));

    newTask().execute(stage);

    var output = outputsFrom(stage.getContext().get("runMultiplePipelinesOutputs")).get(0);
    assertEquals("my-app-from-trigger", output.getExecutionIdentifier());
  }

  @Test
  public void shouldPreferExecutionIdentifierFromContextOverParentTrigger() {
    var stage =
        monitorStage(
            1,
            childPipeline("child-1", ExecutionStatus.SUCCEEDED, "my-app"),
            childPipeline("child-2", ExecutionStatus.SUCCEEDED, "other-app"));
    stage.getContext().put("executionIdToIdentifier", Map.of("child-1", "my-app-from-context"));

    newTask().execute(stage);

    assertEquals(
        List.of("my-app-from-context", "other-app-from-trigger"),
        outputsFrom(stage.getContext().get("runMultiplePipelinesOutputs")).stream()
            .map(RunMultiplePipelinesOutputs::getExecutionIdentifier)
            .collect(Collectors.toList()));
  }

  @Test
  public void shouldFinishWithoutExecutionIdentifierWhenItCannotBeDetermined() {
    var child = childPipeline("child-1", ExecutionStatus.SUCCEEDED, "my-app");
    child.setTrigger(new DefaultTrigger("manual"));
    var stage = monitorStage(1, child);

    var result = newTask().execute(stage);

    assertEquals(ExecutionStatus.SUCCEEDED, result.getStatus());
    var output = outputsFrom(stage.getContext().get("runMultiplePipelinesOutputs")).get(0);
    assertEquals("child-1", output.getId());
    assertNull(output.getExecutionIdentifier());
  }

  @Test
  public void shouldPollEveryFifteenSecondsByDefault() {
    assertEquals(15_000L, newTask().getBackoffPeriod());
  }

  @Test
  public void shouldPollAtTheConfiguredInterval() {
    var source =
        new MapConfigurationPropertySource(
            Map.of("executions.multiple-executions.monitor-backoff-period-seconds", "60"));
    new Binder(source).bind("executions", Bindable.ofInstance(executionConfigurationProperties));

    assertEquals(60_000L, newTask().getBackoffPeriod());
  }

  private MonitorMultiplePipelinesTask newTask() {
    return new MonitorMultiplePipelinesTask(
        executionRepository, OrcaObjectMapper.getInstance(), executionConfigurationProperties);
  }

  /** Builds a runMultiplePipelines stage at level 0 that monitors the given children. */
  private StageExecutionImpl monitorStage(int levels, PipelineExecutionImpl... children) {
    var context = new HashMap<String, Object>();
    context.put("levelNumber", 0);
    context.put("orderOfExecutions", new ArrayList<>());
    context.put("orderOfExecutionsSize", levels);
    context.put(
        "executionIds",
        Arrays.stream(children).map(PipelineExecutionImpl::getId).collect(Collectors.toList()));
    for (var child : children) {
      when(executionRepository.retrieve(PIPELINE, child.getId())).thenReturn(child);
    }
    var stage = new StageExecutionImpl(pipeline, "runMultiplePipelines", context);
    pipeline.getStages().add(stage);
    return stage;
  }

  private PipelineExecutionImpl childPipeline(String id, ExecutionStatus status, String app) {
    var parentTrigger = new DefaultTrigger("manual");
    parentTrigger.setOther("executionIdentifier", app + "-from-trigger");
    var parent = new PipelineExecutionImpl(PIPELINE, testApplication);
    parent.setTrigger(parentTrigger);

    var trigger = new PipelineTrigger(parent);
    trigger.getParameters().put("app", app);
    var child = new PipelineExecutionImpl(PIPELINE, id, testApplication);
    child.setStatus(status);
    child.setTrigger(trigger);
    return child;
  }

  private StageExecutionImpl addStage(
      PipelineExecutionImpl child,
      String name,
      ExecutionStatus status,
      Map<String, Object> context) {
    var stage = new StageExecutionImpl(child, "wait", name, new HashMap<>(context));
    stage.setStatus(status);
    child.getStages().add(stage);
    return stage;
  }

  private void addDeployStage(
      PipelineExecutionImpl child, String type, String name, String manifestName, long endTime) {
    var stage =
        addStage(
            child, name, ExecutionStatus.SUCCEEDED, Map.of("deploy.account.name", "test_account"));
    stage.setType(type);
    stage.setEndTime(endTime);
    stage.setOutputs(
        new HashMap<>(
            Map.of(
                "manifests",
                List.of(Map.of("kind", "Deployment", "metadata", Map.of("name", manifestName))),
                "outputs.createdArtifacts",
                List.of(Map.of("name", manifestName, "location", "test-namespace")))));
  }

  private List<RunMultiplePipelinesOutputs> outputsFrom(Object value) {
    return objectMapper.convertValue(value, new TypeReference<>() {});
  }
}
