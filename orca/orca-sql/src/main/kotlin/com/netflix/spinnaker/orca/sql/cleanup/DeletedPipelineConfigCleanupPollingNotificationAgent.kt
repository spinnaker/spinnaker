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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.netflix.spectator.api.Registry
import com.netflix.spinnaker.config.DeletedPipelineConfigCleanupAgentConfiguration
import com.netflix.spinnaker.config.OrcaSqlProperties
import com.netflix.spinnaker.kork.exceptions.SpinnakerException
import com.netflix.spinnaker.kork.retrofit.Retrofit2SyncCall
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType
import com.netflix.spinnaker.orca.front50.Front50Service
import com.netflix.spinnaker.orca.notifications.NotificationClusterLock
import com.netflix.spinnaker.orca.notifications.scheduling.PipelineDependencyCleanupOperator
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.q.handler.ExpressionAware.Companion.mapper
import com.netflix.spinnaker.orca.sql.pipeline.persistence.tableName
import org.jooq.DSLContext
import org.jooq.impl.DSL.field
import org.jooq.impl.DSL.name
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * This deletes pipeline executions from active applications (i.e. application exists in Front50)
 * belonging to pipeline definitions that no longer exist in Front50.
 *
 * The [OldPipelineCleanupPollingNotificationAgent]'s job is to delete executions from all pipeline
 * configs, irrespective of its existence in front50. It keeps around a minimum number of executions
 * at all times for such pipeline definitions. In contrast, this agent's job is to delete executions
 * that belong to deleted pipeline definitions only.
 *
 * When paired with [OldPipelineCleanupPollingNotificationAgent], this agent will only delete those remaining
 * executions.
 *
 * When paired without [OldPipelineCleanupPollingNotificationAgent], this agent will delete all candidate
 * executions from deleted pipeline definitions in active applications
 */
