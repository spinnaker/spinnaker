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
package com.netflix.spinnaker.orca.sql

import com.netflix.spinnaker.orca.exceptions.DefaultExceptionHandler
import com.netflix.spinnaker.orca.exceptions.ExceptionHandler
import java.sql.SQLDataException
import java.sql.SQLIntegrityConstraintViolationException
import java.sql.SQLRecoverableException
import java.sql.SQLTransactionRollbackException
import java.sql.SQLTransientConnectionException
import org.assertj.core.api.Assertions.assertThat
import org.jooq.exception.DataAccessException
import org.junit.jupiter.api.Test
import org.springframework.core.annotation.AnnotationAwareOrderComparator

class SqlExceptionHandlerTest {
  private val handler = SqlExceptionHandler()

  @Test
  fun `wins over the catch-all DefaultExceptionHandler regardless of registration order`() {
    val e = DataAccessException("reset", SQLTransientConnectionException("reset"))
    listOf(
      listOf<ExceptionHandler>(DefaultExceptionHandler(), handler),
      listOf<ExceptionHandler>(handler, DefaultExceptionHandler())
    ).forEach { registered ->
      val handlers = registered.toMutableList()
      AnnotationAwareOrderComparator.sort(handlers)

      val resolved = handlers.first { it.handles(e) }
      assertThat(resolved).isSameAs(handler)
      assertThat(resolved.handle("monitorPipelines", e).shouldRetry).isTrue()
    }
  }

  @Test
  fun `retries transient SQL failures wrapped by jOOQ`() {
    val e = DataAccessException("deadlock", SQLTransactionRollbackException("deadlock", "40001"))

    assertThat(handler.handles(e)).isTrue()
    val response = handler.handle("monitorPipelines", e)
    assertThat(response.shouldRetry).isTrue()
    assertThat(response.details["error"]).isEqualTo("Transient SQL Failure")
  }

  @Test
  fun `retries lost connections wrapped by jOOQ`() {
    val e = DataAccessException("connection reset", SQLRecoverableException("connection reset", "08S01"))

    assertThat(handler.handles(e)).isTrue()
    assertThat(handler.handle("monitorPipelines", e).shouldRetry).isTrue()
  }

  @Test
  fun `does not handle permanent SQL failures wrapped by jOOQ`() {
    listOf(
      DataAccessException("plain"),
      DataAccessException(
        "duplicate key",
        SQLIntegrityConstraintViolationException("duplicate key", "23000")
      ),
      DataAccessException("data too long", SQLDataException("data too long", "22001"))
    ).forEach { e ->
      assertThat(handler.handles(e)).describedAs(e.message).isFalse()
    }
  }

  @Test
  fun `does not handle other illegal state exceptions`() {
    assertThat(handler.handles(IllegalStateException("something else"))).isFalse()
  }
}
