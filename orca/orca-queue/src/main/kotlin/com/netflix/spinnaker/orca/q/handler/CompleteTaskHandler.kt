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

package com.netflix.spinnaker.orca.q.handler

import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.FAILED_CONTINUE
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.NOT_STARTED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.REDIRECT
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SKIPPED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SUCCEEDED
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution
import com.netflix.spinnaker.orca.api.pipeline.models.TaskExecution
import com.netflix.spinnaker.orca.events.TaskComplete
import com.netflix.spinnaker.orca.ext.afterStages
import com.netflix.spinnaker.orca.ext.isManuallySkipped
import com.netflix.spinnaker.orca.ext.nextTask
import com.netflix.spinnaker.orca.pipeline.StageDefinitionBuilderFactory
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.pipeline.util.ContextParameterProcessor
import com.netflix.spinnaker.orca.q.CompleteStage
import com.netflix.spinnaker.orca.q.CompleteTask
import com.netflix.spinnaker.orca.q.NoDownstreamTasks
import com.netflix.spinnaker.orca.q.SkipStage
import com.netflix.spinnaker.orca.q.StartTask
import com.netflix.spinnaker.orca.q.get
import com.netflix.spinnaker.orca.q.metrics.MetricsTagHelper
import com.netflix.spinnaker.q.Message
import com.netflix.spinnaker.q.Queue
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import java.lang.Exception
import java.time.Clock
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Component