@Component
@ConditionalOnExpression("\${pollers.deleted-pipeline-config-cleanup.enabled:false} && \${execution-repository.sql.enabled:false}")
@EnableConfigurationProperties(DeletedPipelineConfigCleanupAgentConfiguration::class, OrcaSqlProperties::class)
class DeletedPipelineConfigCleanupPollingNotificationAgent(
  clusterLock: NotificationClusterLock,
  private val jooq: DSLContext,
  private val clock: Clock,
  registry: Registry,
  private val executionRepository: ExecutionRepository,
  private val front50Service: Front50Service,
  private val configurationProperties: DeletedPipelineConfigCleanupAgentConfiguration,
  private val orcaSqlProperties: OrcaSqlProperties,
  private val pipelineDependencyCleanupOperators: List<PipelineDependencyCleanupOperator>,
) : AbstractCleanupPollingAgent(
  clusterLock,
  configurationProperties.intervalSeconds * 1000,
  registry
) {

  /**
   * Finds suitable pipeline definitions from which executions are ot be deleted, and then deletes
   * the executions based on the thresholds set in [DeletedPipelineConfigCleanupAgentConfiguration]
   */
  override fun performCleanup() {
    val pipelineConfigs = getPipelineConfigsToDelete()
    val pipelineConfigsByApplication = pipelineConfigs.groupBy { it.application }

    log.info("found ${pipelineConfigsByApplication.size} applications in which pipeline configs are to be deleted")

    // will be slow for a system with lots of applications, but only for the first run of
    // this poller. So not optimizing it for that at the moment.
    pipelineConfigsByApplication.forEach doCleanup@{
      val startTime = System.currentTimeMillis()
      try {
        val deletedPipelineCount = performCleanup(it.value)
        if (!configurationProperties.dryRun) {
          log.info(
            "[${it.key}] cleaned up {} executions in {}ms",
            deletedPipelineCount,
            System.currentTimeMillis() - startTime,
          )
        }
      } catch (e: Exception) {
        log.error(
          "[${it.key}] failed to delete executions",
          e
        )
        errorsCounter.increment()
      }
    }
  }

  /**
   * Fetch applications from Front50
   */
  private fun getApplicationsInFront50(): List<String> {
    var allFront50Applications = listOf<String>()
    try {
      allFront50Applications = Retrofit2SyncCall.execute(front50Service.allApplicationsUnrestricted).map { it.name }
    } catch (exception: Exception) {
      log.error("Cannot perform cleanup. Failed to fetch applications from front50. ", exception)
      errorsCounter.increment()
      throw SpinnakerException("Failed to fetch applications from front50", exception)
    }

    if (allFront50Applications.isEmpty()) {
      log.error("Did not find any applications in front50. Aborting this cleanup as it could potentially be risky to delete all applications")
      errorsCounter.increment()
      throw IllegalStateException("Did not find any applications in front50")
    }

    log.info("Found ${allFront50Applications.size} applications in front50: $allFront50Applications")
    return allFront50Applications
  }

  /**
   * Get all pipeline configs that should be deleted.
   *
   * Limiting this to just active applications (i.e. applications that exist in Front50) as there are other
   * pollers that deal with inactive/stale/deleted applications.
   */
  private fun getPipelineConfigsToDelete(): List<PipelineConfigDetails> {
    // get all active applications
    val allFront50Applications = getApplicationsInFront50()

    // get all pipeline configs - this is an expensive call, but it cuts down on the number of
    // requests made to Front50 (if we make one per application).
    var allKnownPipelineConfigs = mutableListOf<Map<String, Any>>()
    try {
      allKnownPipelineConfigs = Retrofit2SyncCall.execute(front50Service.allPipelines).toMutableList()
    } catch (exception: Exception) {
      log.error("Cannot perform cleanup. Failed to fetch pipelines from front50. ", exception)
      errorsCounter.increment()
      throw SpinnakerException("Failed to fetch pipelines from front50", exception)
    }

    var convertedConfigs = listOf<PipelineConfigDetails>()
    try {
      convertedConfigs = allKnownPipelineConfigs.map {
        mapper.convertValue(it, PipelineConfigDetails::class.java)
      }
    } catch (exception: Exception) {
      log.error("Cannot perform cleanup. Failed to convert pipelines response into desired type.", exception)
      errorsCounter.increment()
      throw SpinnakerException("Failed to convert pipelines response into desired type", exception)
    }

    // logic to filter configs to only include applications that we care about
    val filteredConfigs = convertedConfigs
      .filter { pipelineConfig ->
        !configurationProperties.exceptionalApplications.contains(pipelineConfig.application) &&
        allFront50Applications.any { app ->
          app.equals(pipelineConfig.application, ignoreCase = true)
        }
      }

    if (filteredConfigs.isEmpty()) {
      val message = "No suitable pipeline configs found for deletion." +
        " This likely means all pipeline configs will be deleted. " +
        "This is not a supported operation at this time"
      log.info(message)
      errorsCounter.increment()
      throw IllegalStateException(message)
    }

    val resultMap: MutableMap<String, PipelineConfigDetails> = mutableMapOf()
    allFront50Applications.chunked(configurationProperties.applicationChunkSize).forEach { apps ->

      // get known ids belonging to apps registered in Front50
      val knownPipelineConfigs = filteredConfigs.filter { apps.any { app -> app.equals(it.application, ignoreCase = true)} }

      // we have to do this unfortunate mapping because Front50 app names and app names registered in the pipelines table
      // don't match without ignoring case.
      val knownPipelineConfigsApps = knownPipelineConfigs.map { it.application }
      val knownPipelineConfigsIds = knownPipelineConfigs.map { it.id }

      val thresholdMillis = Instant.ofEpochMilli(clock.millis()).minus(configurationProperties.deleteExecutionsOlderThanThresholdDays, ChronoUnit.DAYS).toEpochMilli()

      // get all config ids that are not known to Front50.
      var queryBuilder = jooq
        .select(field("application"))
        .select(field("config_id"))
        .select(field("id"))
        .from(ExecutionType.PIPELINE.tableName)
        .where(field("application").`in`(*knownPipelineConfigsApps.toTypedArray()))
        .and(field("config_id").notIn(*knownPipelineConfigsIds.toTypedArray()))
        .and(field("build_time").le(thresholdMillis))

      if (orcaSqlProperties.partitionName != null) {
        queryBuilder = queryBuilder
          .and(
            field(name("partition")).eq(orcaSqlProperties.partitionName)
          )
      }

      val records: ResultSet = queryBuilder
        .groupBy(field("application"), field("config_id"), field("id"))
        .orderBy(field("application"), field("config_id"))
        .fetch().intoResultSet()
      while (records.next()) {
        val application = records.getString("application")
        val pipelineConfigId = records.getString("config_id")
        val id = records.getString("id")
        val existingEntry = resultMap.getOrDefault(
          pipelineConfigId,
          PipelineConfigDetails("N/A", pipelineConfigId, application, mutableListOf())
        )
        existingEntry.addExecutionId(id)
        resultMap[pipelineConfigId] = existingEntry
      }
    }

    return resultMap.values.toList()
  }

  /**
   * Cleanup executions for [PipelineConfigDetails]
   */
  private fun performCleanup(
    pipelineConfigDetailsList: List<PipelineConfigDetails>
  ): Int {
    val deletedExecutionCount = AtomicInteger()

    pipelineConfigDetailsList.forEach { pipelineConfig ->
      log.info("[${pipelineConfig.application}] attempting to clean ${pipelineConfig.executionIds.size} executions " +
        "for pipeline config: ${pipelineConfig.id}, name: ${pipelineConfig.name}")

      // only delete if dry run is disabled
      if (!configurationProperties.dryRun) {
        pipelineConfig.executionIds.chunked(configurationProperties.executionChunkSize).forEach { ids ->
          pipelineDependencyCleanupOperators.forEach { it.cleanup(ids) }
          deletedExecutionCount.addAndGet(ids.size)
          executionRepository.delete(ExecutionType.PIPELINE, ids)
          log.info("[${pipelineConfig.application}] cleaned up ${ids.size} executions for pipeline config: ${pipelineConfig.id}, " +
            "name: ${pipelineConfig.name}")
          registry.counter(
            deletedId.withTags(
              "application", pipelineConfig.application,
              "pipeline", pipelineConfig.name,
              "config_id", pipelineConfig.id,
              "dry_run", configurationProperties.dryRun.toString()
            )
          ).add(ids.size.toDouble())
        }
      }
    }

    return deletedExecutionCount.toInt()
  }

  /**
   * Custom class to keep track of a pipeline definition and its associated metadata
   * (such as name, application, execution ids)
   */
  @JsonIgnoreProperties("executionIds")
  class PipelineConfigDetails(
    val name: String,
    val id: String,
    val application: String,
    val executionIds: MutableList<String> = mutableListOf()
  ) {
    fun addExecutionId(executionId: String) {
      this.executionIds.add(executionId)
    }
  }
}
