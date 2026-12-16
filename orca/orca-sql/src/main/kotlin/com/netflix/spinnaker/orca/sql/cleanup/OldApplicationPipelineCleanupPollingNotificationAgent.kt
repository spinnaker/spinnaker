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
import com.netflix.spinnaker.config.OldApplicationCleanupAgentConfiguration
import com.netflix.spinnaker.config.OrcaSqlProperties
import com.netflix.spinnaker.orca.front50.Front50Service
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE
import com.netflix.spinnaker.orca.notifications.NotificationClusterLock
import com.netflix.spinnaker.orca.notifications.scheduling.PipelineDependencyCleanupOperator
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import org.jooq.DSLContext
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.stereotype.Component
import java.time.Clock

/**
 * This deletes pipeline executions from inactive applications (i.e. application that do not exist in Front50)
 *
 * The [OldPipelineCleanupPollingNotificationAgent]'s job is to delete executions from all pipeline
 * definitions in all applications, irrespective of its existence in front50. It keeps around a minimum number
 * of executions at all times for such pipeline definitions. In contrast, this agent's job is to delete
 * executions that belong to deleted applications only.
 *
 * When paired with [OldPipelineCleanupPollingNotificationAgent], this agent will only delete those
 * remaining executions from deleted applications.
 *
 * When paired without the [OldPipelineCleanupPollingNotificationAgent], this agent will delete all the old
 * executions from deleted applications only
 */
@Component
@ConditionalOnExpression("\${pollers.old-application-pipeline-cleanup.enabled:false} && \${execution-repository.sql.enabled:false}")
@EnableConfigurationProperties(OldApplicationCleanupAgentConfiguration::class, OrcaSqlProperties::class)
class OldApplicationPipelineCleanupPollingNotificationAgent(
  clusterLock: NotificationClusterLock,
  jooq: DSLContext,
  clock: Clock,
  registry: Registry,
  executionRepository: ExecutionRepository,
  front50Service: Front50Service,
  configurationProperties: OldApplicationCleanupAgentConfiguration,
  orcaSqlProperties: OrcaSqlProperties,
  pipelineDependencyCleanupOperators: List<PipelineDependencyCleanupOperator>
) : AbstractApplicationCleanupPollingNotificationAgent(
  clusterLock,
  jooq,
  clock,
  registry,
  executionRepository,
  front50Service,
  configurationProperties,
  orcaSqlProperties,
  pipelineDependencyCleanupOperators,
  PIPELINE
)