@Component
class CompleteTaskHandler(
  override val queue: Queue,
  override val repository: ExecutionRepository,
  override val stageDefinitionBuilderFactory: StageDefinitionBuilderFactory,
  override val contextParameterProcessor: ContextParameterProcessor,
  @Qualifier("queueEventPublisher") private val publisher: ApplicationEventPublisher,
  private val clock: Clock,
  private val registry: MeterRegistry
) : OrcaMessageHandler<CompleteTask>, ExpressionAware {

  override fun handle(message: CompleteTask) {
    message.withTask { stage, task ->
      if (message.isRepeatFor(task)) {
        // Idempotency guard: a redelivered CompleteTask must not re-mutate a task that
        // has already been completed, nor publish or count its completion again.
        //
        // The "duplicate" vs "conflict" distinction is observable via the
        // `orca.task.complete.suppressed` counter: a non-zero `kind=conflict` rate means two
        // RunTask handlers raced and produced divergent outcomes.
        val suppressionKind = if (task.status == message.status || task.status == NOT_STARTED) "duplicate" else "conflict"
        registry.counter(
          "orca.task.complete.suppressed",
          "kind", suppressionKind,
          "existingStatus", task.status.toString(),
          "messageStatus", message.status.toString()
        ).increment()

        if (suppressionKind == "duplicate") {
          log.debug(
            "Ignoring duplicate CompleteTask for stage {} task {} (status {}); already complete",
            stage.id, task.id, task.status
          )
        } else {
          log.warn(
            "Ignoring conflicting CompleteTask for stage {} task {} (existing status {}, message status {}); refusing to overwrite",
            stage.id, task.id, task.status, message.status
          )
        }
        stage.ensureFollowUp(task, message)
        return@withTask
      }

      task.status = message.status
      task.endTime = clock.millis()
      val mergedContextStage = stage.withMergedContext()
      trackResult(stage, task, message.status)

      if (message.status == REDIRECT) {
        mergedContextStage.handleRedirect()
      } else {
        repository.storeStage(mergedContextStage)

        queue.push(stage.followUp(task, message, message.originalStatus))

        publisher.publishEvent(TaskComplete(this, mergedContextStage, task))
      }
    }
  }

  /**
   * @return `true` if this message's outcome, or another one, is already stored for [task].
   */
  private fun CompleteTask.isRepeatFor(task: TaskExecution): Boolean =
    when {
      // handleRedirect resets the task, so if it is not started the loop was already reset.
      status == REDIRECT && task.status == NOT_STARTED -> true
      // StartTaskHandler stores a task disabled by configuration as SKIPPED with no end time and
      // relies on this handler to complete it.
      status == SKIPPED && task.status == SKIPPED && task.endTime == null -> false
      else -> task.status.isComplete
    }

  /**
   * @return the message that moves the stage on from [task], based on the status stored for it.
   */
  private fun StageExecution.followUp(task: TaskExecution, message: CompleteTask, originalStatus: ExecutionStatus?): Message =
    when {
      isManuallySkipped() -> SkipStage(topLevelStage)
      shouldCompleteStage(task, task.status, originalStatus) -> CompleteStage(message)
      else -> nextTask(task)?.let { StartTask(message, it.id) } ?: NoDownstreamTasks(message)
    }

  /**
   * The handler may have failed after storing the outcome of [task] but before pushing the message
   * that follows it, so make sure that message exists, unless the stage has already moved on.
   */
  private fun StageExecution.ensureFollowUp(task: TaskExecution, message: CompleteTask) {
    if (status.isComplete) {
      return
    }

    if (task.status == NOT_STARTED) {
      // the loop was reset by an earlier REDIRECT
      tasks.first { it.isLoopStart }.let {
        if (it.status == NOT_STARTED) {
          queue.ensure(StartTask(message, it.id), Duration.ZERO)
        }
      }
      return
    }

    // After stages are only planned by CompleteStageHandler. Another CompleteStage while they run
    // would fail the stage.
    val nextTaskStarted = nextTask(task).let { it != null && it.status != NOT_STARTED }
    if (nextTaskStarted || afterStages().isNotEmpty()) {
      return
    }

    if (isManuallySkipped()) {
      if (!topLevelStage.status.isComplete) {
        queue.ensure(SkipStage(topLevelStage), Duration.ZERO)
      }
      return
    }

    val sameStatus = task.status == message.status
    if (!sameStatus && task.status == FAILED_CONTINUE && !task.isStageEnd) {
      // Whether to run the next task depends on the original status, which is not stored. Leave it
      // to the message that stored this status, which is redelivered if it failed.
      log.warn("Not ensuring the message that follows stage {} task {}; its original status is unknown", id, task.id)
      return
    }

    queue.ensure(followUp(task, message, if (sameStatus) message.originalStatus else null), Duration.ZERO)
  }

  fun shouldCompleteStage(task: TaskExecution, status: ExecutionStatus, originalStatus: ExecutionStatus?): Boolean {
    if (task.isStageEnd) {
      // last task in the stage
      return true
    }

    if (originalStatus == FAILED_CONTINUE) {
      // the task explicitly returned FAILED_CONTINUE and _should_ run subsequent tasks
      return false
    }

    // the task _should not_ run subsequent tasks
    return status.isHalt || originalStatus?.isHalt == true
  }

  override val messageType = CompleteTask::class.java

  private fun StageExecution.handleRedirect() {
    tasks.let { tasks ->
      val start = tasks.indexOfFirst { it.isLoopStart }
      val end = tasks.indexOfLast { it.isLoopEnd }
      tasks[start..end].forEach {
        it.endTime = null
        it.status = NOT_STARTED
      }
      repository.storeStage(this)
      queue.push(StartTask(execution.type, execution.id, execution.application, id, tasks[start].id))
    }
  }

  private fun trackResult(stage: StageExecution, taskModel: TaskExecution, status: ExecutionStatus) {
    try {
      val commonTags = MetricsTagHelper.commonTags(stage, taskModel, status)
      val detailedTags = MetricsTagHelper.detailedTaskTags(stage, taskModel, status)

      // we are looking at the time it took to complete the whole execution, not just one invocation
      val elapsedMillis = clock.millis() - (taskModel.startTime ?: 0)

      hashMapOf(
        "task.completions.duration" to commonTags + Tag.of("application", stage.execution.application),
        "task.completions.duration.withType" to commonTags + detailedTags
      ).forEach { name, tags ->
        registry.timer(name, tags).record(elapsedMillis, TimeUnit.MILLISECONDS)
      }
    } catch (e: Exception) {
      log.warn("Failed to track result for stage: ${stage.id}, task: ${taskModel.id}", e)
    }
  }
}
