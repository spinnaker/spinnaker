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
import com.netflix.spinnaker.kork.sql.config.RetryProperties
import com.netflix.spinnaker.kork.sql.test.SqlTestUtil
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType
import com.netflix.spinnaker.orca.jackson.OrcaObjectMapper
import com.netflix.spinnaker.orca.pipeline.model.DefaultTrigger
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl
import dev.minutest.junit.JUnit5Minutests
import dev.minutest.rootContext
import org.assertj.core.api.Assertions.assertThat

class SqlExecutionRepositoryStageUpdatedAtTest : JUnit5Minutests {

  fun tests() = rootContext<Fixture> {
    fixture {
      Fixture()
    }

    after {
      SqlTestUtil.cleanupDb(testDb.context)
    }

    test("with the flag on, rewriting an unchanged stage leaves updated_at alone") {
      val repository = repository(stageUpdatedAtOnChangeOnly = true, compression = true)
      val stage = storeNewStage(repository)
      val before = stageUpdatedAt(stage.id)

      Thread.sleep(5)
      repository.storeStage(stage)

      assertThat(stageUpdatedAt(stage.id)).isEqualTo(before)
    }

    test("with the flag on and the body compressed, a context-only change is saved but leaves updated_at alone") {
      val repository = repository(stageUpdatedAtOnChangeOnly = true, compression = true)
      val stage = storeNewStage(repository)
      val before = stageUpdatedAt(stage.id)

      Thread.sleep(5)
      stage.context["progress"] = "halfway"
      repository.storeStage(stage)

      assertThat(stageUpdatedAt(stage.id)).isEqualTo(before)
      val stored = repository.retrieve(ExecutionType.PIPELINE, stage.execution.id).stages.single()
      assertThat(stored.context["progress"]).isEqualTo("halfway")
    }

    test("with the flag on, a status change advances updated_at") {
      val repository = repository(stageUpdatedAtOnChangeOnly = true, compression = true)
      val stage = storeNewStage(repository)
      val before = stageUpdatedAt(stage.id)

      Thread.sleep(5)
      stage.status = ExecutionStatus.SUCCEEDED
      repository.storeStage(stage)

      assertThat(stageUpdatedAt(stage.id)).isGreaterThan(before)
      val stored = repository.retrieve(ExecutionType.PIPELINE, stage.execution.id).stages.single()
      assertThat(stored.status).isEqualTo(ExecutionStatus.SUCCEEDED)
    }

    test("with the flag on, a stage with an inline body is unaffected and still advances updated_at") {
      val repository = repository(stageUpdatedAtOnChangeOnly = true, compression = false)
      val stage = storeNewStage(repository)
      val before = stageUpdatedAt(stage.id)

      Thread.sleep(5)
      stage.context["progress"] = "halfway"
      repository.storeStage(stage)

      assertThat(stageUpdatedAt(stage.id)).isGreaterThan(before)
    }

    test("with the flag off, rewriting an unchanged stage advances updated_at") {
      val repository = repository(stageUpdatedAtOnChangeOnly = false, compression = true)
      val stage = storeNewStage(repository)
      val before = stageUpdatedAt(stage.id)

      Thread.sleep(5)
      repository.storeStage(stage)

      assertThat(stageUpdatedAt(stage.id)).isGreaterThan(before)
    }
  }

  private inner class Fixture {
    val testDb = SqlTestUtil.initTcMysqlDatabase()!!

    fun repository(stageUpdatedAtOnChangeOnly: Boolean, compression: Boolean) =
      SqlExecutionRepository(
        "test",
        testDb.context,
        OrcaObjectMapper.newInstance(),
        RetryProperties(),
        compressionProperties = ExecutionCompressionProperties().apply {
          enabled = compression
          compressionType = CompressionType.ZLIB
        },
        pipelineRefEnabled = false,
        dataSource = testDb.dataSource,
        enforceForeignPartition = false,
        stageUpdatedAtOnChangeOnly = stageUpdatedAtOnChangeOnly
      )

    fun storeNewStage(repository: SqlExecutionRepository): StageExecutionImpl {
      val execution = PipelineExecutionImpl(ExecutionType.PIPELINE, "test-app").apply {
        status = ExecutionStatus.RUNNING
        trigger = DefaultTrigger("manual")
      }
      // Large enough to cross the 1024-character compression threshold.
      val stage = StageExecutionImpl(execution, "wait", mutableMapOf<String, Any>("padding" to "x".repeat(2048))).apply {
        status = ExecutionStatus.RUNNING
      }
      execution.stages.add(stage)
      repository.store(execution)
      return stage
    }

    fun stageUpdatedAt(stageId: String): Long =
      testDb.context
        .fetchValue("SELECT updated_at FROM pipeline_stages WHERE id = ? OR legacy_id = ?", stageId, stageId)
        .toString()
        .toLong()
  }
}
