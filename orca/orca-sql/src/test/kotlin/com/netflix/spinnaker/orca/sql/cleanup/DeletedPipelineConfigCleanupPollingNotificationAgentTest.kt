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

package com.netflix.spinnaker.orca.sql.cleanup

import com.netflix.spectator.api.NoopRegistry
import com.netflix.spinnaker.config.DeletedPipelineConfigCleanupAgentConfiguration
import com.netflix.spinnaker.config.ExecutionCompressionProperties
import com.netflix.spinnaker.config.OrcaSqlProperties
import com.netflix.spinnaker.kork.exceptions.SpinnakerException
import com.netflix.spinnaker.kork.sql.config.RetryProperties
import com.netflix.spinnaker.kork.sql.test.SqlTestUtil
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType
import com.netflix.spinnaker.orca.front50.Front50Service
import com.netflix.spinnaker.orca.front50.model.Application
import com.netflix.spinnaker.orca.jackson.OrcaObjectMapper
import retrofit2.mock.Calls
import com.netflix.spinnaker.orca.notifications.SqlNotificationClusterLock
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl
import com.netflix.spinnaker.orca.sql.pipeline.persistence.SqlExecutionRepository
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.reset
import org.mockito.kotlin.whenever
import dev.minutest.junit.JUnit5Minutests
import dev.minutest.rootContext
import org.jooq.SQLDialect
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.assertThrows
import org.testcontainers.DockerClientFactory
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Note: Docker desktop is required to run these tests
 */
class DeletedPipelineConfigCleanupPollingNotificationAgentTest: JUnit5Minutests {
  private val front50Service: Front50Service = mock()
  private val clock = Clock.systemDefaultZone()
  private val app1 = Application()
  private val app2 = Application()

  companion object {
    private const val PIPELINE_CONFIG_1: String = "pipeline-config-1"
    private const val PIPELINE_CONFIG_2: String = "pipeline-config-2"
    private const val PIPELINE_CONFIG_3: String = "pipeline-config-3"
    private const val PIPELINE_CONFIG_4: String = "pipeline-config-4"
  }

  // [Fixture] that allows testing against a real sql database
  private inner class AgentWithRealSQLContext(configuration: DeletedPipelineConfigCleanupAgentConfiguration) {
    val database = SqlTestUtil.initDatabase("jdbc:tc:mysql:8.0.39:///somedb",  SQLDialect.MYSQL)!!
    val executionRepository = SqlExecutionRepository(
      null,
      database.context,
      OrcaObjectMapper.newInstance(),
      RetryProperties(),
      10,
      200,
      "default",
      "read",
      null,
      emptyList(),
      ExecutionCompressionProperties(),
      false,
      database.dataSource
    )
    val subject = DeletedPipelineConfigCleanupPollingNotificationAgent(
      SqlNotificationClusterLock(database.context, clock, RetryProperties()) ,
      database.context,
      clock,
      NoopRegistry(),
      executionRepository,
      front50Service,
      configuration,
      OrcaSqlProperties(),
      listOf()
    )
  }

  fun tests() = rootContext<AgentWithRealSQLContext> {
    fixture {
      val defaultConfiguration = DeletedPipelineConfigCleanupAgentConfiguration(
        3600,
        5,
        1,
        emptySet(),
        false,
        5
      )
      AgentWithRealSQLContext(defaultConfiguration)
    }

    beforeAll {
      Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable)
      app1.name = "APPLICATION-1"
      app2.name = "APPLICATION-2"
    }

    before {
      // given:
      // store 6 pipelines in the db, one for each application
      executionRepository.store(buildExecution(app1.name, PIPELINE_CONFIG_1, 6))
      executionRepository.store(buildExecution(app1.name, PIPELINE_CONFIG_1,5))
      executionRepository.store(buildExecution(app1.name, PIPELINE_CONFIG_2,4))
      executionRepository.store(buildExecution(app2.name, PIPELINE_CONFIG_3,8))
      executionRepository.store(buildExecution(app2.name, PIPELINE_CONFIG_4,6))
      executionRepository.store(buildExecution(app2.name, PIPELINE_CONFIG_4,4))

      val observable = executionRepository.retrieve(ExecutionType.PIPELINE)
      val executions = observable.toList().blockingGet()
      // verify we see 6 pipelines in the db
      assert(executions.size == 6)
    }

