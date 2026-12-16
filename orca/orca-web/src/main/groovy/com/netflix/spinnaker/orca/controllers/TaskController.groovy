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
import com.google.common.annotations.VisibleForTesting
import com.google.common.base.Preconditions
import com.google.common.base.Strings
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ThreadFactoryBuilder
import com.netflix.spinnaker.config.TaskControllerConfigurationProperties
import com.netflix.spinnaker.kork.retrofit.Retrofit2SyncCall
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerHttpException
import com.netflix.spinnaker.kork.web.exceptions.NotFoundException
import com.netflix.spinnaker.orca.api.pipeline.graph.StageDefinitionBuilder
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType
import com.netflix.spinnaker.orca.pipeline.model.FailedStageExecution
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution
import com.netflix.spinnaker.orca.api.pipeline.models.Trigger
import com.netflix.spinnaker.orca.front50.Front50Service
import com.netflix.spinnaker.orca.model.OrchestrationViewModel
import com.netflix.spinnaker.orca.pipeline.CompoundExecutionOperator
import com.netflix.spinnaker.orca.pipeline.ExecutionRunner
import com.netflix.spinnaker.orca.pipeline.StageDefinitionBuilderFactory
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionNotFoundException
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository
import com.netflix.spinnaker.orca.pipeline.util.ContextParameterProcessor
import com.netflix.spinnaker.orca.security.AllowedAccountsResolver
import com.netflix.spinnaker.orca.util.ExpressionUtils
import com.netflix.spinnaker.security.AuthenticatedRequest
import groovy.transform.InheritConstructors
import groovy.util.logging.Slf4j
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.http.HttpStatus
import org.springframework.lang.Nullable
import org.springframework.security.access.prepost.PostAuthorize
import org.springframework.security.access.prepost.PostFilter
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.access.prepost.PreFilter
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.core.Observable
import java.nio.charset.Charset
import java.time.Clock
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.stream.Collectors

import static com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.ORCHESTRATION
import static com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE
import static com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository.ExecutionComparator.*
import static com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository.ExecutionComparator
import static com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository.ExecutionCriteria
import static java.time.temporal.ChronoUnit.DAYS

@Slf4j
@RestController
class TaskController {
  Front50Service front50Service
  ExecutionRepository executionRepository
  ExecutionRunner executionRunner
  CompoundExecutionOperator executionOperator
  Collection<StageDefinitionBuilder> stageBuilders
  ContextParameterProcessor contextParameterProcessor
  ExpressionUtils expressionUtils
  ObjectMapper mapper
  MeterRegistry registry
  StageDefinitionBuilderFactory stageDefinitionBuilderFactory
  TaskControllerConfigurationProperties configurationProperties
  Clock clock
  AllowedAccountsResolver allowedAccountsResolver

  TaskController(@Nullable Front50Service front50Service,
                 ExecutionRepository executionRepository,
                 ExecutionRunner executionRunner,
                 CompoundExecutionOperator executionOperator,
                 Collection<StageDefinitionBuilder> stageBuilders,
                 ContextParameterProcessor contextParameterProcessor,
                 ExpressionUtils expressionUtils,
                 ObjectMapper mapper,
                 MeterRegistry registry,
                 StageDefinitionBuilderFactory stageDefinitionBuilderFactory,
                 TaskControllerConfigurationProperties configurationProperties,
                 AllowedAccountsResolver allowedAccountsResolver
  ) {
    this.front50Service = front50Service
    this.executionRepository = executionRepository
    this.executionRunner = executionRunner
    this.executionOperator = executionOperator
    this.stageBuilders = stageBuilders
    this.contextParameterProcessor = contextParameterProcessor
    this.expressionUtils = expressionUtils
    this.mapper = mapper
    this.registry = registry
    this.stageDefinitionBuilderFactory = stageDefinitionBuilderFactory
    this.configurationProperties = configurationProperties
    this.allowedAccountsResolver = allowedAccountsResolver
    this.clock = Clock.systemUTC()
  }

  @PreAuthorize("hasPermission(#application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/applications/{application}/tasks", method = RequestMethod.GET)
  List<OrchestrationViewModel> list(
    @PathVariable String application,
    @RequestParam(value = "page", defaultValue = "1") int page,
    @RequestParam(value = "limit", defaultValue = "3500") int limit,
    @RequestParam(value = "statuses", required = false) String statuses
  ) {
    statuses = statuses ?: ExecutionStatus.values()*.toString().join(",")
    def executionCriteria = new ExecutionCriteria()
      .setPage(page)
      .setPageSize(limit)
      .setStatuses(statuses.split(",") as Collection)
      .setStartTimeCutoff(
        clock
          .instant()
          .atZone(ZoneOffset.UTC)
          .minusDays(this.configurationProperties.getDaysOfExecutionHistory())
          .toInstant()
      )

    executionRepository.retrieveOrchestrationsForApplication(
      application,
      executionCriteria,
      START_TIME_OR_ID
    ).collect { convert(it) }
  }

  @PreAuthorize("@fiatPermissionEvaluator.storeWholePermission()")
  @PostFilter("hasPermission(filterObject.application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/tasks", method = RequestMethod.GET)
  List<OrchestrationViewModel> list() {
    executionRepository.retrieve(ORCHESTRATION).blockingIterable().collect {
      convert it
    }
  }

  // @PostAuthorize("hasPermission(returnObject.application, 'APPLICATION', 'READ')")
  //
  // This endpoint is unsecured because of the create application process, where Deck immediately
  // queries this endpoint to check on the status of creating a new application before the
  // application permissions have been propagated. Furthermore, given that the ID is a hard-to-guess
  // GUID, it's unlikely than an attacker would be able to guess the identifier for any task.
  @RequestMapping(value = "/tasks/{id}", method = RequestMethod.GET)
  OrchestrationViewModel getTask(@PathVariable String id) {
    convert executionRepository.retrieve(ORCHESTRATION, id)
  }

  PipelineExecution getOrchestration(String id) {
    executionRepository.retrieve(ORCHESTRATION, id)
  }

  @PreAuthorize("hasPermission(this.getOrchestration(#id)?.application, 'APPLICATION', 'WRITE')")
  @RequestMapping(value = "/tasks/{id}", method = RequestMethod.DELETE)
  void deleteTask(@PathVariable String id) {
    executionRepository.retrieve(ORCHESTRATION, id).with {
      if (it.status.complete) {
        executionRepository.delete(ORCHESTRATION, id)
      } else {
        log.warn("Not deleting $ORCHESTRATION $id as it is $it.status")
        throw new CannotDeleteRunningExecution(ORCHESTRATION, id)
      }
    }
  }

