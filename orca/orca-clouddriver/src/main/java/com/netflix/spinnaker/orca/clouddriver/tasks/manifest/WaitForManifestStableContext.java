/*
 * Copyright 2019 Cerner Corporation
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
 *
 */

package com.netflix.spinnaker.orca.clouddriver.tasks.manifest;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Getter;

@Getter
public class WaitForManifestStableContext extends HashMap<String, Object> {

  private final List<String> messages;
  private final List<String> failureMessages;
  private final List<Map<String, String>> stableManifests;
  private final List<Map<String, String>> failedManifests;
  private final List warnings;
  private final List<Object> events;
  private final boolean includeEvents;

  // There does not seem to be a way to auto-generate a constructor using our current version of
  // Lombok (1.16.20) that
  // Jackson can use to deserialize.
  public WaitForManifestStableContext(
      @JsonProperty("messages") Optional<List<String>> messages,
      @JsonProperty("exception") Optional<Exception> exception,
      @JsonProperty("stableManifests") Optional<List<Map<String, String>>> stableManifests,
      @JsonProperty("failedManifests") Optional<List<Map<String, String>>> failedManifests,
      @JsonProperty("warnings") Optional<List> warnings,
      @JsonProperty("events") Optional<List<Object>> events,
      @JsonProperty("includeEvents") Optional<Boolean> includeEvents) {
    this.messages = messages.orElseGet(ArrayList::new);
    this.failureMessages =
        exception
            .flatMap(e -> e.getDetails().map(ExceptionDetails::getErrors))
            .orElseGet(ArrayList::new);
    this.stableManifests = stableManifests.orElseGet(ArrayList::new);
    this.failedManifests = failedManifests.orElseGet(ArrayList::new);
    this.warnings = warnings.orElseGet(ArrayList::new);
    this.events = events.orElseGet(ArrayList::new);
    this.includeEvents = includeEvents.orElse(false);
  }

  public List<Map<String, String>> getCompletedManifests() {
    return Stream.concat(stableManifests.stream(), failedManifests.stream())
        .collect(Collectors.toList());
  }

  @Getter
  private static class Exception {
    private final Optional<ExceptionDetails> details;

    public Exception(@JsonProperty("details") Optional<ExceptionDetails> details) {
      this.details = details;
    }
  }

  /**
   * The part of the {@code details} map written by orca's {@code ExceptionHandler} implementations
   * that this context needs. Handlers also write values that are not lists, such as the {@code
   * stackTrace} String from {@code DefaultExceptionHandler}, so everything except {@code errors} is
   * ignored.
   */
  @Getter
  @JsonIgnoreProperties(ignoreUnknown = true)
  private static class ExceptionDetails {
    private final List<String> errors;

    public ExceptionDetails(@JsonProperty("errors") Optional<List<String>> errors) {
      this.errors = errors.orElseGet(ArrayList::new);
    }
  }
}
