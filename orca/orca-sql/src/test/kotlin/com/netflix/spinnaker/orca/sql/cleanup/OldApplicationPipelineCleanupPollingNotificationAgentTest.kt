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
import com.netflix.spinnaker.config.ExecutionCompressionProperties
import com.netflix.spinnaker.config.OldApplicationCleanupAgentConfiguration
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
class OldApplicationPipelineCleanupPollingNotificationAgentTest: JUnit5Minutests {
  val front50Service: Front50Service = mock()
  val clock = Clock.systemDefaultZone()

  val configuration: OldApplicationCleanupAgentConfiguration = OldApplicationCleanupAgentConfiguration(
    3600,
    1,
    1,
    setOf("application-2"),
    3,
    4
  )

  // [Fixture] that allows testing against a real sql database
  private inner class AgentWithRealSQLContext {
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
    val subject = OldApplicationPipelineCleanupPollingNotificationAgent(
      SqlNotificationClusterLock(database.context, clock, RetryProperties()) ,
      database.context,
      clock,
      NoopRegistry(),
      executionRepository,
      front50Service,
      configuration,
      OrcaSqlProperties(),
      listOf())
  }

  fun tests() = rootContext<AgentWithRealSQLContext> {
    fixture {
      AgentWithRealSQLContext()
    }

    beforeAll {
      Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable)
    }

    after {
      SqlTestUtil.cleanupDb(database.context)
      reset(front50Service)
    }

    context("successful cleanup") {
      val app1 = Application()
      app1.name = "application-1"
      val app2 = Application()
      app2.name = "application-2"

      test("validate that only those applications not known to front50 are deleted, and that are older than the threshold") {
        // given:
        // store 5 pipelines in the db, one for each application
        for (i in 1..5) {
          if (i == 5) executionRepository.store(buildExecution("application-$i", 5))
          else executionRepository.store(buildExecution("application-$i", 2))
        }
        var observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        var executions = observable.toList().blockingGet()

        // verify we see 5 pipelines in the db
        assert(executions.size == 5)

        val expectedFront50Applications = listOf(app1, app2)
          // let front50 say that it only knows of 2 applications
        whenever(front50Service.allApplicationsUnrestricted).doReturn(Calls.response(expectedFront50Applications))

        // when:
        subject.performCleanup()

        observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        executions = observable.toList().blockingGet()

        // validate that only those pipelines exist whose applications are known to front50,
        // and that have not breached the age threshold. So in this run, the threshold is 3 days
        // so we should expect to see only application-5 executions deleted
        assert(executions.size == 4)

        val expectedFront50ApplicationNames = expectedFront50Applications.map { it.name }.toSet()
        executions.forEach { assert(it.application != "application-5") }
      }

      test("validate that pipelines from applications in exclusion list are not deleted") {
        // given:
        // store 5 pipelines in the db, one for each application
        for (i in 1..5) {
          executionRepository.store(buildExecution("application-$i", 4))
        }
        var observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        var executions = observable.toList().blockingGet()

        // verify we see 5 pipelines in the db
        assert(executions.size == 5)

        val expectedFront50Applications = listOf(app1)
        // let front50 say that it only knows of 2 applications
        whenever(front50Service.allApplicationsUnrestricted).doReturn(Calls.response(expectedFront50Applications))

        // when:
        subject.performCleanup()

        observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        executions = observable.toList().blockingGet()

        // validate that only those pipelines exist whose applications are known to front50 and in excluded list
        assert(executions.size == 2)

        val expectedFront50ApplicationNames = "application-1"
        executions.forEach {
          assert(it.application == "application-2" || expectedFront50ApplicationNames.contains(it.application))
        }
      }
    }

    context("front50 exception handling") {
      val app1 = Application()
      app1.name = "application-1"
      val app2 = Application()
      app2.name = "application-2"

      test("no applications are deleted if front50 throws an exception") {
        // given:
        // store 5 pipelines in the db, one for each application
        for (i in 1..5) {
          executionRepository.store(buildExecution("application-$i", 4))
        }
        var observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        var executions = observable.toList().blockingGet()

        // verify we see 5 pipelines in the db
        assert(executions.size == 5)

        // front50 threw an exception for some reason
        whenever(front50Service.allApplicationsUnrestricted).doThrow(SpinnakerException("some-exception"))

        // when:
        val exception = assertThrows<SpinnakerException> {
          subject.performCleanup()
        }

        assert(exception.message != null)
        assert(exception.message!!.contains("Failed to fetch applications from front50"))
        assert(exception.cause!!.message!!.contains("some-exception"))

        observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        executions = observable.toList().blockingGet()

        // no pipelines are deleted since we couldn't get any applications from front50
        assert(executions.size == 5)
      }

      test("no applications are deleted if front50 returns 0 applications") {
        // given:
        // store 5 pipelines in the db, one for each application
        for (i in 1..5) {
          executionRepository.store(buildExecution("application-$i", 4))
        }
        var observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        var executions = observable.toList().blockingGet()

        // verify we see 5 pipelines in the db
        assert(executions.size == 5)

        // front50 returns 0 applications
        whenever(front50Service.allApplicationsUnrestricted).doReturn(Calls.response(emptyList<Application>()))

        // when:
        val exception = assertThrows<IllegalStateException> {
          subject.performCleanup()
        }

        // then:
        assert(exception.message != null)
        assert(exception.message!!.contains("Did not find any applications in front50"))

        observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        executions = observable.toList().blockingGet()

        // no pipelines are deleted since we don't want to delete all applications in the db
        assert(executions.size == 5)
      }

      test("no applications are deleted if applications to be deleted are greater than allowed configuration") {
        // given:
        // store 6 pipelines in the db, one for each application
        for (i in 1..6) {
          executionRepository.store(buildExecution("application-$i", 4))
        }
        var observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        var executions = observable.toList().blockingGet()

        // verify we see 6 pipelines in the db
        assert(executions.size == 6)

        // front50 returns 1 applications
        whenever(front50Service.allApplicationsUnrestricted).doReturn(Calls.response(listOf(app1)))

        // when:
        val exception = assertThrows<IllegalStateException> {
          subject.performCleanup()
        }

        // then:
        assert(exception.message != null)
        assert(exception.message!!.contains("Number of applications to delete: 4 is greater than the allowed value: 3"))

        observable = executionRepository.retrieve(ExecutionType.PIPELINE)
        executions = observable.toList().blockingGet()

        // no pipelines are deleted since we don't want to delete all applications in the db
        assert(executions.size == 6)
      }
    }
  }

  private fun buildExecution(application: String, daysOffset: Long): PipelineExecutionImpl {
    val execution = PipelineExecutionImpl(ExecutionType.PIPELINE, application)
    execution.status = ExecutionStatus.SUCCEEDED
    execution.buildTime = Instant.now().minus(daysOffset, ChronoUnit.DAYS).toEpochMilli()
    execution.name = daysOffset.toString()
    execution.stages.add(StageExecutionImpl(execution, "wait", "wait stage", mutableMapOf()))
    return execution
  }
}