  @PreAuthorize("hasPermission(this.getOrchestration(#id)?.application, 'APPLICATION', 'EXECUTE')")
  @RequestMapping(value = "/tasks/{id}/cancel", method = RequestMethod.PUT)
  @ResponseStatus(HttpStatus.ACCEPTED)
  void cancelTask(@PathVariable String id) {
    executionOperator.cancel(ORCHESTRATION, id)
  }

  @PreFilter("hasPermission(this.getOrchestration(filterObject)?.application, 'APPLICATION', 'EXECUTE')")
  @RequestMapping(value = "/tasks/cancel", method = RequestMethod.PUT)
  @ResponseStatus(HttpStatus.ACCEPTED)
  void cancelTasks(@RequestBody List<String> taskIds) {
    taskIds.each {
      executionOperator.cancel(ORCHESTRATION, it)
    }
  }

/**
 * Retrieves an ad-hoc collection of executions based on a number of user-supplied parameters. Either executionIds or
 * pipelineConfigIds must be supplied in order to return any results. If both are supplied, an IllegalArgumentException
 * will be thrown.
 * @param pipelineConfigIds A comma-separated list of pipeline config ids
 * @param executionIds A comma-separated list of execution ids; if specified, limit and statuses parameters will be
 * ignored
 * @param limit (optional) Number of most recent executions to retrieve per pipeline config; defaults to 1, ignored if
 * executionIds is specified
 * @param statuses (optional) Execution statuses to filter results by; defaults to all, ignored if executionIds is
 * specified
 * @param expand (optional) Expands each execution object in the resulting list. If this value is missing,
 * it is defaulted to true.
 * @return
 */
  @PostFilter("hasPermission(filterObject.application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/pipelines", method = RequestMethod.GET)
  List<PipelineExecution> listSubsetOfPipelines(
    @RequestParam(value = "pipelineConfigIds", required = false) String pipelineConfigIds,
    @RequestParam(value = "executionIds", required = false) String executionIds,
    @RequestParam(value = "limit", required = false) Integer limit,
    @RequestParam(value = "statuses", required = false) String statuses,
    @RequestParam(value = "expand", defaultValue = "true") boolean expand) {
    statuses = statuses ?: ExecutionStatus.values()*.toString().join(",")
    limit = limit ?: 1
    ExecutionCriteria executionCriteria = new ExecutionCriteria(
      pageSize: limit,
      statuses: (statuses.split(",") as Collection)
    )

    if (!pipelineConfigIds && !executionIds) {
      return []
    }

    if (pipelineConfigIds && executionIds) {
      throw new IllegalArgumentException("Only pipelineConfigIds OR executionIds can be specified")
    }

    if (executionIds) {
      List<String> ids = executionIds.split(',')

      List<PipelineExecution> executions = Observable.fromIterable(ids.collect {
        try {
          executionRepository.retrieve(PIPELINE, it, false)
        } catch (ExecutionNotFoundException e) {
          null
        }
      }.findAll()).subscribeOn(Schedulers.io()).toList().blockingGet()

      if (!expand) {
        unexpandPipelineExecutions(executions)
      }

      return executions
    }
    List<String> ids = pipelineConfigIds.split(',')

    List<PipelineExecution> allPipelines = Observable.merge(ids.collect {
      executionRepository.retrievePipelinesForPipelineConfigId(it, executionCriteria)
    }).subscribeOn(Schedulers.io()).toList().blockingGet().sort(startTimeOrId)

    if (!expand) {
      unexpandPipelineExecutions(allPipelines)
    }

    return filterPipelinesByHistoryCutoff(allPipelines, limit)
  }

  /**
   * Retrieves the subset of pipeline stages in a failed state.
   * For stages which are nested pipelines the execution graph is traversed and leaf failed child stages are also returned.
   * An empty list is returned if no failed stages map to the given pipeline execution id.
   *
   * @param executionId Pipeline execution id for which to retrieve failed stages.
   * @param deckOrigin (optional) The Deck UI origin to use for building the pipeline execution URL for failing stages.
   * If not set then only the path is generated and returned, i.e. the part after scheme://host:port.
   * @param limit (optional) The maximum number of nested pipeline executions to return for failing stages. The default value is 1.
   * @return List of one or more failed stage summaries.
   */
  @PreAuthorize("hasPermission(this.getPipeline(#executionId)?.application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/pipelines/failedStages", method = RequestMethod.GET)
  List<FailedStageExecution> getFailedStagesForPipelineExecution(
    @RequestParam(value = "executionId") String executionId,
    @RequestParam(value = "deckOrigin", required = false) String inputDeckOrigin,
    @RequestParam(value = "limit", defaultValue = "1") Integer limit
  ) {
    // Input validation.
    Preconditions.checkArgument(limit > 0, "limit must be positive!");
    final String deckOrigin = Strings.isNullOrEmpty(inputDeckOrigin) ? null : inputDeckOrigin.trim();

    // Check the root pipeline stages for failure. If none then we are done!
    // Topological sorting ensures the stage index can be used to build the URL path fragment for the Deck UI.
    // Simple BFS on the root pipeline and traversing the nested pipeline tree to find failed stages.
    // Since, there are no cycles, we needn't explicitly track the visited nodes.
    // Terminate the search when either 'limit' number of failed leaf stages are added or all the failed leaf stages are added.

    // Build up the list of failing leaf stages (result)
    final List<FailedStageExecution> failedLeafStageExecutions = new ArrayList<>()
    // Queue is used in BFS for temporarily storing the unvisited intermediate nodes (pipeline execution IDs) waiting to be processed in the FIFO order.
    final Deque<String> queue = new ArrayDeque<String>()

    // Add the root pipeline execution ID to the queue
    queue.add(executionId)

    // We perform BFS until the queue is empty or we have collected 'limit' number of failed leaf stages.
    while (failedLeafStageExecutions.size() < limit && queue.size() > 0) {

      String currentPipelineID = queue.removeFirst()
      PipelineExecution currentPipelineExecution = getPipelineExecution(currentPipelineID)

      // If there's no execution with id = currentPipelineID. This could happen with invalid input, invalid pipeline contents, or possible races with execution cleanup.
      if (currentPipelineExecution == null) {
        continue;
      }

      // The stage index part of the Deck UI URL path fragment requires sorting the stages.
      int stageIndex = 0;
      for (final StageExecution stageExecution : StageExecutionImpl.topologicalSortAsImmutableList(currentPipelineExecution.getStages())) {

        if (configurationProperties.failedStages.onlyIncludeStagesThatFailPipelines ?
            stageCausesPipelineFailure(stageExecution) : stageExecution.getStatus().isFailure()) {
          FailedStageExecution childFailedStageExecution = FailedStageExecution.of(currentPipelineExecution, stageExecution, stageIndex, deckOrigin);

          String nextExecutionId = childFailedStageExecution.getChildPipelineExecutionId()

          if (nextExecutionId == null) {
            // childFailedStageExecution is a leaf failed stage. Add it to the result.
            failedLeafStageExecutions.add(childFailedStageExecution)

            if (failedLeafStageExecutions.size() >= limit) {
              break;
            }
          }
          else {
            // It is an intermediate failed stage. Add its pipeline execution ID to the queue for processing.
            queue.addLast(nextExecutionId)
          }
        }
        stageIndex++;
      }
    }
    // Return the array of failed leaf nodes
    return failedLeafStageExecutions;
  }

