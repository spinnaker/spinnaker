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

import lombok.Builder;
import lombok.Value;

/**
 * The execution that started this one. {@code relation} is "stage" or "trigger". When the caller
 * cannot read the parent's application only {@code relation} and {@code denied} are set.
 */
@Value
@Builder
public class ParentSummary {
  String executionId;
  String application;
  String stageId;
  String relation;
  boolean denied;
}
