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
package com.netflix.spinnaker.orca.sql.pipeline.persistence

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.exc.MismatchedInputException
import com.netflix.spinnaker.config.CompressionType
import com.netflix.spinnaker.config.ExecutionCompressionProperties
import com.netflix.spinnaker.kork.artifacts.model.Artifact
import com.netflix.spinnaker.kork.artifacts.model.ExpectedArtifact
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution
import com.netflix.spinnaker.orca.jackson.OrcaObjectMapper
import com.netflix.spinnaker.orca.pipeline.model.DefaultTrigger
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl
import com.netflix.spinnaker.orca.pipeline.model.PipelineTrigger
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl
import org.mockito.kotlin.mock
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.verify
import org.mockito.kotlin.any
import org.mockito.kotlin.times
import dev.minutest.junit.JUnit5Minutests
import dev.minutest.rootContext
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.DSL.field
import org.jooq.tools.jdbc.MockConnection
import org.jooq.tools.jdbc.MockResult
import org.mockito.Mockito
import strikt.api.expectThat
import strikt.assertions.isA
import strikt.assertions.isEmpty
import strikt.assertions.isEqualTo
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.sql.ResultSet
import java.util.zip.DeflaterOutputStream


class ExecutionMapperTest : JUnit5Minutests {

  fun tests() = rootContext<Unit> {

    context("handle body decompression") {
      val mapper = ExecutionMapper(mapper = ObjectMapper(), stageBatchSize = 200, ExecutionCompressionProperties().apply {
        enabled = true
      }, false)

      val mockedResultSet = mock<ResultSet>()

      test("decompression ignored when compressed body is null") {
        doReturn("12345").`when`(mockedResultSet).getString("body")
        doReturn(null).`when`(mockedResultSet).getBytes("compressedBody")
        doReturn(CompressionType.ZLIB.toString())
          .`when`(mockedResultSet).getString("compression_type")
        assertThat(mapper.getDecompressedBody(mockedResultSet)).isEqualTo("12345")
      }

      test("decompression performed when compressed body is not null") {
        val compressedBodyByteStream = ByteArrayOutputStream()
        DeflaterOutputStream(compressedBodyByteStream).bufferedWriter(StandardCharsets.UTF_8).use {
          it.write("12345", 0, 5)
        }
        doReturn("").`when`(mockedResultSet).getString("body")
        doReturn(compressedBodyByteStream.toByteArray())
          .`when`(mockedResultSet).getBytes("compressed_body")
        doReturn(CompressionType.ZLIB.toString())
          .`when`(mockedResultSet).getString("compression_type")
        assertThat(mapper.getDecompressedBody(mockedResultSet)).isEqualTo("12345")
      }
    }

    context("skipping unreadable executions") {
      val objectMapper = OrcaObjectMapper.newInstance()
      val sql = DSL.using(SQLDialect.MYSQL)
      val id = field("id", String::class.java)
      val body = field("body", String::class.java)
      val partition = field(DSL.name("partition"), String::class.java)
      val executionId = field("execution_id", String::class.java)

      fun executionRows(vararg rows: Pair<String, String>) =
        sql.newResult(id, body, partition).apply {
          rows.forEach { (rowId, rowBody) ->
            add(sql.newRecord(id, body, partition).values(rowId, rowBody, null))
          }
        }

      fun stageDatabase(
        vararg stageRows: Pair<String, String>,
        requestedBatches: MutableList<List<String>>? = null
      ): DSLContext = DSL.using(
        MockConnection { ctx ->
          val requestedIds = ctx.bindings().map { it.toString() }
          requestedBatches?.add(requestedIds)
          val matching = sql.newResult(executionId, body).apply {
            stageRows
              .filter { (execId, _) -> execId in requestedIds }
              .forEach { (execId, stageBody) ->
                add(sql.newRecord(executionId, body).values(execId, stageBody))
              }
          }
          arrayOf(MockResult(matching.size, matching))
        },
        SQLDialect.MYSQL
      )

      test("omits an execution with an empty stage body when requested") {
        val mapper = ExecutionMapper(objectMapper, 200, ExecutionCompressionProperties(), false)
        val readable = PipelineExecutionImpl(ExecutionType.PIPELINE, "readable", "test-app")
        val unreadable = PipelineExecutionImpl(ExecutionType.PIPELINE, "unreadable", "test-app")
        val stage = StageExecutionImpl(readable, "test").apply { refId = "1" }

        val executions = executionRows(
          unreadable.id to objectMapper.writeValueAsString(unreadable),
          readable.id to objectMapper.writeValueAsString(readable)
        )
        val database = stageDatabase(
          unreadable.id to "",
          readable.id to objectMapper.writeValueAsString(stage)
        )

        assertThatThrownBy { mapper.map(executions.intoResultSet(), database) }
          .isInstanceOf(MismatchedInputException::class.java)

        val result = mapper.map(executions.intoResultSet(), database, skipUnreadableExecutions = true).single()
        assertThat(result.id).isEqualTo(readable.id)
        assertThat(result.stages.single().id).isEqualTo(stage.id)
      }

      test("skips a malformed execution body and continues when requested") {
        val mapper = ExecutionMapper(objectMapper, 200, ExecutionCompressionProperties(), false)
        val readable = PipelineExecutionImpl(ExecutionType.PIPELINE, "readable", "test-app")
        val stage = StageExecutionImpl(readable, "test").apply { refId = "1" }

        val executions = executionRows(
          "unreadable" to "{not-json",
          readable.id to objectMapper.writeValueAsString(readable)
        )
        val requestedBatches = mutableListOf<List<String>>()
        val database = stageDatabase(
          readable.id to objectMapper.writeValueAsString(stage),
          requestedBatches = requestedBatches
        )

        assertThatThrownBy { mapper.map(executions.intoResultSet(), database) }
          .isInstanceOf(JsonProcessingException::class.java)

        requestedBatches.clear()
        val result = mapper.map(executions.intoResultSet(), database, skipUnreadableExecutions = true).single()
        assertThat(result.id).isEqualTo(readable.id)
        assertThat(result.stages.single().id).isEqualTo(stage.id)
        assertThat(requestedBatches).containsExactly(listOf(readable.id))
      }

      test("omits an execution with a legacy id when a stage keyed by its SQL id is unreadable") {
        val mapper = ExecutionMapper(objectMapper, 200, ExecutionCompressionProperties(), false)
        val legacySqlId = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
        val legacy = PipelineExecutionImpl(ExecutionType.PIPELINE, "legacy-serialized-id", "test-app")
        val readable = PipelineExecutionImpl(ExecutionType.PIPELINE, "readable", "test-app")
        val legacyReadableStage = StageExecutionImpl(legacy, "test").apply { refId = "1" }
        val readableStage = StageExecutionImpl(readable, "test").apply { refId = "1" }

        val executions = executionRows(
          legacySqlId to objectMapper.writeValueAsString(legacy),
          readable.id to objectMapper.writeValueAsString(readable)
        )
        val database = stageDatabase(
          legacySqlId to objectMapper.writeValueAsString(legacyReadableStage),
          legacySqlId to "{not-json",
          readable.id to objectMapper.writeValueAsString(readableStage)
        )

        assertThatThrownBy { mapper.map(executions.intoResultSet(), database) }
          .isInstanceOf(JsonProcessingException::class.java)

        val result = mapper.map(executions.intoResultSet(), database, skipUnreadableExecutions = true).single()
        assertThat(result.id).isEqualTo(readable.id)
        assertThat(result.stages.single().id).isEqualTo(readableStage.id)
      }

      test("continues across stage batches after omitting an execution in an earlier batch") {
        val mapper = ExecutionMapper(objectMapper, 1, ExecutionCompressionProperties(), false)
        val unreadable = PipelineExecutionImpl(ExecutionType.PIPELINE, "unreadable", "test-app")
        val readable = PipelineExecutionImpl(ExecutionType.PIPELINE, "readable", "test-app")
        val stage2 = StageExecutionImpl(readable, "test").apply { refId = "2" }
        val stage1 = StageExecutionImpl(readable, "test").apply { refId = "1" }

        val executions = executionRows(
          unreadable.id to objectMapper.writeValueAsString(unreadable),
          readable.id to objectMapper.writeValueAsString(readable)
        )
        val requestedBatches = mutableListOf<List<String>>()
        val database = stageDatabase(
          unreadable.id to "{not-json",
          readable.id to objectMapper.writeValueAsString(stage2),
          readable.id to objectMapper.writeValueAsString(stage1),
          requestedBatches = requestedBatches
        )

        assertThatThrownBy { mapper.map(executions.intoResultSet(), database) }
          .isInstanceOf(JsonProcessingException::class.java)

        requestedBatches.clear()
        val result = mapper.map(executions.intoResultSet(), database, skipUnreadableExecutions = true).single()
        assertThat(result.id).isEqualTo(readable.id)
        assertThat(result.stages.map { it.id }).containsExactly(stage1.id, stage2.id)
        assertThat(requestedBatches).containsExactly(listOf(unreadable.id), listOf(readable.id))
      }
    }

    context("handle PipelineRef conversion") {
      val compressionProperties = ExecutionCompressionProperties().apply {
        enabled = false
      }
      val database: DSLContext = Mockito.mock(DSLContext::class.java, Mockito.RETURNS_DEEP_STUBS)

      test("conversion ignored when trigger is not PipelineRef") {
        val mockedExecution = mock<PipelineExecution>()
        val mapper = ExecutionMapper(mapper = ObjectMapper(), stageBatchSize = 200, compressionProperties = compressionProperties, true)
        val spyMapper = Mockito.spy(mapper)

        doReturn(DefaultTrigger(type = "default")).`when`(mockedExecution).trigger
        spyMapper.convertPipelineRefTrigger(mockedExecution, database)
        verify(mockedExecution, times(1)).trigger
        verify(spyMapper, times(0)).fetchParentExecution(any(), any(), any())
      }

      test("conversion is aborted when trigger is PipelineRef but parentExecution not found") {
        val mockedExecution = mock<PipelineExecution>()
        val mapper = ExecutionMapper(mapper = ObjectMapper(), stageBatchSize = 200, compressionProperties = compressionProperties, true)
        val spyMapper = Mockito.spy(mapper)

        doReturn(PipelineRefTrigger(parentExecutionId = "test-parent-id")).`when`(mockedExecution).trigger
        doReturn(ExecutionType.PIPELINE).`when`(mockedExecution).type
        doReturn(null).`when`(spyMapper).fetchParentExecution(any(), any(), any())
        spyMapper.convertPipelineRefTrigger(mockedExecution, database)
        verify(mockedExecution, times(1)).trigger
        verify(spyMapper, times(1)).fetchParentExecution(any(), any(), any())
      }

      test("conversion is processed when trigger is PipelineRef") {
        val correlationId = "test-correlation"
        val parentExecutionId = "test-execution"
        val parameters = mutableMapOf<String, Any>("test-parameter" to "test-body")
        val artifacts = mutableListOf(Artifact.builder().build())
        val resolvedExpectedArtifact = mutableListOf(ExpectedArtifact.builder().boundArtifact(Artifact.builder().build()).build())
        val otherTest = mutableMapOf<String, Any>("test-other" to "other-body")

        val execution = PipelineExecutionImpl(ExecutionType.PIPELINE, "test-app").apply {
          trigger = PipelineRefTrigger(
            correlationId = correlationId,
            parentExecutionId = parentExecutionId,
            parameters = parameters,
            artifacts = artifacts
          ).apply {
            resolvedExpectedArtifacts = resolvedExpectedArtifact
            other = otherTest
          }
        }

        val mockedParentExecution = mock<PipelineExecution>()
        val mapper = ExecutionMapper(mapper = ObjectMapper(), stageBatchSize = 200, compressionProperties = compressionProperties, true)
        val spyMapper = Mockito.spy(mapper)

        doReturn(mockedParentExecution).`when`(spyMapper).fetchParentExecution(any(), any(), any())

        spyMapper.convertPipelineRefTrigger(execution, database)

        expectThat(execution.trigger) {
          isA<PipelineTrigger>()
          get { this.correlationId }.isEqualTo(correlationId)
          get { this.parameters }.isEqualTo(parameters)
          get { this.artifacts }.isEqualTo(artifacts)
          get { this.resolvedExpectedArtifacts }.isEqualTo(resolvedExpectedArtifact)
          get { this.other }.isEqualTo(otherTest)
          get { this.notifications }.isEmpty()
        }

        expectThat(execution.trigger as PipelineTrigger)
          .get(PipelineTrigger::parentExecution).isEqualTo(mockedParentExecution)

        verify(spyMapper, times(1)).fetchParentExecution(any(), any(), any())
      }
    }
  }
}