    after {
      SqlTestUtil.cleanupDb(database.context)
      reset(front50Service)
    }

    context("successful cleanup") {
      test("validate that only executions belonging to those pipeline configs not known to front50 are deleted, and that are older than the threshold") {
        // given:
        val expectedFront50Applications = listOf(app1, app2)
        // let front50 say that it only knows of 2 applications
        whenever(front50Service.allApplicationsUnrestricted).doReturn(Calls.response(expectedFront50Applications))

        val expectedFront50PipelineConfigs = listOf(
          mapOf(
            "id" to PIPELINE_CONFIG_1,
            "application" to app1.name,
            "name" to "sandboxDeploy",
            "triggers" to emptyList<Any>(),
            "stages" to emptyList<Map<String, Any>>()
            ),
          mapOf(
            "id" to PIPELINE_CONFIG_3,
            "application" to app2.name,
            "name" to "SingleEnvironmentPromote",
            "triggers" to emptyList<Any>(),
            "stages" to emptyList<Map<String, Any>>()
          )
        )
        // let front50 say that it only knows of 2 pipeline definitions
        whenever(front50Service.allPipelines).doReturn(Calls.response(expectedFront50PipelineConfigs))

        // when:
        subject.performCleanup()

        // then:
        val observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        val executions = observable.toList().blockingGet()

        // validate that only 5 pipelines exist, 2 for pipeline-config-1, 1 for pipeline-config-2, 1 for pipeline-config-3
        // and 1 for pipeline-config-4. Since config.deleteExecutionsOlderThanThresholdDays is 5, we only
        // delete the pipeline-config-4 execution named '6'
        assert(executions.size == 5)
        assert(executions.filter { it.pipelineConfigId.equals(PIPELINE_CONFIG_1) }.size == 2)
        assert(executions.filter { it.pipelineConfigId.equals(PIPELINE_CONFIG_2) }.size == 1)
        assert(executions.filter { it.pipelineConfigId.equals(PIPELINE_CONFIG_3) }.size == 1)
        assert(executions.filter { it.pipelineConfigId.equals(PIPELINE_CONFIG_4) }.size == 1)
        assert(executions.filter { it.pipelineConfigId.equals(PIPELINE_CONFIG_4) && it.name == "4"}.size == 1)

        val expectedFront50ApplicationNames = expectedFront50Applications.map { it.name }.toSet()
        executions.forEach { assert(expectedFront50ApplicationNames.contains(it.application)) }
      }
    }

    context("dry run mode") {
      fixture {
        val dryRunModeConfiguration = DeletedPipelineConfigCleanupAgentConfiguration(
          3600,
          1,
          1,
          emptySet(),
          true,
          5
        )
        AgentWithRealSQLContext(dryRunModeConfiguration)
      }

      test("verify no executions are deleted") {
        // given:
        val expectedFront50Applications = listOf(app1, app2)
        // let front50 say that it only knows of 2 applications
        whenever(front50Service.allApplicationsUnrestricted).doReturn(Calls.response(expectedFront50Applications))

        val expectedFront50PipelineConfigs = listOf(
          mapOf(
            "id" to PIPELINE_CONFIG_1,
            "application" to app1.name,
            "name" to "sandboxDeploy",
            "triggers" to emptyList<Any>(),
            "stages" to emptyList<Map<String, Any>>()
          ),
          mapOf(
            "id" to PIPELINE_CONFIG_3,
            "application" to app2.name,
            "name" to "SingleEnvironmentPromote",
            "triggers" to emptyList<Any>(),
            "stages" to emptyList<Map<String, Any>>()
          )
        )
        // let front50 say that it only knows of 2 applications
        whenever(front50Service.allPipelines).doReturn(Calls.response(expectedFront50PipelineConfigs))
        // when:
        subject.performCleanup()

        val observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        val executions = observable.toList().blockingGet()

        // validate that only 3 pipelines exist, 2 for pipeline-config-1 and one for pipeline-config-3
        assert(executions.size == 6)
        assert(executions.filter { it.pipelineConfigId.equals(PIPELINE_CONFIG_1) }.size == 2)
        assert(executions.filter { it.pipelineConfigId.equals(PIPELINE_CONFIG_2) }.size == 1)
        assert(executions.filter { it.pipelineConfigId.equals(PIPELINE_CONFIG_3) }.size == 1)
        assert(executions.filter { it.pipelineConfigId.equals(PIPELINE_CONFIG_4) }.size == 2)

        val expectedFront50ApplicationNames = expectedFront50Applications.map { it.name }.toSet()
        executions.forEach { assert(expectedFront50ApplicationNames.contains(it.application)) }
      }
    }

