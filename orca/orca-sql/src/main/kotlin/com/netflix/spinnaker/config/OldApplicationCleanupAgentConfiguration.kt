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

package com.netflix.spinnaker.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("pollers.old-application-cleanup")
class OldApplicationCleanupAgentConfiguration() {
  /**
   * How often the agent runs, in seconds. Defaults to 1hr
   */
  var intervalSeconds: Long = 3600

  /**
   * Chunk size for SQL operations - controls how many applications are considered at a time
   * from which pipeline executions are deleted
   */
  var applicationChunkSize: Int = 1

  /**
   * Chunk size for SQL operations - controls how many pipeline executions for a pipeline config
   * in an application are deleted at a time
   */
  var executionChunkSize: Int = 5

  /**
   * Application that should not be deleted (e.g. for compliance reasons)
   */
  var exceptionalApplications: Set<String> = setOf()

  /**
   * If the number of applications whose pipelines need to be deleted is greater than this number,
   * no deletion occurs. This is to prevent this agent from inadvertently deleting pipelines from a large
   * number of applications
   */
  var maxNumberOfApplicationsToDelete: Int = 1

  /**
   * How long to keep a deleted pipeline's executions around before those are removed from the database
   * for good. For compliance reasons, even if a user deletes a pipeline config (i.e. a pipeline definition),
   * we may want to keep its executions around for some days.
   */
  var deleteExecutionsOlderThanThresholdDays: Long = 90

  constructor(
    intervalSeconds: Long,
    applicationChunkSize: Int,
    executionChunkSize: Int,
    exceptionalApplications: Set<String>,
    maxNumberOfApplicationsToDelete: Int,
    deleteExecutionsOlderThanThresholdDays: Long
  ) : this() {
    this.intervalSeconds = intervalSeconds
    this.applicationChunkSize = applicationChunkSize
    this.executionChunkSize = executionChunkSize
    this.exceptionalApplications = exceptionalApplications
    this.maxNumberOfApplicationsToDelete = maxNumberOfApplicationsToDelete
    this.deleteExecutionsOlderThanThresholdDays = deleteExecutionsOlderThanThresholdDays
  }
}
