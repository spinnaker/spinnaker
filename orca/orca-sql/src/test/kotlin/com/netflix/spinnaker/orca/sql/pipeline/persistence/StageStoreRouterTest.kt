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
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl
import de.huxhorn.sulky.ulid.ULID
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.sql.Connection
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.jooq.ConnectionProvider
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.DefaultConfiguration
import org.jooq.tools.jdbc.MockConnection
import org.jooq.tools.jdbc.MockDataProvider
import org.jooq.tools.jdbc.MockResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource
import strikt.api.expectThat
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import strikt.assertions.isFalse
import strikt.assertions.isNull

class StageStoreRouterTest {
  private val ulid = ULID()
  private val jooq: DSLContext = mock()
  private val retrySupport = RetrySupport()
  private val retryProperties = RetryProperties(maxRetries = 2, backoffMs = 0)

  @AfterEach
  fun clearPool() {
    NamedDatabaseContextHolder.clear()
  }

  @Test
  fun `routes by pipeline name`() {
    val router = router(properties {
      stores["a"] = store("pool-a")
      routes += route("a", pipelineNames = listOf("PreviewDeploy"))
    })

    expectThat(router.storeFor(execution(start, name = "PreviewDeploy"))?.name).isEqualTo("a")
    expectThat(router.storeFor(execution(start, name = "Preview"))).isNull()
  }

  @Test
  fun `routes by application`() {
    val router = router(properties {
      stores["a"] = store("pool-a")
      routes += route("a", applications = listOf("preview"))
    })

    expectThat(router.storeFor(execution(start, application = "preview"))?.name).isEqualTo("a")
    expectThat(router.storeFor(execution(start, application = "prod"))).isNull()
  }

  @Test
  fun `routes by pipeline config id`() {
    val router = router(properties {
      stores["a"] = store("pool-a")
      routes += route("a", pipelineConfigIds = listOf("config-1"))
    })

    expectThat(router.storeFor(execution(start, pipelineConfigId = "config-1"))?.name).isEqualTo("a")
    expectThat(router.storeFor(execution(start, pipelineConfigId = "config-2"))).isNull()
    expectThat(router.storeFor(execution(start))).isNull()
  }

  @Test
  fun `any matcher on a route is enough`() {
    val router = router(properties {
      stores["a"] = store("pool-a")
      routes += route(
        "a",
        pipelineNames = listOf("PreviewDeploy"),
        applications = listOf("preview"),
        pipelineConfigIds = listOf("config-1")
      )
    })

    expectThat(router.storeFor(execution(start, name = "PreviewDeploy", application = "other", pipelineConfigId = "nope"))?.name)
      .isEqualTo("a")
    expectThat(router.storeFor(execution(start, name = "nope", application = "preview", pipelineConfigId = "nope"))?.name)
      .isEqualTo("a")
    expectThat(router.storeFor(execution(start, name = "nope", application = "other", pipelineConfigId = "config-1"))?.name)
      .isEqualTo("a")
    expectThat(router.storeFor(execution(start, name = "nope", application = "other", pipelineConfigId = "nope")))
      .isNull()
  }

  @Test
  fun `the first matching route wins`() {
    val router = router(properties {
      stores["a"] = store("pool-a")
      stores["b"] = store("pool-b")
      routes += route("a", pipelineNames = listOf("PreviewDeploy"))
      routes += route("b", pipelineNames = listOf("PreviewDeploy"), applications = listOf("app"))
    })

    expectThat(router.storeFor(execution(start, name = "PreviewDeploy", application = "app"))?.name).isEqualTo("a")
  }

  @Test
  fun `match-all matches any pipeline`() {
    val router = router(properties {
      stores["general"] = store("pool-general")
      routes += route("general", matchAll = true)
    })

    expectThat(
      router.storeFor(
        execution(start, name = "PreviewDeploy", application = "preview", pipelineConfigId = "config-1")
      )?.name
    ).isEqualTo("general")
    expectThat(
      router.storeFor(
        execution(start, name = "OtherDeploy", application = "prod", pipelineConfigId = "config-2")
      )?.name
    ).isEqualTo("general")
    expectThat(
      router.storeFor(execution(start, application = "app", pipelineConfigId = "config-3").apply { name = null })?.name
    ).isEqualTo("general")
  }

