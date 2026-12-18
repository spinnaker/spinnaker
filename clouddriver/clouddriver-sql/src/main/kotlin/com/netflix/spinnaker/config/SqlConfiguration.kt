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
package com.netflix.spinnaker.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.netflix.spinnaker.cats.cluster.DefaultNodeIdentity
import com.netflix.spinnaker.clouddriver.cache.MaintenanceLock
import com.netflix.spinnaker.clouddriver.data.task.TaskRepository
import com.netflix.spinnaker.clouddriver.event.persistence.EventRepository
import com.netflix.spinnaker.clouddriver.security.AccountDefinitionMapper
import com.netflix.spinnaker.clouddriver.security.AccountDefinitionRepository
import com.netflix.spinnaker.clouddriver.sql.SqlMaintenanceLock
import com.netflix.spinnaker.clouddriver.sql.SqlRetries
import com.netflix.spinnaker.clouddriver.sql.SqlTaskCleanupAgent
import com.netflix.spinnaker.clouddriver.sql.SqlTaskLeaseManager
import com.netflix.spinnaker.clouddriver.sql.SqlTaskReaperAgent
import com.netflix.spinnaker.clouddriver.sql.SqlTaskRepository
import com.netflix.spinnaker.clouddriver.sql.event.SqlEventCleanupAgent
import com.netflix.spinnaker.clouddriver.sql.event.SqlEventRepository
import com.netflix.spinnaker.clouddriver.sql.security.SqlAccountDefinitionRepository
import com.netflix.spinnaker.kork.dynamicconfig.DynamicConfigService
import com.netflix.spinnaker.kork.jackson.ObjectMapperSubtypeConfigurer
import com.netflix.spinnaker.kork.jackson.ObjectMapperSubtypeConfigurer.SubtypeLocator
import com.netflix.spinnaker.kork.sql.config.DefaultSqlConfiguration
import com.netflix.spinnaker.kork.sql.config.SqlProperties
import com.netflix.spinnaker.kork.telemetry.InstrumentedProxy
import com.netflix.spinnaker.kork.version.ServiceVersion
import io.micrometer.core.instrument.MeterRegistry
import org.jooq.DSLContext
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import java.time.Clock

@Configuration
@ConditionalOnProperty("sql.enabled")
@Import(DefaultSqlConfiguration::class)
@EnableConfigurationProperties(
  SqlTaskCleanupAgentProperties::class,
  SqlEventCleanupAgentConfigProperties::class,
  SqlTaskLeaseProperties::class
)
class SqlConfiguration {

  /** Retries shared by the clouddriver-sql repositories, configured by `sql.retries`. */
  @Bean
  fun sqlRetries(sqlProperties: SqlProperties): SqlRetries = SqlRetries(sqlProperties.retries)

  @Bean
  @ConditionalOnProperty("sql.task-repository.enabled")
  @ConditionalOnExpression("\${sql.read-only:false} == false")
  fun sqlTaskLeaseManager(
    jooq: DSLContext,
    registry: MeterRegistry,
    properties: SqlTaskLeaseProperties,
    sqlTaskReaperAgent: SqlTaskReaperAgent,
    sqlRetries: SqlRetries
  ): SqlTaskLeaseManager {
    val manager = SqlTaskLeaseManager(jooq, registry, properties, sqlTaskReaperAgent, sqlRetries)
    manager.start()
    return manager
  }

  @Bean
  @ConditionalOnProperty("sql.task-repository.enabled")
  fun sqlTaskRepository(
    jooq: DSLContext,
    clock: Clock,
    objectMapper: ObjectMapper,
    sqlRetries: SqlRetries,
    sqlTaskLeaseManager: SqlTaskLeaseManager?
  ): TaskRepository =
    SqlTaskRepository(jooq, objectMapper, clock, ConnectionPools.TASKS.value, sqlRetries, sqlTaskLeaseManager)