  /**
   * Helper method to return the pipeline execution.
   *
   * @param executionId Pipeline for which to return the execution
   * @return pipelineExecution for the given executionId
   */
  private PipelineExecution getPipelineExecution(final String executionId) {
    final PipelineExecution pipelineExecution;
    try {
      pipelineExecution = executionRepository.retrieve(PIPELINE, executionId)
    }
    catch (ExecutionNotFoundException e) {
      log.info("No pipeline execution found for executionID: " + executionId)
      return null;
    }
    return pipelineExecution;
  }

  /** @return true if a stage caused a pipeline to fail, false otherwise. */
  private boolean stageCausesPipelineFailure(StageExecution stage) {
    // Stages with TERMINAL status, or STOPPED status with
    // completeOtherBranchesThenFail set to true cause pipeline failure.
    //
    // Relevant methods where this logic lives in orca:
    //
    // CompleteExecution.determineFinalStatus
    // StageExecution.determineStatus
    // StageExecution.failureStatus
    // PipelineExecution.shouldOverrideSuccess
    return stage.status == ExecutionStatus.TERMINAL ||
        (stage.status == ExecutionStatus.STOPPED &&
            stage.context['completeOtherBranchesThenFail'] == true)
  }

  /**
   * Search for pipeline executions using a combination of criteria. The returned list is sorted by
   * buildTime (trigger time) in reverse order so that newer executions are first in the list.
   *
   * @param application Only includes executions that are part of this application. If this value is
   * '*', includes executions of all applications.
   * @param triggerTypes (optional) Only includes executions that were triggered by a trigger with a
   * type that is equal to a type provided in this field. The list of trigger types should be a
   * comma-delimited string. If this value is missing, includes executions of all trigger types.
   * @param pipelineName (optional) Only includes executions that with this pipeline name.
   * @param eventId (optional) Only includes executions that were triggered by a trigger with this
   * eventId. This only applies to triggers that return a response message when called.
   * @param trigger (optional) Only includes executions that were triggered by a trigger that
   * matches the subset of fields provided by this value. This value should be a base64-encoded
   * string of a JSON representation of a trigger object. The comparison succeeds if the execution
   * trigger contains all the fields of the input trigger, the fields are of the same type, and each
   * value of the field "matches". The term "matches" is specific for each field's type:
   * - For Strings: A String value in the execution's trigger matches the input trigger's String
   * value if the former equals the latter (case-insensitive) OR if the former matches the latter as
   * a regular expression.
   * - For Maps: A Map value in the execution's trigger matches the input trigger's Map value if the
   * former contains all keys of the latter and their values match.
   * - For Collections: A Collection value in the execution's trigger matches the input trigger's
   * Collection value if the former has a unique element that matches each element of the latter.
   * - Every other value is compared using the Java "equals" method (Groovy "==" operator)
   * @param triggerTimeStartBoundary (optional) Only includes executions that were built at or after
   * the given time, represented as a Unix timestamp in ms (UTC). This value must be >= 0 and <=
   * the value of [triggerTimeEndBoundary], if provided. If this value is missing, it is defaulted
   * to 0.
   * @param triggerTimeEndBoundary (optional) Only includes executions that were built at or before
   * the given time, represented as a Unix timestamp in ms (UTC). This value must be <=
   * 9223372036854775807 (Long.MAX_VALUE) and >= the value of [triggerTimeStartBoundary], if
   * provided. If this value is missing, it is defaulted to 9223372036854775807.
   * @param statuses (optional) Only includes executions with a status that is equal to a status
   * provided in this field. The list of statuses should be given as a comma-delimited string. If
   * this value is missing, includes executions of all statuses. Allowed statuses are: NOT_STARTED,
   * RUNNING, PAUSED, SUSPENDED, SUCCEEDED, FAILED_CONTINUE, TERMINAL, CANCELED, REDIRECT, STOPPED,
   * SKIPPED, BUFFERED. @see com.netflix.spinnaker.orca.ExecutionStatus for more info.
   * @param startIndex (optional) Sets the first item of the resulting list for pagination. The list
   * is 0-indexed. This value must be >= 0. If this value is missing, it is defaulted to 0.
   * @param size (optional) Sets the size of the resulting list for pagination. This value must be >
   * 0. If this value is missing, it is defaulted to 10.
   * @param reverse (optional) Reverses the resulting list before it is paginated. If this value is
   * missing, it is defaulted to false.
   * @param expand (optional) Expands each execution object in the resulting list. If this value is
   * missing, it is defaulted to false.
   * @param includeDeletedPipelines (optional) When true, and a specific (non-"*") application is
   * given without a pipelineName, also includes executions belonging to pipeline config ids that
   * Front50 no longer knows about (e.g. the pipeline was since deleted) but that Orca still has
   * execution history for. Has no effect when pipelineName is supplied, since a deleted pipeline's
   * name can no longer be resolved from Front50. If this value is missing, it is defaulted to false.
   * @return
   */
  @PreAuthorize("hasPermission(#application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/applications/{application}/pipelines/search", method = RequestMethod.GET)
  List<PipelineExecution> searchForPipelinesByTrigger(
    @PathVariable(value = "application") String application,
    @RequestParam(value = "triggerTypes", required = false) String triggerTypes,
    @RequestParam(value = "pipelineName", required = false) String pipelineName,
    @RequestParam(value = "eventId", required = false) String eventId,
    @RequestParam(value = "trigger", required = false) String encodedTriggerParams,
    @RequestParam(value = "triggerTimeStartBoundary", defaultValue = "0") long triggerTimeStartBoundary,
    @RequestParam(value = "triggerTimeEndBoundary", defaultValue = "9223372036854775807" /* Long.MAX_VALUE */) long triggerTimeEndBoundary,
    @RequestParam(value = "statuses", required = false) String statuses,
    @RequestParam(value = "startIndex", defaultValue = "0") int startIndex,
    @RequestParam(value = "size", defaultValue = "10") int size,
    @RequestParam(value = "reverse", defaultValue = "false") boolean reverse,
    @RequestParam(value = "expand", defaultValue = "false") boolean expand,
    @RequestParam(value = "includeDeletedPipelines", defaultValue = "false") boolean includeDeletedPipelines
    // TODO(joonlim): May make sense to add a summary boolean so that, when true, this returns a condensed summary rather than complete execution objects.
  ) {
    validateSearchForPipelinesByTriggerParameters(triggerTimeStartBoundary, triggerTimeEndBoundary, startIndex, size)

    ExecutionComparator sortType = BUILD_TIME_DESC
    if (reverse) {
      sortType = BUILD_TIME_ASC
    }

    // Returned map will be empty if encodedTriggerParams is null
    final Map triggerParams = decodeTriggerParams(encodedTriggerParams)

    Set<String> triggerTypesAsSet = (triggerTypes && triggerTypes != "*")
      ? triggerTypes.split(",") as Set
      : null // null means all trigger types

    // Filter by application (and pipeline name, if that parameter has been given in addition to application name)
    List<String> pipelineConfigIds = Collections.emptyList()
    if (application == "*") {
      pipelineConfigIds = getPipelineConfigIdsOfReadableApplications(pipelineName)
    } else {
      if (pipelineName != null && pipelineName != "") {
        try {
          Map<String, Object> pipeline = Retrofit2SyncCall.execute(front50Service.getPipeline(application, pipelineName, false))
          // double check that the name actually matches since that's what the previous code did
          if (pipelineName.equals(pipeline.get("name"))) {
            pipelineConfigIds = [pipeline.id as String]
          }
        } catch (SpinnakerHttpException e) {
          // pipeline not found was silently ignored before.  At least log at
          // debug.  Let other exceptions bubble up.
          if (e.getResponseCode() == HttpStatus.NOT_FOUND.value()) {
            log.debug("no pipeline with name '{}' in application '{}'", pipelineName, application);
          } else {
            throw e;
          }
        }
      } else {
        List<Map<String, Object>> pipelines = Retrofit2SyncCall.execute(front50Service.getPipelines(application, false))
        pipelineConfigIds = pipelines*.id as List<String>
        if (includeDeletedPipelines) {
          // Front50 only knows about pipelines that still exist; union in every pipeline config id
          // Orca has execution history for so that deleted pipelines' executions remain searchable.
          pipelineConfigIds = (pipelineConfigIds + executionRepository.retrievePipelineConfigIdsForApplication(application)).unique()
        }
      }
    }

    ExecutionCriteria executionCriteria = new ExecutionCriteria()
      .setSortType(sortType)
      .setPageSize(size * 2)

    if (statuses != null && statuses != "") {
      executionCriteria.setStatuses(statuses.split(",").toList())
    }

    List<PipelineExecution> matchingExecutions = new ArrayList<>()

    if (pipelineConfigIds.isEmpty()) {
      return []
    }

    int page = 1
    while (matchingExecutions.size() < startIndex + size) {
      List<PipelineExecution> executions = executionRepository.retrievePipelinesForPipelineConfigIdsBetweenBuildTimeBoundary(
          pipelineConfigIds,
          triggerTimeStartBoundary,
          triggerTimeEndBoundary,
          executionCriteria.setPage(page)
      )

      matchingExecutions.addAll(
          executions
              .stream()
              .filter({
                // Filter by trigger type
                if (triggerTypesAsSet && !triggerTypesAsSet.contains(it.getTrigger().type)) {
                  return false
                }
                // Filter by event ID
                if (eventId && eventId != it.getTrigger().other.eventId) {
                  return false
                }
                // Filter by trigger params
                return compareTriggerWithTriggerSubset(it.getTrigger(), triggerParams)
              })
              .collect(Collectors.toList())
      )

      if (executions.size() < executionCriteria.pageSize) {
        break
      }

      page++
    }

    List<PipelineExecution> rval
    if (startIndex >= matchingExecutions.size()) {
      rval = []
    } else {
      rval = matchingExecutions.subList(startIndex, Math.min(matchingExecutions.size(), startIndex + size))
    }

    if (!expand) {
      unexpandPipelineExecutions(rval)
    }

    return rval
  }

