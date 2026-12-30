/*
 * Copyright 2017 Netflix, Inc.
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
 */

package com.netflix.spinnaker.orca.q

import com.netflix.spinnaker.assertj.assertSoftly
import com.netflix.spinnaker.config.OrcaQueueConfiguration
import com.netflix.spinnaker.config.QueueConfiguration
import com.netflix.spinnaker.kork.discovery.DiscoveryStatusChangeEvent
import com.netflix.spinnaker.kork.discovery.InstanceStatus
import com.netflix.spinnaker.kork.discovery.RemoteStatusChangedEvent
import com.netflix.spinnaker.orca.api.pipeline.CancellableStage
import com.netflix.spinnaker.orca.api.pipeline.SkippableTask
import com.netflix.spinnaker.orca.api.pipeline.SyntheticStageOwner
import com.netflix.spinnaker.orca.api.pipeline.SyntheticStageOwner.STAGE_BEFORE
import com.netflix.spinnaker.orca.api.pipeline.TaskResult
import com.netflix.spinnaker.orca.api.pipeline.graph.StageDefinitionBuilder
import com.netflix.spinnaker.orca.api.pipeline.graph.StageGraphBuilder
import com.netflix.spinnaker.orca.api.pipeline.graph.TaskNode.Builder
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.CANCELED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.FAILED_CONTINUE
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.NOT_STARTED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.RUNNING
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SKIPPED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.STOPPED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SUCCEEDED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.TERMINAL
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution
import com.netflix.spinnaker.orca.api.test.pipeline
import com.netflix.spinnaker.orca.api.test.stage
import com.netflix.spinnaker.orca.api.test.task
import com.netflix.spinnaker.orca.config.OrcaConfiguration
import com.netflix.spinnaker.orca.exceptions.DefaultExceptionHandler
import com.netflix.spinnaker.orca.ext.withTask
import com.netflix.spinnaker.orca.listeners.DelegatingApplicationEventMulticaster
import com.netflix.spinnaker.orca.pipeline.RestrictExecutionDuringTimeWindow
import com.netflix.spinnaker.orca.pipeline.StageExecutionFactory
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.pipeline.util.ContextParameterProcessor
import com.netflix.spinnaker.orca.pipeline.util.StageNavigator
import com.netflix.spinnaker.q.DeadMessageCallback
import com.netflix.spinnaker.q.Queue
import com.netflix.spinnaker.q.memory.InMemoryQueue
import com.netflix.spinnaker.q.metrics.EventPublisher
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.check
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Duration
import java.time.Instant.now
import java.time.ZoneId
import java.time.temporal.ChronoUnit.HOURS
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.context.event.ApplicationEventMulticaster
import org.springframework.context.event.SimpleApplicationEventMulticaster
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.test.context.junit.jupiter.SpringExtension

@SpringBootTest(
  classes = [TestConfig::class],
  properties = ["queue.retry.delay.ms=10"]
)
@ExtendWith(SpringExtension::class)
abstract class QueueIntegrationTest {

  @Autowired
  lateinit var queue: Queue
  @Autowired
  lateinit var runner: QueueExecutionRunner
  @Autowired
  lateinit var repository: ExecutionRepository
  @Autowired
  lateinit var dummyTask: DummyTask
  @Autowired
  lateinit var context: ConfigurableApplicationContext

  @Value("\${tasks.execution-window.timezone:America/Los_Angeles}")
  lateinit var timeZoneId: String
  private val timeZone by lazy { ZoneId.of(timeZoneId) }

  @BeforeEach
  fun discoveryUp() {
    context.publishEvent(RemoteStatusChangedEvent(DiscoveryStatusChangeEvent(InstanceStatus.STARTING, InstanceStatus.UP)))
  }

  @AfterEach
  fun discoveryDown() {
    context.publishEvent(RemoteStatusChangedEvent(DiscoveryStatusChangeEvent(InstanceStatus.UP, InstanceStatus.OUT_OF_SERVICE)))
  }

