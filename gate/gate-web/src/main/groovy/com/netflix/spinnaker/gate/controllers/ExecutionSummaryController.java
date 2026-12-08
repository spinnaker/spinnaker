/*
 * Copyright 2026 Harness, Inc.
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

package com.netflix.spinnaker.gate.controllers;

import com.netflix.spinnaker.gate.services.internal.OrcaServiceSelector;
import com.netflix.spinnaker.kork.retrofit.Retrofit2SyncCall;
import io.swagger.v3.oas.annotations.Operation;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Alpha: passes Orca's bounded execution summaries (execution summary plan, 3.1) through to Deck.
 * Off unless {@code pipelines.execution-summary.enabled} is true, in which case the endpoint does
 * not exist (404). Orca owns the limits and the shape; Gate authorizes READ on the application, as
 * Orca does again on its side, and forwards only the supported parameters.
 *
 * <p>TODO: typed DTOs instead of {@code Map}, and ETag pass-through (execution summary plan).
 */
@RestController
@ConditionalOnProperty(value = "pipelines.execution-summary.enabled", matchIfMissing = false)
public class ExecutionSummaryController {
  private final OrcaServiceSelector orcaServiceSelector;

  public ExecutionSummaryController(OrcaServiceSelector orcaServiceSelector) {
    this.orcaServiceSelector = orcaServiceSelector;
  }

  @Operation(summary = "Retrieve bounded summaries of an application's pipeline executions")
  // This READ check duplicates the one Orca makes for the same application, and could be removed
  // from Gate to leave Orca as the single enforcement point (as the existing
  // /applications/{application}/pipelines listing does). It is kept deliberately for now:
  //  - it still protects the endpoint if Orca runs with Fiat disabled while Gate has it enabled,
  //  - a denied request never costs an Orca round trip, and
  //  - a summary can name executions of other applications (parent and root); Orca redacts those
  //    unless the caller can read them, and this check is cheap extra insurance. The lookup is a
  //    cached in-memory Fiat permission read.
  // TODO: consider removing this check from Gate once Orca's enforcement is proven in use.
  @PreAuthorize("hasPermission(#application, 'APPLICATION', 'READ')")
  @GetMapping("/applications/{application}/pipelines/summary")
  Map<String, Object> getSummaries(
      @PathVariable("application") String application,
      @RequestParam(value = "limit", required = false) Integer limit,
      @RequestParam(value = "statuses", required = false) String statuses,
      @RequestParam(value = "pipelineConfigIds", required = false) String pipelineConfigIds,
      @RequestParam(value = "ids", required = false) String ids,
      @RequestParam(value = "since", required = false) Long since,
      @RequestParam(value = "pageSize", required = false) Integer pageSize,
      @RequestParam(value = "cursor", required = false) String cursor) {
    return Retrofit2SyncCall.execute(
        orcaServiceSelector
            .select()
            .getExecutionSummaries(
                application, limit, statuses, pipelineConfigIds, ids, since, pageSize, cursor));
  }
}