  private boolean compareTriggerWithTriggerSubset(Trigger trigger, Map triggerSubset) {
    Map triggerAsMap = mapper.convertValue(trigger, Map.class)

    long startMillis = clock.millis()
    boolean result = checkObjectMatchesSubset(triggerAsMap, triggerSubset)
    long ellapsedMillis = clock.millis() - startMillis

    registry.timer("trigger.comparison").record(ellapsedMillis, TimeUnit.MILLISECONDS)

    return result
  }

  @PostAuthorize("hasPermission(returnObject.application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/pipelines/{id}", method = RequestMethod.GET)
  PipelineExecution getPipeline(@PathVariable String id) {
    executionRepository.retrieve(PIPELINE, id, false)
  }

  @PreAuthorize("hasPermission(this.getPipeline(#id)?.application, 'APPLICATION', 'WRITE')")
  @RequestMapping(value = "/pipelines/{id}", method = RequestMethod.DELETE)
  void deletePipeline(@PathVariable String id) {
    executionRepository.retrieve(PIPELINE, id).with {
      if (it.status.complete) {
        executionRepository.delete(PIPELINE, id)
      } else {
        log.warn("Not deleting $PIPELINE $id as it is $it.status")
        throw new CannotDeleteRunningExecution(PIPELINE, id)
      }
    }
  }

  @PreAuthorize("hasPermission(this.getPipeline(#id)?.application, 'APPLICATION', 'EXECUTE')")
  @RequestMapping(value = "/pipelines/{id}/cancel", method = RequestMethod.PUT)
  @ResponseStatus(HttpStatus.ACCEPTED)
  void cancel(
    @PathVariable String id, @RequestParam(required = false) String reason,
    @RequestParam(defaultValue = "false") boolean force) {
    executionOperator.cancel(PIPELINE, id, AuthenticatedRequest.getSpinnakerUser().orElse("anonymous"), reason)
  }

  @PreAuthorize("hasPermission(this.getPipeline(#id)?.application, 'APPLICATION', 'EXECUTE')")
  @RequestMapping(value = "/pipelines/{id}/pause", method = RequestMethod.PUT)
  @ResponseStatus(HttpStatus.ACCEPTED)
  void pause(@PathVariable String id) {
    executionOperator.pause(PIPELINE, id, AuthenticatedRequest.getSpinnakerUser().orElse("anonymous"))
  }

  @PreAuthorize("hasPermission(this.getPipeline(#id)?.application, 'APPLICATION', 'EXECUTE')")
  @RequestMapping(value = "/pipelines/{id}/resume", method = RequestMethod.PUT)
  @ResponseStatus(HttpStatus.ACCEPTED)
  void resume(@PathVariable String id) {
    executionOperator.resume(PIPELINE, id, AuthenticatedRequest.getSpinnakerUser().orElse("anonymous"), false)
  }