  @Bean
  @ConditionalOnProperty("sql.task-repository.enabled", "sql.task-repository.secondary.enabled")
  fun secondarySqlTaskRepository(
    jooq: DSLContext,
    clock: Clock,
    objectMapper: ObjectMapper,
    @Value("\${sql.task-repository.secondary.pool-name}") poolName: String,
    sqlRetries: SqlRetries
  ): TaskRepository =
    // The secondary pool serves a different database; a single reaper scans one pool,
    // so its tasks stay unfenced/legacy rather than stamped and never reaped.
    SqlTaskRepository(jooq, objectMapper, clock, poolName, sqlRetries, null)

  @Bean
  @ConditionalOnProperty("sql.task-repository.enabled")
  @ConditionalOnExpression("\${sql.read-only:false} == false")
  fun sqlTaskCleanupAgent(
    jooq: DSLContext,
    clock: Clock,
    registry: MeterRegistry,
    properties: SqlTaskCleanupAgentProperties,
    sqlRetries: SqlRetries
  ): SqlTaskCleanupAgent =
    SqlTaskCleanupAgent(jooq, clock, registry, properties, sqlRetries)

  @Bean
  @ConditionalOnProperty("sql.task-repository.enabled")
  @ConditionalOnExpression("\${sql.read-only:false} == false")
  fun sqlTaskReaperAgent(
    jooq: DSLContext,
    objectMapper: ObjectMapper,
    registry: MeterRegistry,
    clock: Clock,
    properties: SqlTaskLeaseProperties,
    sqlRetries: SqlRetries
  ): SqlTaskReaperAgent {
    val agent = SqlTaskReaperAgent(jooq, objectMapper, registry, clock, properties, sqlRetries)
    agent.start()
    return agent
  }

  @Bean
  fun sqlEventRepository(
    jooq: DSLContext,
    sqlProperties: SqlProperties,
    serviceVersion: ServiceVersion,
    objectMapper: ObjectMapper,
    applicationEventPublisher: ApplicationEventPublisher,
    registry: MeterRegistry,
    subtypeLocators: List<SubtypeLocator>,
    sqlRetries: SqlRetries
  ): EventRepository {
    // TODO(rz): ObjectMapperSubtypeConfigurer should become a standard kork feature. This is pretty gross.
    ObjectMapperSubtypeConfigurer(true).registerSubtypes(objectMapper, subtypeLocators)
    return SqlEventRepository(
      jooq,
      serviceVersion,
      objectMapper,
      applicationEventPublisher,
      registry,
      sqlRetries
    ).let {
      InstrumentedProxy.proxy(registry, it, "eventRepository", mapOf("backend" to "sql"))
    }
  }

  @Bean
  @ConditionalOnExpression("\${sql.read-only:false} == false")
  fun sqlEventCleanupAgent(
    jooq: DSLContext,
    registry: MeterRegistry,
    properties: SqlEventCleanupAgentConfigProperties,
    dynamicConfigService: DynamicConfigService
  ): SqlEventCleanupAgent {
    return SqlEventCleanupAgent(jooq, registry, properties, dynamicConfigService)
  }

  /**
   * Lock for [com.netflix.spinnaker.clouddriver.cache.MaintenanceAgent]s, backed by the same
   * `cats_agent_locks` table (and `sql.table-namespace`) the CATS SQL scheduler uses. When a
   * namespace is set, the namespaced table is created if missing.
   *
   * Only created on writable pods with maintenance agents enabled: read-only or
   * maintenance-disabled pods have no maintenance work and may lack DDL rights for that table.
   */
  @Bean
  @ConditionalOnExpression("\${sql.read-only:false} == false")
  @ConditionalOnProperty(value = ["maintenance-agents.enabled"], matchIfMissing = true)
  fun sqlMaintenanceLock(
    jooq: DSLContext,
    @Value("\${sql.table-namespace:#{null}}") tableNamespace: String?
  ): MaintenanceLock =
    SqlMaintenanceLock(jooq, DefaultNodeIdentity(), tableNamespace)

  @Bean
  @ConditionalOnProperty("account.storage.enabled", matchIfMissing = true)
  fun sqlAccountDefinitionRepository(
    jooq: DSLContext,
    clock: Clock,
    mapper: AccountDefinitionMapper,
    sqlRetries: SqlRetries
  ): AccountDefinitionRepository =
    SqlAccountDefinitionRepository(jooq, mapper, clock, ConnectionPools.ACCOUNTS.value, sqlRetries)

}
