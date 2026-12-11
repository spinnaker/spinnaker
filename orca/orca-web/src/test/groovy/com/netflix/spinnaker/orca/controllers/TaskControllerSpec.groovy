/*
 * Copyright 2014 Netflix, Inc.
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

package com.netflix.spinnaker.orca.controllers

import com.fasterxml.jackson.databind.ObjectMapper
import com.google.common.collect.Collections2
import com.netflix.spinnaker.config.TaskControllerConfigurationProperties
import com.netflix.spinnaker.kork.artifacts.model.Artifact
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerHttpException
import com.netflix.spinnaker.orca.api.pipeline.graph.StageDefinitionBuilder
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType
import com.netflix.spinnaker.orca.front50.Front50Service
import com.netflix.spinnaker.orca.jackson.OrcaObjectMapper
import com.netflix.spinnaker.orca.pipeline.CompoundExecutionOperator
import com.netflix.spinnaker.orca.pipeline.ExecutionRunner
import com.netflix.spinnaker.orca.pipeline.StageDefinitionBuilderFactory
import com.netflix.spinnaker.orca.pipeline.model.*
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionNotFoundException
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.pipeline.util.ContextParameterProcessor
import com.netflix.spinnaker.orca.security.AllowedAccountsResolver
import com.netflix.spinnaker.orca.util.ExpressionUtils
import groovy.json.JsonSlurper
import jakarta.servlet.ServletException
import okhttp3.ResponseBody
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import retrofit2.Retrofit
import retrofit2.converter.jackson.JacksonConverterFactory
import retrofit2.mock.Calls
import spock.lang.Specification
import spock.lang.Unroll
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.reactivex.rxjava3.core.Observable

import java.time.Clock
import java.time.Instant

import static com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.ORCHESTRATION
import static com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository.ExecutionComparator.*
import static com.netflix.spinnaker.orca.test.model.ExecutionBuilder.*
import static java.time.ZoneOffset.UTC
import static java.time.temporal.ChronoUnit.DAYS
import static java.time.temporal.ChronoUnit.HOURS
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

class TaskControllerSpec extends Specification {

  MockMvc mockMvc
  def executionRepository = Mock(ExecutionRepository)
  def front50Service = Mock(Front50Service)
  def executionRunner = Mock(ExecutionRunner)
  def executionOperator = Mock(CompoundExecutionOperator)
  def mapper = OrcaObjectMapper.getInstance()
  def registry = new SimpleMeterRegistry()

  def clock = Clock.fixed(Instant.now(), UTC)
  def taskControllerConfigurationProperties = new TaskControllerConfigurationProperties()

  int daysOfExecutionHistory = taskControllerConfigurationProperties.getDaysOfExecutionHistory()
  ObjectMapper objectMapper = OrcaObjectMapper.newInstance()

  void setup() {
    mockMvc = MockMvcBuilders.standaloneSetup(
      new TaskController(
        front50Service,
        executionRepository,
        executionRunner,
        executionOperator,
        List.of(Mock(StageDefinitionBuilder)),
        new ContextParameterProcessor(),
        Mock(ExpressionUtils),
        mapper,
        registry,
        Mock(StageDefinitionBuilderFactory),
        taskControllerConfigurationProperties,
        Mock(AllowedAccountsResolver)
      )
    ).build()
  }

  void '/tasks returns a list of active tasks'() {
    when:
    mockMvc.perform(get('/tasks')).andReturn().response

    then:
    1 * executionRepository.retrieve(ORCHESTRATION) >> {
      return Observable.empty()
    }
    0 * executionRepository._
  }

  void 'should cancel a list of tasks by id'() {
    given:
    def orc1 = Stub(PipelineExecutionImpl)
    def orc2 = Stub(PipelineExecutionImpl)
    when:
    def response = mockMvc.perform(
      put('/tasks/cancel').contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(["id1", "id2"]))
    )

    then:
    response.andExpect(status().isAccepted())
    1 * executionOperator.cancel(ORCHESTRATION, 'id1')
    1 * executionOperator.cancel(ORCHESTRATION, 'id2')
    0 * _
  }

  void 'step names are properly translated'() {
    when:
    def response = mockMvc.perform(get('/tasks')).andReturn().response

    then:
    1 * executionRepository.retrieve(ORCHESTRATION) >> Observable.fromIterable([orchestration {
      id = "1"
      application = "covfefe"
      stage {
        type = "test"
        tasks = [new TaskExecutionImpl(id:'1', name: 'jobOne', startTime: 1L, endTime: 2L, implementingClass: 'Class' ),
                 new TaskExecutionImpl(id:'2', name: 'jobTwo', startTime: 1L, endTime: 2L, implementingClass: 'Class' )]
      }
    }])
    0 * executionRepository._

    response.status == 200
    with(new JsonSlurper().parseText(response.contentAsString).first()) {
      steps.name == ['jobOne', 'jobTwo']
    }
  }

  void 'stage contexts are included for orchestrated tasks'() {
    setup:
    def orchestration = orchestration {
      id = "1"
      application = "covfefe"
      stages << new StageExecutionImpl(delegate, "OrchestratedType")
      stages.first().context = [customOutput: "variable"]
    }

    when:
    def response = mockMvc.perform(get('/tasks/1')).andReturn().response

    then:
    1 * executionRepository.retrieve(orchestration.type, orchestration.id) >> orchestration
    0 * executionRepository._

    new JsonSlurper().parseText(response.contentAsString).variables == [
      [key: "customOutput", value: "variable"]
    ]
  }

  @Unroll
  void 'duplicate empty keys are not saved into the list of variables'() {
    setup:
    def variables = [
      mystringkey: "",
      mystringkey2: "mystringval",
      mymapkey: [:],
      mymapkey2: [
        childkey:"childVal"
      ],
      mylistkey: [],
      mylistkey2: ["why", "oh", "why"]
    ]

    when:
    def entry = [(thekey): value].entrySet().first()
    def result = TaskController.shouldReplace(entry, variables)

    then:
    result == shouldReplace

    where:
    thekey            | value    | shouldReplace
    "mystringkey"     | "hi"     | true
    "mystringkey2"    | ""       | false
    "mymapkey"        | [k: "v"] | true
    "mymapkey2"       | [:]      | false
    "mylistkey"       | ["hi"]   | true
    "mylistkey2"      | ["hi"]   | true
    "mylistkey2"      | []       | false
    "mynewkey"        | [:]      | true
    "mynewkey"        | ["hi"]   | true
    "mynewkey"        | "hi"     | true

  }

  void '/tasks returns [] when there are no tasks'() {
    when:
    MockHttpServletResponse response = mockMvc.perform(get('/tasks')).andReturn().response

    then:
    1 * executionRepository.retrieve(ORCHESTRATION) >> Observable.fromIterable([])
    0 * executionRepository._
    response.status == 200
    response.contentAsString == '[]'
  }

  void '/applications/{application}/tasks filters tasks by application'() {
    when:
    def response = mockMvc.perform(get("/applications/$app/tasks")).andReturn().response

    then:
    1 * executionRepository.retrieveOrchestrationsForApplication(app, _, START_TIME_OR_ID) >> []
    0 * executionRepository._

    where:
    app = "test"
  }

  void '/applications/{application}/pipelines should only return pipelines from the past two weeks, newest first'() {
    given:
    def app = 'test'
    def pipelines = [
      [pipelineConfigId: "1", id: "old", application: app, startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli()],
      [pipelineConfigId: "1", id: "newer", application: app, startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).plus(2, HOURS).toEpochMilli()],
      [pipelineConfigId: "1", id: 'not-started', application: app],
      [pipelineConfigId: "1", id: 'also-not-started', application: app],

      /*
       * If a pipeline has no recent executions, the most recent N executions should be included
       */
      [pipelineConfigId: "2", id: 'older1', application: app, startTime: clock.instant().minus(daysOfExecutionHistory + 1, DAYS).minus(2, HOURS).toEpochMilli()],
      [pipelineConfigId: "2", id: 'older2', application: app, startTime: clock.instant().minus(daysOfExecutionHistory + 1, DAYS).minus(3, HOURS).toEpochMilli()],
      [pipelineConfigId: "2", id: 'older3', application: app, startTime: clock.instant().minus(daysOfExecutionHistory + 1, DAYS).minus(4, HOURS).toEpochMilli()]
    ]

    taskControllerConfigurationProperties.excludeExecutionsOfDisabledPipelines = excludeExecutionsOfDisabledPipelines

    def retrieveConfigIdOne = front50ConfigIds.any { it['id'] == "1" } ? 1 : 0
    def retrieveConfigIdTwo = front50ConfigIds.any { it['id'] == "2" } ? 1 : 0

    when:
    def response = mockMvc.perform(get("/applications/$app/pipelines")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    retrieveConfigIdOne * executionRepository.retrievePipelinesForPipelineConfigId("1", _) >> Observable.fromIterable(pipelines.findAll {
      it.pipelineConfigId == "1"
    }.collect { config ->
      pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
    })
    retrieveConfigIdTwo * executionRepository.retrievePipelinesForPipelineConfigId("2", _) >> Observable.fromIterable(pipelines.findAll {
      it.pipelineConfigId == "2"
    }.collect { config ->
      pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
    })
    0 * executionRepository._

    1 * front50Service.getPipelines(app, false, taskControllerConfigurationProperties.excludeExecutionsOfDisabledPipelines ? true : null, null, null) >> Calls.response(front50ConfigIds)
    1 * front50Service.getStrategies(app) >> Calls.response([])
    0 * front50Service._
    results.id == resultsIds

    where:
    excludeExecutionsOfDisabledPipelines  | front50ConfigIds        | resultsIds
    null                                  | [[id: "1"], [id: "2"]]  | ['not-started', 'also-not-started', 'older2', 'older1', 'newer']
    false                                 | [[id: "1"], [id: "2"]]  | ['not-started', 'also-not-started', 'older2', 'older1', 'newer']
    true                                  | [[id: "2"]]             | ['older2', 'older1']
  }

  void '/applications/{application}/pipelines includes strategy executions by default'() {
    given:
    def app = 'test'
    1 * front50Service.getPipelines(app, false, null, null, null) >> Calls.response([[id: "1"]])
    1 * front50Service.getStrategies(app) >> Calls.response([[id: "s1"]])
    1 * executionRepository.retrievePipelinesForPipelineConfigId("1", _) >> Observable.fromIterable([
      pipeline { id = "p-exec"; application = app; startTime = 1; pipelineConfigId = "1" }
    ])
    1 * executionRepository.retrievePipelinesForPipelineConfigId("s1", _) >> Observable.fromIterable([
      pipeline { id = "s-exec"; application = app; startTime = 2; pipelineConfigId = "s1" }
    ])
    executionRepository.retrievePipelineConfigIdsForApplication(app) >> List.of("1", "s1")

    when:
    def response = mockMvc.perform(get("/applications/$app/pipelines")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    results.id as Set == ['p-exec', 's-exec'] as Set
  }

  void '/applications/{application}/pipelines skips getStrategies when includeStrategyExecutions is false'() {
    given:
    def app = 'test'
    taskControllerConfigurationProperties.includeStrategyExecutions = false
    1 * front50Service.getPipelines(app, false, null, null, null) >> Calls.response([[id: "1"]])
    1 * executionRepository.retrievePipelinesForPipelineConfigId("1", _) >> Observable.fromIterable([
      pipeline { id = "p-exec"; application = app; startTime = 1; pipelineConfigId = "1" }
    ])
    executionRepository.retrievePipelineConfigIdsForApplication(app) >> List.of("1")

    when:
    def response = mockMvc.perform(get("/applications/$app/pipelines")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    0 * front50Service.getStrategies(_)
    0 * executionRepository.retrievePipelinesForPipelineConfigId("s1", _)
    results.id == ['p-exec']

    cleanup:
    taskControllerConfigurationProperties.includeStrategyExecutions = true
  }

  void '/applications/{application}/pipelines with includeDeletedPipelines unions in orca-known pipeline config ids beyond front50'() {
    given:
    def app = 'test'
    def pipelines = [
      [pipelineConfigId: "1", id: "still-exists", application: app, startTime: clock.instant().minus(1, HOURS).toEpochMilli()],
      [pipelineConfigId: "2", id: "from-deleted-pipeline", application: app, startTime: clock.instant().minus(1, HOURS).toEpochMilli()]
    ]

    when:
    def response = mockMvc.perform(get("/applications/$app/pipelines?includeDeletedPipelines=true")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * front50Service.getPipelines(app, false, null, null, null) >> Calls.response([[id: "1"]])
    1 * front50Service.getStrategies(app) >> Calls.response([])
    0 * front50Service._

    // pipeline config id "2" no longer exists in front50 (its pipeline was deleted) but orca still
    // has execution history for it, so it must be unioned in when includeDeletedPipelines=true.
    1 * executionRepository.retrievePipelineConfigIdsForApplication(app) >> ["1", "2"]

    1 * executionRepository.retrievePipelinesForPipelineConfigId("1", _) >> Observable.fromIterable(pipelines.findAll {
      it.pipelineConfigId == "1"
    }.collect { config ->
      pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
    })
    1 * executionRepository.retrievePipelinesForPipelineConfigId("2", _) >> Observable.fromIterable(pipelines.findAll {
      it.pipelineConfigId == "2"
    }.collect { config ->
      pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
    })
    0 * executionRepository._

    results.id as Set == ['still-exists', 'from-deleted-pipeline'] as Set
  }

  void '/applications/{application}/pipelines without includeDeletedPipelines does not query orca for extra pipeline config ids'() {
    given:
    def app = 'test'

    when:
    mockMvc.perform(get("/applications/$app/pipelines")).andReturn().response

    then:
    1 * front50Service.getPipelines(app, false, null, null, null) >> Calls.response([[id: "1"]])
    1 * front50Service.getStrategies(app) >> Calls.response([])
    0 * front50Service._

    1 * executionRepository.retrievePipelinesForPipelineConfigId("1", _) >> Observable.empty()
    0 * executionRepository.retrievePipelineConfigIdsForApplication(_)
    0 * executionRepository._
  }

  void '/applications/{application}/pipelines ignores includeDeletedPipelines when pipelineNameFilter is set'() {
    given:
    def app = 'test'

    when:
    mockMvc.perform(get("/applications/$app/pipelines?includeDeletedPipelines=true&pipelineNameFilter=pipeline1")).andReturn().response

    then:
    1 * front50Service.getPipelines(app, false, null, "pipeline1", null) >> Calls.response([[id: "1"]])
    1 * front50Service.getStrategies(app) >> Calls.response([])
    0 * front50Service._

    1 * executionRepository.retrievePipelinesForPipelineConfigId("1", _) >> Observable.empty()
    0 * executionRepository.retrievePipelineConfigIdsForApplication(_)
    0 * executionRepository._
  }

  void '/applications/{application}/evaluateExpressions precomputes values'() {
    when:
    def response = mockMvc.perform(
      get("/pipelines/1/evaluateExpression")
        .param("id", "1")
        .param("expression", '${parameters.param1}'))
      .andReturn().response
    Map results = new ObjectMapper().readValue(response.contentAsString, Map)

    then:
    1 * executionRepository.retrieve(ExecutionType.PIPELINE, "1") >> {
      pipeline {
        id = "1"
        application = "doesn't matter"
        startTime = 1
        pipelineConfigId = "1"
        trigger = new DefaultTrigger("manual", "id", "user", [param1: "param1Value"])
      }
    }
    0 * executionRepository._

    results == [
      result: "param1Value",
      detail: null
    ]
  }

  void '/pipelines should only return the latest pipelines for the provided config ids, newest first'() {
    given:
    def pipelines = [
      [pipelineConfigId: "1", id: "started-1", application: "covfefe", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(), id: 'old-1'],
      [pipelineConfigId: "1", id: "started-2", application: "covfefe", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).plus(2, HOURS).toEpochMilli(), id: 'newer-1'],
      [pipelineConfigId: "1", id: 'not-started-1', application: "covfefe"],
      [pipelineConfigId: "2", id: "started-3", application: "covfefe", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(), id: 'old-2'],
      [pipelineConfigId: "2", id: "started-4", application: "covfefe", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).plus(2, HOURS).toEpochMilli(), id: 'newer-2'],
      [pipelineConfigId: "2", id: 'not-started-2', application: "covfefe"],
      [pipelineConfigId: "3", id: "started-5", application: "covfefe", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(), id: 'old-3']
    ]

    when:
    def response = mockMvc.perform(get("/pipelines?pipelineConfigIds=1,2")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * executionRepository.retrievePipelinesForPipelineConfigId("1", _) >> Observable.fromIterable(pipelines.findAll {
      it.pipelineConfigId == "1"
    }.collect { config ->
      pipeline {
        id = config.id
        application = "covfefe"
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
    })
    1 * executionRepository.retrievePipelinesForPipelineConfigId("2", _) >> Observable.fromIterable(pipelines.findAll {
      it.pipelineConfigId == "2"
    }.collect { config ->
      pipeline {
        id = config.id
        application = "covfefe"
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
    })
    0 * executionRepository._

    results.id == ['newer-2', 'newer-1']
  }

  void '/pipelines with executionIds omits missing executions instead of failing with NPE'() {
    given:
    def existing = pipeline {
      id = 'found-1'
      application = 'covfefe'
    }

    when:
    def response = mockMvc.perform(get('/pipelines?executionIds=missing-1,found-1')).andReturn().response
    List results = objectMapper.readValue(response.contentAsString, List)

    then:
    1 * executionRepository.retrieve(ExecutionType.PIPELINE, 'missing-1', false) >> {
      throw new ExecutionNotFoundException('missing-1')
    }
    1 * executionRepository.retrieve(ExecutionType.PIPELINE, 'found-1', false) >> existing
    0 * executionRepository._

    response.status == 200
    results*.id == ['found-1']
  }

  void '/pipelines with executionIds returns empty list when all executions are missing'() {
    when:
    def response = mockMvc.perform(get('/pipelines?executionIds=missing-1,missing-2')).andReturn().response
    List results = objectMapper.readValue(response.contentAsString, List)

    then:
    1 * executionRepository.retrieve(ExecutionType.PIPELINE, 'missing-1', false) >> {
      throw new ExecutionNotFoundException('missing-1')
    }
    1 * executionRepository.retrieve(ExecutionType.PIPELINE, 'missing-2', false) >> {
      throw new ExecutionNotFoundException('missing-2')
    }
    0 * executionRepository._

    response.status == 200
    results == []
  }

  void 'should update existing stage context'() {
    given:
    def pipeline = PipelineExecutionImpl.newPipeline("covfefe")
    def pipelineStage = new StageExecutionImpl(pipeline, "test", [value: "1"])
    pipelineStage.id = "s1"
    pipeline.stages.add(pipelineStage)

    when:
    mockMvc.perform(patch("/pipelines/$pipeline.id/stages/s1").content(
      objectMapper.writeValueAsString([judgmentStatus: "stop"])
    ).contentType(MediaType.APPLICATION_JSON)).andReturn().response

    then:
    1 * executionOperator.updateStage(pipeline.type, pipeline.id, pipelineStage.id, _)
  }

  void '/applications/{application}/pipelines/search should return pipelines of all types if triggerTypes if not provided'() {
    given:
    def app = "covfefe"
    def pipelines = [
      [pipelineConfigId: "1", id: "test-1", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ],
      [pipelineConfigId: "1", id: "test-2", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new GitTrigger("c681a6af-1096-4727-ac9e-70d3b2460228", "github", "spinnaker", "no-match", "orca", "push")
      ],
      [pipelineConfigId: "1", id: "test-3", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new JenkinsTrigger("master", "job", 1, "test-property-file")
      ],
      [pipelineConfigId: "1", id: "test-4", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new ArtifactoryTrigger("libs-demo-local")
      ],
      [pipelineConfigId: "1", id: "test-5", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new NexusTrigger("libs-nexus-local")
      ]
    ]

    when:
    def response = mockMvc.perform(get("/applications/${app}/pipelines/search")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * front50Service.getPipelines(app, false) >> Calls.response([[id: "1"]])
    0 * front50Service._

    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1"], _, _, _ ) >> pipelines.findAll {
      it.pipelineConfigId == "1"
    }.collect { config ->
      PipelineExecutionImpl pipeline = pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
      pipeline.setTrigger(config.trigger)
      return pipeline
    }
    0 * executionRepository._

    results.id == ['test-1', 'test-2', 'test-3', 'test-4', 'test-5']
  }

  void '/applications/{application}/pipelines/search should only return pipelines of given types'() {
    given:
    def app = "covfefe"
    def pipelines = [
      [pipelineConfigId: "1", id: "test-1", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ],
      [pipelineConfigId: "1", id: "test-2", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(1, HOURS).toEpochMilli(),
       trigger: new GitTrigger("c681a6af-1096-4727-ac9e-70d3b2460228", "github", "spinnaker", "no-match", "orca", "push")
      ],
      [pipelineConfigId: "1", id: "test-3", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new GitTrigger("c681a6af-1096-4727-ac9e-70d3b2460228", "github", "spinnaker", "no-match", "orca", "push")
      ],
      [pipelineConfigId: "1", id: "test-4", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new JenkinsTrigger("master", "job", 1, "test-property-file")
      ],
      [pipelineConfigId: "1", id: "test-5", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new ArtifactoryTrigger("libs-demo-local")
      ],
      [pipelineConfigId: "1", id: "test-6", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new NexusTrigger("libs-nexus-local")
      ]
    ]

    when:
    def response = mockMvc.perform(get("/applications/${app}/pipelines/search?triggerTypes=docker,jenkins")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * front50Service.getPipelines(app, false) >> Calls.response([[id: "1"]])
    0 * front50Service._

    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1"], _, _, _) >> pipelines.findAll {
      it.pipelineConfigId == "1"
    }.collect { config ->
      PipelineExecutionImpl pipeline = pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
      pipeline.setTrigger(config.trigger)
      return pipeline
    }
    0 * executionRepository._

    results.id == ['test-1', 'test-4']
  }

  void '/applications/{application}/pipelines/search should only return pipelines with a given eventId'() {
    given:
    def app = "covfefe"
    def wrongEventId = "a"
    def eventId = "b"
    def pipelines = [
      [pipelineConfigId: "1", id: "test-1", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1"), eventId: wrongEventId
      ],
      [pipelineConfigId: "1", id: "test-2", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(1, HOURS).toEpochMilli(),
       trigger: new GitTrigger("c681a6af-1096-4727-ac9e-70d3b2460228", "github", "spinnaker", "no-match", "orca", "push"), eventId: eventId
      ],
      [pipelineConfigId: "1", id: "test-3", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new GitTrigger("c681a6af-1096-4727-ac9e-70d3b2460228", "github", "spinnaker", "no-match", "orca", "push"), eventId: wrongEventId
      ],
      [pipelineConfigId: "1", id: "test-4", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new JenkinsTrigger("master", "job", 1, "test-property-file"), eventId: eventId
      ],
      [pipelineConfigId: "1", id: "test-5", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new ArtifactoryTrigger("libs-demo-local"), eventId: wrongEventId
      ],
      [pipelineConfigId: "1", id: "test-6", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new NexusTrigger("libs-nexus-local"), eventId: wrongEventId
      ]
    ]

    when:
    def response = mockMvc.perform(get("/applications/${app}/pipelines/search?eventId=" + eventId)).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1"], _, _, _) >> pipelines.findAll {
      it.pipelineConfigId == "1"
    }.collect { config ->
      PipelineExecutionImpl pipeline = pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
      config.trigger.other.put("eventId", config.eventId)
      pipeline.setTrigger(config.trigger)
      return pipeline
    }
    0 * executionRepository._

    1 * front50Service.getPipelines(app, false) >> Calls.response([[id: "1"]])
    0 * front50Service._

    results.id == ['test-2', 'test-4']
  }

  void '/applications/{application}/pipelines/search should only return pipelines with a given application'() {
    given:
    def app1 = "app1"
    def pipelines = [
      [pipelineConfigId: "1", id: "test-1", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ],
      [pipelineConfigId: "1", id: "test-2", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new GitTrigger("c681a6af-1096-4727-ac9e-70d3b2460228", "github", "spinnaker", "no-match", "orca", "push")
      ],
      [pipelineConfigId: "2", id: "test-3", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new JenkinsTrigger("master", "job", 1, "test-property-file")
      ],
      [pipelineConfigId: "2", id: "test-4", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new JenkinsTrigger("master", "job", 1, "test-property-file")
      ]
    ]

    when:
    def response = mockMvc.perform(get("/applications/${app1}/pipelines/search")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1"], _, _, _) >> pipelines.findAll {
      it.pipelineConfigId == "1"
    }.collect { config ->
      PipelineExecutionImpl pipeline = pipeline {
        id = config.id
        application = app1
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
      pipeline.setTrigger(config.trigger)
      return pipeline
    }
    0 * executionRepository._

    1 * front50Service.getPipelines(app1, false) >> Calls.response([[id: "1"]])
    0 * front50Service._

    results.id == ['test-1', 'test-2']
  }

  void '/applications/{application}/pipelines/search when front50 returns no pipelines'() {
    given:
    def app = "covfefe"

    when:
    mockMvc.perform(get("/applications/${app}/pipelines/search")).andReturn().response

    then:
    1 * front50Service.getPipelines(app, false) >> Calls.response([])
    0 * front50Service._
    0 * executionRepository._
  }

  void '/applications/{application}/pipelines/search when front50 responds with 500'() {
    given:
    def app = "covfefe"
    SpinnakerHttpException front50Error = makeSpinnakerHttpException(500)

    when:
    mockMvc.perform(get("/applications/${app}/pipelines/search")).andReturn().response

    then:
    1 * front50Service.getPipelines(app, false) >> { throw front50Error }
    0 * front50Service._
    0 * executionRepository._

    def e = thrown ServletException
    e.cause == front50Error
  }

  void '/applications/{application}/pipelines/search should return executions with a given pipeline name'() {
    given:
    def app = "covfefe"
    def pipelines = [
      [name: "pipeline1", pipelineConfigId: "1", id: "test-1", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ],
      [name: "pipeline2", pipelineConfigId: "2", id: "test-2", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new GitTrigger("c681a6af-1096-4727-ac9e-70d3b2460228", "github", "spinnaker", "no-match", "orca", "push")
      ],
      [name: "pipeline3", pipelineConfigId: "3", id: "test-3", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new JenkinsTrigger("master", "job", 1, "test-property-file")
      ]
    ]

    when:
    def response = mockMvc.perform(get("/applications/${app}/pipelines/search?pipelineName=pipeline2")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["2"], _, _, _) >> pipelines.findAll {
      it.pipelineConfigId == "2"
    }.collect { config ->
      PipelineExecutionImpl pipeline = pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
      pipeline.setTrigger(config.trigger)
      pipeline.setName(config.name)
      return pipeline
    }
    0 * executionRepository._

    1 * front50Service.getPipeline(app, 'pipeline2', false) >> Calls.response([id: "2", name: "pipeline2"])
    0 * front50Service._

    results.id == ['test-2']
  }

  void '/applications/{application}/pipelines/search checks that pipelines with a given pipeline name actually have that name'() {
    given:
    def app = "covfefe"

    when:
    def response = mockMvc.perform(get("/applications/${app}/pipelines/search?pipelineName=pipeline2")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * front50Service.getPipeline(app, 'pipeline2', false) >> Calls.response([id: "2", name: "some-other-name"])
    0 * front50Service._
    0 * executionRepository._

    results.id == []
  }

  void '/applications/{application}/pipelines/search with a given pipeline name when front50 returns no pipelines'() {
    given:
    def app = "covfefe"

    when:
    def response = mockMvc.perform(get("/applications/${app}/pipelines/search?pipelineName=pipeline2")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * front50Service.getPipeline(app, 'pipeline2', false) >> { throw makeSpinnakerHttpException(404) }
    0 * front50Service._
    0 * executionRepository._

    results.id == []
  }

  void '/applications/{application}/pipelines/search with a given pipeline name when front50 responds with 500'() {
    given:
    def app = "covfefe"
    SpinnakerHttpException front50Error = makeSpinnakerHttpException(500)

    when:
    mockMvc.perform(get("/applications/${app}/pipelines/search?pipelineName=pipeline2")).andReturn().response

    then:
    1 * front50Service.getPipeline(app, 'pipeline2', false) >> { throw front50Error }
    0 * front50Service._
    0 * executionRepository._

    def e = thrown ServletException
    e.cause == front50Error
  }

  void '/applications/{application}/pipelines/search with application "*" still filters by pipelineName'() {
    given:
    def pipelines = [
      [pipelineConfigId: "1", id: "test-1", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ],
      [pipelineConfigId: "3", id: "test-3", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ]
    ]

    when:
    def response = mockMvc.perform(get("/applications/*/pipelines/search?pipelineName=pipeline-A")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * front50Service.getAllApplications() >> Calls.response([[name: "app1"], [name: "app2"]])
    1 * front50Service.getPipelines("app1", false) >> Calls.response([[id: "1", name: "pipeline-A"], [id: "2", name: "pipeline-B"]])
    1 * front50Service.getPipelines("app2", false) >> Calls.response([[id: "3", name: "pipeline-A"]])
    0 * front50Service._

    // pipelineConfigId "2" (name "pipeline-B") must be excluded even though application is "*"
    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1", "3"], _, _, _) >> pipelines.collect { config ->
      PipelineExecutionImpl pipeline = pipeline {
        id = config.id
        application = "covfefe"
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
      pipeline.setTrigger(config.trigger)
      return pipeline
    }
    0 * executionRepository._

    results.id as Set == ['test-1', 'test-3'] as Set
  }

  void '/applications/{application}/pipelines/search with includeDeletedPipelines unions in orca-known pipeline config ids beyond front50'() {
    given:
    def app = "covfefe"
    def pipelines = [
      [pipelineConfigId: "1", id: "test-1", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ],
      [pipelineConfigId: "2", id: "test-2", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ]
    ]

    when:
    def response = mockMvc.perform(get("/applications/${app}/pipelines/search?includeDeletedPipelines=true")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * front50Service.getPipelines(app, false) >> Calls.response([[id: "1"]])
    0 * front50Service._

    // pipeline config id "2" no longer exists in front50 (its pipeline was deleted) but orca still
    // has execution history for it, so it must be unioned in when includeDeletedPipelines=true.
    1 * executionRepository.retrievePipelineConfigIdsForApplication(app) >> ["1", "2"]

    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1", "2"], _, _, _) >> pipelines.collect { config ->
      PipelineExecutionImpl pipeline = pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
      pipeline.setTrigger(config.trigger)
      return pipeline
    }
    0 * executionRepository._

    results.id as Set == ['test-1', 'test-2'] as Set
  }

  void '/applications/{application}/pipelines/search without includeDeletedPipelines does not query orca for extra pipeline config ids'() {
    given:
    def app = "covfefe"

    when:
    mockMvc.perform(get("/applications/${app}/pipelines/search")).andReturn().response

    then:
    1 * front50Service.getPipelines(app, false) >> Calls.response([[id: "1"]])
    0 * front50Service._

    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1"], _, _, _) >> []
    0 * executionRepository.retrievePipelineConfigIdsForApplication(_)
    0 * executionRepository._
  }

  void '/applications/{application}/pipelines/search ignores includeDeletedPipelines when pipelineName is set'() {
    given:
    def app = "covfefe"

    when:
    mockMvc.perform(get("/applications/${app}/pipelines/search?includeDeletedPipelines=true&pipelineName=pipeline1")).andReturn().response

    then:
    1 * front50Service.getPipeline(app, 'pipeline1', false) >> Calls.response([id: "1", name: "pipeline1"])
    0 * front50Service._

    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1"], _, _, _) >> []
    0 * executionRepository.retrievePipelineConfigIdsForApplication(_)
    0 * executionRepository._
  }

  void '/applications/{application}/pipelines/search with a malformed trigger param fails with an IllegalArgumentException'() {
    given:
    def app = "covfefe"

    when:
    mockMvc.perform(get("/applications/${app}/pipelines/search?trigger=not-valid-base64!!!"))

    then:
    0 * front50Service._
    0 * executionRepository._

    def e = thrown ServletException
    e.cause instanceof IllegalArgumentException
  }

  void '/applications/{application}/pipelines/search should handle a trigger field that is a string'() {
    given:
    def app = "covfefe"
    def pipelines = [
      [pipelineConfigId: "1", id: "test-1", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ],
      [pipelineConfigId: "1", id: "test-2", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new JenkinsTrigger("master", "job", 1, "test-property-file")
      ],
      [pipelineConfigId: "1", id: "test-3", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(1, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ]
    ]

    when:
    String encodedTriggerParams = new String(Base64.getEncoder().encode('{"account":"test-account","repository":"test-repo","tag":"1"}'.getBytes()))
    def response = mockMvc.perform(get("/applications/${app}/pipelines/search?trigger=${encodedTriggerParams}")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1"], _, _, _) >> pipelines.findAll {
      it.pipelineConfigId == "1"
    }.collect { config ->
      PipelineExecutionImpl pipeline = pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
      pipeline.setTrigger(config.trigger)
      return pipeline
    }
    0 * executionRepository._

    1 * front50Service.getPipelines(app, false) >> Calls.response([[id: "1"]])
    0 * front50Service._
    results.id == ['test-1', 'test-3']
  }

  void '/applications/{application}/pipelines/search should handle a trigger search field that is a list of maps correctly and deterministically'() {
    given:
    def app = "covfefe"
    def pipelines = [
      [pipelineConfigId: "1", id: "test-1", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ],
      [pipelineConfigId: "1", id: "test-2", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(1, HOURS).toEpochMilli(),
       trigger: new DockerTrigger("test-account", "test-repo", "1")
      ]
    ]
    pipelines[0].trigger.artifacts.addAll([Artifact.builder().name("a").version("1").build(), Artifact.builder().name("a").build()])
    pipelines[1].trigger.artifacts.addAll([Artifact.builder().name("a").build(), Artifact.builder().name("a").version("1").build()])

    when:
    String encodedTriggerParams1 = new String(Base64.getEncoder().encode('{"artifacts":[{"name":"a","version":"1"},{"name":"a"}]}'.getBytes()))
    def response1 = mockMvc.perform(get("/applications/${app}/pipelines/search?trigger=${encodedTriggerParams1}")).andReturn().response
    List results1 = new ObjectMapper().readValue(response1.contentAsString, List)

    String encodedTriggerParams2 = new String(Base64.getEncoder().encode('{"artifacts":[{"name":"a"},{"name":"a","version":"1"}]}'.getBytes()))
    def response2 = mockMvc.perform(get("/applications/${app}/pipelines/search?trigger=${encodedTriggerParams2}")).andReturn().response
    List results2 = new ObjectMapper().readValue(response2.contentAsString, List)

    then:
    2 * front50Service.getPipelines(app, false) >> { return Calls.response([[id: "1"]]) }
    0 * front50Service._

    2 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1"], _, _, _) >> pipelines.findAll {
      it.pipelineConfigId == "1"
    }.collect { config ->
      PipelineExecutionImpl pipeline = pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
      pipeline.setTrigger(config.trigger)
      return pipeline
    }
    0 * executionRepository._

    results1.id == ['test-1', 'test-2']
    results2.id == ['test-1', 'test-2']
  }

  void '/applications/{application}/pipelines/search should handle a trigger field that is a map'() {
    given:
    def app = "covfefe"
    def pipelines = [
      [pipelineConfigId: "1", id: "test-1", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DefaultTrigger("webhook", null, "test"), payload: [a: "1"]
      ],
      [pipelineConfigId: "1", id: "test-2", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(1, HOURS).toEpochMilli(),
       trigger: new DefaultTrigger("webhook", null, "test"), payload: [a: "1", b: "2"]
      ],
      [pipelineConfigId: "1", id: "test-3", startTime: clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli(),
       trigger: new DefaultTrigger("webhook", null, "test"), payload: [a: "1", b: "2", c: "3"]
      ]
    ]

    when:
    String encodedTriggerParams = new String(Base64.getEncoder().encode('{"payload":{"a":"1","b":"2"}}'.getBytes()))
    def response = mockMvc.perform(get("/applications/${app}/pipelines/search?trigger=${encodedTriggerParams}")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1"], _, _, _) >> pipelines.findAll {
      it.pipelineConfigId == "1"
    }.collect { config ->
      PipelineExecutionImpl pipeline = pipeline {
        id = config.id
        application = app
        startTime = config.startTime
        pipelineConfigId = config.pipelineConfigId
      }
      config.trigger.other.put("payload", config.payload)
      pipeline.setTrigger(config.trigger)
      return pipeline
    }
    0 * executionRepository._

    1 * front50Service.getPipelines(app, false) >> Calls.response([[id: "1"]])
    0 * front50Service._

    results.id == ['test-2', 'test-3']
  }

  void '/applications/{application}/pipelines/search should fetch enough pages to satisfy startIndex beyond the first page'() {
    given:
    def app = "covfefe"
    def toExecutions = { List<String> ids ->
      ids.collect { executionId ->
        PipelineExecutionImpl pipeline = pipeline {
          id = executionId
          application = app
          startTime = clock.instant().minus(daysOfExecutionHistory, DAYS).minus(2, HOURS).toEpochMilli()
          pipelineConfigId = "1"
        }
        pipeline.setTrigger(new DockerTrigger("test-account", "test-repo", "1"))
        return pipeline
      }
    }
    // First page is a full page (size == pageSize), so the search must keep
    // fetching a second page to gather enough matches to satisfy startIndex + size.
    def page1 = toExecutions((1..10).collect { "test-${it}".toString() })
    def page2 = toExecutions((11..15).collect { "test-${it}".toString() })

    when:
    def response = mockMvc.perform(get("/applications/${app}/pipelines/search?startIndex=10&size=5")).andReturn().response
    List results = new ObjectMapper().readValue(response.contentAsString, List)

    then:
    1 * front50Service.getPipelines(app, false) >> Calls.response([[id: "1"]])
    0 * front50Service._

    2 * executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(["1"], _, _, _) >>> [page1, page2]
    0 * executionRepository._

    results.id == (11..15).collect { "test-${it}".toString() }
  }

  void 'checkObjectMatchesSubset matches identical strings'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset("this is a test", "this is a test")

    then:
    result
  }

  void 'checkObjectMatchesSubset matches identical case-insensitive strings'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset("THIS is a TEST", "this IS A test")

    then:
    result
  }

  void 'checkObjectMatchesSubset matches strings using regex'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset("this is a test", "this.*")

    then:
    result
  }

  void 'checkObjectMatchesSubset does not match different strings'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset("this is a test", "this is a test ")

    then:
    !result
  }

  void 'checkObjectMatchesSubset matches identical integers'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(1, 1)

    then:
    result
  }

  void 'checkObjectMatchesSubset integer object matches identical integer primitive'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(Integer.valueOf(1), 1)

    then:
    result
  }

  void 'checkObjectMatchesSubset matches identical lists'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      ["a", 1, true],
      ["a", 1, true]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset matches identical lists in any order'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      ["a", 1, true],
      [1, true, "a"]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset list matches subset'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      ["a", 1, true],
      [true, "a"]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset list matches empty list'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      ["a", 1, true],
      []
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset list does not non-list'() {
    given:
    def object = ["a", 1, true]

    def subsets = [
      [:],
      "test",
      1,
      false
    ]

    when:
    boolean result = subsets.every{ false == TaskController.checkObjectMatchesSubset(object, it) }

    then:
    result
  }

  void 'checkObjectMatchesSubset matches identical complex lists'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      [
        [],
        ["a", "b", "c"],
        [true, false],
        [:],
        "test",
        [x: 1, y: 2,
         z: [
           q: "asdf",
           r: [
             "t", "u", "v"
           ]
         ]
        ]
      ],
      [
        [],
        ["a", "b", "c"],
        [true, false],
        [:],
        "test",
        [x: 1, y: 2,
         z: [
           q: "asdf",
           r: [
             "t", "u", "v"
           ]
         ]
        ]
      ]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset matches identical complex lists in any order'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      [
        [],
        ["a", "b", "c"],
        [true, false],
        [:],
        "test",
        [x: 1, y: 2,
         z: [
           q: "asdf",
           r: [
             "t", "u", "v"
           ]
         ]
        ]
      ],
      [
        [y: 2, x: 1,
         z: [
           r: [
             "v", "u", "t"
           ],
           q: "asdf"
         ]
        ],
        [:],
        "test",
        ["c", "a", "b"],
        [false, true],
        []
      ]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset complex list matches subset'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      [
        [],
        ["a", "b", "c"],
        [true, false],
        [:],
        "test",
        [x: 1, y: 2,
         z: [
           q: "asdf",
           r: [
             "t", "u", "v"
           ]
         ]
        ]
      ],
      [
        [z:
           [
             r: [
               "t"
             ]
           ]
        ],
        "test",
        ["c", "b"],
        [false]
      ]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset matches list inputs of all permutations'() {
    given:
    def object = [
      [
        name: "a",
        version: 1,
        type: "test",
        timestamp: 1529415883467
      ],
      [
        name: "a",
        version: 1,
        type: "test"
      ],
      [
        name: "a",
        version: 1
      ],
      [
        name: "a"
      ]
    ]

    def subsets = Collections2.permutations(object)

    when:
    boolean result = subsets.every{ TaskController.checkObjectMatchesSubset(object, it) }

    then:
    result
  }

  void 'checkObjectMatchesSubset does not match lists if subset list is larger'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      ["", "", ""],
      ["", "", "", ""]
    )

    then:
    !result
  }

  void 'checkObjectMatchesSubset matches identical maps'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      [d: 1, e: true, f: "a"],
      [d: 1, e: true, f: "a"]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset matches identical maps in any order'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      [d: 1, e: true, f: "a"],
      [f: "a", d: 1, e: true]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset map matches subset'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      [d: 1, e: true, f: "a"],
      [f: "a", e: true]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset map matches empty map'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      [d: 1, e: true, f: "a"],
      [:]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset map does not non-map'() {
    given:
    def object = [d: 1, e: true, f: "a"]

    def subsets = [
      [],
      "test",
      1,
      false
    ]

    when:
    boolean result = subsets.every{ false == TaskController.checkObjectMatchesSubset(object, it) }

    then:
    result
  }

  void 'checkObjectMatchesSubset matches identical complex maps'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      [
        g: [],
        h: ["a", "b", "c"],
        i: [true, false],
        j: [:],
        k: "test",
        l: [x: 1, y: 2,
            z: [
              q: "asdf",
              r: [
                "t", "u", "v"
              ]
            ]
        ]
      ],
      [
        g: [],
        h: ["a", "b", "c"],
        i: [true, false],
        j: [:],
        k: "test",
        l: [x: 1, y: 2,
            z: [
              q: "asdf",
              r: [
                "t", "u", "v"
              ]
            ]
        ]
      ]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset matches identical complex maps in any order'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      [
        g: [],
        h: ["a", "b", "c"],
        i: [true, false],
        j: [:],
        k: "test",
        l: [x: 1, y: 2,
            z: [
              q: "asdf",
              r: [
                "t", "u", "v"
              ]
            ]
        ]
      ],
      [
        l: [y: 2, x: 1,
            z: [
              r: [
                "v", "u", "t"
              ],
              q: "asdf"
            ]
        ],
        j: [:],
        k: "test",
        h: ["c", "a", "b"],
        i: [false, true],
        g: []
      ]
    )

    then:
    result
  }

  void 'checkObjectMatchesSubset complex map matches subset'() {
    when:
    boolean result = TaskController.checkObjectMatchesSubset(
      [
        g: [],
        h: ["a", "b", "c"],
        i: [true, false],
        j: [:],
        k: "test",
        l: [x: 1, y: 2,
            z: [
              q: "asdf",
              r: [
                "t", "u", "v"
              ]
            ]
        ]
      ],
      [
        l: [
          z: [
            r: [
              "t"
            ]
          ]
        ],
        k: "test",
        h: ["c", "b"],
        i: [false]
      ]
    )

    then:
    result
  }

  static SpinnakerHttpException makeSpinnakerHttpException(int status, String message = "{ \"message\": \"arbitrary message\" }") {
    String url = "https://front50";
    retrofit2.Response retrofit2Response =
      retrofit2.Response.error(
        status,
        ResponseBody.create(
          okhttp3.MediaType.parse("application/json"), message))

    Retrofit retrofit =
      new Retrofit.Builder()
        .baseUrl(url)
        .addConverterFactory(JacksonConverterFactory.create())
        .build();

    return new SpinnakerHttpException(retrofit2Response, retrofit)
  }
}