  @Test
  fun `an orchestration is not matched by match-all`() {
    val router = router(properties {
      stores["general"] = store("pool-general")
      routes += route("general", matchAll = true)
    })

    val orchestration = execution(start, name = "PreviewDeploy", type = ExecutionType.ORCHESTRATION)
    expectThat(router.storeFor(orchestration)).isNull()
  }

  @Test
  fun `a specific route before match-all wins and everything else uses the match-all store`() {
    val router = router(properties {
      stores["preview"] = store("pool-preview")
      stores["general"] = store("pool-general")
      routes += route("preview", pipelineNames = listOf("PreviewDeploy", "PreviewCleanup"))
      routes += route("general", matchAll = true)
    })

    expectThat(router.storeFor(execution(start, name = "PreviewDeploy"))?.name).isEqualTo("preview")
    expectThat(router.storeFor(execution(start, name = "PreviewCleanup", application = "preview"))?.name)
      .isEqualTo("preview")
    expectThat(
      router.storeFor(execution(start, name = "ProdDeploy", application = "prod", pipelineConfigId = "config-9"))?.name
    ).isEqualTo("general")
  }

  @Test
  fun `a route to a store with routing off is skipped and the next route matches`() {
    val router = router(properties {
      stores["preview"] = store("pool-preview", routeNewExecutions = false)
      stores["general"] = store("pool-general")
      routes += route("preview", pipelineNames = listOf("PreviewDeploy"))
      routes += route("general", matchAll = true)
    })

    expectThat(router.storeFor(execution(start, name = "PreviewDeploy"))?.name).isEqualTo("general")
    expectThat(router.storeFor(execution(start, name = "ProdDeploy"))?.name).isEqualTo("general")
  }

  @Test
  fun `match-all to a store with routing off routes nothing`() {
    val router = router(properties {
      stores["general"] = store("pool-general", routeNewExecutions = false)
      routes += route("general", matchAll = true)
    })
    expectThat(router.storeFor(execution(start, name = "anything"))).isNull()

    val store = StageStoreRouter.StageStore("general", "general", "general")
    val direct = StageStoreRouter(
      listOf(store),
      listOf(StageStoreRouter.Route(store, matchAll = true)),
      jooq,
      retrySupport,
      retryProperties
    )
    expectThat(direct.storeFor(execution(start, name = "anything"))).isNull()
  }

  @Test
  fun `storeFor matches on name without a time window or a ULID`() {
    val router = router(properties {
      stores["a"] = store("pool-a")
      routes += route("a", pipelineNames = listOf("PreviewDeploy"))
    })

    expectThat(router.storeFor(execution(start, name = "PreviewDeploy", id = "legacy-id"))?.name).isEqualTo("a")
    expectThat(router.storeFor(execution(start + 10_000_000_000L, name = "PreviewDeploy"))?.name).isEqualTo("a")
    expectThat(router.storeFor(execution(start - 1, name = "other"))).isNull()
  }

  @Test
  fun `store returns a configured store by name`() {
    val router = router(properties {
      stores["a"] = store("pool-a", "pool-a-read")
      stores["b"] = store("pool-b")
      routes += route("a", pipelineNames = listOf("PreviewDeploy"))
    })

    expectThat(router.store("a")?.readPoolName).isEqualTo("pool-a-read")
    expectThat(router.store("b")?.poolName).isEqualTo("pool-b")
    expectThat(router.store("missing")).isNull()
  }

  @Test
  fun `orchestrations never match`() {
    val router = router(properties {
      stores["a"] = store("pool-a")
      routes += route("a", pipelineNames = listOf("PreviewDeploy"))
    })

    val orchestration = execution(start, name = "PreviewDeploy", type = ExecutionType.ORCHESTRATION)
    expectThat(router.storeFor(orchestration)).isNull()
  }

  @Test
  fun `read pool defaults to the writer and all stores are returned`() {
    val router = router(properties {
      stores["a"] = store("pool-a")
      stores["b"] = store("pool-b", "pool-b-read")
      routes += route("a", pipelineNames = listOf("PreviewDeploy"))
    })

    expectThat(router.allStores().map { it.name }).isEqualTo(listOf("a", "b"))
    expectThat(router.allStores().first { it.name == "a" }.readPoolName).isEqualTo("pool-a")
    expectThat(router.allStores().first { it.name == "b" }.readPoolName).isEqualTo("pool-b-read")
  }