  @AfterEach
  fun resetMocks() {
    reset(dummyTask)
    whenever(dummyTask.extensionClass) doReturn dummyTask::class.java
    whenever(dummyTask.getDynamicTimeout(any())) doReturn 2000L
    whenever(dummyTask.isEnabledPropertyName) doReturn SkippableTask.isEnabledPropertyName(dummyTask.javaClass.simpleName)
  }


  @Test
  fun `can run a simple pipeline`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doReturn TaskResult.SUCCEEDED

    context.runToCompletion(pipeline, runner::start, repository)

    assertThat(repository.retrieve(PIPELINE, pipeline.id).status)
      .isEqualTo(SUCCEEDED)
  }

  @Test
  fun `will run tasks to completion`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doReturn TaskResult.RUNNING doReturn TaskResult.SUCCEEDED

    context.runToCompletion(pipeline, runner::start, repository)

    assertThat(repository.retrieve(PIPELINE, pipeline.id).status)
      .isEqualTo(SUCCEEDED)
  }

  @Test
  fun `can run a fork join pipeline`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
      stage {
        refId = "2a"
        requisiteStageRefIds = setOf("1")
        type = "dummy"
      }
      stage {
        refId = "2b"
        requisiteStageRefIds = setOf("1")
        type = "dummy"
      }
      stage {
        refId = "3"
        requisiteStageRefIds = setOf("2a", "2b")
        type = "dummy"
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doReturn TaskResult.SUCCEEDED

    context.runToCompletion(pipeline, runner::start, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("1").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2a").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2b").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("3").status).isEqualTo(SUCCEEDED)
    }
  }

  @Test
  fun `can run a pipeline that ends in a branch`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
      stage {
        refId = "2a"
        requisiteStageRefIds = setOf("1")
        type = "dummy"
      }
      stage {
        refId = "2b1"
        requisiteStageRefIds = setOf("1")
        type = "dummy"
      }
      stage {
        refId = "2b2"
        requisiteStageRefIds = setOf("2b1")
        type = "dummy"
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doReturn TaskResult.SUCCEEDED

    context.runToCompletion(pipeline, runner::start, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("1").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2a").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2b1").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2b2").status).isEqualTo(SUCCEEDED)
    }
  }

  @Test
  fun `can skip stages`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
        context["stageEnabled"] = mapOf(
          "type" to "expression",
          "expression" to "false"
        )
      }
    }
    repository.store(pipeline)

    context.runToCompletion(pipeline, runner::start, repository)

    assertThat(repository.retrieve(PIPELINE, pipeline.id).status)
      .isEqualTo(SUCCEEDED)

    verify(dummyTask, never()).execute(any())
  }

  @Test
  fun `pipeline fails if a task fails`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doReturn TaskResult.ofStatus(TERMINAL)

    context.runToCompletion(pipeline, runner::start, repository)

    assertThat(repository.retrieve(PIPELINE, pipeline.id).status)
      .isEqualTo(TERMINAL)
  }

  @Test
  fun `parallel stages that fail cancel other branches`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
      stage {
        refId = "2a1"
        type = "dummy"
        requisiteStageRefIds = listOf("1")
      }
      stage {
        refId = "2a2"
        type = "dummy"
        requisiteStageRefIds = listOf("2a1")
      }
      stage {
        refId = "2b1"
        type = "wait"
        context = mapOf("waitTime" to 2)
        requisiteStageRefIds = listOf("1")
      }
      stage {
        refId = "2b2"
        type = "dummy"
        requisiteStageRefIds = listOf("2b1")
      }
      stage {
        refId = "3"
        type = "dummy"
        requisiteStageRefIds = listOf("2a2", "2b")
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(argThat { refId == "2a1" })) doReturn TaskResult.ofStatus(TERMINAL)
    whenever(dummyTask.execute(argThat { refId != "2a1" })) doReturn TaskResult.SUCCEEDED

    context.runToCompletion(pipeline, runner::start, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(TERMINAL)
      assertThat(stageByRef("1").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2a1").status).isEqualTo(TERMINAL)
      assertThat(stageByRef("2a2").status).isEqualTo(NOT_STARTED)
      assertThat(stageByRef("2b2").status).isEqualTo(NOT_STARTED)
      assertThat(stageByRef("3").status).isEqualTo(NOT_STARTED)
    }
  }

  @Test
  fun `stages set to allow failure will proceed in spite of errors`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
      stage {
        refId = "2a1"
        type = "dummy"
        requisiteStageRefIds = listOf("1")
        context["continuePipeline"] = true
      }
      stage {
        refId = "2a2"
        type = "dummy"
        requisiteStageRefIds = listOf("2a1")
      }
      stage {
        refId = "2b"
        type = "dummy"
        requisiteStageRefIds = listOf("1")
      }
      stage {
        refId = "3"
        type = "dummy"
        requisiteStageRefIds = listOf("2a2", "2b")
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(argThat { refId == "2a1" })) doReturn TaskResult.ofStatus(TERMINAL)
    whenever(dummyTask.execute(argThat { refId != "2a1" })) doReturn TaskResult.SUCCEEDED

    context.runToCompletion(pipeline, runner::start, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("1").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2a1").status).isEqualTo(FAILED_CONTINUE)
      assertThat(stageByRef("2a2").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2b").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("3").status).isEqualTo(SUCCEEDED)
    }
  }

  @Test
  fun `stages set to allow failure but fail the pipeline will run to completion but then mark the pipeline failed`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
      stage {
        refId = "2a1"
        type = "dummy"
        requisiteStageRefIds = listOf("1")
        context["continuePipeline"] = false
        context["failPipeline"] = false
        context["completeOtherBranchesThenFail"] = true
      }
      stage {
        refId = "2a2"
        type = "dummy"
        requisiteStageRefIds = listOf("2a1")
      }
      stage {
        refId = "2b1"
        type = "dummy"
        requisiteStageRefIds = listOf("1")
      }
      stage {
        refId = "2b2"
        type = "dummy"
        requisiteStageRefIds = listOf("1")
      }
      stage {
        refId = "3"
        type = "dummy"
        requisiteStageRefIds = listOf("2a2", "2b2")
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(argThat { refId == "2a1" })) doReturn TaskResult.ofStatus(TERMINAL)
    whenever(dummyTask.execute(argThat { refId != "2a1" })) doReturn TaskResult.SUCCEEDED

    context.runToCompletion(pipeline, runner::start, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(TERMINAL)
      assertThat(stageByRef("1").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2a1").status).isEqualTo(STOPPED)
      assertThat(stageByRef("2a2").status).isEqualTo(NOT_STARTED)
      assertThat(stageByRef("2b1").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2b2").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("3").status).isEqualTo(NOT_STARTED)
    }
  }

  @Test
  fun `child pipeline is prompty cancelled with the parent regardless of task backoff time`() {
    val childPipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "wait"
        type = "wait"
        context = mapOf("waitTime" to 60)
      }
    }
    val parentPipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1a"
        type = "wait"
        context = mapOf("waitTime" to 2)
      }
      stage {
        refId = "1b"
        type = "pipeline"
        context = mapOf("executionId" to childPipeline.id)
        requisiteStageRefIds = linkedSetOf("1a")
      }
    }

    repository.store(childPipeline)
    repository.store(parentPipeline)

    whenever(dummyTask.execute(argThat { refId == "1b" })) doReturn TaskResult.ofStatus(CANCELED)

    context.runParentToCompletion(parentPipeline, childPipeline, runner::start, repository)

    repository.retrieve(PIPELINE, parentPipeline.id).apply {
      assertThat(status == CANCELED)
    }
    repository.retrieve(PIPELINE, childPipeline.id).apply {
      assertThat(stageByRef("wait").status == RUNNING)
    }

    context.runToCompletion(childPipeline, runner::start, repository)

    repository.retrieve(PIPELINE, childPipeline.id).apply {
      assertThat(isCanceled).isTrue()
      assertThat(stageByRef("wait").wasShorterThan(10000L)).isTrue()
      assertThat(stageByRef("wait").status == CANCELED)
    }
  }

  @Test
  fun `terminal pipeline immediately cancels stages in other branches where tasks have long backoff times`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "wait"
        context = mapOf("waitTime" to 60)
      }
      stage {
        refId = "2a"
        type = "wait"
        context = mapOf("waitTime" to 2)
        requisiteStageRefIds = emptyList()
      }
      stage {
        refId = "2b"
        type = "dummy"
        requisiteStageRefIds = listOf("2a")
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(argThat { refId == "2b" })) doReturn TaskResult.ofStatus(TERMINAL)

    context.runToCompletion(pipeline, runner::start, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(TERMINAL)
      assertThat(stageByRef("2b").status).isEqualTo(TERMINAL)
      assertThat(stageByRef("2a").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("1").status).isEqualTo(CANCELED)
      assertThat(stageByRef("1").startTime).isGreaterThan(1L)
      assertThat(stageByRef("1").endTime).isGreaterThan(1L)
      assertThat(stageByRef("1").wasShorterThan(10000L)).isTrue()
    }
  }

  private fun StageExecution.wasShorterThan(lengthMs: Long): Boolean {
    val start = startTime
    val end = endTime
    return if (start == null || end == null) {
      false
    } else {
      start + lengthMs > end
    }
  }

  @Test
  fun `can run a stage with an execution window`() {
    val now = now().atZone(timeZone)
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
        context = mapOf(
          "restrictExecutionDuringTimeWindow" to true,
          "restrictedExecutionWindow" to mapOf(
            "days" to (1..7).toList(),
            "whitelist" to listOf(
              mapOf(
                "startHour" to now.hour,
                "startMin" to 0,
                "endHour" to now.plus(1, HOURS).hour,
                "endMin" to 0
              )
            )
          )
        )
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doReturn TaskResult.SUCCEEDED

    context.runToCompletion(pipeline, runner::start, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(SUCCEEDED)
      assertThat(stages.size).isEqualTo(2)
      assertThat(stages.map { it.type }).contains(RestrictExecutionDuringTimeWindow.TYPE)
      assertThat(stages.map { it.status }).allMatch { it == SUCCEEDED }
    }
  }

  @Test
  fun `parallel stages do not duplicate execution windows`() {
    val now = now().atZone(timeZone)
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "parallel"
        context = mapOf(
          "restrictExecutionDuringTimeWindow" to true,
          "restrictedExecutionWindow" to mapOf(
            "days" to (1..7).toList(),
            "whitelist" to listOf(
              mapOf(
                "startHour" to now.hour,
                "startMin" to 0,
                "endHour" to now.plus(1, HOURS).hour,
                "endMin" to 0
              )
            )
          )
        )
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doReturn TaskResult.SUCCEEDED

    context.runToCompletion(pipeline, runner::start, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertSoftly {
        assertThat(status).isEqualTo(SUCCEEDED)
        assertThat(stages.size).isEqualTo(5)
        assertThat(stages.map { it.type }).containsExactlyInAnyOrder(
          RestrictExecutionDuringTimeWindow.TYPE,
          "dummy",
          "dummy",
          "dummy",
          "parallel"
        )
        assertThat(stages.map { it.status }).allMatch { it == SUCCEEDED }
      }
    }
  }

  // TODO: this test is verifying a bunch of things at once, it would make sense to break it up
  @Test
  fun `can resolve expressions in stage contexts`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
        context = mapOf(
          "expr" to "\${1 == 1}",
          "key" to mapOf(
            "expr" to "\${1 == 1}"
          )
        )
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doReturn TaskResult.builder(SUCCEEDED).context(mapOf("output" to "foo")).build()

    context.runToCompletion(pipeline, runner::start, repository)

    verify(dummyTask).execute(
      check {
        // expressions should be resolved in the stage passes to tasks
        assertThat(it.context["expr"]).isEqualTo(true)
        assertThat((it.context["key"] as Map<String, Any>)["expr"]).isEqualTo(true)
      }
    )

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(SUCCEEDED)
      // resolved expressions should be persisted
      assertThat(stages.first().context["expr"]).isEqualTo(true)
      assertThat((stages.first().context["key"] as Map<String, Any>)["expr"]).isEqualTo(true)
    }
  }

  @Test
  fun `a restarted branch will not stall due to original cancellation`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
        status = TERMINAL
        startTime = now().minusSeconds(30).toEpochMilli()
        endTime = now().minusSeconds(10).toEpochMilli()
      }
      stage {
        refId = "2"
        type = "dummy"
        status = CANCELED // parallel stage canceled when other failed
        startTime = now().minusSeconds(30).toEpochMilli()
        endTime = now().minusSeconds(10).toEpochMilli()
      }
      stage {
        refId = "3"
        requisiteStageRefIds = setOf("1", "2")
        type = "dummy"
        status = NOT_STARTED // never ran first time
      }
      status = TERMINAL
      startTime = now().minusSeconds(31).toEpochMilli()
      endTime = now().minusSeconds(9).toEpochMilli()
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doReturn TaskResult.SUCCEEDED // second run succeeds

    context.restartAndRunToCompletion(pipeline.stageByRef("1"), runner::restart, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(CANCELED)
      assertThat(stageByRef("1").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2").status).isEqualTo(CANCELED)
    }
  }

  @Test
  fun `conditional stages can depend on outputs of previous stages`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
      stage {
        refId = "2a"
        requisiteStageRefIds = setOf("1")
        type = "dummy"
        context["stageEnabled"] = mapOf(
          "type" to "expression",
          "expression" to "\${foo == true}"
        )
      }
      stage {
        refId = "2b"
        requisiteStageRefIds = setOf("1")
        type = "dummy"
        context["stageEnabled"] = mapOf(
          "type" to "expression",
          "expression" to "\${foo == false}"
        )
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doAnswer {
      val stage = it.arguments.first() as StageExecution
      if (stage.refId == "1") {
        TaskResult.builder(SUCCEEDED).outputs(mapOf("foo" to false)).build()
      } else {
        TaskResult.SUCCEEDED
      }
    }

    context.runToCompletion(pipeline, runner::start, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("1").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2a").status).isEqualTo(SKIPPED)
      assertThat(stageByRef("2b").status).isEqualTo(SUCCEEDED)
    }
  }

  @Test
  fun `conditional stages can depend on global context values after restart`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
        status = SUCCEEDED
      }
      stage {
        refId = "2a"
        requisiteStageRefIds = setOf("1")
        type = "dummy"
        status = SKIPPED
        context = mapOf(
          "stageEnabled" to mapOf(
            "type" to "expression",
            "expression" to "\${foo == true}"
          )
        )
      }
      stage {
        refId = "2b"
        requisiteStageRefIds = setOf("1")
        type = "dummy"
        status = TERMINAL
        context = mapOf(
          "stageEnabled" to mapOf(
            "type" to "expression",
            "expression" to "\${foo == false}"
          )
        )
      }
      status = TERMINAL
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doAnswer {
      val stage = it.arguments.first() as StageExecution
      if (stage.refId == "1") {
        TaskResult.builder(SUCCEEDED).outputs(mapOf("foo" to false)).build()
      } else {
        TaskResult.SUCCEEDED
      }
    }

    context.restartAndRunToCompletion(pipeline.stageByRef("1"), runner::restart, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("2a").status).isEqualTo(SKIPPED)
      assertThat(stageByRef("2b").status).isEqualTo(SUCCEEDED)
    }
  }

  @Test
  fun `stages with synthetic failure stages will run those before terminating`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "syntheticFailure"

        stage {
          refId = "1>1"
          syntheticStageOwner = SyntheticStageOwner.STAGE_AFTER
          type = "dummy"
          status = SUCCEEDED
        }
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doAnswer {
      val stage = it.arguments.first() as StageExecution
      if (stage.refId == "1") {
        TaskResult.ofStatus(TERMINAL)
      } else {
        TaskResult.SUCCEEDED
      }
    }

    context.runToCompletion(pipeline, runner::start, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertSoftly {
        assertThat(status).isEqualTo(TERMINAL)
        assertThat(stageByRef("1").status).isEqualTo(TERMINAL)
        assertThat(stageByRef("1>2").name).isEqualTo("onFailure1")
        assertThat(stageByRef("1>2").status).isEqualTo(SUCCEEDED)

        assertThat(stageByRef("1>3").requisiteStageRefIds).isEqualTo(setOf("1>2"))
        assertThat(stageByRef("1>3").name).isEqualTo("onFailure2")
        assertThat(stageByRef("1>3").status).isEqualTo(SUCCEEDED)
      }
    }
  }

  @Test
  fun `cancelling a zombied execution sets task, stage and execution statuses to CANCELED`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doAnswer {
      TaskResult.RUNNING
    }

    context.run(pipeline, runner::start)

    // simulate a zombie by clearing the queue
    queue.clear()

    context.runToCompletion(pipeline, { runner.cancel(it, "anonymous", null) }, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(CANCELED)
      assertThat(stageByRef("1").status).isEqualTo(CANCELED)
      assertThat(stageByRef("1").tasks.all { it.status == CANCELED })
    }
  }

  @Test
  fun `can run a stage whose task is disabled by configuration`() {
    val pipeline = pipeline {
      application = "spinnaker"
      stage {
        refId = "1"
        type = "dummy"
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.isEnabledPropertyName) doReturn "tasks.disabledDummyTask.enabled"
    System.setProperty("tasks.disabledDummyTask.enabled", "false")
    try {
      context.runToCompletion(pipeline, runner::start, repository)
    } finally {
      System.clearProperty("tasks.disabledDummyTask.enabled")
    }

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("1").status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("1").tasks.first().status).isEqualTo(SKIPPED)
      assertThat(stageByRef("1").tasks.first().endTime).isNotNull()
    }
    verify(dummyTask, never()).execute(any())
  }

  @Test
  fun `a redelivered CompleteTask continues a stage whose next message was never pushed`() {
    val taskEndTime = now().minusSeconds(10).toEpochMilli()
    val pipeline = pipeline {
      application = "spinnaker"
      status = RUNNING
      stage {
        refId = "1"
        type = "dummy"
        status = RUNNING
        startTime = now().minusSeconds(30).toEpochMilli()
        task {
          id = "1"
          implementingClass = DummyTask::class.java.name
          status = SUCCEEDED
          endTime = taskEndTime
        }
        task {
          id = "2"
          implementingClass = DummyTask::class.java.name
          isStageEnd = true
        }
      }
    }
    repository.store(pipeline)

    whenever(dummyTask.execute(any())) doReturn TaskResult.SUCCEEDED

    val stage = pipeline.stageByRef("1")
    val message = CompleteTask(PIPELINE, pipeline.id, "spinnaker", stage.id, "1", SUCCEEDED, SUCCEEDED)
    context.runToCompletion(pipeline, { queue.push(message) }, repository)

    repository.retrieve(PIPELINE, pipeline.id).apply {
      assertThat(status).isEqualTo(SUCCEEDED)
      assertThat(stageByRef("1").tasks.map { it.status }).containsExactly(SUCCEEDED, SUCCEEDED)
      assertThat(stageByRef("1").tasks.first().endTime).isEqualTo(taskEndTime)
    }
    verify(dummyTask, times(1)).execute(any())
  }
}

