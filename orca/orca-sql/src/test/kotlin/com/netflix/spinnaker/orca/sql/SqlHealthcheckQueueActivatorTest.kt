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
package com.netflix.spinnaker.orca.sql

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.isA
import org.mockito.kotlin.mock
import org.mockito.kotlin.reset
import org.mockito.kotlin.whenever
import dev.minutest.junit.JUnit5Minutests
import dev.minutest.rootContext
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SQLDialect
import strikt.api.expectThat
import strikt.assertions.isEqualTo
import strikt.assertions.isFalse
import strikt.assertions.isTrue

class SqlHealthcheckQueueActivatorTest : JUnit5Minutests {

  fun tests() = rootContext<Unit> {

    val dslContext = mock<DSLContext>()
    val record = mock<Record>()

    after {
      reset(dslContext, record)
    }

    context("a healthy current state") {
      val subject = SqlHealthcheckActivator(dslContext, SimpleMeterRegistry(), unhealthyThreshold = 1).apply {
        _enabled.set(true)
      }

      test("successive check failures disable activator") {
        whenever(dslContext.fetchOne(isA<String>())) doThrow RuntimeException("oh no")

        subject.performWrite()
        subject.performWrite()

        expectThat(subject.enabled).isFalse()
      }
    }

    context("an unhealthy sql connection") {
      val subject = SqlHealthcheckActivator(dslContext, SimpleMeterRegistry(), healthyThreshold = 1).apply {
        _enabled.set(false)
      }

      test("successive healthy checks enable activator") {
        whenever(record.get(0)) doReturn 0
        whenever(dslContext.fetchOne(isA<String>())) doReturn record

        subject.performWrite()
        subject.performWrite()

        expectThat(subject.enabled).isTrue()
      }
    }

    context("a postgres connection") {
      test("a writable database enables activator") {
        val subject = SqlHealthcheckActivator(dslContext, SimpleMeterRegistry(), healthyThreshold = 1)
        whenever(record.get(0)) doReturn "off"
        whenever(dslContext.family()) doReturn SQLDialect.POSTGRES
        whenever(dslContext.fetchOne("SHOW transaction_read_only")) doReturn record

        subject.performWrite()

        expectThat(subject.enabled).isTrue()
      }

      test("a read-only database disables activator") {
        val subject = SqlHealthcheckActivator(dslContext, SimpleMeterRegistry(), unhealthyThreshold = 1).apply {
          _enabled.set(true)
        }
        whenever(record.get(0)) doReturn "on"
        whenever(dslContext.family()) doReturn SQLDialect.POSTGRES
        whenever(dslContext.fetchOne("SHOW transaction_read_only")) doReturn record

        subject.performWrite()

        expectThat(subject.enabled).isFalse()
        expectThat(subject.healthException?.message)
          .isEqualTo("Database is in read-only mode (transaction_read_only = on)")
      }
    }
  }
}
