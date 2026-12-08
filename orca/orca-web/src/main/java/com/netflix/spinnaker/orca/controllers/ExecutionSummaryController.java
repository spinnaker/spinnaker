/*
 * Copyright 2026 Harness, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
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

package com.netflix.spinnaker.orca.controllers;

import static com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE;

import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution;
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionNotFoundException;
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository;
import com.netflix.spinnaker.orca.pipeline.persistence.ExecutionRepository.ExecutionCriteria;
import com.netflix.spinnaker.orca.pipeline.summary.ExecutionSummary;
import com.netflix.spinnaker.orca.pipeline.summary.ExecutionSummaryPage;
import com.netflix.spinnaker.orca.pipeline.summary.ExecutionSummaryProjector;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.PermissionEvaluator;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Alpha: a bounded summary of an application's pipeline executions (execution summary plan, 3.1).
 *
 * <p>The summaries are computed on the fly from fully loaded executions, so Orca does not read less
 * than it does for {@code /applications/{application}/pipelines}; what leaves Orca is small and
 * independent of what the pipelines carry. Off unless {@code pipelines.execution-summary.enabled}
 * is true, in which case the endpoint does not exist (404).
 *
 * <p>Authorization is READ on the path application, and executions of other applications are
 * dropped from the results. A summary's {@code parent} and {@code rootExecutionId} can belong to
 * another application, so they are named only when the caller can also read that application
 * (otherwise {@code parent.denied} is set and the root is null), as the execution graph plan (3.9)
 * does per node.
 */
@Slf4j
@RestController
@ConditionalOnProperty(value = "pipelines.execution-summary.enabled", matchIfMissing = false)
public class ExecutionSummaryController {
  static final int MAX_IDS = 100;
  static final int MAX_LIMIT = 100;
  static final int DEFAULT_PAGE_SIZE = 25;
  static final int MAX_PAGE_SIZE = 100;

  private final TaskController taskController;
  private final ExecutionRepository executionRepository;
  private final PermissionEvaluator permissionEvaluator;
  private final Clock clock = Clock.systemUTC();

  public ExecutionSummaryController(
      TaskController taskController,
      ExecutionRepository executionRepository,
      PermissionEvaluator permissionEvaluator) {
    this.taskController = taskController;
    this.executionRepository = executionRepository;
    this.permissionEvaluator = permissionEvaluator;
  }

