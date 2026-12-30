/*
 * Copyright 2026 DoorDash, Inc.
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

package com.netflix.spinnaker.orca.q.handler

import com.netflix.spinnaker.orca.DefaultStageResolver
import com.netflix.spinnaker.orca.NoOpTaskImplementationResolver
import com.netflix.spinnaker.orca.api.pipeline.SyntheticStageOwner.STAGE_AFTER
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.FAILED_CONTINUE
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.NOT_STARTED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.REDIRECT
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.RUNNING
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SKIPPED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SUCCEEDED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.TERMINAL
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution
import com.netflix.spinnaker.orca.api.test.pipeline
import com.netflix.spinnaker.orca.api.test.stage
import com.netflix.spinnaker.orca.events.TaskComplete
import com.netflix.spinnaker.orca.pipeline.DefaultStageDefinitionBuilderFactory
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.pipeline.util.ContextParameterProcessor
import com.netflix.spinnaker.orca.q.CompleteStage
import com.netflix.spinnaker.orca.q.CompleteTask
import com.netflix.spinnaker.orca.q.SkipStage
import com.netflix.spinnaker.orca.q.StageDefinitionBuildersProvider
import com.netflix.spinnaker.orca.q.StartTask
import com.netflix.spinnaker.orca.q.buildTasks
import com.netflix.spinnaker.orca.q.multiTaskStage
import com.netflix.spinnaker.orca.q.rollingPushStage
import com.netflix.spinnaker.q.Message
import com.netflix.spinnaker.q.Queue
import com.netflix.spinnaker.time.fixedClock
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import org.springframework.context.ApplicationEventPublisher

/**
 * The handler stores a task's outcome before pushing the message that follows it, so a repeated
 * CompleteTask must leave the task alone but still make sure that message exists.
 */
class CompleteTaskHandlerRepeatedMessageTest {

  private val queue: Queue = mock()
  private val repository: ExecutionRepository = mock()
  private val publisher: ApplicationEventPublisher = mock()
  private val registry = SimpleMeterRegistry()
  private val clock = fixedClock()

  private val subject = CompleteTaskHandler(
    queue,
    repository,
    DefaultStageDefinitionBuilderFactory(DefaultStageResolver(StageDefinitionBuildersProvider(emptyList()))),
    ContextParameterProcessor(),
    publisher,
    clock,
    registry
  )

  private val stage = runningStage()

  // -- the first delivery stored the outcome but failed to push the next message

  @Test
  fun `redelivery after a failed push starts the next task`() {
    assertRedeliveryEnsures(completeTask("1", SUCCEEDED), StartTask(stage, "2"))
  }

  @Test
  fun `redelivery after a failed push completes the stage after its last task`() {
    stage.tasks[0].status = SUCCEEDED
    stage.tasks[1].status = SUCCEEDED

    assertRedeliveryEnsures(completeTask("3", SUCCEEDED), CompleteStage(stage))
  }

  @Test
  fun `redelivery after a failed push completes the stage of a failed task`() {
    assertRedeliveryEnsures(completeTask("1", TERMINAL), CompleteStage(stage))
  }

  @Test
  fun `redelivery after a failed push completes the stage if the task's failure was ignored`() {
    assertRedeliveryEnsures(completeTask("1", FAILED_CONTINUE, TERMINAL), CompleteStage(stage))
  }

  @Test
  fun `redelivery after a failed push starts the next task if the task asked to continue`() {
    assertRedeliveryEnsures(completeTask("1", FAILED_CONTINUE, FAILED_CONTINUE), StartTask(stage, "2"))
  }

  @Test
  fun `redelivery after a failed push skips a manually skipped stage`() {
    stage.context["manualSkip"] = true

    assertRedeliveryEnsures(completeTask("1", SKIPPED), SkipStage(stage))
  }

  @Test
  fun `redelivery after a failed push restarts the loop`() {
    val stage = loopingStage()
    val message = completeTask("4", REDIRECT, stage = stage)
    failNextPush()

    assertThrows<IllegalStateException> { subject.handle(message) }
    subject.handle(message)

    verify(queue).ensure(StartTask(stage, "2"), Duration.ZERO)
    verify(repository, times(1)).storeStage(any())
    assertThat(stage.tasks.map { it.status })
      .containsExactly(SUCCEEDED, NOT_STARTED, NOT_STARTED, NOT_STARTED, NOT_STARTED)
  }

  // -- late duplicates, once the stage has moved on

  @Test
  fun `a late duplicate pushes nothing if the next task has started`() {
    listOf(RUNNING, SUCCEEDED).forEach { nextStatus ->
      complete("1", SUCCEEDED)
      stage.tasks[1].status = nextStatus

      assertIgnored(completeTask("1", SUCCEEDED))
    }
  }

  @Test
  fun `a late duplicate pushes nothing if the stage is complete`() {
    listOf("1", "2", "3").forEach { complete(it, SUCCEEDED) }
    stage.status = SUCCEEDED

    assertIgnored(completeTask("3", SUCCEEDED))
  }

  @Test
  fun `a late duplicate does not complete a stage whose after stages are running`() {
    listOf("1", "2", "3").forEach { complete(it, SUCCEEDED) }
    stage.stage {
      syntheticStageOwner = STAGE_AFTER
      status = RUNNING
    }

    assertIgnored(completeTask("3", SUCCEEDED))
  }

