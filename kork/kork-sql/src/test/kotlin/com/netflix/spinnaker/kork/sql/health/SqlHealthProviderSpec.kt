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
  }
})
