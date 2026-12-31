/*
 * Copyright 2026 spinnaker.io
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

package com.netflix.spinnaker.orca.q.sql

import com.netflix.spinnaker.config.ExecutionCompressionProperties
import com.netflix.spinnaker.kork.sql.config.RetryProperties
import com.netflix.spinnaker.kork.sql.test.SqlTestUtil
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.CANCELED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.NOT_STARTED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.RUNNING
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SUCCEEDED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.TERMINAL
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution
import com.netflix.spinnaker.orca.api.test.pipeline
import com.netflix.spinnaker.orca.api.test.stage
import com.netflix.spinnaker.orca.events.ExecutionComplete
import com.netflix.spinnaker.orca.jackson.OrcaObjectMapper
import com.netflix.spinnaker.orca.pipeline.StageDefinitionBuilderFactory
import com.netflix.spinnaker.orca.q.CancelExecution
import com.netflix.spinnaker.orca.q.CompleteExecution
import com.netflix.spinnaker.orca.q.RestartStage
import com.netflix.spinnaker.orca.q.handler.CancelExecutionHandler
import com.netflix.spinnaker.orca.q.handler.CompleteExecutionHandler
import com.netflix.spinnaker.orca.q.handler.RestartStageHandler
import com.netflix.spinnaker.orca.q.singleTaskStage
import com.netflix.spinnaker.orca.sql.pipeline.persistence.SqlExecutionRepository
import com.netflix.spinnaker.q.Queue
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.time.Clock
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.context.ApplicationEventPublisher
import org.testcontainers.DockerClientFactory

class CompleteExecutionHandlerSqlTest {

  private lateinit var database: SqlTestUtil.TestDatabase
  private lateinit var repository: SqlExecutionRepository
  private val queue: Queue = mock()
  private val publisher: ApplicationEventPublisher = mock()

  @BeforeEach
  fun setUp() {
    assumeTrue(DockerClientFactory.instance().isDockerAvailable)
    database = SqlTestUtil.initTcMysqlDatabase()!!
    repository = SqlExecutionRepository(
      "test",
      database.context,
      OrcaObjectMapper.newInstance(),
      RetryProperties(),
      10,
      100,
      "poolName",
      "readPoolName",
      null,
      emptyList(),
      ExecutionCompressionProperties().apply { enabled = false },
      false,
      mock<DataSource>()
    )
  }

  @AfterEach
  fun tearDown() {
    SqlTestUtil.cleanupDb(database.context)
    database.close()
  }

  @Test
  fun `a stage restarted while the execution is being completed can still complete it`() {
    val execution = runningPipeline(TERMINAL)

    completeExecution(execution) { restartStage(execution) }

    var stored = repository.retrieve(PIPELINE, execution.id)
    assertThat(stored.status).isEqualTo(RUNNING)
    assertThat(stored.stageByRef("1").status).isEqualTo(NOT_STARTED)

    // the restarted stage succeeds and completes the execution
    repository.storeStage(stored.stageByRef("1").apply { status = SUCCEEDED })
    completeExecution(execution)

    stored = repository.retrieve(PIPELINE, execution.id)
    assertThat(stored.status).isEqualTo(SUCCEEDED)
    assertThat(publishedStatuses()).containsExactly(SUCCEEDED)
  }

  @Test
  fun `a cancellation made while the execution is being completed is not erased`() {
    val execution = runningPipeline(SUCCEEDED)

    completeExecution(execution) { cancel(execution) }

    val stored = repository.retrieve(PIPELINE, execution.id)
    assertThat(stored.status).isEqualTo(CANCELED)
    assertThat(stored.isCanceled).isTrue()
    assertThat(stored.canceledBy).isEqualTo("user")
    assertThat(publishedStatuses()).containsExactly(CANCELED)
  }

  @Test
  fun `a cancellation that leaves the execution running is kept when a failed branch completes it`() {
    val execution = runningPipeline(TERMINAL, RUNNING)

    // the second branch is still running, so the cancellation doesn't change the execution's status
    completeExecution(execution) {
      cancel(execution)
      assertThat(repository.retrieve(PIPELINE, execution.id).status).isEqualTo(RUNNING)
    }

    val stored = repository.retrieve(PIPELINE, execution.id)
    assertThat(stored.status).isEqualTo(TERMINAL)
    assertThat(stored.isCanceled).isTrue()
    assertThat(stored.canceledBy).isEqualTo("user")
  }

  private fun runningPipeline(vararg stageStatuses: ExecutionStatus) =
    pipeline {
      application = "orca"
      status = RUNNING
      stageStatuses.forEachIndexed { i, stageStatus ->
        stage {
          refId = "${i + 1}"
          type = singleTaskStage.type
          status = stageStatus
        }
      }
    }.also(repository::store)

  /** Handles [CompleteExecution], running [afterLoad] right after the handler loaded the execution. */
  private fun completeExecution(execution: PipelineExecution, afterLoad: () -> Unit = {}) {
    val interleavingRepository = spy(repository)
    doAnswer { invocation -> invocation.callRealMethod().also { afterLoad() } }
      .whenever(interleavingRepository).retrieve(PIPELINE, execution.id)

    CompleteExecutionHandler(queue, interleavingRepository, publisher, SimpleMeterRegistry(), 0)
      .handle(CompleteExecution(execution))
  }

  private fun cancel(execution: PipelineExecution) =
    CancelExecutionHandler(queue, repository, publisher)
      .handle(CancelExecution(execution, "user", "reason"))

  private fun restartStage(execution: PipelineExecution) =
    RestartStageHandler(
      queue,
      repository,
      StageDefinitionBuilderFactory { singleTaskStage },
      mock(),
      Clock.systemUTC()
    ).handle(RestartStage(execution, execution.stageByRef("1").id, "user"))

  private fun publishedStatuses() =
    argumentCaptor<ExecutionComplete>().run {
      verify(publisher, atLeastOnce()).publishEvent(capture())
      allValues.map { it.status }
    }
}
