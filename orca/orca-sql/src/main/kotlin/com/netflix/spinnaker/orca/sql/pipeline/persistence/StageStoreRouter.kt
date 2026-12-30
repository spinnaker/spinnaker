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
package com.netflix.spinnaker.orca.sql.pipeline.persistence

import com.netflix.spinnaker.config.StageStoreProperties
import com.netflix.spinnaker.kork.core.RetrySupport
import com.netflix.spinnaker.kork.sql.config.RetryProperties
import com.netflix.spinnaker.kork.sql.routing.NamedDatabaseContextHolder
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.composite.CompositeMeterRegistry
import java.time.Duration
import javax.sql.DataSource
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource

/**
 * Chooses which database holds an execution's stage rows.
 *
 * Each store's [StageStore.routeNewExecutions] controls whether routes may send new executions to
 * it. Stores stay readable and writable for executions that already recorded them either way.
 *
 * [storeFor] is only consulted when an execution is first saved. Afterwards the recorded
 * `pipelines.stage_store` decides which store holds that execution's stages.
 */
class StageStoreRouter(
  stores: Collection<StageStore>,
  private val routes: List<Route>,
  private val jooq: DSLContext,
  private val retrySupport: RetrySupport,
  private val retryProperties: RetryProperties,
  private val registry: MeterRegistry = CompositeMeterRegistry()
) {
  data class StageStore(
    val name: String,
    val poolName: String,
    val readPoolName: String,
    val routeNewExecutions: Boolean = false
  )

  /** A resolved route. The first match, including a match-all route, is recorded on first save. */
  data class Route(
    val store: StageStore,
    val pipelineNames: List<String> = emptyList(),
    val applications: List<String> = emptyList(),
    val pipelineConfigIds: List<String> = emptyList(),
    val matchAll: Boolean = false
  )

  private val stores: List<StageStore> = stores.distinctBy { it.name }
  private val storesByName: Map<String, StageStore> = this.stores.associateBy { it.name }

  /**
   * The first matching route whose store routes new executions, or null when the execution stays
   * in the main database. Routes to a store with routing off are skipped. A match-all route matches
   * every pipeline. Orchestrations never match, including a match-all route. There is no time
   * window and the id does not have to be a ULID.
   *
   * Only consulted when an execution is first saved. Afterwards the recorded `pipelines.stage_store`
   * decides.
   */
  fun storeFor(execution: PipelineExecution): StageStore? {
    if (execution.type != ExecutionType.PIPELINE) {
      return null
    }
    return routes.firstOrNull { it.store.routeNewExecutions && it.matches(execution) }?.store
  }

  /**
   * The configured store named [name], or null when [name] is unknown. Returned whether or not the
   * store routes new executions.
   */
  fun store(name: String): StageStore? = storesByName[name]

  /**
   * The configured store named [name], which [executionId] recorded. When it is not configured,
   * increments `sql.stageStores.unconfigured` and throws [UnconfiguredStageStoreException]. Counting
   * here covers every read and write, including execution loads that fail before any task
   * exception handler runs.
   */
  fun requireStore(executionId: String, name: String): StageStore =
    storesByName[name] ?: run {
      registry.counter("sql.stageStores.unconfigured", "store", name).increment()
      throw UnconfiguredStageStoreException(executionId, name)
    }

  fun allStores(): Collection<StageStore> = stores

  /**
   * Runs [fn] against the root [jooq] on the store's reader, or its writer when [useReader] is false.
   *
   * The root context is required: a transaction-scoped [DSLContext] is pinned to the connection it
   * already opened, so changing the pool name has no effect on it. The caller's pool is restored
   * afterwards. kork's `withPool` clears the thread-local instead of restoring it.
   */
  fun <T> inStoreRead(store: StageStore, useReader: Boolean, fn: (DSLContext) -> T): T {
    val previous = NamedDatabaseContextHolder.get()
    return try {
      NamedDatabaseContextHolder.set(if (useReader) store.readPoolName else store.poolName)
      fn(jooq)
    } finally {
      restorePool(previous)
    }
  }

  /**
   * Runs [fn] in a transaction on the store's writer.
   *
   * The pool is set inside every retry attempt, before the transaction opens. Code inside [fn]
   * calls kork `withPool`, which clears [NamedDatabaseContextHolder] in its `finally` instead of
   * restoring the previous value. A helper that set the pool only once would send the retried
   * attempt to the main database, because an empty pool name falls back to the default datasource.
   * The caller's pool is restored when this returns, including when the retries are exhausted.
   */
  fun inStoreTransaction(store: StageStore, fn: (DSLContext) -> Unit) {
    val previous = NamedDatabaseContextHolder.get()
    try {
      retrySupport.retry(
        {
          NamedDatabaseContextHolder.set(store.poolName)
          jooq.transaction { ctx ->
            fn(DSL.using(ctx))
          }
        },
        retryProperties.maxRetries,
        Duration.ofMillis(retryProperties.backoffMs),
        false
      )
    } finally {
      restorePool(previous)
    }
  }

  private fun restorePool(previous: String?) {
    if (previous != null) {
      NamedDatabaseContextHolder.set(previous)
    } else {
      NamedDatabaseContextHolder.clear()
    }
  }

  private fun Route.matches(execution: PipelineExecution): Boolean {
    if (matchAll) {
      return true
    }
    val name = execution.name
    if (name != null && name in pipelineNames) {
      return true
    }
    if (execution.application in applications) {
      return true
    }
    val pipelineConfigId = execution.pipelineConfigId
    return pipelineConfigId != null && pipelineConfigId in pipelineConfigIds
  }

  companion object {
    fun create(
      properties: StageStoreProperties,
      jooq: DSLContext,
      retrySupport: RetrySupport,
      retryProperties: RetryProperties,
      registry: MeterRegistry = CompositeMeterRegistry()
    ): StageStoreRouter {
      val stores = properties.stores.map { (name, store) ->
        StageStore(
          name = name,
          poolName = store.poolName,
          readPoolName = store.readPoolName ?: store.poolName,
          routeNewExecutions = store.routeNewExecutions
        )
      }
      val storesByName = stores.associateBy { it.name }
      val routes = properties.routes.map { route ->
        val store = storesByName[route.store]
          ?: throw IllegalArgumentException("Route references unknown stage store '${route.store}'")
        Route(
          store = store,
          pipelineNames = route.pipelineNames.toList(),
          applications = route.applications.toList(),
          pipelineConfigIds = route.pipelineConfigIds.toList(),
          matchAll = route.matchAll
        )
      }
      return StageStoreRouter(stores, routes, jooq, retrySupport, retryProperties, registry)
    }
  }
}