  @Test
  fun `a store with routing off receives nothing new but is still returned`() {
    val router = router(properties {
      stores["preview"] = store("preview", routeNewExecutions = false)
      routes += route("preview", pipelineNames = listOf("PreviewDeploy"))
    })

    expectThat(router.storeFor(execution(start, name = "PreviewDeploy"))).isNull()
    expectThat(router.store("preview")?.poolName).isEqualTo("preview")
    expectThat(router.store("preview")?.routeNewExecutions).isEqualTo(false)
    expectThat(router.allStores().map { it.name }).isEqualTo(listOf("preview"))
  }

  @Test
  fun `stores default to routing off`() {
    expectThat(StageStoreProperties.StoreProperties().routeNewExecutions).isEqualTo(false)

    val store = StageStoreRouter.StageStore("preview", "preview", "preview")
    val disabled = StageStoreRouter(
      listOf(store),
      listOf(StageStoreRouter.Route(store, pipelineNames = listOf("PreviewDeploy"))),
      jooq,
      retrySupport,
      retryProperties
    )

    expectThat(disabled.storeFor(execution(start, name = "PreviewDeploy"))).isNull()
    expectThat(disabled.store("preview")).isEqualTo(store)
    expectThat(disabled.allStores().toList()).isEqualTo(listOf(store))
  }

  @Test
  fun `accepts pool names that match a routing key after lowercasing`() {
    validateStageStores(
      properties {
        stores["preview"] = store("PreView", "PreViewRead")
        routes += route("preview", pipelineNames = listOf("PreviewDeploy"))
      },
      setOf("preview", "previewread"),
      secondaryExecutionRepositoryEnabled = false
    )
  }

  @Test
  fun `accepts a null read pool when the writer pool exists`() {
    validateStageStores(
      properties {
        stores["preview"] = store("preview")
        routes += route("preview", applications = listOf("app"))
      },
      setOf("preview"),
      secondaryExecutionRepositoryEnabled = false
    )
  }

  @Test
  fun `rejects a route that names an unknown store`() {
    assertInvalid(
      properties {
        stores["preview"] = store("preview")
        routes += route("missing", pipelineNames = listOf("PreviewDeploy"))
      },
      "unknown stage store"
    )
  }

  @Test
  fun `rejects a writer pool that is not a routing key`() {
    assertInvalid(
      properties {
        stores["preview"] = store("not-a-pool")
        routes += route("preview", pipelineNames = listOf("PreviewDeploy"))
      },
      pools = setOf("preview"),
      snippet = "lookup key 'not-a-pool'"
    )
  }

  @Test
  fun `rejects a read pool that is not a routing key`() {
    assertInvalid(
      properties {
        stores["preview"] = store("preview", "missing-read")
        routes += route("preview", pipelineNames = listOf("PreviewDeploy"))
      },
      pools = setOf("preview"),
      snippet = "read-pool-name 'missing-read'"
    )
  }

  @Test
  fun `rejects a pool whose only routing key differs in case`() {
    assertInvalid(
      properties {
        stores["preview"] = store("Preview")
        routes += route("preview", pipelineNames = listOf("PreviewDeploy"))
      },
      pools = setOf("Preview"),
      snippet = "lookup key 'preview'"
    )
  }

  @Test
  fun `rejects a route with no matchers`() {
    assertInvalid(
      properties {
        stores["preview"] = store("preview")
        routes += route("preview")
      },
      "has no matchers; set pipeline-names, applications, pipeline-config-ids, or match-all"
    )
  }

  @Test
  fun `rejects match-all together with matchers`() {
    val snippet = "routes[0] (store 'general') sets match-all and matchers; a match-all route matches every pipeline, " +
      "remove pipeline-names, applications, and pipeline-config-ids"
    assertInvalid(
      properties {
        stores["general"] = store("general")
        routes += route("general", pipelineNames = listOf("PreviewDeploy"), matchAll = true)
      },
      pools = setOf("general"),
      snippet = snippet
    )
    assertInvalid(
      properties {
        stores["general"] = store("general")
        routes += route("general", applications = listOf("preview"), matchAll = true)
      },
      pools = setOf("general"),
      snippet = snippet
    )
    assertInvalid(
      properties {
        stores["general"] = store("general")
        routes += route("general", pipelineConfigIds = listOf("config-1"), matchAll = true)
      },
      pools = setOf("general"),
      snippet = snippet
    )
  }

