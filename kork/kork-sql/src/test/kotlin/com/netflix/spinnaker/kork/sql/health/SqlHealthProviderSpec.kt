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

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.isA
import org.mockito.kotlin.mock
import org.mockito.kotlin.reset
import org.mockito.kotlin.whenever
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SQLDialect
import org.spekframework.spek2.Spek
import org.spekframework.spek2.style.gherkin.Feature
import strikt.api.expectThat
import strikt.assertions.isEqualTo

internal object SqlHealthProviderSpec : Spek({

  Feature("healthchecking sql") {

    val dslContext = mock<DSLContext>()
    val record = mock<Record>()

    Scenario("a healthy current state") {
      val subject = SqlHealthProvider(dslContext, SimpleMeterRegistry(), readOnly = false, unhealthyThreshold = 1).apply {
        _enabled.set(true)
      }

      afterEachStep { reset(dslContext, record) }

      When("successive check failures") {
        whenever(dslContext.fetchOne(isA<String>())) doThrow RuntimeException("oh no")

        subject.performCheck()
        subject.performCheck()
      }

      Then("deactivates its enabled flag") {
        expectThat(subject.enabled).isEqualTo(false)
      }
    }

    Scenario("a healthy current readOnly state") {
      val subject = SqlHealthProvider(dslContext, SimpleMeterRegistry(), readOnly = true, unhealthyThreshold = 1).apply {
        _enabled.set(true)
      }

      afterEachStep { reset(dslContext, record) }

      When("successive read failures") {
        whenever(dslContext.fetchOne(isA<String>())) doThrow RuntimeException("oh no")

        subject.performCheck()
        subject.performCheck()
      }

      Then("deactivates its enabled flag") {
        expectThat(subject.enabled).isEqualTo(false)
      }
    }

    Scenario("an unhealthy sql connection") {
      val subject = SqlHealthProvider(dslContext, SimpleMeterRegistry(), readOnly = false, healthyThreshold = 1).apply {
        _enabled.set(false)
      }

      afterEachStep { reset(dslContext, record) }

      When("successive healthy checks") {
        whenever(record.get(0)) doReturn 0
        whenever(dslContext.fetchOne(isA<String>())) doReturn record

        subject.performCheck()
        subject.performCheck()
      }

      Then("activates its enabled flag") {
        expectThat(subject.enabled).isEqualTo(true)
      }
    }

    Scenario("a writable postgres database") {
      val subject = SqlHealthProvider(dslContext, SimpleMeterRegistry(), readOnly = false, healthyThreshold = 1)

      afterEachStep { reset(dslContext, record) }

      When("a healthy check") {
        whenever(record.get(0)) doReturn "off"
        whenever(dslContext.family()) doReturn SQLDialect.POSTGRES
        whenever(dslContext.fetchOne("SHOW transaction_read_only")) doReturn record

        subject.performCheck()
      }

      Then("activates its enabled flag") {
        expectThat(subject.enabled).isEqualTo(true)
      }
    }

    Scenario("a read-only postgres database") {
      val subject = SqlHealthProvider(dslContext, SimpleMeterRegistry(), readOnly = false, unhealthyThreshold = 1).apply {
        _enabled.set(true)
      }

      afterEachStep { reset(dslContext, record) }

      When("a failed check") {
        whenever(record.get(0)) doReturn "on"
        whenever(dslContext.family()) doReturn SQLDialect.POSTGRES
        whenever(dslContext.fetchOne("SHOW transaction_read_only")) doReturn record

        subject.performCheck()
      }

      Then("deactivates its enabled flag") {
        expectThat(subject.enabled).isEqualTo(false)
        expectThat(subject.healthException?.message)
          .isEqualTo("Database is in read-only mode (transaction_read_only = on)")
      }
    }
  }
})
