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

package com.netflix.spinnaker.orca.pipeline.summary;

import java.util.List;
import lombok.Builder;
import lombok.Value;

/**
 * A fixed, typed set of values a client needs to render a stage without loading its context. Every
 * field is bounded by {@link ExecutionSummaryProjector}, so the size does not depend on what the
 * stage carries.
 */
@Value
@Builder
public class StageHints {
  List<String> accounts;
  int accountCount;
  List<String> labelLines;
  String failureMessage;
  boolean failureMessageTruncated;
  String childExecutionId;
  int artifactCount;
  int manifestCount;

  /** Expected artifacts the stage refers to in order to run (for example requiredArtifactIds). */
  int requiredArtifactCount;

  /** How many of those no execution-level expected artifact bound to an artifact. */
  int unresolvedArtifactCount;

  /**
   * {@code region/name} of server groups the stage created or acted on, from deploy.server.groups.
   */
  List<String> serverGroups;

  int serverGroupCount;

  /** Configured wait in seconds for a wait stage; the client derives the end from startTime. */
  Long waitSeconds;
}