  @PreAuthorize("@fiatPermissionEvaluator.storeWholePermission()")
  @PostFilter("hasPermission(this.getPipeline(filterObject)?.application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/pipelines/running", method = RequestMethod.GET)
  @ResponseStatus(HttpStatus.GONE)
  List<String> runningPipelines() {
    []
  }

  @PreAuthorize("@fiatPermissionEvaluator.storeWholePermission()")
  @PostFilter("hasPermission(this.getPipeline(filterObject)?.application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/pipelines/waiting", method = RequestMethod.GET)
  @ResponseStatus(HttpStatus.GONE)
  List<String> waitingPipelines() {
    []
  }

  @PreAuthorize("hasPermission(this.getPipeline(#id)?.application, 'APPLICATION', 'EXECUTE')")
  @RequestMapping(value = "/pipelines/{id}/stages/{stageId}", method = RequestMethod.PATCH)
  PipelineExecution updatePipelineStage(
    @PathVariable String id,
    @PathVariable String stageId, @RequestBody Map context) {
    return executionOperator.updateStage(PIPELINE, id, stageId,
        { stage ->
          stage.context.putAll(context)
          validateStageUpdate(stage)
          def user = AuthenticatedRequest.getSpinnakerUser().orElse("anonymous")
          stage.lastModified = new StageExecution.LastModifiedDetails(
              user: user,
              allowedAccounts: allowedAccountsResolver.resolve(user),
              lastModifiedTime: System.currentTimeMillis()
          )

          // `lastModifiedBy` is deprecated (pending a update to deck)
          stage.context["lastModifiedBy"] = stage.lastModified.user
        })
  }

  // If other execution mutations need validation, factor this out.
  void validateStageUpdate(StageExecution stage) {
    if (stage.context.manualSkip
      && !stageDefinitionBuilderFactory.builderFor(stage)?.canManuallySkip(stage)) {
      throw new CannotUpdateExecutionStage("Cannot manually skip stage.")
    }
  }

  @PreAuthorize("hasPermission(this.getPipeline(#id)?.application, 'APPLICATION', 'EXECUTE')")
  @RequestMapping(value = "/pipelines/{id}/stages/{stageId}/restart", method = RequestMethod.PUT)
  PipelineExecution retryPipelineStage(
    @PathVariable String id, @PathVariable String stageId, @RequestBody Map restartDetails) {
    return executionOperator.restartStage(id, stageId, restartDetails)
  }

  @PreAuthorize("hasPermission(this.getPipeline(#id)?.application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/pipelines/{id}/evaluateExpression", method = RequestMethod.GET)
  Map evaluateExpressionForExecution(@PathVariable("id") String id,
                                     @RequestParam("expression")
                                       String expression) {
    def execution = executionRepository.retrieve(PIPELINE, id)
    def context = [
      execution: execution,
      trigger  : mapper.convertValue(execution.trigger, Map.class)
    ]

    def evaluated = contextParameterProcessor.process(
      [expression: expression],
      context,
      true
    )
    return [result: evaluated?.expression, detail: evaluated?.expressionEvaluationSummary]
  }

  @PreAuthorize("hasPermission(this.getPipeline(#id)?.application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/pipelines/{id}/{stageId}/evaluateExpression", method = RequestMethod.GET)
  Map evaluateExpressionForExecutionAtStage(@PathVariable("id") String id,
                                            @PathVariable("stageId") String stageId,
                                            @RequestParam("expression") String expression) {
    def execution = executionRepository.retrieve(PIPELINE, id)
    def stage = execution.stages.find { it.id == stageId }

    if (stage == null) {
      throw new NotFoundException("Stage $stageId not found in execution $id")
    }

    def evaluated = contextParameterProcessor.process(
      [expression: expression],
      contextParameterProcessor.buildExecutionContext(stage),
      true
    )
    return [result: evaluated?.expression, detail: evaluated?.expressionEvaluationSummary]
  }

  @PreAuthorize("hasPermission(this.getPipeline(#id)?.application, 'APPLICATION', 'READ')")
  @PostMapping("/pipelines/{id}/evaluateVariables")
  Map evaluateVariables(@PathVariable("id") String id,
                        @RequestParam(value = "requisiteStageRefIds", defaultValue = "") String requisiteStageRefIds,
                        @RequestParam(value = "spelVersion", defaultValue = "") String spelVersionOverride,
                        @RequestBody List<Map<String, String>> expressions) {
    def execution = executionRepository.retrieve(PIPELINE, id)

    return expressionUtils.evaluateVariables(execution,
      requisiteStageRefIds.split("[,;\\s]").findAll({ it -> !it.empty }),
      spelVersionOverride,
      expressions)
  }

/**
 * Adds trigger and execution to stage context so that expression evaluation can be tested.
 * This is not great, because it's brittle, but it's very useful to be able to test expressions.
 */
  private Map<String, Object> augmentContext(StageExecution stage) {
    Map<String, Object> augmentedContext = stage.context
    augmentedContext.put("trigger", stage.execution.trigger)
    augmentedContext.put("execution", stage.execution)
    return augmentedContext
  }

  /**
   * The v2 version of the endpoint to fetch a list of pipeline executions by application name.
   * This method simply passes through all of it's parameters to the v1 version of the endpoint
   * at {@link TaskController#getPipelinesForApplication}.
   * @param application
   * @param limit
   * @param statuses
   * @param expand
   * @param pipelineNameFilter
   * @param pipelineLimit
   * @param includeDeletedPipelines
   * @return
   */
  @PreAuthorize("hasPermission(#application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/v2/applications/{application}/pipelines", method = RequestMethod.GET)
  List<PipelineExecution> getApplicationPipelines(@PathVariable String application,
                                                      @RequestParam(value = "limit", defaultValue = "5") int limit,
                                                      @RequestParam(value = "statuses", required = false) String statuses,
                                                      @RequestParam(value = "expand", defaultValue = "true") Boolean expand,
                                                      @RequestParam(value = "pipelineNameFilter", required = false) String pipelineNameFilter,
                                                      @RequestParam(value = "pipelineLimit", required = false) Integer pipelineLimit,
                                                      @RequestParam(value = "includeDeletedPipelines", defaultValue = "false") boolean includeDeletedPipelines) {
    return getPipelinesForApplication(application, limit, statuses, expand, pipelineNameFilter, pipelineLimit, includeDeletedPipelines)
  }