    context("front50 exception handling") {
      test("no pipelines are deleted if front50 throws an exception") {
        // given:
        // front50 threw an exception for some reason
        whenever(front50Service.allApplicationsUnrestricted).doThrow(SpinnakerException("some-exception"))

        // when:
        val exception = assertThrows<SpinnakerException> {
          subject.performCleanup()
        }

        assert(exception.message != null)
        assert(exception.message!!.contains("Failed to fetch applications from front50"))
        assert(exception.cause!!.message!!.contains("some-exception"))

        val observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        val executions = observable.toList().blockingGet()

        // no pipelines are deleted
        assert(executions.size == 6)
      }

      test("no pipelines are deleted if front50 returns 0 applications") {
        // given:
        // front50 returns 0 applications
        whenever(front50Service.allApplicationsUnrestricted).doReturn(Calls.response(emptyList<Application>()))

        // when:
        val exception = assertThrows<IllegalStateException> {
          subject.performCleanup()
        }

        // then:
        assert(exception.message != null)
        assert(exception.message!!.contains("Did not find any applications in front50"))

        val observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        val executions = observable.toList().blockingGet()

        // no pipelines are deleted
        assert(executions.size == 6)
      }

      test("no pipelines are deleted if front50 fails to return pipeline configs") {
        // given:

        val expectedFront50Applications = listOf(app1, app2)
        // let front50 say that it only knows of 2 applications
        whenever(front50Service.allApplicationsUnrestricted).doReturn(Calls.response(expectedFront50Applications))

        // front50 returns 0 pipeline configs
        whenever(front50Service.allPipelines).doThrow(SpinnakerException("some-exception"))

        // when:
        val exception = assertThrows<SpinnakerException> {
          subject.performCleanup()
        }

        // then:
        assert(exception.message != null)
        assert(exception.message!!.contains("Failed to fetch pipelines from front50"))

        val observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        val executions = observable.toList().blockingGet()

        // no pipelines are deleted
        assert(executions.size == 6)
      }

      test("no pipelines are deleted if front50 returns no pipeline configs") {
        // given:

        val expectedFront50Applications = listOf(app1, app2)
        // let front50 say that it only knows of 2 applications
        whenever(front50Service.allApplicationsUnrestricted).doReturn(Calls.response(expectedFront50Applications))

        // front50 returns 0 pipeline configs
        whenever(front50Service.allPipelines).doReturn(Calls.response(emptyList<Map<String, Any>>()))

        // when:
        val exception = assertThrows<IllegalStateException> {
          subject.performCleanup()
        }

        // then:
        assert(exception.message != null)
        assert(exception.message!!.contains("No suitable pipeline configs found for deletion"))

        val observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        val executions = observable.toList().blockingGet()

        // no pipelines are deleted
        assert(executions.size == 6)
      }
    }
  }

  private fun buildExecution(application: String, pipelineConfigId: String, daysOffset: Long): PipelineExecutionImpl {
    val execution = PipelineExecutionImpl(ExecutionType.PIPELINE, application)
    execution.pipelineConfigId = pipelineConfigId
    execution.status = ExecutionStatus.SUCCEEDED
    execution.buildTime = Instant.now().minus(daysOffset, ChronoUnit.DAYS).toEpochMilli()
    execution.name = daysOffset.toString()
    execution.stages.add(StageExecutionImpl(execution, "wait", "wait stage", mutableMapOf()))
    return execution
  }
}