/**
 * The execution recorded [storeName], and this instance has no such store configured.
 * This can be temporary: another instance may have recorded the store during a rollout before this one has it.
 */
class UnconfiguredStageStoreException(
  val executionId: String,
  val storeName: String
) : IllegalStateException(
  "Execution $executionId has its stages in stage store '$storeName', which is not configured. " +
    "Restore the store in sql.stage-stores before Orca can read or write this execution."
)

/**
 * Same key [NamedDatabaseContextHolder.set] uses. The routing datasource looks that key up
 * case-sensitively, and an unknown key silently uses the main database.
 */
@Suppress("DEPRECATION")
internal fun stageStorePoolKey(name: String): String = name.toLowerCase()

/**
 * Pool names configured on the routing datasource, or null when [dataSource] cannot route by name.
 * Keys are compared as stored. kork lowercases the lookup key, so a mixed-case map key does not match.
 */
internal fun stageStorePoolNames(dataSource: DataSource): Set<String>? {
  val router = dataSource as? AbstractRoutingDataSource ?: return null
  return router.resolvedDataSources.keys.map { it.toString() }.toSet()
}

/**
 * Fails startup when stage stores could send stages to the wrong database.
 *
 * Checks run whenever a store or route is configured, whether or not any store routes new
 * executions: a store with routing off still serves executions that recorded it, and an unknown
 * pool name would silently read the main database. The secondary execution repository is never
 * routed, and orca-peering copies pipeline_stages from the main database only, so neither can be
 * combined with stores. Does nothing when no stores or routes are configured.
 */
