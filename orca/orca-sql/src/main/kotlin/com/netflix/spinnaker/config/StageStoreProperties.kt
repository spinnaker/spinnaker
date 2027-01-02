/*
 * Copyright 2026 DoorDash, Inc.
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

import com.netflix.spinnaker.kork.sql.config.SqlMigrationProperties
import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Routes the stage rows of selected pipelines to additional databases.
 *
 * `pipelines` rows stay in the main database. Routes are static and evaluated in order; the first
 * match wins, and only when an execution is first saved. A match-all route matches every pipeline
 * and must be last. That decision is recorded in `pipelines.stage_store`. Every Orca instance that
 * reads a given main database must be able to reach the stores named there.
 *
 * With no stores configured nothing is routed.
 */
@ConfigurationProperties("sql.stage-stores")
class StageStoreProperties {
  var stores: MutableMap<String, StoreProperties> = mutableMapOf()
  var routes: MutableList<RouteProperties> = mutableListOf()

  class StoreProperties {
    /**
     * Whether routes may send new executions to this store. A route whose store has this off is
     * skipped, and evaluation continues with the next route. The store stays readable and writable
     * for executions that already recorded it either way.
     */
    var routeNewExecutions: Boolean = false

    /** Writer pool under `sql.connectionPools`. */
    var poolName: String = ""

    /**
     * Reader pool. Null uses [poolName], so routed stages are read from the writer.
     */
    var readPoolName: String? = null

    /** When set, Orca's Liquibase changelog is applied to this store at startup. */
    var migration: SqlMigrationProperties? = null
  }

  /**
   * A route matches when any matcher matches, or when [matchAll] is set. Matchers use fields an
   * execution never changes. The match is consulted only when an execution is first saved, then
   * recorded in `pipelines.stage_store`.
   */
  class RouteProperties {
    var store: String = ""
    var pipelineNames: MutableList<String> = mutableListOf()
    var applications: MutableList<String> = mutableListOf()
    var pipelineConfigIds: MutableList<String> = mutableListOf()

    /**
     * A match-all route matches every pipeline execution. It must be the last route and must not
     * set matchers.
     */
    var matchAll: Boolean = false
  }
}