  @Test
  fun `rejects a match-all route that is not last`() {
    assertInvalid(
      properties {
        stores["general"] = store("general")
        stores["preview"] = store("preview")
        routes += route("general", matchAll = true)
        routes += route("preview", pipelineNames = listOf("PreviewDeploy"))
      },
      pools = setOf("general", "preview"),
      snippet = "routes[0] (store 'general') is match-all but is not the last route; routes after it would never match"
    )
  }

  @Test
  fun `a specific route followed by match-all is valid`() {
    validateStageStores(
      properties {
        stores["preview"] = store("preview")
        stores["general"] = store("general")
        routes += route("preview", pipelineNames = listOf("PreviewDeploy", "PreviewCleanup"))
        routes += route("general", matchAll = true)
      },
      setOf("preview", "general"),
      secondaryExecutionRepositoryEnabled = false
    )
  }

  @Test
  fun `rejects stage stores when the secondary execution repository is enabled`() {
    assertInvalid(
      properties {
        stores["preview"] = store("preview")
        routes += route("preview", pipelineNames = listOf("PreviewDeploy"))
      },
      secondary = true,
      snippet = "execution-repository.sql.secondary.enabled"
    )
  }

  @Test
  fun `rejects stage stores when peering is enabled and allows peering without stores`() {
    assertThatThrownBy {
      validateStageStores(
        properties {
          stores["preview"] = store("preview")
          routes += route("preview", pipelineNames = listOf("PreviewDeploy"))
        },
        setOf("preview"),
        secondaryExecutionRepositoryEnabled = false,
        peeringEnabled = true
      )
    }
      .isInstanceOf(IllegalStateException::class.java)
      .hasMessageContaining(
        "pollers.peering.enabled is true. Stage stores cannot be used with orca-peering: peering copies " +
          "pipeline_stages from the main database only, so routed executions would reach the peer without their stages"
      )

    validateStageStores(
      properties { },
      knownPoolNames = null,
      secondaryExecutionRepositoryEnabled = false,
      peeringEnabled = true
    )
  }

  @Test
  fun `rejects stage stores when the data source is not a routing data source`() {
    assertInvalid(
      properties {
        stores["preview"] = store("preview")
        routes += route("preview", pipelineNames = listOf("PreviewDeploy"))
      },
      pools = null,
      snippet = "not a routing data source"
    )
  }

  @Test
  fun `no stores or routes skip validation`() {
    validateStageStores(
      properties { },
      knownPoolNames = null,
      secondaryExecutionRepositoryEnabled = true,
      peeringEnabled = true
    )
  }

  @Test
  fun `stores with routing off are still validated`() {
    assertThatThrownBy {
      validateStageStores(
        properties {
          stores["preview"] = store("missing-pool", routeNewExecutions = false)
          routes += route("missing")
        },
        knownPoolNames = setOf("default"),
        secondaryExecutionRepositoryEnabled = false,
        peeringEnabled = true
      )
    }
      .isInstanceOf(IllegalStateException::class.java)
      .hasMessageContaining("pool-name 'missing-pool'")
      .hasMessageContaining("unknown stage store")
      .hasMessageContaining("pollers.peering.enabled")
  }

  @Test
  fun `a config that still sets the old global enabled flag binds and validates`() {
    val bound = Binder(
      MapConfigurationPropertySource(
        mapOf(
          "sql.stage-stores.enabled" to "true",
          "sql.stage-stores.stores.preview.pool-name" to "preview",
          "sql.stage-stores.stores.preview.route-new-executions" to "true",
          "sql.stage-stores.routes[0].store" to "preview",
          "sql.stage-stores.routes[0].pipeline-names[0]" to "PreviewDeploy"
        )
      )
    ).bind("sql.stage-stores", StageStoreProperties::class.java).get()

    validateStageStores(bound, setOf("default", "preview"), secondaryExecutionRepositoryEnabled = false)
    expectThat(router(bound).storeFor(execution(start, name = "PreviewDeploy"))?.name).isEqualTo("preview")
  }

