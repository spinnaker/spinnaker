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

import com.netflix.spinnaker.config.CompressionType
import com.netflix.spinnaker.config.ExecutionCompressionProperties
import com.netflix.spinnaker.config.StageStoreProperties
import com.netflix.spinnaker.kork.core.RetrySupport
import com.netflix.spinnaker.kork.sql.config.RetryProperties
import com.netflix.spinnaker.kork.sql.routing.NamedDataSourceRouter
import com.netflix.spinnaker.kork.sql.routing.NamedDatabaseContextHolder
import com.netflix.spinnaker.kork.sql.routing.withPool
import com.netflix.spinnaker.kork.sql.test.SqlTestUtil
import com.netflix.spinnaker.orca.api.pipeline.SyntheticStageOwner
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.ORCHESTRATION
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution
import com.netflix.spinnaker.orca.jackson.OrcaObjectMapper
import com.netflix.spinnaker.orca.pipeline.model.DefaultTrigger
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl
import com.netflix.spinnaker.orca.pipeline.model.PipelineTrigger
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl
import com.netflix.spinnaker.orca.pipeline.model.support.TriggerDeserializer
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.sql.PipelineRefTriggerDeserializerSupplier
import de.huxhorn.sulky.ulid.ULID
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.jooq.DSLContext
import org.jooq.ExecuteContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.DataSourceConnectionProvider
import org.jooq.impl.DefaultConfiguration
import org.jooq.impl.DefaultDSLContext
import org.jooq.impl.DefaultExecuteListener
import org.jooq.impl.DefaultExecuteListenerProvider
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * One MySQL container with three schemas: `current` is pool `default` (main), `previous` is store
 * `a`, and `store_b` is store `b`. Each store has a writer and a reader pool so tests can tell which
 * one a query used. `pipelines` rows must only ever be in `current`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SqlExecutionRepositoryStageStoresTest {
  private val ulids = ULID()
  private val mapper = OrcaObjectMapper.newInstance()
  private val registry = SimpleMeterRegistry()
  private val retryProperties = RetryProperties(maxRetries = 3, backoffMs = 1)
  private val failOnce = FailOnceStageInsert()

  private lateinit var database: SqlTestUtil.TestDatabase
  private lateinit var storeBDatabase: SqlTestUtil.TestDatabase
  private lateinit var mainContext: DSLContext
  private lateinit var storeAContext: DSLContext
  private lateinit var storeBContext: DSLContext
  private lateinit var aWriter: CountingDataSource
  private lateinit var aReader: CountingDataSource
  private lateinit var bWriter: CountingDataSource
  private lateinit var bReader: CountingDataSource
  private lateinit var bGate: GatedDataSource
  private lateinit var routing: NamedDataSourceRouter
  private lateinit var jooq: DSLContext
  private lateinit var router: StageStoreRouter

  private lateinit var repository: SqlExecutionRepository
  private lateinit var compressing: SqlExecutionRepository
  private lateinit var enforcing: SqlExecutionRepository
  private lateinit var disabled: SqlExecutionRepository
  private lateinit var withoutRouter: SqlExecutionRepository

  @BeforeAll
  fun startDatabases() {
    database = SqlTestUtil.initDualTcMysqlDatabases()
    mainContext = database.context
    storeAContext = database.previousContext
    storeBDatabase = migratedDatabase(database.dataSource.jdbcUrl, STORE_B_SCHEMA)
    storeBContext = storeBDatabase.context

    aWriter = CountingDataSource(database.previousDataSource)
    aReader = CountingDataSource(database.previousDataSource)
    bGate = GatedDataSource(storeBDatabase.dataSource)
    bWriter = CountingDataSource(bGate)
    bReader = CountingDataSource(storeBDatabase.dataSource)

    routing = NamedDataSourceRouter()
    routing.setTargetDataSources(
      linkedMapOf<Any, Any>(
        "default" to database.dataSource,
        "a" to aWriter,
        "a-read" to aReader,
        "b" to bWriter,
        "b-read" to bReader
      )
    )
    routing.setDefaultTargetDataSource(database.dataSource)
    routing.afterPropertiesSet()

    val configuration = DefaultConfiguration()
    configuration.set(DataSourceConnectionProvider(routing))
    configuration.set(SQLDialect.MYSQL)
    configuration.set(DefaultExecuteListenerProvider(failOnce))
    jooq = DefaultDSLContext(configuration)

    router = StageStoreRouter.create(stageStoreProperties(), jooq, RetrySupport(), retryProperties)
    val disabledRouter = StageStoreRouter.create(
      StageStoreProperties(),
      jooq,
      RetrySupport(),
      retryProperties
    )

    repository = repository(router, pipelineRefEnabled = true)
    compressing = repository(router, compression = true)
    enforcing = repository(router, enforceForeignPartition = true)
    disabled = repository(disabledRouter)
    withoutRouter = repository(null)
  }

  @AfterAll
  fun shutdown() {
    if (this::storeBDatabase.isInitialized) {
      storeBDatabase.close()
    }
    if (this::database.isInitialized) {
      database.close()
    }
    NamedDatabaseContextHolder.clear()
  }

  @BeforeEach
  fun reset() {
    // partition_name keeps its row: every repository was built with the same partition in startDatabases.
    clearExecutions(mainContext)
    clearExecutions(storeAContext)
    clearExecutions(storeBContext)
    failOnce.reset()
    bGate.available = true
    NamedDatabaseContextHolder.clear()
  }

  @AfterEach
  fun restore() {
    failOnce.reset()
    bGate.available = true
    NamedDatabaseContextHolder.clear()
  }

  @Test
  fun `routes stages by pipeline name and keeps pipelines rows in main`() {
    val toA = pipeline("ToA", "a")
    val toB = pipeline("ToB", "b", timestamp = INSIDE + 1)
    val unmatched = pipeline("Plain", "main", timestamp = INSIDE + 2)

    listOf(toA, toB, unmatched).forEach { repository.store(it) }

    assertStagesIn(toA.id, "a")
    assertStagesIn(toB.id, "b")
    assertStagesIn(unmatched.id, "main")
    assertThat(marker(repository.retrieve(PIPELINE, toA.id))).isEqualTo("a")
    assertThat(marker(repository.retrieve(PIPELINE, toB.id))).isEqualTo("b")
    assertThat(marker(repository.retrieve(PIPELINE, unmatched.id))).isEqualTo("main")
  }

  @Test
  fun `the first matching route wins`() {
    val overlap = pipeline("Overlap", "first")

    repository.store(overlap)

    assertStagesIn(overlap.id, "a")
  }

  @Test
  fun `a specific route then match-all sends every other pipeline to the second store`() {
    val properties = stageStoreProperties().apply {
      routes.clear()
      routes += StageStoreProperties.RouteProperties().apply {
        store = "a"
        pipelineNames = mutableListOf("PreviewDeploy")
      }
      routes += StageStoreProperties.RouteProperties().apply {
        store = "b"
        matchAll = true
      }
    }
    val repo = repository(StageStoreRouter.create(properties, jooq, RetrySupport(), retryProperties))
    val preview = pipeline("PreviewDeploy", "preview", application = "preview-app")
    val other = pipeline("ProdDeploy", "general", timestamp = INSIDE + 1, application = "prod-app")

    repo.store(preview)
    repo.store(other)

    assertThat(stageStoreColumn(preview.id)).isEqualTo("a")
    assertThat(stageStoreColumn(other.id)).isEqualTo("b")
    assertStagesIn(preview.id, "a")
    assertStagesIn(other.id, "b")
    assertThat(marker(repo.retrieve(PIPELINE, preview.id))).isEqualTo("preview")
    assertThat(marker(repo.retrieve(PIPELINE, other.id))).isEqualTo("general")
  }

  @Test
  fun `routes by application and by pipeline config id`() {
    val byApplication = pipeline("Plain", "app", application = "preview-app")
    val byConfig = pipeline("Plain", "config", timestamp = INSIDE + 1, pipelineConfigId = "config-b")

    repository.store(byApplication)
    repository.store(byConfig)

    assertStagesIn(byApplication.id, "b")
    assertStagesIn(byConfig.id, "b")
  }

  @Test
  fun `storeStage addStage and removeStage on a routed execution touch only its store`() {
    val execution = pipeline("ToA", "original")
    repository.store(execution)
    val stage = execution.stages.single()
    val before = connections()

    stage.context["marker"] = "patched"
    repository.storeStage(stage)
    val synthetic = StageExecutionImpl(execution, "wait", mutableMapOf<String, Any>("marker" to "synthetic")).apply {
      refId = "1<1"
      parentStageId = stage.id
      syntheticStageOwner = SyntheticStageOwner.STAGE_BEFORE
      status = ExecutionStatus.RUNNING
    }
    execution.stages.add(synthetic)
    repository.addStage(synthetic)

    val afterWrites = connections()
    assertThat(afterWrites.aWriter).isGreaterThan(before.aWriter)
    assertThat(afterWrites.copy(aWriter = before.aWriter)).isEqualTo(before)
    assertStagesIn(execution.id, "a", count = 2)
    assertThat(repository.retrieve(PIPELINE, execution.id).stages.map { it.context["marker"] })
      .containsExactlyInAnyOrder("patched", "synthetic")

    repository.removeStage(execution, synthetic.id)

    assertStagesIn(execution.id, "a", count = 1)
    assertThat(stageExists(storeAContext, synthetic.id)).isFalse()
    assertThat(stageExists(mainContext, synthetic.id)).isFalse()
  }

  @Test
  fun `storeStage writes nothing to the store for a foreign execution`() {
    val foreign = pipeline("ToA", "foreign")
    insertPipelineRow(foreign, partition = "remote")
    val stage = foreign.stages.single()

    assertThatThrownBy { enforcing.storeStage(stage) }
      .isInstanceOf(ForeignExecutionException::class.java)

    assertThat(stageRows(storeAContext, foreign.id)).isZero()
    assertThat(stageRows(storeBContext, foreign.id)).isZero()
    assertThat(stageRows(mainContext, foreign.id)).isZero()
  }

  @Test
  fun `storeStage writes nothing to the store for a missing execution`() {
    val missing = pipeline("ToA", "missing")
    val before = connections()

    assertThatCode { enforcing.storeStage(missing.stages.single()) }.doesNotThrowAnyException()

    assertThat(connections().aWriter).isEqualTo(before.aWriter)
    assertThat(stageRows(storeAContext, missing.id)).isZero()
    assertThat(stageRows(mainContext, missing.id)).isZero()
    assertThat(pipelineRows(mainContext, missing.id)).isZero()
  }

  @Test
  fun `storeStage on a local routed execution with enforceForeignPartition writes to the store`() {
    val local = pipeline("ToA", "local")
    enforcing.store(local)
    val stage = local.stages.single()

    stage.context["marker"] = "patched"
    enforcing.storeStage(stage)

    assertStagesIn(local.id, "a")
    assertThat(marker(enforcing.retrieve(PIPELINE, local.id))).isEqualTo("patched")
  }

  @Test
  fun `restart removes dropped stages from the store and writes none to main`() {
    val execution = pipeline("ToA", "kept")
    val dropped = StageExecutionImpl(execution, "wait", mutableMapOf<String, Any>("marker" to "dropped")).apply {
      refId = "2"
      status = ExecutionStatus.RUNNING
    }
    execution.stages.add(dropped)
    repository.store(execution)
    assertStagesIn(execution.id, "a", count = 2)

    execution.stages.remove(dropped)
    repository.store(execution)

    assertStagesIn(execution.id, "a", count = 1)
    assertThat(stageExists(storeAContext, dropped.id)).isFalse()
    assertThat(execution.stages.map { it.id }).doesNotContain(dropped.id).hasSize(1)
    assertThat(repository.retrieve(PIPELINE, execution.id).stages.map { it.id })
      .containsExactly(execution.stages.single().id)
  }

  @Test
  fun `a retried store transaction lands in the store after an inner withPool`() {
    val execution = pipeline("ToA", "retried")
    failOnce.armed = true

    repository.store(execution)

    assertThat(failOnce.failures).isEqualTo(1)
    assertThat(failOnce.poolAtFailure)
      .describedAs("withPool in upsert had replaced the store pool when the insert failed")
      .isEqualTo("default")
    assertStagesIn(execution.id, "a")
    assertThat(execution.stages).hasSize(1)
    assertThat(marker(repository.retrieve(PIPELINE, execution.id))).isEqualTo("retried")
  }

  @Test
  fun `a failed main write leaves store stages and counts mainWriteFailures`() {
    val execution = pipeline("ToA", "orphaned")
    val failures = mainWriteFailures("a")
    failOnce.failMainPipelineInserts = true
    try {
      assertThatThrownBy { repository.store(execution) }
        .hasMessageContaining("pipelines")
      assertThat(stageRows(storeAContext, execution.id)).isEqualTo(1)
      assertThat(mainWriteFailures("a") - failures).isEqualTo(1)
    } finally {
      failOnce.failMainPipelineInserts = false
    }
  }

  @Test
  fun `mixed pages return complete stages from main and both stores`() {
    val toA = pipeline("ToA", "from-a", application = SHARED_APP, pipelineConfigId = SHARED_CONFIG)
    val toB = pipeline("ToB", "from-b", timestamp = INSIDE + 1, application = SHARED_APP, pipelineConfigId = SHARED_CONFIG)
    val inMain = pipeline("Plain", "from-main", timestamp = INSIDE + 2, application = SHARED_APP, pipelineConfigId = SHARED_CONFIG)
    listOf(toA, toB, inMain).forEach { repository.store(it) }
    val expected = mapOf(toA.id to "from-a", toB.id to "from-b", inMain.id to "from-main")
    val criteria = ExecutionRepository.ExecutionCriteria().setPageSize(10)
    val before = connections()

    val byId = expected.keys.map { repository.retrieve(PIPELINE, it, false) }
    val byType = repository.retrieve(PIPELINE).toList().blockingGet()
    val byConfig = repository.retrievePipelinesForPipelineConfigId(SHARED_CONFIG, criteria).toList().blockingGet()
    val byApplication = repository.retrievePipelinesForApplication(SHARED_APP).toList().blockingGet()

    assertComplete(byId, expected)
    assertComplete(byType, expected)
    assertComplete(byConfig, expected)
    assertComplete(byApplication, expected)
    val after = connections()
    assertThat(after.aReader).isGreaterThan(before.aReader)
    assertThat(after.bReader).isGreaterThan(before.bReader)
    assertThat(after.aWriter).describedAs("reads use the store reader").isEqualTo(before.aWriter)
    assertThat(after.bWriter).describedAs("reads use the store reader").isEqualTo(before.bWriter)
  }

  @Test
  fun `a child with a pipeline ref loads its routed parent with stages`() {
    val supplier = PipelineRefTriggerDeserializerSupplier(true)
    TriggerDeserializer.customTriggerSuppliers.add(supplier)
    try {
      val parent = pipeline("ToA", PARENT_MARKER)
      repository.store(parent)
      val child = pipeline("Child", "child", timestamp = INSIDE + 1)
      child.trigger = PipelineTrigger(parentExecution = parent, parentPipelineStageId = parent.stages.single().id)

      repository.store(child)

      val body = mainContext.fetchValue("select body from pipelines where id = ?", child.id).toString()
      assertThat(body).contains("pipelineRef").contains(parent.id).doesNotContain(PARENT_MARKER)
      assertStagesIn(parent.id, "a")
      assertStagesIn(child.id, "main")

      val loaded = repository.retrieve(PIPELINE, child.id)
      val trigger = loaded.trigger
      assertThat(trigger).isInstanceOf(PipelineTrigger::class.java)
      val loadedParent = (trigger as PipelineTrigger).parentExecution
      assertThat(loadedParent.id).isEqualTo(parent.id)
      assertThat(loadedParent.stages.map { it.context["marker"] }).containsExactly(PARENT_MARKER)
      assertThat(marker(loaded)).isEqualTo("child")
    } finally {
      TriggerDeserializer.customTriggerSuppliers.remove(supplier)
    }
  }

  @Test
  fun `delete removes stage and compressed rows from every store`() {
    val toA = pipeline("ToA", "a")
    val toB = pipeline("ToB", "b", timestamp = INSIDE + 1)
    val inMain = pipeline("Plain", "main", timestamp = INSIDE + 2)
    listOf(toA, toB, inMain).forEach { compressing.store(it) }
    assertThat(compressedStageRows(storeAContext, toA.stages.single().id)).isEqualTo(1)
    assertThat(compressedStageRows(storeBContext, toB.stages.single().id)).isEqualTo(1)
    assertThat(compressedStageRows(mainContext, inMain.stages.single().id)).isEqualTo(1)
    assertThat(compressedStageRows(mainContext, toA.stages.single().id)).isZero()
    assertThat(marker(compressing.retrieve(PIPELINE, toB.id))).isEqualTo("b")
    val deletedA = deletedStages("a")
    val deletedB = deletedStages("b")

    compressing.delete(PIPELINE, toA.id)
    compressing.delete(PIPELINE, listOf(toB.id, inMain.id))

    listOf(toA, toB, inMain).forEach { execution ->
      assertThat(pipelineRows(mainContext, execution.id)).isZero()
      listOf(mainContext, storeAContext, storeBContext).forEach { context ->
        assertThat(stageRows(context, execution.id)).isZero()
        assertThat(compressedStageRows(context, execution.stages.single().id)).isZero()
      }
    }
    assertThat(deletedStages("a") - deletedA).isEqualTo(1)
    assertThat(deletedStages("b") - deletedB).isEqualTo(1)
  }

  @Test
  fun `orchestrations never touch a store`() {
    val orchestration = pipeline("ToA", "task", type = ORCHESTRATION)
    val before = connections()

    repository.store(orchestration)
    val loaded = repository.retrieve(ORCHESTRATION, orchestration.id)
    repository.delete(ORCHESTRATION, orchestration.id)

    assertThat(marker(loaded)).isEqualTo("task")
    assertThat(connections()).isEqualTo(before)
    assertThat(pipelineRows(mainContext, orchestration.id, ORCHESTRATION)).isZero()
    assertThat(stageRows(mainContext, orchestration.id, ORCHESTRATION)).isZero()
  }

  @Test
  fun `deleting unrouted executions makes no store queries`() {
    val plain = pipeline("Plain", "main")
    repository.store(plain)
    assertStagesIn(plain.id, "main")
    assertThat(stageStoreColumn(plain.id)).isNull()
    val before = connections()

    repository.delete(PIPELINE, plain.id)
    repository.delete(PIPELINE, listOf(ulids.nextULID(INSIDE), "not-a-ulid"))

    assertThat(connections()).isEqualTo(before)
    assertThat(pipelineRows(mainContext, plain.id)).isZero()
    assertThat(stageRows(mainContext, plain.id)).isZero()
  }

  @Test
  fun `a store that is down does not fail the delete`() {
    val toA = pipeline("ToA", "a")
    val toB = pipeline("ToB", "b", timestamp = INSIDE + 1)
    repository.store(toA)
    repository.store(toB)
    val failuresA = deleteFailures("a")
    val failuresB = deleteFailures("b")
    bGate.available = false

    assertThatCode { repository.delete(PIPELINE, listOf(toA.id, toB.id)) }.doesNotThrowAnyException()

    bGate.available = true
    assertThat(pipelineRows(mainContext, toA.id)).isZero()
    assertThat(pipelineRows(mainContext, toB.id)).isZero()
    assertThat(stageRows(storeAContext, toA.id)).isZero()
    assertThat(stageRows(storeBContext, toB.id)).describedAs("left behind and counted in deleteFailures").isEqualTo(1)
    assertThat(deleteFailures("b") - failuresB).isEqualTo(1)
    assertThat(deleteFailures("a") - failuresA).isZero()
  }

  @Test
  fun `a routed execution records stage_store and keeps it out of the body`() {
    val execution = pipeline("ToA", "recorded")

    repository.store(execution)

    assertStagesIn(execution.id, "a")
    assertThat(stageStoreColumn(execution.id)).isEqualTo("a")
    val body = mainContext.fetchValue("select body from pipelines where id = ?", execution.id).toString()
    assertThat(body).doesNotContain("stageStore").doesNotContain("stage_store").doesNotContain("stageStoreResolved")
    val loaded = repository.retrieve(PIPELINE, execution.id) as PipelineExecutionImpl
    assertThat(loaded.stageStore).isEqualTo("a")
    assertThat(loaded.isStageStoreResolved).isTrue()
    assertThat(marker(loaded)).isEqualTo("recorded")
  }

  @Test
  fun `a recorded store is used after its route is removed and a new execution stays in main`() {
    val existing = pipeline("ToA", "recorded")
    repository.store(existing)
    val unrouted = repository(StageStoreRouter.create(storesWithoutRoutes(), jooq, RetrySupport(), retryProperties))

    val loaded = unrouted.retrieve(PIPELINE, existing.id) as PipelineExecutionImpl
    assertThat(loaded.stageStore).isEqualTo("a")
    val stage = loaded.stages.single()
    stage.context["marker"] = "patched"
    unrouted.storeStage(stage)
    loaded.stages.single().context["marker"] = "restarted"
    unrouted.store(loaded)

    assertStagesIn(existing.id, "a")
    assertThat(stageStoreColumn(existing.id)).isEqualTo("a")
    assertThat(marker(unrouted.retrieve(PIPELINE, existing.id))).isEqualTo("restarted")

    val createdLater = pipeline("ToA", "new", timestamp = INSIDE + 5)
    unrouted.store(createdLater)
    assertStagesIn(createdLater.id, "main")
    assertThat(stageStoreColumn(createdLater.id)).isNull()
  }

  @Test
  fun `adding a route later does not move an existing unrouted execution`() {
    val early = repository(StageStoreRouter.create(storesWithoutRoutes(), jooq, RetrySupport(), retryProperties))
    val existing = pipeline("ToA", "stays-main")
    early.store(existing)
    assertStagesIn(existing.id, "main")
    assertThat(stageStoreColumn(existing.id)).isNull()

    val loaded = repository.retrieve(PIPELINE, existing.id) as PipelineExecutionImpl
    assertThat(loaded.stageStore).isNull()
    assertThat(loaded.isStageStoreResolved).isTrue()
    loaded.stages.single().context["marker"] = "still-main"
    repository.storeStage(loaded.stages.single())

    assertStagesIn(existing.id, "main")
    assertThat(stageStoreColumn(existing.id)).isNull()
    assertThat(marker(repository.retrieve(PIPELINE, existing.id))).isEqualTo("still-main")
  }

  @Test
  fun `store of a fresh execution object uses the recorded store`() {
    val existing = pipeline("ToA", "original")
    repository.store(existing)
    val unrouted = repository(StageStoreRouter.create(storesWithoutRoutes(), jooq, RetrySupport(), retryProperties))
    val fresh = PipelineExecutionImpl(PIPELINE, existing.id, existing.application).apply {
      name = "ToA"
      status = ExecutionStatus.RUNNING
      trigger = DefaultTrigger("manual")
      buildTime = existing.buildTime
    }
    fresh.stages.add(
      StageExecutionImpl(fresh, "wait", mutableMapOf<String, Any>("marker" to "rewritten")).apply {
        refId = "1"
        status = ExecutionStatus.RUNNING
      }
    )
    assertThat(fresh.isStageStoreResolved).isFalse()

    unrouted.store(fresh)

    assertThat(fresh.isStageStoreResolved).isTrue()
    assertThat(fresh.stageStore).isEqualTo("a")
    assertStagesIn(existing.id, "a")
    assertThat(stageStoreColumn(existing.id)).isEqualTo("a")
    assertThat(marker(unrouted.retrieve(PIPELINE, existing.id))).isEqualTo("rewritten")
  }

  @Test
  fun `a recorded store that is not configured fails reads and counts delete failures`() {
    val existing = pipeline("ToA", "stranded")
    repository.store(existing)
    val onlyB = StageStoreProperties().apply {
      stores["b"] = StageStoreProperties.StoreProperties().apply {
        poolName = "b"
        readPoolName = "b-read"
      }
    }
    val partial = repository(StageStoreRouter.create(onlyB, jooq, RetrySupport(), retryProperties, registry))
    val failures = deleteFailures("a")
    val unconfigured = registry.counter("sql.stageStores.unconfigured", "store", "a").count()

    assertThatThrownBy { partial.retrieve(PIPELINE, existing.id) }
      .isInstanceOf(UnconfiguredStageStoreException::class.java)
      .hasMessageContaining("stage store 'a'")
      .hasMessageContaining(existing.id)
      .hasMessageContaining("sql.stage-stores")
    assertThat(registry.counter("sql.stageStores.unconfigured", "store", "a").count() - unconfigured).isEqualTo(1.0)

    assertThatCode { partial.delete(PIPELINE, existing.id) }.doesNotThrowAnyException()

    assertThat(pipelineRows(mainContext, existing.id)).isZero()
    assertThat(stageRows(storeAContext, existing.id)).isEqualTo(1)
    assertThat(deleteFailures("a") - failures).isEqualTo(1)
  }

  @Test
  fun `a router without stores counts delete failures for a recorded store`() {
    val existing = pipeline("ToA", "was-routed")
    repository.store(existing)
    assertStagesIn(existing.id, "a")
    val failures = deleteFailures("a")

    assertThatThrownBy { disabled.retrieve(PIPELINE, existing.id) }
      .isInstanceOf(UnconfiguredStageStoreException::class.java)
      .hasMessageContaining("stage store 'a'")
      .hasMessageContaining(existing.id)

    assertThatCode { disabled.delete(PIPELINE, listOf(existing.id)) }.doesNotThrowAnyException()

    assertThat(pipelineRows(mainContext, existing.id)).isZero()
    assertThat(stageRows(storeAContext, existing.id)).isEqualTo(1)
    assertThat(deleteFailures("a") - failures).isEqualTo(1)
  }

  @Test
  fun `stores with routing off keep serving recorded executions and route nothing new`() {
    val existing = pipeline("ToA", "recorded")
    repository.store(existing)
    val routingOff = stageStoreProperties().apply { stores.values.forEach { it.routeNewExecutions = false } }
    val disabledWithStores = repository(StageStoreRouter.create(routingOff, jooq, RetrySupport(), retryProperties))
    val failures = deleteFailures("a")

    val loaded = disabledWithStores.retrieve(PIPELINE, existing.id) as PipelineExecutionImpl
    assertThat(loaded.stageStore).isEqualTo("a")
    val stage = loaded.stages.single()
    stage.context["marker"] = "patched"
    disabledWithStores.storeStage(stage)
    assertStagesIn(existing.id, "a")
    assertThat(marker(disabledWithStores.retrieve(PIPELINE, existing.id))).isEqualTo("patched")

    val createdLater = pipeline("ToA", "new", timestamp = INSIDE + 5)
    disabledWithStores.store(createdLater)
    assertStagesIn(createdLater.id, "main")
    assertThat(stageStoreColumn(createdLater.id)).isNull()

    disabledWithStores.delete(PIPELINE, listOf(existing.id, createdLater.id))
    assertThat(pipelineRows(mainContext, existing.id)).isZero()
    assertThat(stageRows(storeAContext, existing.id)).isZero()
    assertThat(stageRows(mainContext, createdLater.id)).isZero()
    assertThat(deleteFailures("a") - failures).isZero()
  }

  @Test
  fun `turning routing off for one store sends its pipelines to the next matching route`() {
    val aOff = stageStoreProperties().apply { stores.getValue("a").routeNewExecutions = false }
    val repo = repository(StageStoreRouter.create(aOff, jooq, RetrySupport(), retryProperties))

    val overlap = pipeline("Overlap", "b")
    val toA = pipeline("ToA", "main", timestamp = INSIDE + 1)
    repo.store(overlap)
    repo.store(toA)

    assertStagesIn(overlap.id, "b")
    assertThat(stageStoreColumn(overlap.id)).isEqualTo("b")
    assertStagesIn(toA.id, "main")
    assertThat(stageStoreColumn(toA.id)).isNull()
  }

  @Test
  fun `mapping pipelines without stage_store fails when a router is configured`() {
    val execution = pipeline("Plain", "main")
    repository.store(execution)
    val rs = jooq.selectExecution(PIPELINE, ExecutionCompressionProperties())
      .where(DSL.field("id").eq(execution.id))
      .fetch()
      .intoResultSet()

    assertThatThrownBy {
      ExecutionMapper(mapper, 200, ExecutionCompressionProperties(), false, router, true).map(rs, jooq)
    }
      .isInstanceOf(IllegalStateException::class.java)
      .hasMessage("Pipeline executions were selected without the stage_store column; stages could be read from the wrong database")
  }

  @Test
  fun `store calls restore the caller's pool inside an outer withPool`() {
    val execution = pipeline("ToA", "pool")
    repository.store(execution)
    val stage = execution.stages.single()

    withPool("default") {
      stage.context["marker"] = "patched"
      repository.storeStage(stage)
      assertThat(NamedDatabaseContextHolder.get()).isEqualTo("default")

      repository.removeStage(execution, stage.id)
      assertThat(NamedDatabaseContextHolder.get()).isEqualTo("default")

      repository.storeStage(stage)
      assertThat(NamedDatabaseContextHolder.get()).isEqualTo("default")

      val rs = jooq.selectExecution(
        PIPELINE,
        ExecutionCompressionProperties(),
        selectExecutionFields(ExecutionCompressionProperties()) + DSL.field("stage_store")
      )
        .where(DSL.field("id").eq(execution.id))
        .fetch()
        .intoResultSet()
      val mapped = ExecutionMapper(mapper, 200, ExecutionCompressionProperties(), false, router, true).map(rs, jooq)
      assertThat(NamedDatabaseContextHolder.get()).isEqualTo("default")
      assertThat(mapped.single().stages.map { it.context["marker"] }).containsExactly("patched")
    }

    assertStagesIn(execution.id, "a")
  }

  @Test
  fun `a router without stores never touches store pools`() {
    assertNoStoreTraffic(disabled)
  }

  @Test
  fun `a null router never touches store pools`() {
    assertNoStoreTraffic(withoutRouter)
  }

  private fun assertNoStoreTraffic(repo: SqlExecutionRepository) {
    val execution = pipeline("ToA", "off")
    val before = connections()

    repo.store(execution)
    val stage = execution.stages.single()
    stage.context["marker"] = "patched"
    repo.storeStage(stage)
    assertThat(marker(repo.retrieve(PIPELINE, execution.id))).isEqualTo("patched")
    assertStagesIn(execution.id, "main")
    repo.delete(PIPELINE, execution.id)

    assertThat(connections()).isEqualTo(before)
    assertThat(pipelineRows(mainContext, execution.id)).isZero()
    assertThat(stageRows(mainContext, execution.id)).isZero()
  }

  private fun repository(
    stageStoreRouter: StageStoreRouter?,
    compression: Boolean = false,
    enforceForeignPartition: Boolean = false,
    pipelineRefEnabled: Boolean = false
  ) = SqlExecutionRepository(
    partitionName = PARTITION,
    jooq = jooq,
    mapper = mapper,
    retryProperties = retryProperties,
    batchReadSize = 10,
    stageReadSize = 200,
    poolName = "default",
    compressionProperties = ExecutionCompressionProperties().apply {
      enabled = compression
      compressionType = CompressionType.ZLIB
      bodyCompressionThreshold = 0
    },
    pipelineRefEnabled = pipelineRefEnabled,
    dataSource = routing,
    enforceForeignPartition = enforceForeignPartition,
    registry = registry,
    stageStoreRouter = stageStoreRouter
  )

  private fun stageStoreProperties() = StageStoreProperties().apply {
    stores["a"] = StageStoreProperties.StoreProperties().apply {
      poolName = "a"
      readPoolName = "a-read"
      routeNewExecutions = true
    }
    stores["b"] = StageStoreProperties.StoreProperties().apply {
      poolName = "b"
      readPoolName = "b-read"
      routeNewExecutions = true
    }
    routes += StageStoreProperties.RouteProperties().apply {
      store = "a"
      pipelineNames = mutableListOf("ToA", "Overlap")
    }
    routes += StageStoreProperties.RouteProperties().apply {
      store = "b"
      pipelineNames = mutableListOf("ToB", "Overlap")
      applications = mutableListOf("preview-app")
      pipelineConfigIds = mutableListOf("config-b")
    }
  }

  /** Same stores, no routes: existing rows keep their recorded store and new rows stay in main. */
  private fun storesWithoutRoutes() = stageStoreProperties().apply {
    routes.clear()
  }

  private fun pipeline(
    name: String,
    marker: String,
    timestamp: Long = INSIDE,
    application: String = "plain-app",
    pipelineConfigId: String? = null,
    type: ExecutionType = PIPELINE
  ): PipelineExecutionImpl {
    val execution = PipelineExecutionImpl(type, ulids.nextULID(timestamp), application).apply {
      this.name = name
      this.pipelineConfigId = pipelineConfigId
      status = ExecutionStatus.RUNNING
      trigger = DefaultTrigger("manual")
      buildTime = timestamp
    }
    execution.stages.add(
      StageExecutionImpl(execution, "wait", mutableMapOf<String, Any>("marker" to marker)).apply {
        refId = "1"
        status = ExecutionStatus.RUNNING
      }
    )
    return execution
  }

  /** Writes only the pipelines row, so the stages are not stored anywhere. */
  private fun insertPipelineRow(execution: PipelineExecutionImpl, partition: String) {
    val stages = execution.stages.toList()
    execution.stages.clear()
    val body = mapper.writeValueAsString(execution)
    execution.stages.addAll(stages)
    mainContext.insertInto(DSL.table("pipelines"))
      .columns(
        DSL.field("id"),
        DSL.field("application"),
        DSL.field("name"),
        DSL.field("status"),
        DSL.field("build_time"),
        DSL.field("body"),
        DSL.field(DSL.name("partition"))
      )
      .values(execution.id, execution.application, execution.name, "RUNNING", execution.buildTime, body, partition)
      .execute()
  }

  private fun assertStagesIn(
    executionId: String,
    location: String,
    count: Int = 1,
    type: ExecutionType = PIPELINE
  ) {
    assertThat(pipelineRows(mainContext, executionId, type)).describedAs("$executionId row in main").isEqualTo(1)
    assertThat(pipelineRows(storeAContext, executionId, type)).describedAs("$executionId row in a").isZero()
    assertThat(pipelineRows(storeBContext, executionId, type)).describedAs("$executionId row in b").isZero()
    mapOf("main" to mainContext, "a" to storeAContext, "b" to storeBContext).forEach { (name, context) ->
      assertThat(stageRows(context, executionId, type))
        .describedAs("$executionId stages in $name")
        .isEqualTo(if (name == location) count else 0)
    }
  }

  private fun assertComplete(executions: Collection<PipelineExecution>, expected: Map<String, String>) {
    assertThat(executions.map { it.id }).containsExactlyInAnyOrderElementsOf(expected.keys)
    executions.forEach { execution ->
      assertThat(marker(execution)).describedAs("stages of ${execution.id}").isEqualTo(expected[execution.id])
    }
  }

  private fun marker(execution: PipelineExecution): Any? = execution.stages.single().context["marker"]

  private fun stageStoreColumn(id: String): String? =
    mainContext.fetchValue("select stage_store from pipelines where id = ?", id) as String?

  private fun pipelineRows(context: DSLContext, id: String, type: ExecutionType = PIPELINE): Int =
    context.fetchCount(type.tableName, DSL.field("id").eq(id))

  private fun stageRows(context: DSLContext, executionId: String, type: ExecutionType = PIPELINE): Int =
    context.fetchCount(type.stagesTableName, DSL.field("execution_id").eq(executionId))

  private fun stageExists(context: DSLContext, stageId: String): Boolean =
    context.fetchCount(DSL.table("pipeline_stages"), DSL.field("id").eq(stageId)) > 0

  private fun compressedStageRows(context: DSLContext, stageId: String): Int =
    context.fetchCount(DSL.table("pipeline_stages_compressed_executions"), DSL.field("id").eq(stageId))

  private fun deleteFailures(store: String): Long =
    registry.counter("sql.stageStores.deleteFailures", "store", store).count().toLong()

  private fun mainWriteFailures(store: String): Long =
    registry.counter("sql.stageStores.mainWriteFailures", "store", store).count().toLong()

  private fun deletedStages(store: String): Long =
    registry.counter("sql.stageStores.deletedStages", "store", store).count().toLong()

  private fun connections() = Connections(
    aWriter.connections.get(),
    aReader.connections.get(),
    bWriter.connections.get(),
    bReader.connections.get()
  )

  private fun clearExecutions(context: DSLContext) {
    context.execute("set foreign_key_checks=0")
    try {
      EXECUTION_TABLES.forEach { context.execute("truncate table $it") }
    } finally {
      context.execute("set foreign_key_checks=1")
    }
  }

  private fun migratedDatabase(mainJdbcUrl: String, schema: String): SqlTestUtil.TestDatabase {
    val rootUrl = mainJdbcUrl.replace("/current", "/").replace("user=test", "user=root")
    DriverManager.getConnection(rootUrl).use { connection ->
      connection.createStatement().use { statement ->
        statement.executeUpdate("CREATE DATABASE IF NOT EXISTS $schema")
        statement.executeUpdate("GRANT ALL PRIVILEGES ON $schema.* TO 'test'@'%'")
      }
    }
    return SqlTestUtil.initDatabase(mainJdbcUrl.replace("/current", "/$schema"), SQLDialect.MYSQL, "test")
  }

  private data class Connections(val aWriter: Int, val aReader: Int, val bWriter: Int, val bReader: Int)

  private class CountingDataSource(private val delegate: DataSource) : DataSource by delegate {
    val connections = AtomicInteger()

    override fun getConnection(): Connection {
      connections.incrementAndGet()
      return delegate.connection
    }

    override fun getConnection(username: String?, password: String?): Connection {
      connections.incrementAndGet()
      return delegate.getConnection(username, password)
    }
  }

  /** Stands in for a store that is down: every new connection fails while [available] is false. */
  private class GatedDataSource(private val delegate: DataSource) : DataSource by delegate {
    @Volatile
    var available = true

    override fun getConnection(): Connection {
      if (!available) throw SQLException("stage store is down")
      return delegate.connection
    }

    override fun getConnection(username: String?, password: String?): Connection {
      if (!available) throw SQLException("stage store is down")
      return delegate.getConnection(username, password)
    }
  }

  /**
   * Fails the first INSERT into pipeline_stages on a store_a connection. The pool name is checked
   * on the connection, not the thread-local: upsert's withPool has already reset the thread-local
   * to the repository pool by then, while the open transaction stays on the store connection.
   */
  private class FailOnceStageInsert : DefaultExecuteListener() {
    @Volatile
    var armed = false
    @Volatile
    var failures = 0
    @Volatile
    var poolAtFailure: String? = null

    /** When set, every insert into the main pipelines table fails. Selects still succeed. */
    @Volatile
    var failMainPipelineInserts = false

    fun reset() {
      armed = false
      failures = 0
      poolAtFailure = null
      failMainPipelineInserts = false
    }

    override fun executeStart(ctx: ExecuteContext) {
      if (failMainPipelineInserts) {
        val sql = ctx.sql()?.lowercase() ?: return
        val pipelineInsert = sql.startsWith("insert into pipelines ") || sql.startsWith("insert into pipelines(") ||
          sql.startsWith("insert into `pipelines`")
        if (pipelineInsert && ctx.connection()?.catalog == MAIN_SCHEMA) {
          throw IllegalStateException("pipelines main write failed")
        }
      }
      if (!armed || failures > 0) {
        return
      }
      val sql = ctx.sql()?.lowercase() ?: return
      if (!sql.startsWith("insert into pipeline_stages ") && !sql.startsWith("insert into pipeline_stages(")) {
        return
      }
      if (ctx.connection()?.catalog != STORE_A_SCHEMA) {
        return
      }
      failures += 1
      poolAtFailure = NamedDatabaseContextHolder.get()
      throw IllegalStateException("injected failure on the first store insert")
    }
  }

  private companion object {
    const val PARTITION = "local"
    const val MAIN_SCHEMA = "current"
    const val STORE_A_SCHEMA = "previous"
    const val STORE_B_SCHEMA = "store_b"
    const val INSIDE = 1_700_000_060_000L
    const val SHARED_APP = "shared-app"
    const val SHARED_CONFIG = "shared-config"
    const val PARENT_MARKER = "parent-stage-marker"

    val EXECUTION_TABLES = listOf(
      "pipelines",
      "pipelines_compressed_executions",
      "pipeline_stages",
      "pipeline_stages_compressed_executions",
      "orchestrations",
      "orchestrations_compressed_executions",
      "orchestration_stages",
      "orchestration_stages_compressed_executions",
      "correlation_ids",
      "deleted_executions"
    )
  }
}
