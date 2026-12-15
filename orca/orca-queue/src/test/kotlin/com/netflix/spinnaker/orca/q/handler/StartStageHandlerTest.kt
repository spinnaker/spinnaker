/*
 * Copyright 2017 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License")
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.orca.q.handler

import com.fasterxml.jackson.databind.ObjectMapper
import com.netflix.spinnaker.assertj.assertSoftly
import com.netflix.spinnaker.kork.common.Header
import com.netflix.spinnaker.kork.expressions.ExpressionEvaluationSummary
import com.netflix.spinnaker.orca.DefaultStageResolver
import com.netflix.spinnaker.orca.NoOpTaskImplementationResolver
import com.netflix.spinnaker.orca.api.pipeline.SyntheticStageOwner.STAGE_BEFORE
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.NOT_STARTED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.FAILED_CONTINUE
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.RUNNING
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SUCCEEDED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.TERMINAL
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution
import com.netflix.spinnaker.orca.api.pipeline.models.TaskExecution
import com.netflix.spinnaker.orca.api.test.pipeline
import com.netflix.spinnaker.orca.api.test.stage
import com.netflix.spinnaker.orca.events.StageStarted
import com.netflix.spinnaker.orca.exceptions.ExceptionHandler
import com.netflix.spinnaker.orca.pipeline.DefaultStageDefinitionBuilderFactory
import com.netflix.spinnaker.orca.pipeline.RestrictExecutionDuringTimeWindow
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionNotFoundException
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.pipeline.util.ContextParameterProcessor
import com.netflix.spinnaker.orca.pipeline.util.StageNavigator
import com.netflix.spinnaker.orca.q.CompleteExecution
import com.netflix.spinnaker.orca.q.CompleteStage
import com.netflix.spinnaker.orca.q.DummyTask
import com.netflix.spinnaker.orca.q.InvalidExecutionId
import com.netflix.spinnaker.orca.q.InvalidStageId
import com.netflix.spinnaker.orca.q.SkipStage
import com.netflix.spinnaker.orca.q.StageDefinitionBuildersProvider
import com.netflix.spinnaker.orca.q.StartStage
import com.netflix.spinnaker.orca.q.StartTask
import com.netflix.spinnaker.orca.q.buildBeforeStages
import com.netflix.spinnaker.orca.q.buildTasks
import com.netflix.spinnaker.orca.q.complexPipeline
import com.netflix.spinnaker.orca.q.failPlanningStage
import com.netflix.spinnaker.orca.q.get
import com.netflix.spinnaker.orca.q.multiTaskStage
import com.netflix.spinnaker.orca.q.rollingPushStage
import com.netflix.spinnaker.orca.q.singleTaskStage
import com.netflix.spinnaker.orca.q.stageWithParallelBranches
import com.netflix.spinnaker.orca.q.stageWithSyntheticAfter
import com.netflix.spinnaker.orca.q.stageWithSyntheticAfterAndNoTasks
import com.netflix.spinnaker.orca.q.stageWithSyntheticBefore
import com.netflix.spinnaker.orca.q.webhookStage
import com.netflix.spinnaker.orca.q.zeroTaskStage
import com.netflix.spinnaker.q.Queue
import com.netflix.spinnaker.security.AuthenticatedRequest
import com.netflix.spinnaker.spek.and
import com.netflix.spinnaker.time.fixedClock
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.check
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.isA
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.jetbrains.spek.api.dsl.context
import org.jetbrains.spek.api.dsl.describe
import org.jetbrains.spek.api.dsl.given
import org.jetbrains.spek.api.dsl.it
import org.jetbrains.spek.api.dsl.on
import org.jetbrains.spek.api.lifecycle.CachingMode.GROUP
import org.jetbrains.spek.subject.SubjectSpek
import org.slf4j.MDC
import org.springframework.context.ApplicationEventPublisher
import redis.clients.jedis.exceptions.JedisConnectionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object StartStageHandlerTest : SubjectSpek<StartStageHandler>({

  val queue: Queue = mock()
  val repository: ExecutionRepository = mock()
  val stageNavigator: StageNavigator = mock()
  val publisher: ApplicationEventPublisher = mock()
  val exceptionHandler: ExceptionHandler = mock()
  val objectMapper = ObjectMapper()
  val clock = fixedClock()
  val registry = spy(SimpleMeterRegistry())
  val retryDelay = Duration.ofSeconds(5)
  val usersSeenDuringExpressionEvaluation = mutableListOf<String?>()
  val executionIdsSeenDuringExpressionEvaluation = mutableListOf<String?>()
  val recordingContextParameterProcessor = object : ContextParameterProcessor() {
    override fun process(
      source: MutableMap<String, Any>?,
      context: MutableMap<String, Any>?,
      allowUnknownKeys: Boolean,
      summary: ExpressionEvaluationSummary?
    ): MutableMap<String, Any> {
      usersSeenDuringExpressionEvaluation.add(AuthenticatedRequest.getSpinnakerUser().orElse(null))
      executionIdsSeenDuringExpressionEvaluation.add(MDC.get(Header.EXECUTION_ID.header))
      return super.process(source, context, allowUnknownKeys, summary)
    }
  }

  subject(GROUP) {
    StartStageHandler(
      queue,
      repository,
      stageNavigator,
      DefaultStageDefinitionBuilderFactory(
        DefaultStageResolver(
          StageDefinitionBuildersProvider(
            listOf(
              singleTaskStage,
              multiTaskStage,
              stageWithSyntheticBefore,
              stageWithSyntheticAfter,
              stageWithParallelBranches,
              rollingPushStage,
              zeroTaskStage,
              stageWithSyntheticAfterAndNoTasks,
              webhookStage,
              failPlanningStage
            )
          )
        )
      ),
      recordingContextParameterProcessor,
      publisher,
      listOf(exceptionHandler),
      objectMapper,
      clock,
      registry,
      retryDelay.toMillis(),
      NoOpTaskImplementationResolver()
    )
  }

  fun resetMocks() {
    reset(queue, repository, stageNavigator, publisher, exceptionHandler, registry)
    usersSeenDuringExpressionEvaluation.clear()
    executionIdsSeenDuringExpressionEvaluation.clear()
  }

  describe("starting a stage") {

    given("there is a single initial task") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          type = singleTaskStage.type
        }
      }
      val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages.first().id)

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("updates the stage status") {
        verify(repository).storeStage(
          check {
            assertThat(it.status).isEqualTo(RUNNING)
            assertThat(it.startTime).isEqualTo(clock.millis())
          }
        )
      }

      it("attaches tasks to the stage") {
        verify(repository).storeStage(
          check {
            assertThat(it.tasks.size).isEqualTo(1)
            it.tasks.first().apply {
              assertThat(id).isEqualTo("1")
              assertThat(name).isEqualTo("dummy")
              assertThat(implementingClass).isEqualTo(DummyTask::class.java.name)
              assertThat(isStageStart).isEqualTo(true)
              assertThat(isStageEnd).isEqualTo(true)
            }
          }
        )
      }

      it("starts the first task") {
        verify(queue).push(StartTask(message, "1"))
      }

      it("publishes an event") {
        verify(publisher).publishEvent(
          check<StageStarted> {
            assertThat(it.executionType).isEqualTo(pipeline.type)
            assertThat(it.executionId).isEqualTo(pipeline.id)
            assertThat(it.stage.id).isEqualTo(message.stageId)
          }
        )
      }
    }

    given("the stage has no tasks") {
      and("no after stages") {
        val pipeline = pipeline {
          application = "foo"
          stage {
            refId = "1"
            type = zeroTaskStage.type
          }
        }
        val message = StartStage(pipeline.stageByRef("1"))

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          subject.handle(message)
        }

        it("updates the stage status") {
          verify(repository).storeStage(
            check {
              assertThat(it.status).isEqualTo(RUNNING)
              assertThat(it.startTime).isEqualTo(clock.millis())
            }
          )
        }

        it("immediately completes the stage") {
          verify(queue).push(CompleteStage(message))
          verifyNoMoreInteractions(queue)
        }

        it("publishes an event") {
          verify(publisher).publishEvent(
            check<StageStarted> {
              assertThat(it.executionType).isEqualTo(pipeline.type)
              assertThat(it.executionId).isEqualTo(pipeline.id)
              assertThat(it.stage.id).isEqualTo(message.stageId)
            }
          )
        }
      }

      and("at least one after stage") {
        val pipeline = pipeline {
          application = "foo"
          stage {
            refId = "1"
            type = stageWithSyntheticAfterAndNoTasks.type
          }
        }
        val message = StartStage(pipeline.stageByRef("1"))

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          subject.handle(message)
        }

        it("updates the stage status") {
          verify(repository).storeStage(
            check {
              assertThat(it.status).isEqualTo(RUNNING)
              assertThat(it.startTime).isEqualTo(clock.millis())
            }
          )
        }

        it("completes the stage") {
          verify(queue).push(CompleteStage(message))
          verifyNoMoreInteractions(queue)
        }

        it("publishes an event") {
          verify(publisher).publishEvent(
            check<StageStarted> {
              assertThat(it.executionType).isEqualTo(pipeline.type)
              assertThat(it.executionId).isEqualTo(pipeline.id)
              assertThat(it.stage.id).isEqualTo(message.stageId)
            }
          )
        }
      }
    }

    given("the stage has several linear tasks") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          type = multiTaskStage.type
        }
      }
      val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages.first().id)

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
      }

      on("receiving a message") {
        subject.handle(message)
      }

      afterGroup(::resetMocks)

      it("attaches tasks to the stage") {
        verify(repository).storeStage(
          check {
            assertThat(it.tasks.size).isEqualTo(3)
            it.tasks[0].apply {
              assertThat(id).isEqualTo("1")
              assertThat(name).isEqualTo("dummy1")
              assertThat(implementingClass).isEqualTo(DummyTask::class.java.name)
              assertThat(isStageStart).isEqualTo(true)
              assertThat(isStageEnd).isEqualTo(false)
            }
            it.tasks[1].apply {
              assertThat(id).isEqualTo("2")
              assertThat(name).isEqualTo("dummy2")
              assertThat(implementingClass).isEqualTo(DummyTask::class.java.name)
              assertThat(isStageStart).isEqualTo(false)
              assertThat(isStageEnd).isEqualTo(false)
            }
            it.tasks[2].apply {
              assertThat(id).isEqualTo("3")
              assertThat(name).isEqualTo("dummy3")
              assertThat(implementingClass).isEqualTo(DummyTask::class.java.name)
              assertThat(isStageStart).isEqualTo(false)
              assertThat(isStageEnd).isEqualTo(true)
            }
          }
        )
      }

      it("starts the first task") {
        verify(queue).push(
          StartTask(
            message.executionType,
            message.executionId,
            "foo",
            message.stageId,
            "1"
          )
        )
      }
    }

    given("the stage has synthetic stages") {
      context("before the main stage") {
        val pipeline = pipeline {
          application = "foo"
          stage {
            type = stageWithSyntheticBefore.type
          }
        }
        val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages.first().id)

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        on("receiving a message") {
          subject.handle(message)
        }

        afterGroup(::resetMocks)

        it("attaches the synthetic stage to the pipeline") {
          verify(repository, times(2)).addStage(
            check {
              assertThat(it.parentStageId).isEqualTo(message.stageId)
              assertThat(it.syntheticStageOwner).isEqualTo(STAGE_BEFORE)
            }
          )
        }

        it("raises an event to indicate the synthetic stage is starting") {
          verify(queue).push(
            StartStage(
              message.executionType,
              message.executionId,
              "foo",
              pipeline.stages.first().id
            )
          )
        }
      }

      context("after the main stage") {
        val pipeline = pipeline {
          application = "foo"
          stage {
            type = stageWithSyntheticAfter.type
          }
        }
        val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages.first().id)

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          subject.handle(message)
        }

        it("defers planning the after stages") {
          verify(repository, never()).addStage(any())
        }

        it("raises an event to indicate the first task is starting") {
          verify(queue).push(
            StartTask(
              message.executionType,
              message.executionId,
              "foo",
              message.stageId,
              "1"
            )
          )
        }
      }
    }

    given("the stage has other upstream stages") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          refId = "1"
          type = singleTaskStage.type
        }
        stage {
          refId = "2"
          type = singleTaskStage.type
        }
        stage {
          refId = "3"
          requisiteStageRefIds = setOf("1", "2")
          type = singleTaskStage.type
        }
      }
      val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stageByRef("3").id)

      and("at least one is incomplete") {
        beforeGroup {
          pipeline.stageByRef("1").status = SUCCEEDED
          pipeline.stageByRef("2").status = RUNNING
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          subject.handle(message)
        }

        it("doesn't build its tasks") {
          assertThat(pipeline.stageByRef("3").tasks).isEmpty()
        }

        it("waits for the other upstream stage to complete") {
          verify(queue, never()).push(isA<StartTask>())
        }

        it("does not publish an event") {
          verifyNoMoreInteractions(publisher)
        }

        it("re-queues the message with a delay") {
          verify(queue).push(message, retryDelay)
        }
      }

      and("they are all complete") {
        beforeGroup {
          pipeline.stageByRef("1").status = SUCCEEDED
          pipeline.stageByRef("2").status = SUCCEEDED
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          subject.handle(message)
        }

        it("starts its first task") {
          verify(queue).push(isA<StartTask>())
        }

        it("publishes an event") {
          verify(publisher).publishEvent(isA<StageStarted>())
        }
      }

      and("one of them failed") {
        beforeGroup {
          pipeline.stageByRef("1").status = SUCCEEDED
          pipeline.stageByRef("2").status = TERMINAL
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving $message") {
          subject.handle(message)
        }

        it("publishes no events") {
          verifyNoMoreInteractions(publisher)
        }

        it("completes the execution") {
          verify(queue).push(CompleteExecution(message))
          verifyNoMoreInteractions(queue)
        }
      }

      and("completion of another has already started this stage") {
        beforeGroup {
          pipeline.stageByRef("1").status = SUCCEEDED
          pipeline.stageByRef("2").status = SUCCEEDED
          pipeline.stageByRef("3").status = RUNNING
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          subject.handle(message)
        }

        it("does not queue any messages") {
          verifyNoMoreInteractions(queue)
        }

        it("does not publish any events") {
          verifyNoMoreInteractions(publisher)
        }
      }
    }

    given("the stage has multiple layers of upstream stages") {
      val pipeline = complexPipeline
      val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stageByRef("Final").id)
      fun withTimeout(timeoutMs: Long, block: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit(block)

        try {
          future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
          future.cancel(true) // Force interruption
          throw RuntimeException("Task timed out!")
        } finally {
          executor.shutdownNow()
        }
      }

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      it("handles a message in a timely manner") {
        withTimeout(5000) {
          subject.handle(message)
          verify(queue).push(eq(message), any())
        }
      }
    }

    given("the stage has an execution window") {
      and("synthetic before stages") {
        val pipeline = pipeline {
          application = "foo"
          stage {
            refId = "1"
            type = stageWithSyntheticBefore.type
            context["restrictExecutionDuringTimeWindow"] = true
          }
        }
        val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages.first().id)

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          subject.handle(message)
        }

        it("injects a 'wait for execution window' stage before any other synthetic stages") {
          argumentCaptor<StageExecution>().apply {
            verify(repository, times(3)).addStage(capture())
            assertSoftly {
              assertThat(firstValue.type).isEqualTo(RestrictExecutionDuringTimeWindow.TYPE)
              assertThat(firstValue.parentStageId).isEqualTo(message.stageId)
              assertThat(firstValue.syntheticStageOwner).isEqualTo(STAGE_BEFORE)
              assertThat(secondValue.requisiteStageRefIds).isEqualTo(setOf(firstValue.refId))
            }
          }
        }

        it("starts the 'wait for execution window' stage") {
          verify(queue).push(
            check<StartStage> {
              assertThat(it.stageId).isEqualTo(pipeline.stages.find { it.type == RestrictExecutionDuringTimeWindow.TYPE }!!.id)
            }
          )
          verifyNoMoreInteractions(queue)
        }
      }

      and("the stage has a stage type alias") {
        val pipeline = pipeline {
          application = "foo"
          stage {
            refId = "1"
            type = "bar"
            context["restrictExecutionDuringTimeWindow"] = true
            context["stageTimeoutMs"] = "3"
            context["anotherContext"] = "foo2"
            context["alias"] = webhookStage.type
          }
        }
        val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages.first().id)

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          subject.handle(message)
        }

        it("copies parent's context to RestrictExecutionDuringTimeWindow context except some") {
          argumentCaptor<StageExecution>().apply {
            verify(repository, times(1)).addStage(capture())
            assertSoftly {
              assertThat(firstValue.type).isEqualTo(RestrictExecutionDuringTimeWindow.TYPE)
              assertThat(firstValue.parentStageId).isEqualTo(message.stageId)
              assertThat(firstValue.syntheticStageOwner).isEqualTo(STAGE_BEFORE)
              assertThat(firstValue.context.size).isEqualTo(1)
              assertThat(firstValue.context["anotherContext"]).isEqualTo("foo2")
            }
          }
        }
      }

      and("parallel stages") {
        val pipeline = pipeline {
          application = "foo"
          stage {
            refId = "1"
            type = stageWithParallelBranches.type
            context["restrictExecutionDuringTimeWindow"] = true
          }
        }
        val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages.first().id)

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          subject.handle(message)
        }

        it("injects a 'wait for execution window' stage before any other synthetic stages") {
          argumentCaptor<StageExecution>().apply {
            verify(repository, times(4)).addStage(capture())
            assertSoftly {
              assertThat(firstValue.type)
                .isEqualTo(RestrictExecutionDuringTimeWindow.TYPE)
              assertThat(firstValue.parentStageId).isEqualTo(message.stageId)
              assertThat(firstValue.syntheticStageOwner).isEqualTo(STAGE_BEFORE)
              allValues[1..3].forEach {
                assertThat(it.requisiteStageRefIds)
                  .isEqualTo(setOf(firstValue.refId))
              }
              assertThat(allValues[1..3].map { it.type })
                .allMatch { it == singleTaskStage.type }
            }
          }
        }

        it("starts the 'wait for execution window' stage") {
          verify(queue).push(
            check<StartStage> {
              assertThat(it.stageId).isEqualTo(pipeline.stages.find { it.type == RestrictExecutionDuringTimeWindow.TYPE }!!.id)
            }
          )
          verifyNoMoreInteractions(queue)
        }
      }
    }

    given("the stage has a stage type alias") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          type = "bar"
          context["alias"] = webhookStage.type
        }
      }
      val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages.first().id)

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("starts the stage") {
        verify(repository).storeStage(
          check {
            assertThat(it.type).isEqualTo("bar")
            assertThat(it.status).isEqualTo(RUNNING)
            assertThat(it.startTime).isEqualTo(clock.millis())
          }
        )
      }

      it("attaches a task to the stage") {
        verify(repository).storeStage(
          check {
            assertThat(it.tasks.size).isEqualTo(1)
            it.tasks.first().apply {
              assertThat(id).isEqualTo("1")
              assertThat(name).isEqualTo("createWebhook")
              assertThat(implementingClass).isEqualTo(DummyTask::class.java.name)
              assertThat(isStageStart).isEqualTo(true)
              assertThat(isStageEnd).isEqualTo(true)
            }
          }
        )
      }
    }

    given("the stage has a start time after ttl") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          refId = "bar"
          type = singleTaskStage.type
          startTimeExpiry = clock.instant().minusSeconds(30).toEpochMilli()
        }
      }
      val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages.first().id)

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("cancels the stage") {
        verify(queue).push(
          SkipStage(
            pipeline.stageByRef("bar")
          )
        )
      }
    }

    given("an exception is thrown planning the stage") {
      val pipeline = pipeline {
        application = "covfefe"
        stage {
          refId = "1"
          type = failPlanningStage.type
        }
      }
      val message = StartStage(pipeline.stageByRef("1"))

      and("it is not recoverable") {
        val exceptionDetails = ExceptionHandler.Response(
          RuntimeException::class.qualifiedName,
          "o noes",
          ExceptionHandler.responseDetails("o noes"),
          false
        )

        and("the pipeline should fail") {
          beforeGroup {
            whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
            whenever(exceptionHandler.handles(any())) doReturn true
            whenever(exceptionHandler.handle(anyOrNull(), any())) doReturn exceptionDetails
          }

          afterGroup(::resetMocks)

          on("receiving $message") {
            subject.handle(message)
          }

          it("completes the stage") {
            verify(queue).push(isA<CompleteStage>())
          }

          it("attaches the exception to the stage context") {
            verify(repository).storeStage(
              check {
                assertThat(it.context["exception"]).isEqualTo(exceptionDetails)
              }
            )
          }

          it("updates the stage with a non-default start time") {
            verify(repository).storeStage(
              check {
                assertThat(it.startTime).isPositive()
              }
            )
          }
        }

        and("only the branch should fail") {
          beforeGroup {
            pipeline.stageByRef("1").apply {
              context["failPipeline"] = false
              context["continuePipeline"] = false
              context["beforeStagePlanningFailed"] = null
            }

            whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
            whenever(exceptionHandler.handles(any())) doReturn true
            whenever(exceptionHandler.handle(anyOrNull(), any())) doReturn exceptionDetails
          }

          afterGroup(::resetMocks)

          on("receiving $message") {
            subject.handle(message)
          }

          it("completes the stage") {
            verify(queue).push(isA<CompleteStage>())
          }

          it("attaches the exception to the stage context") {
            verify(repository).storeStage(
              check {
                assertThat(it.context["exception"]).isEqualTo(exceptionDetails)
              }
            )
          }

          it("attaches flag to the stage context to indicate that before stage planning failed") {
            verify(repository).storeStage(
              check {
                assertThat(it.context["beforeStagePlanningFailed"]).isEqualTo(true)
              }
            )
          }

          it("updates the stage with a non-default start time") {
            verify(repository).storeStage(
              check {
                assertThat(it.startTime).isPositive()
              }
            )
          }
        }

        and("the branch should be allowed to continue") {
          beforeGroup {
            pipeline.stageByRef("1").apply {
              context["failPipeline"] = false
              context["continuePipeline"] = true
              context["beforeStagePlanningFailed"] = null
            }

            whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
            whenever(exceptionHandler.handles(any())) doReturn true
            whenever(exceptionHandler.handle(anyOrNull(), any())) doReturn exceptionDetails
          }

          afterGroup(::resetMocks)

          on("receiving $message") {
            subject.handle(message)
          }

          it("completes the stage") {
            verify(queue).push(isA<CompleteStage>())
          }

          it("attaches the exception to the stage context") {
            verify(repository).storeStage(
              check {
                assertThat(it.context["exception"]).isEqualTo(exceptionDetails)
              }
            )
          }

          it("attaches flag to the stage context to indicate that before stage planning failed") {
            verify(repository).storeStage(
              check {
                assertThat(it.context["beforeStagePlanningFailed"]).isEqualTo(true)
              }
            )
          }

          it("updates the stage with a non-default start time") {
            verify(repository).storeStage(
              check {
                assertThat(it.startTime).isPositive()
              }
            )
          }
        }
      }

      and("it is recoverable") {
        val exceptionDetails = ExceptionHandler.Response(
          RuntimeException::class.qualifiedName,
          "o noes",
          ExceptionHandler.responseDetails("o noes"),
          true
        )

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
          whenever(exceptionHandler.handles(any())) doReturn true
          whenever(exceptionHandler.handle(anyOrNull(), any())) doReturn exceptionDetails
        }

        afterGroup(::resetMocks)

        action("the handler receives a message") {
          subject.handle(message)
        }

        it("re-runs the task") {
          verify(queue).push(message, retryDelay)
        }
      }
    }

    given("the stage has additional metric tags") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          type = singleTaskStage.type
          additionalMetricTags = mapOf("tag1" to "value1", "tag2" to "value2")
        }
      }
      val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages.first().id)

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("updates the stage status") {
        verify(repository).storeStage(
          check {
            assertThat(it.status).isEqualTo(RUNNING)
            assertThat(it.startTime).isEqualTo(clock.millis())
          }
        )
      }

      it("attaches tasks to the stage") {
        verify(repository).storeStage(
          check {
            assertThat(it.tasks.size).isEqualTo(1)
            it.tasks.first().apply {
              assertThat(id).isEqualTo("1")
              assertThat(name).isEqualTo("dummy")
              assertThat(implementingClass).isEqualTo(DummyTask::class.java.name)
              assertThat(isStageStart).isEqualTo(true)
              assertThat(isStageEnd).isEqualTo(true)
            }
          }
        )
      }

      it("starts the first task") {
        verify(queue).push(StartTask(message, "1"))
      }

      it("publishes an event") {
        verify(publisher).publishEvent(
          check<StageStarted> {
            assertThat(it.executionType).isEqualTo(pipeline.type)
            assertThat(it.executionId).isEqualTo(pipeline.id)
            assertThat(it.stage.id).isEqualTo(message.stageId)
          }
        )
      }

      it("tracks result with stage tags") {
        val nameCaptor = argumentCaptor<String>()
        val tagsCaptor = argumentCaptor<Tags>()
        verify(registry, atLeastOnce()).counter(nameCaptor.capture(), tagsCaptor.capture())
        assertThat(nameCaptor.firstValue).isEqualTo("stage.invocations")
        val tags = tagsCaptor.firstValue
        assertThat(tags.any { t -> t.key == "tag1" && t.value == "value1" }).isTrue
        assertThat(tags.any { t -> t.key == "tag2" && t.value == "value2" }).isTrue
      }
    }
  }

  describe("running a branching stage") {
    context("when the stage starts") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          refId = "1"
          name = "parallel"
          type = stageWithParallelBranches.type
        }
      }
      val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stageByRef("1").id)

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, pipeline.id)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("builds tasks for the main branch") {
        val stage = pipeline.stageById(message.stageId)
        assertThat(stage.tasks.map(TaskExecution::getName)).isEqualTo(listOf("post-branch"))
      }

      it("builds synthetic stages for each parallel branch") {
        assertThat(pipeline.stages.size).isEqualTo(4)
        assertThat(pipeline.stages.map { it.type })
          .isEqualTo(listOf(singleTaskStage.type, singleTaskStage.type, singleTaskStage.type, stageWithParallelBranches.type))
      }

      it("builds stages that will run in parallel") {
        assertThat(pipeline.stages.flatMap { it.requisiteStageRefIds })
          .isEmpty()
        // TODO: contexts, etc.
      }

      it("renames each parallel branch") {
        val stage = pipeline.stageByRef("1")
        assertThat(pipeline.stages.filter { it.parentStageId == stage.id }.map { it.name }).isEqualTo(listOf("run in us-east-1", "run in us-west-2", "run in eu-west-1"))
      }

      it("runs the parallel stages") {
        verify(queue, times(3)).push(
          check<StartStage> {
            assertThat(pipeline.stageById(it.stageId).parentStageId).isEqualTo(message.stageId)
          }
        )
      }
    }

    context("when one branch starts") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          refId = "1"
          name = "parallel"
          type = stageWithParallelBranches.type
          stageWithParallelBranches.buildBeforeStages(this)
          stageWithParallelBranches.buildTasks(this, NoOpTaskImplementationResolver())
        }
      }
      val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stages[0].id)

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, pipeline.id)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("builds tasks for the branch") {
        val stage = pipeline.stageById(message.stageId)
        assertThat(stage.tasks).isNotEmpty
        assertThat(stage.tasks.map(TaskExecution::getName)).isEqualTo(listOf("dummy"))
      }

      it("does not build more synthetic stages") {
        val stage = pipeline.stageById(message.stageId)
        assertThat(pipeline.stages.mapNotNull(StageExecution::getParentStageId))
          .doesNotContain(stage.id)
      }
    }
  }

  describe("running a rolling push stage") {
    val pipeline = pipeline {
      application = "foo"
      stage {
        refId = "1"
        type = rollingPushStage.type
      }
    }

    context("when the stage starts") {
      val message = StartStage(pipeline.type, pipeline.id, "foo", pipeline.stageByRef("1").id)

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, pipeline.id)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("builds tasks for the main branch") {
        pipeline.stageById(message.stageId).let { stage ->
          assertThat(stage.tasks.size).isEqualTo(5)
          assertThat(stage.tasks[0].isLoopStart).isEqualTo(false)
          assertThat(stage.tasks[1].isLoopStart).isEqualTo(true)
          assertThat(stage.tasks[2].isLoopStart).isEqualTo(false)
          assertThat(stage.tasks[3].isLoopStart).isEqualTo(false)
          assertThat(stage.tasks[4].isLoopStart).isEqualTo(false)
          assertThat(stage.tasks[0].isLoopEnd).isEqualTo(false)
          assertThat(stage.tasks[1].isLoopEnd).isEqualTo(false)
          assertThat(stage.tasks[2].isLoopEnd).isEqualTo(false)
          assertThat(stage.tasks[3].isLoopEnd).isEqualTo(true)
          assertThat(stage.tasks[4].isLoopEnd).isEqualTo(false)
        }
      }

      it("runs the parallel stages") {
        verify(queue).push(
          check<StartTask> {
            assertThat(it.taskId).isEqualTo("1")
          }
        )
      }
    }
  }

  describe("running an optional stage") {
    given("the stage should be run") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          refId = "1"
          type = stageWithSyntheticBefore.type
          context["stageEnabled"] = mapOf(
            "type" to "expression",
            "expression" to "true"
          )
        }
      }
      val message = StartStage(pipeline.stages.first())

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, pipeline.id)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("proceeds with the first synthetic stage as normal") {
        verify(queue).push(any<StartStage>())
      }
    }

    given("the stage should be skipped") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          refId = "1"
          type = stageWithSyntheticBefore.type
          context["stageEnabled"] = mapOf(
            "type" to "expression",
            "expression" to "false"
          )
        }
      }
      val message = StartStage(pipeline.stages.first())

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, pipeline.id)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("skips the stage") {
        verify(queue).push(isA<SkipStage>())
      }

      it("doesn't build any tasks") {
        assertThat(pipeline.stageById(message.stageId).tasks).isEmpty()
      }

      it("doesn't build any synthetic stages") {
        assertThat(pipeline.stages.filter { it.parentStageId == message.stageId })
          .isEmpty()
      }
    }

    given("the stage is optional and the execution has a user") {
      val pipeline = pipeline {
        application = "foo"
        authentication = PipelineExecution.AuthenticationDetails("some-user", "some-account")
        stage {
          refId = "1"
          type = stageWithSyntheticBefore.type
          context["stageEnabled"] = mapOf(
            "type" to "expression",
            "expression" to "false"
          )
        }
      }
      val message = StartStage(pipeline.stages.first())

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, pipeline.id)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("evaluates the skip check as the execution's user") {
        assertThat(usersSeenDuringExpressionEvaluation).isNotEmpty
        assertThat(usersSeenDuringExpressionEvaluation).containsOnly("some-user")
      }

      it("skips the stage") {
        verify(queue).push(isA<SkipStage>())
      }
    }

    given("the stage is optional and the execution has no user") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          refId = "1"
          type = stageWithSyntheticBefore.type
          context["stageEnabled"] = mapOf(
            "type" to "expression",
            "expression" to "false"
          )
        }
      }
      val message = StartStage(pipeline.stages.first())

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, pipeline.id)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("evaluates the skip check without a user") {
        assertThat(usersSeenDuringExpressionEvaluation).isNotEmpty
        assertThat(usersSeenDuringExpressionEvaluation.first()).isNull()
      }

      it("skips the stage") {
        verify(queue).push(isA<SkipStage>())
      }
    }

    given("the stage is optional but should run, and the queue handler set MDC") {
      val pipeline = pipeline {
        application = "foo"
        authentication = PipelineExecution.AuthenticationDetails("some-user", "some-account")
        stage {
          refId = "1"
          type = stageWithSyntheticBefore.type
          context["stageEnabled"] = mapOf(
            "type" to "expression",
            "expression" to "true"
          )
        }
      }
      val message = StartStage(pipeline.stages.first())
      val executionId = "${pipeline.id}:${message.stageId}"

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, pipeline.id)) doReturn pipeline
      }

      afterGroup {
        MDC.clear()
        resetMocks()
      }

      on("receiving a message") {
        MDC.put(Header.EXECUTION_ID.header, executionId)
        MDC.put(Header.APPLICATION.header, "foo")
        subject.handle(message)
      }

      it("does not skip the stage") {
        verify(queue, never()).push(isA<SkipStage>())
      }

      it("still has the execution id in MDC when the stage is planned") {
        assertThat(executionIdsSeenDuringExpressionEvaluation.last()).isEqualTo(executionId)
      }
    }

    given("the stage's optionality is a nested condition") {
      val pipeline = pipeline {
        application = "foo"
        stage {
          refId = "1"
          name = "Preceding"
          status = FAILED_CONTINUE
        }
        stage {
          refId = "2"
          type = stageWithSyntheticBefore.type
          context["stageEnabled"] = mapOf(
            "type" to "expression",
            "expression" to "execution.stages.?[name == 'Preceding'][0]['status'].toString() != \"SUCCEEDED\""
          )
        }
      }
      val message = StartStage(pipeline.stageByRef("2"))

      and("the stage should be run") {
        beforeGroup {
          whenever(repository.retrieve(PIPELINE, pipeline.id)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving $message") {
          subject.handle(message)
        }

        it("proceeds with the first synthetic stage as normal") {
          verify(queue).push(any<StartStage>())
        }
      }

      and("the stage should be skipped") {
        val pipeline = pipeline {
          application = "foo"
          stage {
            refId = "1"
            name = "Preceding"
            status = SUCCEEDED
          }
          stage {
            refId = "2"
            type = stageWithSyntheticBefore.type
            context["stageEnabled"] = mapOf(
              "type" to "expression",
              "expression" to "execution.stages.?[name == 'Preceding'][0]['status'].toString() != \"SUCCEEDED\""
            )
          }
        }
        val message = StartStage(pipeline.stageByRef("2"))

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, pipeline.id)) doReturn pipeline
        }

        afterGroup(::resetMocks)

        on("receiving $message") {
          subject.handle(message)
        }

        it("skips the stage") {
          verify(queue).push(isA<SkipStage>())
        }
      }
    }
  }

  describe("invalid commands") {

    val message = StartStage(PIPELINE, "1", "foo", "1")

    given("no such execution") {
      beforeGroup {
        whenever(repository.retrieve(PIPELINE, message.executionId)) doThrow ExecutionNotFoundException("No Pipeline found for ${message.executionId}")
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("emits an error event") {
        verify(queue).push(isA<InvalidExecutionId>())
      }
    }

    given("no such stage") {
      val pipeline = pipeline {
        id = message.executionId
        application = "foo"
      }

      beforeGroup {
        whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
      }

      afterGroup(::resetMocks)

      on("receiving a message") {
        subject.handle(message)
      }

      it("emits an error event") {
        verify(queue).push(isA<InvalidStageId>())
      }
    }
  }

  describe("handling transient Redis exceptions") {
    given("a JedisConnectionException is thrown during stage.start()") {
      val pipeline = pipeline {
        application = "test"
        stage {
          refId = "1"
          type = singleTaskStage.type
        }
      }
      val message = StartStage(pipeline.stageByRef("1"))

      and("the exception handler marks it as retryable") {
        val retryableResponse = ExceptionHandler.Response(
          "JedisConnectionException",
          "dummy",
          ExceptionHandler.responseDetails("Transient Redis Failure"),
          true
        )

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
          whenever(exceptionHandler.handles(any())) doReturn true
          whenever(exceptionHandler.handle(anyOrNull(), any())) doReturn retryableResponse
          whenever(queue.push(isA<StartTask>())) doThrow JedisConnectionException("Read timed out")
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          subject.handle(message)
        }

        it("retries via queue push with delay instead of completing the stage") {
          verify(queue).push(eq(message), eq(retryDelay))
        }

        it("does not push CompleteStage") {
          verify(queue, never()).push(isA<CompleteStage>())
        }

        it("resets stage status to NOT_STARTED") {
          assertThat(pipeline.stageByRef("1").status).isEqualTo(NOT_STARTED)
        }

        it("does not mark the stage as permanently failed") {
          assertThat(pipeline.stageByRef("1").context["beforeStagePlanningFailed"]).isNull()
        }
      }
    }

    given("a JedisConnectionException is thrown in the outer catch block") {
      val pipeline = pipeline {
        application = "test"
        stage {
          refId = "1"
          type = singleTaskStage.type
        }
      }
      val message = StartStage(pipeline.stageByRef("1"))

      and("both the initial push and the retry push fail with JedisConnectionException") {
        val retryableResponse = ExceptionHandler.Response(
          "JedisConnectionException",
          "dummy",
          ExceptionHandler.responseDetails("Transient Redis Failure"),
          true
        )

        var thrownException: Exception? = null

        beforeGroup {
          whenever(repository.retrieve(PIPELINE, message.executionId)) doReturn pipeline
          whenever(exceptionHandler.handles(any())) doReturn true
          whenever(exceptionHandler.handle(anyOrNull(), any())) doReturn retryableResponse
          whenever(queue.push(isA<StartTask>())) doThrow JedisConnectionException("Read timed out")
          whenever(queue.push(any(), any<Duration>())) doThrow JedisConnectionException("Read timed out")
        }

        afterGroup(::resetMocks)

        on("receiving a message") {
          try {
            subject.handle(message)
          } catch (e: Exception) {
            thrownException = e
          }
        }

        it("rethrows the exception so the message is not acked") {
          assertThat(thrownException).isInstanceOf(JedisConnectionException::class.java)
        }

        it("resets stage status to NOT_STARTED") {
          assertThat(pipeline.stageByRef("1").status).isEqualTo(NOT_STARTED)
        }

        it("does not push CompleteStage") {
          verify(queue, never()).push(isA<CompleteStage>())
        }

        it("does not bake permanent failure into stage context") {
          assertThat(pipeline.stageByRef("1").context["beforeStagePlanningFailed"]).isNull()
          assertThat(pipeline.stageByRef("1").context["exception"]).isNull()
        }
      }
    }
  }
})