  @Test
  fun `requireStore counts and throws for a store that is not configured`() {
    val registry = SimpleMeterRegistry()
    val router = StageStoreRouter.create(
      properties { stores["preview"] = store("preview") },
      jooq,
      retrySupport,
      retryProperties,
      registry
    )

    expectThat(router.requireStore("01EXEC", "preview").name).isEqualTo("preview")
    assertThatThrownBy { router.requireStore("01EXEC", "general") }
      .isInstanceOf(UnconfiguredStageStoreException::class.java)
      .hasMessageContaining("stage store 'general'")
    expectThat(registry.counter("sql.stageStores.unconfigured", "store", "general").count()).isEqualTo(1.0)
    expectThat(registry.counter("sql.stageStores.unconfigured", "store", "preview").count()).isEqualTo(0.0)
  }

  @Test
  fun `reports every violation together`() {
    assertThatThrownBy {
      validateStageStores(
        properties {
          stores["preview"] = store("missing-pool")
          routes += route("nope")
        },
        knownPoolNames = null,
        secondaryExecutionRepositoryEnabled = true
      )
    }
      .isInstanceOf(IllegalStateException::class.java)
      .hasMessageContaining("execution-repository.sql.secondary.enabled")
      .hasMessageContaining("not a routing data source")
      .hasMessageContaining("unknown stage store")
      .hasMessageContaining("no matchers")
  }

  @Test
  fun `stageStorePoolNames is null when the data source cannot route`() {
    expectThat(stageStorePoolNames(mock<DataSource>())).isNull()
  }

  @Test
  fun `stageStorePoolNames returns routing keys as stored`() {
    val router = mock<AbstractRoutingDataSource>()
    doReturn(mapOf<Any, DataSource>("preview" to mock<DataSource>(), "PreviewRead" to mock()))
      .`when`(router)
      .resolvedDataSources

    expectThat(stageStorePoolNames(router)).isEqualTo(setOf("preview", "PreviewRead"))
  }

  @Test
  fun `inStoreRead selects the reader and restores a previous pool`() {
    NamedDatabaseContextHolder.set("outer")
    val store = StageStoreRouter.StageStore("preview", "PreView", "PreViewRead")

    val seen = routerWith(store).inStoreRead(store, useReader = true) { ctx ->
      assertThat(ctx).isSameAs(jooq)
      NamedDatabaseContextHolder.get()
    }

    assertThat(seen).isEqualTo("previewread")
    assertThat(NamedDatabaseContextHolder.get()).isEqualTo("outer")
  }

  @Test
  fun `inStoreRead selects the writer and clears the pool when none was set`() {
    val store = StageStoreRouter.StageStore("preview", "PreView", "PreViewRead")

    val seen = routerWith(store).inStoreRead(store, useReader = false) {
      NamedDatabaseContextHolder.get()
    }

    assertThat(seen).isEqualTo("preview")
    assertThat(NamedDatabaseContextHolder.get()).isNull()
  }

  @Test
  fun `inStoreRead restores the previous pool when the read fails`() {
    NamedDatabaseContextHolder.set("outer")
    val store = StageStoreRouter.StageStore("preview", "preview", "previewRead")

    assertThatThrownBy {
      routerWith(store).inStoreRead(store, useReader = true) {
        throw IllegalStateException("read failed")
      }
    }.isInstanceOf(IllegalStateException::class.java)

    assertThat(NamedDatabaseContextHolder.get()).isEqualTo("outer")
  }

  @Test
  fun `inStoreTransaction restores a previous pool`() {
    NamedDatabaseContextHolder.set("outer")
    val provider = RecordingConnectionProvider()
    val store = StageStoreRouter.StageStore("preview", "preview", "preview")

    transactionRouter(provider, store).inStoreTransaction(store) {
      assertThat(NamedDatabaseContextHolder.get()).isEqualTo("preview")
    }

    assertThat(provider.poolsAtAcquire).containsExactly("preview")
    assertThat(NamedDatabaseContextHolder.get()).isEqualTo("outer")
  }

  @Test
  fun `inStoreTransaction clears the pool when none was set`() {
    val provider = RecordingConnectionProvider()
    val store = StageStoreRouter.StageStore("preview", "preview", "preview")

    transactionRouter(provider, store).inStoreTransaction(store) { }

    assertThat(provider.poolsAtAcquire).containsExactly("preview")
    assertThat(NamedDatabaseContextHolder.get()).isNull()
  }