  /**
   * Fetches all of the pipeline executions for a given application.
   *
   * @param application The name of the application to get executions for
   * @param limit Determines the maximum number of executions present
   *              in each group of executions grouped by name. For example,
   *              if there are 10 executions under the name pipelineA, and limit
   *              is 5, only the 5 most recently executed executions with that pipeline name
   *              will be returned
   * @param statuses A CSV string of pipeline statuses to filter by
   * @param expand If set to false, will reduce the amount of information present in the pipeline
   *               execution json. It removes the following fields; outputs, tasks, everything from context
   *               but the context.group, and all of the stages fields present in the triggers.
   * @param pipelineNameFilter When present, will filter the executions list by pipeline name.
   *                           This value is simply passed through to front50s
   *                           pipelines/applicationName endpoint. The return value from that endpoint is used
   *                           to determine which pipeline names orca should retrieve executions for
   * @param pipelineLimit When present, will limit total number of pipeline executions returned to a max value
   *                      of pipelineLimit. This value is simply passed through to front50s
   *                      pipelines/applicationName endpoint. The return value from that endpoint is used
   *                      to determine which pipeline names orca should retrieve executions for
   * @param includeDeletedPipelines When true, and pipelineNameFilter is not supplied, also includes
   *                      executions belonging to pipeline config ids that front50 no longer knows about
   *                      (e.g. the pipeline was since deleted) but that orca still has execution history
   *                      for. Has no effect when pipelineNameFilter is supplied, since a deleted
   *                      pipeline's name can no longer be resolved from front50. Defaults to false.
   * @return
   */
  @PreAuthorize("hasPermission(#application, 'APPLICATION', 'READ')")
  @RequestMapping(value = "/applications/{application}/pipelines", method = RequestMethod.GET)
  List<PipelineExecution> getPipelinesForApplication(@PathVariable String application,
                                                     @RequestParam(value = "limit", defaultValue = "5") int limit,
                                                     @RequestParam(value = "statuses", required = false) String statuses,
                                                     @RequestParam(value = "expand", defaultValue = "true") Boolean expand,
                                                     @RequestParam(value = "pipelineNameFilter", required = false) String pipelineNameFilter,
                                                     @RequestParam(value = "pipelineLimit", required = false) Integer pipelineLimit,
                                                     @RequestParam(value = "includeDeletedPipelines", defaultValue = "false") boolean includeDeletedPipelines) {
    if (!front50Service) {
      throw new UnsupportedOperationException("Cannot lookup pipelines, front50 has not been enabled. Fix this by setting front50.enabled: true")
    }

    if (!limit) {
      return []
    }
    statuses = statuses ?: ExecutionStatus.values()*.toString().join(",")
    def executionCriteria = new ExecutionCriteria(
      pageSize: limit,
      statuses: (statuses.split(",") as Collection)
    )

    // get all relevant pipeline and strategy configs from front50
    def pipelineConfigs = Retrofit2SyncCall.execute(front50Service.getPipelines(application, false, this.configurationProperties.excludeExecutionsOfDisabledPipelines ? true : null, pipelineNameFilter, pipelineLimit))
    def pipelineConfigIds = pipelineConfigs*.id as List<String>
    log.debug("received ${pipelineConfigIds.size()} pipelines for application: $application from front50")
    List<String> strategyConfigIds
    if (this.configurationProperties.getIncludeStrategyExecutions()) {
      strategyConfigIds = Retrofit2SyncCall.execute(front50Service.getStrategies(application))*.id as List<String>
      log.debug("received ${strategyConfigIds.size()} strategies for application: $application from front50")
    } else {
      strategyConfigIds = []
      log.debug("skipping front50 getStrategies for application: $application (tasks.controller.includeStrategyExecutions=false)")
    }

    def allFront50PipelineConfigIds = pipelineConfigIds + strategyConfigIds

    if (includeDeletedPipelines && (pipelineNameFilter == null || pipelineNameFilter == "")) {
      // front50 only knows about pipelines that still exist; union in every pipeline config id orca
      // has execution history for so that deleted pipelines' executions remain reachable. Skipped
      // when pipelineNameFilter is set since a deleted pipeline's name can't be resolved from front50.
      List<String> allOrcaPipelineConfigIds = executionRepository.retrievePipelineConfigIdsForApplication(application)
      log.debug("received ${allOrcaPipelineConfigIds.size()} pipeline config ids for application: $application from orca")
      allFront50PipelineConfigIds = (allFront50PipelineConfigIds + allOrcaPipelineConfigIds).unique()
    }

    List<PipelineExecution> allPipelineExecutions = []

    if (this.configurationProperties.getOptimizeExecutionRetrieval()) {
      allPipelineExecutions.addAll(
          optimizedGetPipelineExecutions(application, allFront50PipelineConfigIds, executionCriteria)
      )
    } else {
      allPipelineExecutions = Observable.merge(allFront50PipelineConfigIds.collect {
        log.debug("processing pipeline config id: $it")
        executionRepository.retrievePipelinesForPipelineConfigId(it, executionCriteria)
      }).subscribeOn(Schedulers.io()).toList().blockingGet()
    }

    allPipelineExecutions.sort(startTimeOrId)
    if (!expand) {
      log.debug("unexpanding pipeline executions")
      unexpandPipelineExecutions(allPipelineExecutions)
    }

    log.debug("filtering pipelines by history")
    return filterPipelinesByHistoryCutoff(allPipelineExecutions, limit)
  }

  private static void validateSearchForPipelinesByTriggerParameters(long triggerTimeStartBoundary, long triggerTimeEndBoundary, int startIndex, int size) {
    if (triggerTimeStartBoundary < 0) {
      throw new IllegalArgumentException(String.format("triggerTimeStartBoundary must be >= 0: triggerTimeStartBoundary=%s", triggerTimeStartBoundary))
    }
    if (triggerTimeEndBoundary < 0) {
      throw new IllegalArgumentException(String.format("triggerTimeEndBoundary must be >= 0: triggerTimeEndBoundary=%s", triggerTimeEndBoundary))
    }
    if (triggerTimeStartBoundary > triggerTimeEndBoundary) {
      throw new IllegalArgumentException(String.format("triggerTimeStartBoundary must be <= triggerTimeEndBoundary: triggerTimeStartBoundary=%s, triggerTimeEndBoundary=%s", triggerTimeStartBoundary, triggerTimeEndBoundary))
    }
    if (startIndex < 0) {
      throw new IllegalArgumentException(String.format("startIndex must be >= 0: startIndex=%s", startIndex))
    }
    if (size <= 0) {
      throw new IllegalArgumentException(String.format("size must be > 0: size=%s", size))
    }
  }

  private Map decodeTriggerParams(String encodedTriggerParams) {
    Map triggerParams
    if (encodedTriggerParams != null) {
      try {
        byte[] decoded = Base64.getDecoder().decode(encodedTriggerParams)
        String str = new String(decoded, Charset.forName("UTF-8"))
        triggerParams = mapper.readValue(str, Map.class)
      } catch (Exception e) {
        throw new IllegalArgumentException("Failed to parse encoded trigger", e)
      }
    } else {
      triggerParams = new HashMap()
    }
    return Collections.unmodifiableMap(triggerParams)
  }

