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
import com.fasterxml.jackson.module.kotlin.readValue
import com.google.common.annotations.VisibleForTesting
import com.netflix.spinnaker.config.CompressionType
import com.netflix.spinnaker.config.ExecutionCompressionProperties
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl
import java.sql.ResultSet
import org.jooq.DSLContext
import org.jooq.impl.DSL.field
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets

/**
 * Converts a SQL [ResultSet] into an Execution.
 *
 * When retrieving an Execution from SQL, we lazily load its stages on-demand
 * in this mapper as well.
 */
class ExecutionMapper(
  private val mapper: ObjectMapper,
  private val stageBatchSize: Int,
  private val compressionProperties: ExecutionCompressionProperties,
  private val pipelineRefEnabled: Boolean,
  private val stageStoreRouter: StageStoreRouter? = null,
  private val useStoreReader: Boolean = false
) {

  private val log = LoggerFactory.getLogger(javaClass)

  /**
   * Conditionally decompresses a compressed execution body. if present, and provides the
   * execution body content as a string
   *
   * @param rs [ResultSet] to pull the body from
   *
   * @return the decompressed execution body content
   */
  @VisibleForTesting
  fun getDecompressedBody(rs: ResultSet): String {
    val body: String? = rs.getString("body")

    // If compression is disabled, rs doesn't contain compression-related
    // fields, so don't try to access them.
    return if (compressionProperties.enabled && body.isNullOrEmpty()) {
      val compressionType = CompressionType.valueOf(rs.getString("compression_type"))
      val compressedBody = rs.getBytes("compressed_body")
      compressionType.getInflator(compressedBody.inputStream())
        .bufferedReader(StandardCharsets.UTF_8)
        .use { it.readText() }
    } else {
      body ?: ""
    }
  }

  @JvmOverloads
  fun map(
    rs: ResultSet,
    context: DSLContext,
    skipUnreadableExecutions: Boolean = false
  ): Collection<PipelineExecution> {
    val results = mutableListOf<PipelineExecution>()
    val executionMap = mutableMapOf<String, PipelineExecution>()
    val legacyMap = mutableMapOf<String, String>()
    val unreadableExecutionIds = mutableSetOf<String>()

    val readStageStore = stageStoreRouter != null && rs.hasColumn("stage_store")
    while (rs.next()) {
      val body = getDecompressedBody(rs)
      if (body.isEmpty()) continue

      val id = rs.getString("id")
      val execution = try {
        mapper.readValue<PipelineExecution>(body).also { convertPipelineRefTrigger(it, context) }
      } catch (e: JsonProcessingException) {
        if (!skipUnreadableExecutions) throw e
        log.warn(
          "Skipping execution {} because its execution data could not be deserialized ({})",
          id,
          e.javaClass.simpleName
        )
        continue
      }

      if (stageStoreRouter != null && !readStageStore && execution.type == ExecutionType.PIPELINE) {
        throw IllegalStateException(
          "Pipeline executions were selected without the stage_store column; stages could be read from the wrong database"
        )
      }

      execution.setSize(body.length.toLong())
      results.add(execution)
      execution.partition = rs.getString("partition")
      if (readStageStore && execution is PipelineExecutionImpl) {
        execution.stageStore = rs.getString("stage_store")
        execution.isStageStoreResolved = true
      }

      if (id != execution.id) {
        // Map legacyId executions to their current ULID
        legacyMap[execution.id] = id
      }
      executionMap[id] = execution
    }

    if (results.isNotEmpty()) {
      val type = results[0].type

      results.chunked(stageBatchSize) { executions ->
        fun executionKey(execution: PipelineExecution): String =
          legacyMap[execution.id] ?: execution.id

        fun attachStages(stageResultSet: ResultSet) {
          while (stageResultSet.next()) {
            val execution = executionMap.getValue(stageResultSet.getString("execution_id"))
            if (execution.id in unreadableExecutionIds) continue
            try {
              mapStage(stageResultSet, execution)
            } catch (e: JsonProcessingException) {
              if (!skipUnreadableExecutions) throw e
              unreadableExecutionIds.add(execution.id)
              log.warn(
                "Skipping {} execution {} because a stage could not be deserialized ({})",
                execution.type,
                execution.id,
                e.javaClass.simpleName
              )
            }
          }
        }

        val router = stageStoreRouter
        if (router == null) {
          val executionIds = executions.map { executionKey(it) }
          attachStages(context.selectExecutionStages(type, executionIds, compressionProperties))
        } else {
          // One stage query per recorded store in this chunk, plus the main database when any execution
          // stays there. An empty main group is skipped so a fully routed chunk does not query the main
          // stage table. When nothing is routed, the recorded name is null for every execution and this
          // is exactly one main query.
          val byStore = executions.groupBy { recordedStageStoreName(it) }
          val mainExecutions = byStore[null].orEmpty()
          if (mainExecutions.isNotEmpty()) {
            attachStages(
              context.selectExecutionStages(type, mainExecutions.map { executionKey(it) }, compressionProperties)
            )
          }
          byStore.forEach { (storeName, grouped) ->
            if (storeName == null || grouped.isEmpty()) {
              return@forEach
            }
            val store = router.requireStore(grouped.first().id, storeName)
            router.inStoreRead(store, useStoreReader) { root ->
              attachStages(
                root.selectExecutionStages(type, grouped.map { executionKey(it) }, compressionProperties)
              )
            }
          }
        }

        executions.forEach { execution ->
          execution.stages.sortBy { it.refId }
        }
      }
    }

    if (unreadableExecutionIds.isNotEmpty()) {
      // A partially loaded execution cannot be used safely by a caller.
      results.removeAll { it.id in unreadableExecutionIds }
    }
    return results
  }

  /** Recorded `pipelines.stage_store`, or null for the main database (including an unresolved row). */
  private fun recordedStageStoreName(execution: PipelineExecution): String? {
    val impl = execution as? PipelineExecutionImpl ?: return null
    if (!impl.isStageStoreResolved) {
      return null
    }
    return impl.stageStore
  }

  private fun ResultSet.hasColumn(name: String): Boolean {
    val metadata = metaData
    for (index in 1..metadata.columnCount) {
      if (name.equals(metadata.getColumnLabel(index), ignoreCase = true)) {
        return true
      }
    }
    return false
  }

  private fun mapStage(rs: ResultSet, parent: PipelineExecution) {
    val body = getDecompressedBody(rs)
    parent.stages.add(
      mapper.readValue<StageExecution>(body).apply {
        execution = parent
        setSize(body.length.toLong())
      }
    )
  }

  @VisibleForTesting
  fun convertPipelineRefTrigger(execution: PipelineExecution, context: DSLContext) {
    val trigger = execution.trigger
    if (trigger is PipelineRefTrigger) {
      val parentExecution = fetchParentExecution(execution.type, trigger, context)

      if (parentExecution == null) {
        // If someone deletes the parent execution, we'll be unable to load the full, valid child pipeline. Rather than
        // throw an exception, we'll continue to load the execution with [PipelineRefTrigger] and let downstream
        // consumers throw exceptions if they need to. We don't want to throw here as it would break pipeline list
        // operations, etc.
        log.warn("Attempted to load parent execution for '${execution.id}', but it no longer exists: ${trigger.parentExecutionId}")
        return
      }

      execution.trigger = trigger.toPipelineTrigger(parentExecution)
    }
  }

  @VisibleForTesting
  fun fetchParentExecution(type: ExecutionType, trigger: PipelineRefTrigger, context: DSLContext): PipelineExecution? {
    val fields = selectExecutionFields(compressionProperties).let { base ->
      if (stageStoreRouter != null && type == ExecutionType.PIPELINE) {
        base + field("stage_store")
      } else {
        base
      }
    }
    return context
      .selectExecution(type, compressionProperties, fields)
      .where(field("id").eq(trigger.parentExecutionId))
      .fetchExecutions(
        mapper,
        200,
        compressionProperties,
        context,
        pipelineRefEnabled,
        stageStoreRouter,
        useStoreReader
      )
      .firstOrNull()
  }
}
