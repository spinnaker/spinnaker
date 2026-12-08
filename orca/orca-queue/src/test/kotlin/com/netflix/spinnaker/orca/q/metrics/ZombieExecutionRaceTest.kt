/*
 * Copyright 2026 spinnaker.io
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *   http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.netflix.spinnaker.orca.q.metrics

import com.fasterxml.jackson.core.JsonProcessingException
import com.netflix.spectator.api.BasicTag
import com.netflix.spectator.api.DefaultRegistry
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.RUNNING
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SUCCEEDED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.ORCHESTRATION
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution
import com.netflix.spinnaker.orca.api.test.pipeline
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository.ExecutionCriteria
import com.netflix.spinnaker.orca.q.ZombieExecutionService
import com.netflix.spinnaker.q.metrics.MonitorableQueue
import com.netflix.spinnaker.time.fixedClock
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.schedulers.Schedulers
import java.time.Duration
import java.time.Instant
import java.util.Optional
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ZombieExecutionRaceTest {
  private val queue: MonitorableQueue = mock()
  private val repository: ExecutionRepository = mock()
  private val clock = fixedClock(instant = Instant.parse("2026-01-01T10:00:00Z"))
  private val service = ZombieExecutionService(repository, queue, clock, Optional.of(Schedulers.trampoline()))
  private val monitoringCriteria = ExecutionCriteria().setStatuses(RUNNING).setSkipUnreadableExecutions(true)

  @Test
  fun `does not count a pipeline that finishes during the queue check`() {
    val candidate = runningPipeline()
    val completed = pipeline {
      id = candidate.id
      status = SUCCEEDED
      buildTime = candidate.buildTime
    }

    stubCandidates(candidate)
    var currentExecution = candidate
    whenever(repository.retrieve(PIPELINE, candidate.id, true)).thenAnswer { currentExecution }
    whenever(queue.containsMessage(any())).thenAnswer {
      currentExecution = completed
      false
    }

    val registry = DefaultRegistry()
    val agent = ZombieExecutionCheckingAgent(
      service,
      registry,
      clock,
      mock(),
      pollingIntervalMs = 10,
      zombieCheckEnabled = true,
      zombieCheckCutoffMinutes = 10,
      queueEnabled = true
    )
    agent.checkForZombies()

    val counter = registry.counter(
      "queue.zombies",
      listOf(BasicTag("application", candidate.application), BasicTag("type", candidate.type.name))
    )
    assertThat(counter.count()).isZero()
  }

  @Test
  fun `only monitoring can skip a candidate that becomes unreadable`() {
    val unreadable = runningPipeline()
    val running = runningPipeline()
    val failure = object : JsonProcessingException("Unreadable execution") {}
    stubCandidates(unreadable, running)
    whenever(repository.retrieve(PIPELINE, unreadable.id, true)).thenAnswer { throw failure }
    whenever(repository.retrieve(PIPELINE, running.id, true)) doReturn running

    assertThat(service.findAllZombies(Duration.ofMinutes(10), skipUnreadableExecutions = true))
      .containsExactly(running)

    stubCandidates(unreadable, running, criteria = ExecutionCriteria().setStatuses(RUNNING))
    assertThatThrownBy { service.findAllZombies(Duration.ofMinutes(10)) }.isSameAs(failure)
  }

  private fun stubCandidates(vararg executions: PipelineExecution, criteria: ExecutionCriteria = monitoringCriteria) {
    whenever(repository.retrieve(PIPELINE, criteria)) doReturn Observable.fromArray(*executions)
    whenever(repository.retrieve(ORCHESTRATION, criteria)) doReturn Observable.empty()
  }

  private fun runningPipeline() = pipeline {
    status = RUNNING
    buildTime = clock.instant().minus(Duration.ofHours(1)).toEpochMilli()
  }
}
