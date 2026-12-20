/*
 * Copyright 2026 spinnaker.io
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
package com.netflix.spinnaker.clouddriver.sql

import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import com.netflix.spinnaker.clouddriver.data.task.TaskState
import com.netflix.spinnaker.config.ConnectionPools
import com.netflix.spinnaker.config.SqlTaskLeaseProperties
import com.netflix.spinnaker.kork.sql.routing.withPool
import java.time.Clock
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.jooq.DSLContext
import org.jooq.impl.DSL.field
import org.slf4j.LoggerFactory

/** What the reaper does to the tasks of an instance whose lease has expired. */
interface TaskReaper {
  /**
   * Resolves the still-STARTED tasks leased to [owner] under registration [epoch]:
   * FAILED_RETRYABLE when the task carries a saga Orca can resume, FAILED otherwise —
   * a non-idempotent cloud operation is never re-run blindly.
   *
   * @return the number of tasks resolved
   */
  fun reapInstanceTasks(owner: String, epoch: Long): Int
}

/**
 * Finds clouddriver instances whose lease expired and resolves their orphaned tasks, so a
 * crashed, OOM-killed or partitioned pod's work gets an explicit outcome within about one
 * lease TTL instead of Orca waiting out its MonitorKatoTask timeout
 * (plans/2026/clouddriver-task-repository.md section 5a).
 *
 * Declaring an instance DEAD is a conditional update (`WHERE instance_id = ? AND epoch = ?
 * AND lease_expires_at < now`), so exactly one pod wins the reaping of any given instance.
 * Runs on a private per-pod scheduler: every pod reaps, the conditional update picks the
 * single winner.
 */
