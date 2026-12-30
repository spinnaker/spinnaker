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
package com.netflix.spinnaker.kork.sql.health

import io.micrometer.core.instrument.MeterRegistry
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled

/**
 * Continuously verifies connectivity to the database.
 *
 * The provider will poll for connectivity regularly, and requires consecutive [healthyThreshold] to become
 * healthy, and similarly consecutive [unhealthyThreshold] to become unhealthy.
 */
class SqlHealthProvider(
  private val jooq: DSLContext,
  private val registry: MeterRegistry,
  private val readOnly: Boolean,
  private val unhealthyThreshold: Int = 2,
  private val healthyThreshold: Int = 10
) {

  private val log = LoggerFactory.getLogger(javaClass)

  @Suppress("VariableNaming")
  internal val _enabled = AtomicBoolean(false)
  private val _healthException: AtomicReference<Exception> = AtomicReference()

  private val healthyCounter = AtomicInteger(0)
  private val unhealthyCounter = AtomicInteger(0)

  private val invocationName = "sql.healthProvider.invocations"

  /**
   * Returns the enabled state of the health provider.
   */
  val enabled: Boolean
    get() = _enabled.get()

  /**
   * Returns the latest exception, if any, that was raised as part of the health provider's check.
   */
  val healthException: Exception?
    get() = _healthException.get()

  /**
   * Perform a single connectivity check.
   *
   * For writer instances, verifies the database is not in read-only mode by checking
   * @@global.read_only (transaction_read_only on Postgres), which detects primary failover
   * without any DML overhead.
   * For read replicas, performs a lightweight SELECT to verify connectivity.
   */
  @Suppress("TooGenericExceptionThrown")
  @Scheduled(fixedDelay = 1_000)
  fun performCheck() {
    try {
      if (readOnly) {
        jooq.fetchOne("SELECT 1")
      } else if (jooq.family() == SQLDialect.POSTGRES) {
        val record = jooq.fetchOne("SHOW transaction_read_only")
        val isReadOnly = record?.get(0)?.toString()
        if (isReadOnly != "off") {
          throw Exception("Database is in read-only mode (transaction_read_only = $isReadOnly)")
        }
      } else {
        val record = jooq.fetchOne("SELECT @@global.read_only")
        val isReadOnly = record?.get(0)?.toString()
        if (isReadOnly != "0") {
          throw Exception("Database is in read-only mode (@@global.read_only = $isReadOnly)")
        }
      }

      if (!_enabled.get()) {
        if (healthyCounter.incrementAndGet() >= healthyThreshold) {
          _enabled.set(true)
          _healthException.set(null)
          log.info("Enabling after $healthyThreshold healthy cycles")
        }
      }
      unhealthyCounter.set(0)
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
      _healthException.set(e)
      healthyCounter.set(0)
      unhealthyCounter.incrementAndGet().also { unhealthyCount ->
        log.error("Encountered exception, $unhealthyCount/$unhealthyThreshold failures", e)
        if (unhealthyCount >= unhealthyThreshold && _enabled.get()) {
          log.warn("Encountered exception, disabling after $unhealthyCount failures")
          _enabled.set(false)
        }
      }
    } finally {
      registry.counter(invocationName, "status", if (enabled) "enabled" else "disabled").increment()
    }
  }
}
