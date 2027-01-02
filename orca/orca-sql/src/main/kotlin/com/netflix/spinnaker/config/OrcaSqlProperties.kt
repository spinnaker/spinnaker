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

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * @param partitionName Multi-region partitioning; unused presently
 * @param batchReadSize Defines the internal page size for large select scans
 * @param enforceForeignPartition When interlink is disabled, controls whether storeStage and delete
 *   check the execution's partition and throw a ForeignExecutionException for executions owned by
 *   a different partition. Operations that store the whole execution (cancel, pause, resume) are
 *   always rejected for foreign executions. Keep this enabled when multiple Orca partitions share
 *   a database without interlink; disable it to skip the partition lookup when all executions are
 *   local.
 * @param stageUpdatedAtOnChangeOnly When true, a stage whose body is stored compressed only advances
 *   its updated_at when its status changes. Its row stores an empty body, so rewriting it without a
 *   status change leaves the row identical; MySQL then skips the write and generates no undo for
 *   purge to clean up. Stages with inline bodies are unaffected. Only orca-peering reads stage
 *   updated_at, so leave this off when peering is in use.
 */
@ConfigurationProperties("sql")
class OrcaSqlProperties {
  var partitionName: String? = null
  var batchReadSize: Int = 10
  var stageReadSize: Int = 200
  var enforceForeignPartition: Boolean = true
  var stageUpdatedAtOnChangeOnly: Boolean = false
}