internal fun validateStageStores(
  properties: StageStoreProperties,
  knownPoolNames: Set<String>?,
  secondaryExecutionRepositoryEnabled: Boolean,
  peeringEnabled: Boolean = false
) {
  val storesConfigured = properties.stores.isNotEmpty()
  if (!storesConfigured && properties.routes.isEmpty()) {
    return
  }

  val problems = mutableListOf<String>()

  if (storesConfigured && secondaryExecutionRepositoryEnabled) {
    problems += "execution-repository.sql.secondary.enabled is true. Stage stores cannot be used with the " +
      "secondary execution repository: only the primary repository routes stages, and a store belongs to exactly one main database"
  }

  if (storesConfigured && peeringEnabled) {
    problems += "pollers.peering.enabled is true. Stage stores cannot be used with orca-peering: peering copies " +
      "pipeline_stages from the main database only, so routed executions would reach the peer without their stages"
  }

  if (storesConfigured && knownPoolNames == null) {
    problems += "DataSource is not a routing data source (NamedDataSourceRouter). " +
      "Stage stores need named connection pools; an unknown pool name would silently use the main database"
  }

  if (storesConfigured) {
    properties.stores.forEach { (name, store) ->
      if (store.poolName.isBlank()) {
        problems += "store '$name' has no pool-name"
      } else if (knownPoolNames != null) {
        val writerKey = stageStorePoolKey(store.poolName)
        if (writerKey !in knownPoolNames) {
          problems += "store '$name' pool-name '${store.poolName}' (lookup key '$writerKey') is not a target of the " +
            "routing data source (configured pools: ${knownPoolNames.sorted()}). An unknown pool name uses the main database"
        }
      }

      val readPoolName = store.readPoolName
      if (readPoolName != null) {
        if (readPoolName.isBlank()) {
          problems += "store '$name' has a blank read-pool-name"
        } else if (knownPoolNames != null) {
          val readerKey = stageStorePoolKey(readPoolName)
          if (readerKey !in knownPoolNames) {
            problems += "store '$name' read-pool-name '$readPoolName' (lookup key '$readerKey') is not a target of the " +
              "routing data source (configured pools: ${knownPoolNames.sorted()}). An unknown pool name uses the main database"
          }
        }
      }
    }
  }

  properties.routes.forEachIndexed { index, route ->
    val where = "routes[$index] (store '${route.store}')"
    if (route.store.isBlank()) {
      problems += "$where does not name a store"
    } else if (route.store !in properties.stores) {
      problems += "$where names an unknown stage store"
    }
    val hasMatchers = route.pipelineNames.isNotEmpty() ||
      route.applications.isNotEmpty() ||
      route.pipelineConfigIds.isNotEmpty()
    if (!route.matchAll && !hasMatchers) {
      problems += "$where has no matchers; set pipeline-names, applications, pipeline-config-ids, or match-all"
    }
    if (route.matchAll && hasMatchers) {
      problems += "$where sets match-all and matchers; a match-all route matches every pipeline, " +
        "remove pipeline-names, applications, and pipeline-config-ids"
    }
    if (route.matchAll && index != properties.routes.lastIndex) {
      problems += "$where is match-all but is not the last route; routes after it would never match"
    }
  }

  if (problems.isNotEmpty()) {
    throw IllegalStateException("Invalid sql.stage-stores configuration:\n" + problems.joinToString("\n"))
  }
}