@Configuration
@Import(
  PropertyPlaceholderAutoConfiguration::class,
  OrcaConfiguration::class,
  QueueConfiguration::class,
  StageNavigator::class,
  RestrictExecutionDuringTimeWindow::class,
  OrcaQueueConfiguration::class
)
class TestConfig {

  @Bean
  fun registry(): MeterRegistry = SimpleMeterRegistry()

  @Bean
  fun dummyTask(): DummyTask = mock {
    on { extensionClass } doReturn DummyTask::class.java
    on { getDynamicTimeout(any()) } doReturn Duration.ofMinutes(2).toMillis()
    on { isEnabledPropertyName } doReturn SkippableTask.isEnabledPropertyName(DummyTask::class.java.simpleName)
  }

  @Bean
  fun dummyStage() = object : StageDefinitionBuilder {
    override fun taskGraph(stage: StageExecution, builder: Builder) {
      builder.withTask<DummyTask>("dummy")
    }

    override fun getType() = "dummy"
  }

  @Bean
  fun parallelStage() = object : StageDefinitionBuilder {
    override fun beforeStages(parent: StageExecution, graph: StageGraphBuilder) {
      listOf("us-east-1", "us-west-2", "eu-west-1")
        .map { region ->
          StageExecutionFactory.newStage(parent.execution, "dummy", "dummy $region", parent.context + mapOf("region" to region), parent, STAGE_BEFORE)
        }
        .forEach { graph.add(it) }
    }

    override fun getType() = "parallel"
  }

