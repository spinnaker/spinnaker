/*
 * Copyright 2018 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.netflix.spinnaker.orca.sql.telemetry

import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.ORCHESTRATION
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE
import com.netflix.spinnaker.orca.sql.pipeline.persistence.ExecutionStatisticsRepository
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.slf4j.LoggerFactory

class SqlActiveExecutionsMonitor(
  private val executionRepository: ExecutionStatisticsRepository,
  registry: MeterRegistry,
  refreshFrequencyMs: Long
) {

  private val log = LoggerFactory.getLogger(javaClass)

  private val executor = Executors.newScheduledThreadPool(1)

  private val activePipelineCounter = registry.gauge(
    "executions.active",
    Tags.of("executionType", PIPELINE.toString()),
    AtomicInteger(0)
  )

  private val activeOrchestrationCounter = registry.gauge(
    "executions.active",
    Tags.of("executionType", ORCHESTRATION.toString()),
    AtomicInteger(0)
  )

  init {
    executor.scheduleWithFixedDelay(
      {
        try {
          refreshGauges()
        } catch (e: Exception) {
          log.error("Unable to refresh active execution gauges", e)
        } catch (e: Error) {
          log.error("Fatal error refreshing active execution gauges, they will stop refreshing", e)
          throw e
        }
      },
      0,
      refreshFrequencyMs,
      TimeUnit.MILLISECONDS
    )
  }

  fun refreshGauges() {
    executionRepository.countActiveExecutions().run {
      log.info("Refreshing active execution gauges (active: ${total()})")

      activePipelineCounter.set(pipelines)
      activeOrchestrationCounter.set(orchestrations)
    }
  }
}