  /**
   * @param limit maximum executions per pipeline config, as for the full listing
   * @param statuses CSV of execution statuses to include
   * @param pipelineConfigIds CSV of pipeline config ids; when absent the application's pipelines
   *     and strategies are resolved through front50, as for the full listing
   * @param ids CSV of execution ids to fetch (at most {@value #MAX_IDS}); executions that do not
   *     belong to {@code application} are omitted
   * @param pageSize executions per page (at most {@value #MAX_PAGE_SIZE}), newest first
   * @param cursor the {@code nextCursor} of the previous page; pages walk the executions fetched
   *     for this request, which {@code limit} bounds per pipeline config
   * @param since epoch millis; only executions changed since then or still active
   */
  @PreAuthorize("hasPermission(#application, 'APPLICATION', 'READ')")
  @GetMapping("/v2/applications/{application}/pipelines/summary")
  public ExecutionSummaryPage getSummaries(
      @PathVariable String application,
      @RequestParam(value = "limit", defaultValue = "5") int limit,
      @RequestParam(value = "statuses", required = false) String statuses,
      @RequestParam(value = "pipelineConfigIds", required = false) String pipelineConfigIds,
      @RequestParam(value = "ids", required = false) String ids,
      @RequestParam(value = "since", required = false) Long since,
      @RequestParam(value = "pageSize", defaultValue = "" + DEFAULT_PAGE_SIZE) int pageSize,
      @RequestParam(value = "cursor", required = false) String cursor) {
    long serverTime = clock.millis();
    if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "pageSize must be between 1 and " + MAX_PAGE_SIZE);
    }
    Position after = hasText(cursor) ? Position.decode(cursor) : null;
    if (limit < 0 || limit > MAX_LIMIT) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "limit must be between 0 and " + MAX_LIMIT);
    }

    List<PipelineExecution> executions;
    if (hasText(ids)) {
      executions = retrieveByIds(application, csv(ids), csv(statuses));
    } else if (hasText(pipelineConfigIds)) {
      executions = retrieveByConfigIds(application, csv(pipelineConfigIds), csv(statuses), limit);
    } else {
      executions =
          taskController.getPipelinesForApplication(
              application, limit, statuses, true, null, null, false);
    }

    List<PipelineExecution> matching =
        executions.stream()
            .filter(execution -> application.equals(execution.getApplication()))
            .filter(execution -> changedSince(execution, since))
            .sorted(NEWEST_FIRST)
            .filter(execution -> after == null || Position.of(execution).isAfter(after))
            .limit(pageSize + 1L)
            .collect(Collectors.toList());

    boolean more = matching.size() > pageSize;
    List<PipelineExecution> page = more ? matching.subList(0, pageSize) : matching;
    Predicate<String> canRead = readableApplications(application);
    List<ExecutionSummary> items =
        page.stream()
            .map(execution -> ExecutionSummaryProjector.project(execution, canRead))
            .collect(Collectors.toList());
    String nextCursor = more ? Position.of(page.get(page.size() - 1)).encode() : null;
    return new ExecutionSummaryPage(items, serverTime, nextCursor);
  }

  private List<PipelineExecution> retrieveByIds(
      String application, Set<String> ids, Set<String> statuses) {
    if (ids.size() > MAX_IDS) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "at most " + MAX_IDS + " ids per request");
    }
    List<PipelineExecution> executions = new ArrayList<>();
    for (String id : ids) {
      try {
        PipelineExecution execution = executionRepository.retrieve(PIPELINE, id);
        if (statuses.isEmpty() || statuses.contains(execution.getStatus().toString())) {
          executions.add(execution);
        }
      } catch (ExecutionNotFoundException e) {
        log.debug("Execution {} requested for summary of {} not found", id, application);
      }
    }
    return executions;
  }

  private List<PipelineExecution> retrieveByConfigIds(
      String application, Set<String> configIds, Set<String> statuses, int limit) {
    ExecutionCriteria criteria = new ExecutionCriteria().setPageSize(limit);
    if (!statuses.isEmpty()) {
      criteria.setStatuses(statuses);
    }
    List<PipelineExecution> executions = new ArrayList<>();
    for (String configId : configIds) {
      executions.addAll(
          executionRepository
              .retrievePipelinesForPipelineConfigId(configId, criteria)
              .toList()
              .blockingGet());
    }
    return executions;
  }

  /**
   * Whether the caller may READ an application, by the same check as {@code @PreAuthorize}. A
   * parent or root execution can belong to another application, so each distinct application is
   * checked once per request; the path application was authorized by the method annotation.
   */
  private Predicate<String> readableApplications(String application) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    Map<String, Boolean> cache = new HashMap<>();
    cache.put(application, true);
    return other ->
        other != null
            && cache.computeIfAbsent(
                other,
                name ->
                    permissionEvaluator.hasPermission(authentication, name, "APPLICATION", "READ"));
  }

  /** Newest first by build time (executions without one last), ties broken by id. */
  private static final Comparator<PipelineExecution> NEWEST_FIRST =
      Comparator.comparing(
              (PipelineExecution e) -> e.getBuildTime() == null ? Long.MIN_VALUE : e.getBuildTime())
          .thenComparing(PipelineExecution::getId)
          .reversed();

  private record Position(long buildTime, String id) {
    static Position of(PipelineExecution execution) {
      return new Position(
          execution.getBuildTime() == null ? Long.MIN_VALUE : execution.getBuildTime(),
          execution.getId());
    }

    boolean isAfter(Position other) {
      return buildTime < other.buildTime
          || (buildTime == other.buildTime && id.compareTo(other.id) < 0);
    }

    String encode() {
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString((buildTime + ":" + id).getBytes(StandardCharsets.UTF_8));
    }

    static Position decode(String cursor) {
      try {
        String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        int colon = raw.indexOf(':');
        return new Position(Long.parseLong(raw.substring(0, colon)), raw.substring(colon + 1));
      } catch (RuntimeException e) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid cursor");
      }
    }
  }

  private static boolean changedSince(PipelineExecution execution, Long since) {
    if (since == null || !execution.getStatus().isComplete()) {
      return true;
    }
    return Arrays.stream(
            new Long[] {execution.getBuildTime(), execution.getStartTime(), execution.getEndTime()})
        .filter(Objects::nonNull)
        .anyMatch(time -> time >= since);
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }

  private static Set<String> csv(String value) {
    if (!hasText(value)) {
      return Set.of();
    }
    return Arrays.stream(value.split(","))
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }
}