  @Test
  fun `inStoreTransaction sets the store pool before every attempt`() {
    NamedDatabaseContextHolder.set("outer")
    val provider = RecordingConnectionProvider()
    val store = StageStoreRouter.StageStore("preview", "preview", "preview")
    var attempts = 0

    transactionRouter(provider, store).inStoreTransaction(store) {
      attempts += 1
      assertThat(NamedDatabaseContextHolder.get())
        .describedAs("pool when attempt $attempts opens")
        .isEqualTo("preview")
      if (attempts == 1) {
        NamedDatabaseContextHolder.clear()
        throw IllegalStateException("first attempt")
      }
    }

    assertThat(attempts).isEqualTo(2)
    assertThat(provider.poolsAtAcquire).containsExactly("preview", "preview")
    assertThat(NamedDatabaseContextHolder.get()).isEqualTo("outer")
  }

  @Test
  fun `inStoreTransaction restores the previous pool when retries are exhausted`() {
    NamedDatabaseContextHolder.set("outer")
    val provider = RecordingConnectionProvider()
    val store = StageStoreRouter.StageStore("preview", "preview", "preview")

    assertThatThrownBy {
      transactionRouter(provider, store).inStoreTransaction(store) {
        NamedDatabaseContextHolder.clear()
        throw IllegalStateException("still failing")
      }
    }.isInstanceOf(IllegalStateException::class.java)

    assertThat(provider.poolsAtAcquire).containsExactly("preview", "preview")
    assertThat(NamedDatabaseContextHolder.get()).isEqualTo("outer")
  }

  private fun router(properties: StageStoreProperties): StageStoreRouter =
    StageStoreRouter.create(properties, jooq, retrySupport, retryProperties)

  private fun routerWith(store: StageStoreRouter.StageStore): StageStoreRouter =
    StageStoreRouter(listOf(store), emptyList(), jooq, retrySupport, retryProperties)

  private fun transactionRouter(
    provider: ConnectionProvider,
    store: StageStoreRouter.StageStore
  ): StageStoreRouter {
    val transactional = DSL.using(
      DefaultConfiguration().apply {
        set(provider)
        set(SQLDialect.MYSQL)
      }
    )
    return StageStoreRouter(listOf(store), emptyList(), transactional, retrySupport, retryProperties)
  }

  private fun properties(configure: StageStoreProperties.() -> Unit): StageStoreProperties =
    StageStoreProperties().apply(configure)

  private fun store(poolName: String, readPoolName: String? = null, routeNewExecutions: Boolean = true) =
    StageStoreProperties.StoreProperties().apply {
      this.poolName = poolName
      this.readPoolName = readPoolName
      this.routeNewExecutions = routeNewExecutions
    }

  private fun route(
    store: String,
    pipelineNames: List<String> = emptyList(),
    applications: List<String> = emptyList(),
    pipelineConfigIds: List<String> = emptyList(),
    matchAll: Boolean = false
  ) = StageStoreProperties.RouteProperties().apply {
    this.store = store
    this.pipelineNames = pipelineNames.toMutableList()
    this.applications = applications.toMutableList()
    this.pipelineConfigIds = pipelineConfigIds.toMutableList()
    this.matchAll = matchAll
  }

  private fun execution(
    timestamp: Long,
    name: String = "other",
    application: String = "app",
    pipelineConfigId: String? = null,
    type: ExecutionType = ExecutionType.PIPELINE,
    id: String = ulid.nextULID(timestamp)
  ): PipelineExecution =
    PipelineExecutionImpl(type, id, application).apply {
      this.name = name
      this.pipelineConfigId = pipelineConfigId
    }

  private fun assertInvalid(
    properties: StageStoreProperties,
    snippet: String,
    pools: Set<String>? = setOf("preview"),
    secondary: Boolean = false
  ) {
    assertThatThrownBy {
      validateStageStores(properties, pools, secondary)
    }
      .isInstanceOf(IllegalStateException::class.java)
      .hasMessageContaining("Invalid sql.stage-stores configuration")
      .hasMessageContaining(snippet)
  }

  private class RecordingConnectionProvider : ConnectionProvider {
    val poolsAtAcquire = mutableListOf<String?>()

    override fun acquire(): Connection {
      poolsAtAcquire += NamedDatabaseContextHolder.get()
      return MockConnection(MockDataProvider { arrayOf(MockResult(0)) })
    }

    override fun release(connection: Connection) {
      connection.close()
    }
  }

  private companion object {
    const val start = 1_700_000_000_000L
  }
}