class SqlTaskReaperAgent(
  private val jooq: DSLContext,
  private val objectMapper: ObjectMapper,
  private val registry: MeterRegistry,
  private val clock: Clock,
  private val properties: SqlTaskLeaseProperties,
  private val retries: SqlRetries = SqlRetries()
) : TaskReaper {
  private val log = LoggerFactory.getLogger(javaClass)

  private val reapedInstance =
    Counter.builder("sql.taskReaper.instancesReaped").register(registry)
  private val reapedTask = Counter.builder("sql.taskReaper.tasksReaped").register(registry)
  private val deadRowsDeleted =
    Counter.builder("sql.taskReaper.deadRowsDeleted").register(registry)
  private val timing = Timer.builder("sql.taskReaper.timing").register(registry)

  private var scheduler: ScheduledExecutorService? = null

  /** Starts the per-pod reap loop. Called by the configuration after bean construction. */
  fun start() {
    val exec =
      Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "sql-task-reaper").apply { isDaemon = true }
      }
    scheduler = exec
    exec.scheduleWithFixedDelay(
      {
        try {
          run()
        } catch (e: Exception) {
          log.warn("Reaper pass failed: {}", e.message)
        }
      },
      properties.reaperInitialDelayMs,
      properties.reaperIntervalMs,
      TimeUnit.MILLISECONDS
    )
  }

  fun stop() {
    scheduler?.shutdownNow()
  }

  fun run() {
    withPool(ConnectionPools.TASKS.value) {
      val expired =
        jooq.read(retries) { j ->
          j.select(field("instance_id"), field("epoch"))
            .from(clouddriverInstancesTable)
            .where(
              field("state").ne(INSTANCE_DEAD)
                .and(field("lease_expires_at").lessThan(dbNowMillis(j)))
            )
            .fetch { r: org.jooq.Record ->
              Pair(
                r.get("instance_id", String::class.java),
                r.get("epoch", Long::class.javaObjectType)
              )
            }
        }

      for ((instanceId, epoch) in expired) {
        if (declareDead(instanceId, epoch)) {
          val resolved = reapInstanceTasks(instanceId, epoch)
          if (resolved > 0) {
            log.warn(
              "Instance {} (epoch {}) was declared dead with lease expired; resolved {} orphaned task(s)",
              instanceId,
              epoch,
              resolved
            )
          }
        }
      }

      cleanupDeadRows()
    }
  }

  /**
   * Conditional update: only the pod that still sees the expired lease wins, so a
   * partitioned pod that recovered and renewed its lease first is left alone.
   */
  private fun declareDead(instanceId: String, epoch: Long): Boolean {
    var won = false
    withPool(ConnectionPools.TASKS.value) {
      jooq.transactional(retries) { ctx ->
        won =
          ctx.update(clouddriverInstancesTable)
            .set(field("state"), INSTANCE_DEAD)
            .set(field("updated_at"), dbNowMillis(ctx))
            .where(
              field("instance_id").eq(instanceId)
                .and(field("epoch").eq(epoch))
                .and(field("state").ne(INSTANCE_DEAD))
                .and(field("lease_expires_at").lessThan(dbNowMillis(ctx)))
            )
            .execute() == 1
        if (won) {
          reapedInstance.increment()
        }
      }
    }
    return won
  }

  /**
   * DEAD rows are history: their tasks were resolved when the row was declared dead. Left
   * alone the table grows by one row per pod start (instance ids are unique per JVM), so
   * rows past [SqlTaskLeaseProperties.deadRowTtlMs] are deleted here.
   */
  private fun cleanupDeadRows() {
    val cutoff = clock.millis() - properties.deadRowTtlMs
    withPool(ConnectionPools.TASKS.value) {
      jooq.transactional(retries) { ctx ->
        val deleted =
          ctx.deleteFrom(clouddriverInstancesTable)
            .where(
              field("state").eq(INSTANCE_DEAD)
                .and(field("updated_at").lessThan(cutoff))
            )
            .execute()
        if (deleted > 0) {
          deadRowsDeleted.increment(deleted.toDouble())
        }
      }
    }
  }

  override fun reapInstanceTasks(owner: String, epoch: Long): Int {
    var resolved = 0
    withPool(ConnectionPools.TASKS.value) {
      val taskIds =
        jooq.read(retries) { j ->
          j.select(field("id"))
            .from(tasksTable)
            .where(
              field("lease_owner").eq(owner)
                .and(field("lease_epoch").eq(epoch))
                .and(field("current_state").eq(TaskState.STARTED.toString()))
            )
            .fetch("id", String::class.java)
            .filterNotNull()
        }

      timing.record(
        Runnable {
          for (chunk in taskIds.chunked(properties.reaperBatchSize)) {
            for (taskId in chunk) {
              if (resolveOrphanedTask(taskId, owner, epoch)) {
                resolved++
              }
            }
          }
        }
      )
      if (resolved > 0) {
        reapedTask.increment(resolved.toDouble())
      }
    }
    return resolved
  }

  /**
   * Resolves one orphaned task under the task's row lock, re-checking that it is still
   * STARTED and still leased to the dead registration. Saga-backed tasks become
   * FAILED_RETRYABLE so Orca's existing resume path can pick them up; everything else is
   * FAILED — the operation may already have hit the cloud API, so it is never re-run.
   */
  private fun resolveOrphanedTask(taskId: String, owner: String, epoch: Long): Boolean {
    var resolved = false
    withPool(ConnectionPools.TASKS.value) {
      jooq.transactional(retries) { ctx ->
        val record =
          ctx.select(
                field("current_state"),
                field("next_seq"),
                field("lease_owner"),
                field("lease_epoch"),
                field("saga_ids")
              )
            .from(tasksTable)
            .where(field("id").eq(taskId))
            .forUpdate()
            .fetchOne()
            ?: return@transactional

        val currentState = record.get("current_state", String::class.java)
        val leaseOwner = record.get("lease_owner", String::class.java)
        val leaseEpoch = record.get("lease_epoch", Long::class.javaObjectType)
        if (currentState != TaskState.STARTED.toString() || leaseOwner != owner || leaseEpoch != epoch) {
          // The task finished, or the pod recovered and re-registered before we got here.
          return@transactional
        }

        val sagaIds =
          try {
            record.get("saga_ids", String::class.java)?.let { s ->
              objectMapper.readValue(s, List::class.java)
            }
          } catch (e: Exception) {
            log.warn("Could not parse saga ids of task {}: {}", taskId, e.message)
            null
          }
        val sagaResumable = !sagaIds.isNullOrEmpty()
        val state = if (sagaResumable) TaskState.FAILED_RETRYABLE else TaskState.FAILED
        val message =
          if (sagaResumable) {
            "clouddriver instance executing this task stopped before it completed; the saga can be resumed"
          } else {
            "clouddriver instance executing this task stopped before it completed"
          }

        val nextSeq = (record.get("next_seq", Long::class.javaObjectType) ?: FIRST_SEQ)
        val now = clock.millis()
        ctx.insertInto(
              taskStatesTable,
              field("id"),
              field("task_id"),
              field("created_at"),
              field("seq"),
              field("state"),
              field("phase"),
              field("status")
            )
            .values(
              ulid.nextULID(),
              taskId,
              now,
              nextSeq,
              state.toString(),
              "ORCHESTRATION",
              message.take(MAX_STATUS_LENGTH)
            )
            .execute()
        ctx.update(tasksTable)
          .set(field("next_seq"), nextSeq + 1)
          .set(field("current_state"), state.toString())
          .set(field("completed_at"), now)
          .where(field("id").eq(taskId))
          .execute()
        resolved = true
      }
    }
    return resolved
  }

  private val ulid = de.huxhorn.sulky.ulid.ULID()

  fun startSchedulerForTests() = start()

  companion object {
    private const val FIRST_SEQ = 1L
    private const val MAX_STATUS_LENGTH = 200
  }
}