  @Bean
  fun syntheticFailureStage() = object : StageDefinitionBuilder {
    override fun getType() = "syntheticFailure"

    override fun taskGraph(stage: StageExecution, builder: Builder) {
      builder.withTask<DummyTask>("dummy")
    }

    override fun onFailureStages(stage: StageExecution, graph: StageGraphBuilder) {
      graph.add {
        it.type = "dummy"
        it.name = "onFailure1"
        it.context = stage.context
      }

      graph.add {
        it.type = "dummy"
        it.name = "onFailure2"
        it.context = stage.context
      }
    }
  }

  @Bean
  fun pipelineStage(@Autowired repository: ExecutionRepository): StageDefinitionBuilder =
    object : CancellableStage, StageDefinitionBuilder {
      override fun taskGraph(stage: StageExecution, builder: Builder) {
        builder.withTask<DummyTask>("dummy")
      }

      override fun getType() = "pipeline"

      override fun cancel(stage: StageExecution?): CancellableStage.Result {
        repository.cancel(PIPELINE, stage!!.context["executionId"] as String)
        return CancellableStage.Result(stage, mapOf("foo" to "bar"))
      }
    }

  @Bean
  fun currentInstanceId() = "localhost"

  @Bean
  fun contextParameterProcessor() = ContextParameterProcessor()

  @Bean
  fun defaultExceptionHandler() = DefaultExceptionHandler()

  @Bean
  fun deadMessageHandler(): DeadMessageCallback = { _, _ -> }

  @Bean
  @ConditionalOnMissingBean(Queue::class)
  fun queue(
    clock: Clock,
    deadMessageHandler: DeadMessageCallback,
    publisher: EventPublisher
  ) =
    InMemoryQueue(
      clock = clock,
      deadMessageHandlers = listOf(deadMessageHandler),
      publisher = publisher
    )

  @Bean
  fun applicationEventMulticaster(@Qualifier("applicationEventTaskExecutor") taskExecutor: ThreadPoolTaskExecutor): ApplicationEventMulticaster {
    // TODO rz - Add error handlers
    val async = SimpleApplicationEventMulticaster()
    async.setTaskExecutor(taskExecutor)
    val sync = SimpleApplicationEventMulticaster()

    return DelegatingApplicationEventMulticaster(sync, async)
  }
}