  private static void clearTriggerStages(Map trigger) {
    if (trigger.type?.toLowerCase() != "pipeline") {
      return
    }
    ((List) trigger.parentExecution.stages).clear()
    if (trigger.parentExecution.trigger.type.toLowerCase() == "pipeline") {
      clearTriggerStages((Map) trigger.parentExecution.trigger)
    }
  }

  private List<PipelineExecution> filterPipelinesByHistoryCutoff(List<PipelineExecution> pipelines, int limit) {
    // TODO-AJ The eventual goal is to return `allPipelines` without the need to group + filter below (WIP)
    def cutoffTime = clock.instant().minus(this.configurationProperties.getDaysOfExecutionHistory(), DAYS).toEpochMilli()

    def pipelinesSatisfyingCutoff = []
    pipelines.groupBy {
      it.pipelineConfigId
    }.values().each { List<PipelineExecution> pipelinesGroup ->
      def sortedPipelinesGroup = pipelinesGroup.sort(startTimeOrId).reverse()
      def recentPipelines = sortedPipelinesGroup.findAll {
        !it.startTime || it.startTime > cutoffTime
      }
      if (!recentPipelines && sortedPipelinesGroup) {
        // no pipeline executions within `this.configurationProperties.getDaysOfExecutionHistory()` so include
        // the first `this.configurationProperties.numberOfOldPipelineExecutionsToInclude()`
        def upperBounds = Math.min(sortedPipelinesGroup.size(), this.getConfigurationProperties().getNumberOfOldPipelineExecutionsToInclude()) - 1
        recentPipelines = sortedPipelinesGroup[0..upperBounds]
      }

      pipelinesSatisfyingCutoff.addAll(recentPipelines.subList(0, Math.min(recentPipelines.size(), limit)))
    }

    return pipelinesSatisfyingCutoff.sort(startTimeOrId)
  }
  // TODO(joonlim): Consider adding expand flag to RedisExecutionRepository's buildExecution method so that
  // these fields are never added in the first place.
  private static unexpandPipelineExecutions(List<PipelineExecution> pipelineExecutions) {
    pipelineExecutions.each { pipelineExecution ->
      clearTriggerStages(pipelineExecution.trigger.other) // remove from the "other" field - that is what Jackson works against
      pipelineExecution.getStages().each { stage ->
        if (stage.context?.containsKey("group")) {
          // TODO: consider making "group" a top-level field on the Stage model
          // for now, retain group in the context, as it is needed for collapsing templated pipelines in the UI
          stage.context = [group: stage.context.group]
        } else {
          stage.context = [:]
        }
        stage.outputs = [:]
        stage.tasks = []
      }
    }
  }

  private static Closure startTimeOrId = { a, b ->
    def aStartTime = a.startTime ?: 0
    def bStartTime = b.startTime ?: 0

    return aStartTime <=> bStartTime ?: b.id <=> a.id
  }

  static boolean shouldReplace(Map.Entry<String, Object> entry, Map variables) {
    // a duplicate key with an empty value should
    // not overwrite a previous key with a non empty value
    return isNullOrEmpty(variables[entry.key]) || !isNullOrEmpty(entry.value)
  }

  private OrchestrationViewModel convert(PipelineExecution orchestration) {
    def variables = [:]
    for (stage in orchestration.stages) {
      for (entry in stage.context.entrySet()) {
        if (shouldReplace(entry, variables)) {
          variables[entry.key] = entry.value
        }
      }
    }
    new OrchestrationViewModel(
      id: orchestration.id,
      name: orchestration.description,
      application: orchestration.application,
      status: orchestration.getStatus(),
      variables: variables.collect { key, value ->
        [
          "key"  : key,
          "value": value
        ]
      },
      steps: orchestration.stages.tasks.flatten(),
      buildTime: orchestration.buildTime,
      startTime: orchestration.startTime,
      endTime: orchestration.endTime,
      execution: orchestration
    )
  }

  @PostAuthorize("hasPermission(returnObject.application, 'APPLICATION', 'READ')")
  private List<String> getPipelineConfigIdsOfReadableApplications(String pipelineName = null) {
    List<String> applicationNames = Retrofit2SyncCall.execute(front50Service.getAllApplications())*.name as List<String>
    List<String> pipelineConfigIds = applicationNames.stream()
      .map { applicationName ->
        List<Map<String, Object>> pipelines = Retrofit2SyncCall.execute(front50Service.getPipelines(applicationName, false))
        if (pipelineName != null && pipelineName != "") {
          pipelines = pipelines.findAll { pipelineName.equals(it.get("name")) }
        }
        return pipelines*.id as List<String>
      }
      .flatMap { c -> c.stream() }
      .collect(Collectors.toList())

    return pipelineConfigIds
  }

  private static boolean isNullOrEmpty(Object value) {
    if (value == null) {
      return true
    } else if (value instanceof Collection) {
      return value.isEmpty()
    } else if (value instanceof String) {
      return value.length() == 0
    } else if (value == [:]) {
      return true
    }
    return false
  }

  @VisibleForTesting
  private static boolean checkObjectMatchesSubset(Object object, Object subset) {
    if (String.isInstance(object) && String.isInstance(subset)) {
      return checkStringMatchesSubset((String) object, (String) subset)
    } else if (Map.isInstance(object) && Map.isInstance(subset)) {
      return checkMapMatchesSubset((Map) object, (Map) subset)
    } else if (Collection.isInstance(object) && Collection.isInstance(subset)) {
      return checkCollectionMatchesSubset((Collection) object, (Collection) subset)
    } else {
      return object == subset
    }
  }

  private static boolean checkStringMatchesSubset(String string, String subset) {
    // string matches subset if the former equals the latter (case-insensitive) OR if the former
    // matches the latter as a regular expression
    return string.equalsIgnoreCase(subset) ||
      string.matches(subset)
  }

  private static boolean checkMapMatchesSubset(Map map, Map subset) {
    // map matches subset if the former contains all keys of the latter and their values match
    for (Object key : subset.keySet()) {
      if (!checkObjectMatchesSubset(map.get(key), subset.get(key))) {
        return false
      }
    }
    return true
  }

