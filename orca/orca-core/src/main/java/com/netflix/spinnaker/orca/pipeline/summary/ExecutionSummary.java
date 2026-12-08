/*
 * Copyright 2026 Netflix, Inc.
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

package com.netflix.spinnaker.orca.pipeline.summary;

import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** A pipeline execution without stage context, outputs, tasks, trigger parameters or artifacts. */
@Value
@Builder
public class ExecutionSummary {
  String id;
  String application;
  String name;
  String pipelineConfigId;
  ExecutionStatus status;
  Long buildTime;
  Long startTime;
  Long endTime;
  List<String> failedStageIds;
  ParentSummary parent;
  String canceledBy;
  String cancellationReason;
  boolean limitConcurrent;
  boolean keepWaitingPipelines;
  String user;
  TriggerSummary trigger;
  List<StageSummary> stages;
}
