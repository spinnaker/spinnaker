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

import com.netflix.spectator.api.Registry
import com.netflix.spinnaker.config.DeletedPipelineConfigCleanupAgentConfiguration
import com.netflix.spinnaker.config.OldApplicationCleanupAgentConfiguration
import com.netflix.spinnaker.config.OrcaSqlProperties
import com.netflix.spinnaker.kork.exceptions.SpinnakerException
import com.netflix.spinnaker.kork.retrofit.Retrofit2SyncCall
import com.netflix.spinnaker.orca.front50.Front50Service
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType
import com.netflix.spinnaker.orca.notifications.NotificationClusterLock
import com.netflix.spinnaker.orca.notifications.scheduling.PipelineDependencyCleanupOperator
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.sql.pipeline.persistence.tableName
import org.jooq.DSLContext
import org.jooq.impl.DSL.field
import org.jooq.impl.DSL.name

import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicInteger


abstract class AbstractApplicationCleanupPollingNotificationAgent(
  clusterLock: NotificationClusterLock,
  private val jooq: DSLContext,
  private val clock: Clock,
  registry: Registry,
  private val executionRepository: ExecutionRepository,
  private val front50Service: Front50Service,
  private val configurationProperties: OldApplicationCleanupAgentConfiguration,
  private val orcaSqlProperties: OrcaSqlProperties,
  private val pipelineDependencyCleanupOperators: List<PipelineDependencyCleanupOperator>,
  private val executionType: ExecutionType
) : AbstractCleanupPollingAgent(
  clusterLock,
  configurationProperties.intervalSeconds*1000,
  registry
) {

  /**
   * Finds suitable executions to delete from deleted applications, and deletes
   * the executions based on the thresholds set in [OldApplicationCleanupAgentConfiguration]
   */
  override fun performCleanup() {
    val toBeDeletedApps = getApplicationsToBeDeleted()

    for (chunk in toBeDeletedApps.chunked(configurationProperties.applicationChunkSize)) {
      val thresholdMillis = Instant.ofEpochMilli(clock.millis()).minus(configurationProperties.deleteExecutionsOlderThanThresholdDays, ChronoUnit.DAYS).toEpochMilli()

      var queryBuilder = jooq
        .select(field("application"))
        .select(field("id"))
        .from(executionType.tableName)
        .where(field("application").`in`(*chunk.toTypedArray()))
        .and(field("build_time").le(thresholdMillis))

      if (orcaSqlProperties.partitionName != null) {
        queryBuilder = queryBuilder
          .and(
            field(name("partition")).eq(orcaSqlProperties.partitionName)
          )
      }
      val records: ResultSet = queryBuilder
        .groupBy(field("application"), field("id"))
        .orderBy(field("application"))
        .fetch().intoResultSet()

      val applicationExecutionsMap: MutableMap<String, MutableList<String>> = mutableMapOf()
      while (records.next()) {
        val application = records.getString("application")
        val executions = applicationExecutionsMap.getOrDefault(application, mutableListOf())
        executions.add(records.getString("id"))
        applicationExecutionsMap[application] = executions
      }

      applicationExecutionsMap.forEach doCleanup@{
        try {
          val startTime = System.currentTimeMillis()
          log.info("attempting to clean ${it.value} executions in application: ${it.key}")
          val deletedExecutionCount = performCleanup(it.key, it.value)
          log.info(
            "Cleaned up {} executions in application: ${it.key} in {}ms",
            deletedExecutionCount,
            System.currentTimeMillis() - startTime,
          )
        } catch (e: Exception) {
          log.error("Failed to cleanup executions in application: ${it.key}", e)
          errorsCounter.increment()
        }
      }
    }
  }

  /**
   * finds all applications known to Front50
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
   * Finds all applications that are in the [ExecutionRepository] but not known to Front50
   */
  private fun getApplicationsToBeDeleted(): List<String> {
    val applicationsInFront50 = getApplicationsInFront50()
    val storedApplications = executionRepository.retrieveAllApplicationNames(executionType, 1)
    log.info("Found ${storedApplications.size} applications in the execution repository: $storedApplications")

    val toBeDeletedApps = storedApplications.filter {
      !configurationProperties.exceptionalApplications.contains(it) &&
        applicationsInFront50.none { app -> app.equals(it, ignoreCase = true) }
    }
    log.info("Deleting executions from ${toBeDeletedApps.size} applications: $toBeDeletedApps, " +
      "excluding: ${configurationProperties.exceptionalApplications}")

    if (toBeDeletedApps.size == storedApplications.size) {
      log.error("Number of applications to delete: ${toBeDeletedApps.size} is same as the number of applications " +
        "in the execution repository: ${storedApplications.size}. Aborting this cleanup")
      errorsCounter.increment()
      throw IllegalStateException("Number of applications to delete: ${toBeDeletedApps.size} is same as the " +
        "number of applications in the executions repository: ${storedApplications.size}")
    }

    if (toBeDeletedApps.size > configurationProperties.maxNumberOfApplicationsToDelete) {
      log.error("Number of applications to delete: ${toBeDeletedApps.size} is greater than " +
        "${configurationProperties.maxNumberOfApplicationsToDelete}. Aborting this cleanup")
      errorsCounter.increment()
      throw IllegalStateException("Number of applications to delete: ${toBeDeletedApps.size} is greater " +
        "than the allowed value: ${configurationProperties.maxNumberOfApplicationsToDelete}")
    }

    return toBeDeletedApps
  }

  /**
   * Cleanup [executionType] executions [executionIds] in [application]
   */
  private fun performCleanup(
    application: String,
    executionIds: List<String>,
  ): Int {
    val deletedExecutionCount = AtomicInteger()

    executionIds.chunked(configurationProperties.executionChunkSize).forEach { ids ->
      deletedExecutionCount.addAndGet(ids.size)
      pipelineDependencyCleanupOperators.forEach { it.cleanup(ids) }
      executionRepository.delete(executionType, ids)

      registry.counter(deletedId.withTag("application", application)).add(ids.size.toDouble())
    }

    return deletedExecutionCount.toInt()
  }
}