  private static boolean checkCollectionMatchesSubset(Collection collection, Collection subset) {
    // collection matches subset if the former has a unique element that matches each element of the
    // latter.
    //   * this means that an item in subset may not match to more than one item in object, which
    //     means that we should check every permutation of object to avoid greedily stopping
    //     on the first item that matches.
    //     e.g., Given,
    //             collection: [ { "name": "a", "version": "1" }, { "name": "a" } ]
    //           Without checking all permutations, this will match:
    //             subset: [ { "name": "a", "version": "1" }, { "name": "a" } ]
    //           but will not match:
    //             subset: [ { "name": "a" }, { "name", "version": "1" } ]
    //           because the first item in subset will greedily match the first item in collection,
    //           leaving the second items in both, which do not match. This is fixed by checking
    //           all permutations of object.
    if (subset.size() > collection.size()) {
      return false
    }
    if (subset.isEmpty()) {
      return true
    }

    PermutationGenerator subsetPermutations = new PermutationGenerator(subset)
    for (List subsetPermutation : subsetPermutations) {
      List collectionCopy = new ArrayList(collection) // copy this because we will be removing items
      boolean matchedAllItems = true

      for (Object subsetItem : subsetPermutation) {
        boolean matchedItem = false
        for (int i = 0; i < collectionCopy.size(); i++) {
          Object collectionItem = collectionCopy.get(i)
          if (checkObjectMatchesSubset(collectionItem, subsetItem)) {
            collectionCopy.remove(i) // remove to make sure to not match the same item more than once
            matchedItem = true
            break
          }
        }

        if (!matchedItem) {
          matchedAllItems = false
          break
        }
      }

      if (matchedAllItems) {
        return true
      }
    }
    // Failed to match for all permutations
    return false
  }

  /**
   *   this optimized flow speeds up the execution retrieval process for all pipelines in an application. It
   *   does it in three steps:
   *<p>
   *  1. It compares the list of pipeline config ids obtained from front50 with what is stored in the orca db itself.
   *      Rationale: We can ignore those process config ids that have no executions. The absence of a pipeline config
   *      id from the orca db indicates the same. So to reduce the number of config ids to process, we
   *      intersect the result obtained from front50 and orca db, which gives us the reduced list.
   *      Note: this could be further optimized by cutting front50 out from the picture completely.
   *      But I do not know what other side-effects that may cause, hence I am going ahead with the above logic.
   *
   *<p>
   *   2. It then uses the list of pipeline config ids obtained from step 1 and gets all the valid executions
   *   associated with each one of them. The valid executions are found after applying the execution criteria.
   *
   *<p>
   *   3. It then processes n pipeline executions at a time to retrieve the complete execution details. In addition,
   *      we make use of a configured thread pool to process multiple batches of n executions in parallel.
   */
  private List<PipelineExecution> optimizedGetPipelineExecutions(String application,
  List<String> front50PipelineConfigIds, ExecutionCriteria executionCriteria) {
    List<PipelineExecution> finalResult = []
    log.info("running optimized execution retrieval process with: " +
        "${this.configurationProperties.getMaxExecutionRetrievalThreads()} threads and processing" +
        " ${this.configurationProperties.getMaxNumberOfPipelineExecutionsToProcess()} pipeline executions at a time")

    List<String> commonPipelineConfigIdsInFront50AndOrca
    try {
      List<String> allOrcaPipelineConfigIds = executionRepository.retrievePipelineConfigIdsForApplication(application)
      log.info("found ${allOrcaPipelineConfigIds.size()} pipeline config ids for application: $application in orca")
      commonPipelineConfigIdsInFront50AndOrca = front50PipelineConfigIds.intersect(allOrcaPipelineConfigIds)
      log.info("found ${commonPipelineConfigIdsInFront50AndOrca.size()} pipeline config ids that are common in orca " +
          "and front50 for application: $application. " +
          "Saved ${front50PipelineConfigIds.size() - commonPipelineConfigIdsInFront50AndOrca.size()} extra pipeline " +
          "config id queries")
    } catch (Exception e) {
      log.warn("retrieving pipeline config ids from orca db failed. using the result obtained from front50 ", e)
      commonPipelineConfigIdsInFront50AndOrca = front50PipelineConfigIds
    }

    if (commonPipelineConfigIdsInFront50AndOrca.size() == 0 ) {
      log.info("no pipeline config ids found.")
      return finalResult
    }

    // get complete list of executions based on the execution criteria
    log.info("filtering pipeline executions based on the execution criteria: " +
        "limit: ${executionCriteria.getPageSize()}, statuses: ${executionCriteria.getStatuses()}")
    List<String> filteredPipelineExecutionIds = executionRepository.retrieveAndFilterPipelineExecutionIdsForApplication(
        application,
        commonPipelineConfigIdsInFront50AndOrca,
        executionCriteria
    )
    if (filteredPipelineExecutionIds.size() == 0) {
      log.info("no pipeline executions found")
      return finalResult
    }

    // need to define a new executor service since we want a dedicated set of threads to be made available for every
    // new request for performance reasons
    ExecutorService executorService = Executors.newFixedThreadPool(
        this.configurationProperties.getMaxExecutionRetrievalThreads(),
        new ThreadFactoryBuilder()
            .setNameFormat("application-" + application  + "-%d")
            .build())

    try {
      List<Future<Collection<PipelineExecution>>> futures = new ArrayList<>(filteredPipelineExecutionIds.size())
      log.info("processing ${filteredPipelineExecutionIds.size()} pipeline executions")

      // process a chunk of the executions at a time
      filteredPipelineExecutionIds
          .collate(this.configurationProperties.getMaxNumberOfPipelineExecutionsToProcess())
          .each { List<String> chunkedExecutions ->
            futures.add(executorService.submit({
              try {
                List<PipelineExecution> result = executionRepository.retrievePipelineExecutionDetailsForApplication(
                    application,
                    chunkedExecutions,
                    this.configurationProperties.getExecutionRetrievalTimeoutSeconds()
                )
                log.debug("completed execution retrieval for ${result.size()} executions")
                return result
              } catch (Exception e) { // handle exceptions such as query timeouts etc.
                log.error("error occurred while retrieving these executions: ${chunkedExecutions.toString()} " +
                    "for application: ${application}.", e)
                // in case of errors, this will return partial results. We are going with this best-effort approach
                // because the UI keeps refreshing the executions view frequently. Hence, the user will eventually see
                // these executions via one of the subsequent calls. Partial data is better than an exception at this
                // point since the latter will result in a UI devoid of any executions.
                //
                return []
              }
            } as Callable<Collection<PipelineExecution>>))
          }

      futures.each { Future<Collection<PipelineExecution>> future -> finalResult.addAll(future.get()) }
      return finalResult
    } finally {
      try {
        executorService.shutdownNow()   // attempt to shutdown the executor service
      } catch (Exception e) {
        log.error("shutting down the executor service failed", e)
      }
    }
  }

  @InheritConstructors
  @ResponseStatus(HttpStatus.NOT_IMPLEMENTED)
  private static class FeatureNotEnabledException extends RuntimeException {}

  @ResponseStatus(HttpStatus.CONFLICT)
  private static class CannotDeleteRunningExecution extends RuntimeException {
    CannotDeleteRunningExecution(ExecutionType type, String id) {
      super("Cannot delete a running $type, please cancel it first.")
    }
  }

  @InheritConstructors
  @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
  private static class CannotUpdateExecutionStage extends RuntimeException {}
}
