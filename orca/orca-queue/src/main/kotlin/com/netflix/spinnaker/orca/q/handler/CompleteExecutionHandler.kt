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
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.CANCELED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.FAILED_CONTINUE
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.NOT_STARTED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.RUNNING
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SKIPPED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.STOPPED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SUCCEEDED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.TERMINAL
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution
import com.netflix.spinnaker.orca.events.ExecutionComplete
import com.netflix.spinnaker.orca.ext.allUpstreamStagesComplete
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.q.CancelStage
import com.netflix.spinnaker.orca.q.CompleteExecution
import com.netflix.spinnaker.orca.q.StartWaitingExecutions
import com.netflix.spinnaker.q.AttemptsAttribute
import com.netflix.spinnaker.q.Queue
import io.micrometer.core.instrument.MeterRegistry
import net.logstash.logback.argument.StructuredArguments.kv
import java.time.Duration
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Component

@Component
class CompleteExecutionHandler(
  override val queue: Queue,
  override val repository: ExecutionRepository,
  @Qualifier("queueEventPublisher") private val publisher: ApplicationEventPublisher,
  private val registry: MeterRegistry,
  @Value("\${queue.retry.delay.ms:30000}") retryDelayMs: Long
) : OrcaMessageHandler<CompleteExecution> {

  private val log = LoggerFactory.getLogger(javaClass)
  private val retryDelay = Duration.ofMillis(retryDelayMs)

  override fun handle(message: CompleteExecution) {
    message.withExecution { loaded ->
      if (loaded.determineFinalStatus() == null) {
        onNotCompleted(message, loaded)
      } else {
        // The execution may have been canceled or restarted since it was loaded. Decide again based
        // on its latest state, so that storing the final status doesn't undo that.
        val completed = repository.computeStatus(loaded.type, loaded.id) { it.determineFinalStatus() }
        if (completed != null) {
          onCompleted(completed)
        } else {
          onNotCompleted(message, repository.retrieve(loaded.type, loaded.id, true))
        }
      }
    }
  }

  private fun onCompleted(execution: PipelineExecution) {
    val executionContextSize = execution.getTotalSize()
    if (executionContextSize.isPresent) {
      log.info("completed pipeline execution size: {},{},{},{},{}",
        kv("application", execution.application),
        kv("pipelineName", execution.name),
        kv("pipelineConfigId", execution.pipelineConfigId),
        kv("pipelineExecutionId", execution.id),
        kv("size", executionContextSize.get()))
    }
    publisher.publishEvent(ExecutionComplete(this, execution))

    registry.counter(
      "executions.completed",
      "status", execution.status.name,
      "executionType", execution.type.name,
      "application", execution.application,
      "origin", execution.origin ?: "unknown"
    ).increment()
    if (execution.status != SUCCEEDED) {
      execution
        .topLevelStages
        .filter { it.status == RUNNING }
        .forEach {
          queue.push(CancelStage(it))
        }
    }
    startWaitingExecutions(execution)
  }

  /** Handles an execution that already has a final status, or can't get one yet. */
  private fun onNotCompleted(message: CompleteExecution, execution: PipelineExecution) {
    if (execution.status.isComplete) {
      log.info("Execution ${execution.id} already completed with ${execution.status} status")
    } else {
      val attempts = message.getAttribute<AttemptsAttribute>()?.attempts ?: 0
      log.info("Re-queuing $message as the execution is not yet complete (attempts: $attempts)")
      queue.push(message, retryDelay)
    }
    startWaitingExecutions(execution)
  }

  private fun startWaitingExecutions(execution: PipelineExecution) {
    log.debug("Execution ${execution.id} is with ${execution.status} status and  Disabled concurrent executions is ${execution.isLimitConcurrent}")
    if (execution.status != RUNNING) {
      execution.pipelineConfigId?.let {
        queue.push(StartWaitingExecutions(it, purgeQueue = !execution.isKeepWaitingPipelines))
      }
    } else {
      log.debug("Not starting waiting executions as execution ${execution.id} is currently RUNNING.")
    }
  }

  /**
   * @return the final status, or null if the execution already has one or is not yet complete
   */
  private fun PipelineExecution.determineFinalStatus(): ExecutionStatus? {
    val stages = topLevelStages
    return when {
      status.isComplete -> null
      stages.all { it.status in setOf(SUCCEEDED, SKIPPED, FAILED_CONTINUE) } -> SUCCEEDED
      stages.any { it.status == TERMINAL } -> TERMINAL
      stages.any { it.status == CANCELED } -> CANCELED
      stages.any { it.status == STOPPED } && !stages.otherBranchesIncomplete() ->
        if (shouldOverrideSuccess()) TERMINAL else SUCCEEDED
      else -> null
    }
  }

  private val PipelineExecution.topLevelStages
    get(): List<StageExecution> = stages.filter { it.parentStageId == null }

  private fun PipelineExecution.shouldOverrideSuccess(): Boolean =
    stages
      .filter { it.status == STOPPED }
      .any { it.context["completeOtherBranchesThenFail"] == true }

  private fun List<StageExecution>.otherBranchesIncomplete() =
    any { it.status == RUNNING } ||
      any { it.status == NOT_STARTED && it.allUpstreamStagesComplete() }

  override val messageType = CompleteExecution::class.java
}