  @Test
  fun `a late duplicate does not skip a manually skipped stage again`() {
    stage.context["manualSkip"] = true
    val child = stage.stage {
      type = multiTaskStage.type
      multiTaskStage.buildTasks(this, NoOpTaskImplementationResolver())
      status = RUNNING
    }
    child.tasks[0].status = SKIPPED
    child.tasks[0].endTime = 1L
    stage.status = SKIPPED

    assertIgnored(completeTask("1", SKIPPED, stage = child))
  }

  @Test
  fun `a late duplicate does not reset a loop that is running again`() {
    val stage = loopingStage()
    val message = completeTask("4", REDIRECT, stage = stage)
    subject.handle(message)
    stage.tasks[1].status = SUCCEEDED
    stage.tasks[2].status = RUNNING

    subject.handle(message)

    assertThat(stage.tasks.map { it.status })
      .containsExactly(SUCCEEDED, SUCCEEDED, RUNNING, NOT_STARTED, NOT_STARTED)
    verify(repository, times(1)).storeStage(any())
    verify(queue).push(StartTask(stage, "2"))
    verifyNoMoreInteractions(queue)
  }

  // -- a message with a different status than the stored one

  @Test
  fun `a conflicting message follows the stored status`() {
    complete("1", SUCCEEDED)

    subject.handle(completeTask("1", TERMINAL))
    subject.handle(completeTask("1", REDIRECT))

    verify(queue, times(2)).ensure(StartTask(stage, "2"), Duration.ZERO)
    assertUntouched("1", SUCCEEDED)
  }

  @Test
  fun `a conflicting message does not continue a failed stage`() {
    complete("1", TERMINAL)

    subject.handle(completeTask("1", SUCCEEDED))

    verify(queue).ensure(CompleteStage(stage), Duration.ZERO)
    assertUntouched("1", TERMINAL)
  }

  @Test
  fun `a conflicting message pushes nothing if the next step depends on the unknown original status`() {
    complete("1", FAILED_CONTINUE)

    assertIgnored(completeTask("1", SUCCEEDED))
  }

  // -- tasks disabled by configuration, which StartTaskHandler stores as SKIPPED

  @Test
  fun `completes a task that was disabled by configuration once`() {
    stage.tasks[0].status = SKIPPED
    val message = completeTask("1", SKIPPED)

    subject.handle(message)

    assertThat(stage.tasks[0].endTime).isEqualTo(clock.millis())
    verify(repository).storeStage(any())
    verify(queue).push(StartTask(stage, "2"))
    verify(publisher).publishEvent(any<TaskComplete>())
    assertThat(completionCount()).isEqualTo(1L)

    subject.handle(message)

    verify(queue).ensure(StartTask(stage, "2"), Duration.ZERO)
    verifyNoMoreInteractions(queue, publisher)
    verify(repository, times(1)).storeStage(any())
    assertThat(completionCount()).isEqualTo(1L)
  }

  private fun assertRedeliveryEnsures(message: CompleteTask, expected: Message) {
    failNextPush()

    assertThrows<IllegalStateException> { subject.handle(message) }
    verify(queue, never()).ensure(any(), any())
    val endTime = stage.taskById(message.taskId).endTime

    subject.handle(message)

    verify(queue).ensure(expected, Duration.ZERO)
    verify(repository, times(1)).storeStage(any())
    verify(publisher, never()).publishEvent(any<TaskComplete>())
    assertThat(stage.taskById(message.taskId).status).isEqualTo(message.status)
    assertThat(stage.taskById(message.taskId).endTime).isEqualTo(endTime)
    assertThat(completionCount()).isEqualTo(1L)
  }

  private fun assertIgnored(message: CompleteTask) {
    subject.handle(message)

    verifyNoMoreInteractions(queue, publisher)
    verify(repository, never()).storeStage(any())
  }

  private fun assertUntouched(taskId: String, status: ExecutionStatus) {
    assertThat(stage.taskById(taskId).status).isEqualTo(status)
    assertThat(stage.taskById(taskId).endTime).isEqualTo(1L)
    verify(repository, never()).storeStage(any())
    verifyNoMoreInteractions(queue, publisher)
    assertThat(completionCount()).isEqualTo(0L)
  }

  private fun failNextPush() {
    doThrow(IllegalStateException("queue is down")).doNothing().whenever(queue).push(any())
  }

  private fun complete(taskId: String, status: ExecutionStatus) {
    stage.taskById(taskId).status = status
    stage.taskById(taskId).endTime = 1L
  }

  private fun completeTask(
    taskId: String,
    status: ExecutionStatus,
    originalStatus: ExecutionStatus = status,
    stage: StageExecution = this.stage
  ) = CompleteTask(PIPELINE, stage.execution.id, stage.execution.application, stage.id, taskId, status, originalStatus)

  private fun completionCount(): Long =
    registry.find("task.completions.duration").timers().map { it.count() }.sum()

  private fun runningStage(): StageExecution =
    pipeline {
      application = "foo"
      stage {
        type = multiTaskStage.type
        multiTaskStage.buildTasks(this, NoOpTaskImplementationResolver())
        status = RUNNING
        tasks[0].status = RUNNING
      }
    }.also { whenever(repository.retrieve(PIPELINE, it.id)) doReturn it }.stages.first()

  private fun loopingStage(): StageExecution =
    pipeline {
      application = "foo"
      stage {
        type = rollingPushStage.type
        rollingPushStage.buildTasks(this, NoOpTaskImplementationResolver())
        status = RUNNING
        tasks[0].status = SUCCEEDED
        tasks[1].status = SUCCEEDED
        tasks[2].status = SUCCEEDED
        tasks[3].status = RUNNING
      }
    }.also { whenever(repository.retrieve(PIPELINE, it.id)) doReturn it }.stages.first()
}
