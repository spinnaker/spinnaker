/*
 * Copyright 2026 DoorDash, Inc.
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

package com.netflix.spinnaker.orca.clouddriver.tasks.manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.orca.jackson.OrcaObjectMapper;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class WaitForManifestStableContextTest {

  /**
   * Mirror the production mapper: Orca uses {@link OrcaObjectMapper} (with {@code Jdk8Module},
   * unknown-properties tolerated, etc.) when calling {@code stage.mapTo(...)}, so tests must too.
   */
  private final ObjectMapper mapper = OrcaObjectMapper.newInstance();

  /**
   * Regression for a Jackson deserialization failure that surfaced when RunTaskHandler's catch
   * block stored a DefaultExceptionHandler response into the stage context. {@code
   * DefaultExceptionHandler} writes a {@code stackTrace} String alongside the {@code errors} list,
   * producing a heterogeneous {@code details} map; an earlier narrow type ({@code Map<String,
   * List<String>>}) caused
   *
   * <pre>
   *   Cannot construct instance of java.util.ArrayList ... no String-argument
   *   constructor/factory method to deserialize from String value
   *   ('java.lang.InterruptedException: sleep interrupted ...')
   *   at ... WaitForManifestStableContext$Exception["details"]
   *           -> java.util.LinkedHashMap["stackTrace"]
   * </pre>
   */
  @Test
  void deserializesHeterogeneousExceptionDetailsWithStackTraceString() {
    String json =
        "{\n"
            + "  \"exception\": {\n"
            + "    \"details\": {\n"
            + "      \"errors\": [\"could not stabilize\"],\n"
            + "      \"stackTrace\":"
            + " \"java.lang.InterruptedException: sleep interrupted\\n  at"
            + " java.base/java.lang.Thread.sleep(Native Method)\"\n"
            + "    }\n"
            + "  }\n"
            + "}";

    assertThatCode(() -> mapper.readValue(json, WaitForManifestStableContext.class))
        .doesNotThrowAnyException();
  }

  @Test
  void exposesErrorsListFromExceptionDetails() throws IOException {
    String json =
        "{\n"
            + "  \"exception\": {\n"
            + "    \"details\": {\n"
            + "      \"errors\": [\"manifest A failed\", \"manifest B failed\"],\n"
            + "      \"stackTrace\": \"...\"\n"
            + "    }\n"
            + "  }\n"
            + "}";

    WaitForManifestStableContext ctx = mapper.readValue(json, WaitForManifestStableContext.class);

    assertThat(ctx.getFailureMessages()).containsExactly("manifest A failed", "manifest B failed");
  }

  @Test
  void emptyContextProducesEmptyFailureMessages() throws IOException {
    WaitForManifestStableContext ctx = mapper.readValue("{}", WaitForManifestStableContext.class);

    assertThat(ctx.getFailureMessages()).isEmpty();
    assertThat(ctx.getMessages()).isEmpty();
    assertThat(ctx.getStableManifests()).isEmpty();
    assertThat(ctx.getFailedManifests()).isEmpty();
  }

  @Test
  void exceptionWithoutErrorsKeyYieldsEmptyFailureMessages() throws IOException {
    String json =
        "{\n"
            + "  \"exception\": {\n"
            + "    \"details\": {\n"
            + "      \"stackTrace\": \"java.lang.InterruptedException\"\n"
            + "    }\n"
            + "  }\n"
            + "}";

    WaitForManifestStableContext ctx = mapper.readValue(json, WaitForManifestStableContext.class);

    assertThat(ctx.getFailureMessages()).isEmpty();
  }

  /**
   * Handler-specific extras beyond {@code error}/{@code errors}/{@code stackTrace} (e.g.
   * SpinnakerServerExceptionHandler adds {@code rootException}, {@code status}, {@code url}, {@code
   * kind}, {@code method}, {@code errorContext}) must not break deserialization.
   */
  @Test
  void handlerSpecificExtraKeysAreIgnored() throws IOException {
    String json =
        "{\n"
            + "  \"exception\": {\n"
            + "    \"details\": {\n"
            + "      \"error\": \"Unexpected Task Failure\",\n"
            + "      \"errors\": [\"something failed\"],\n"
            + "      \"stackTrace\": \"...\",\n"
            + "      \"rootException\": \"java.lang.RuntimeException\",\n"
            + "      \"status\": 500,\n"
            + "      \"url\": \"http://clouddriver/foo\",\n"
            + "      \"kind\": \"http\",\n"
            + "      \"method\": \"POST\",\n"
            + "      \"errorContext\": {\"foo\": \"bar\"}\n"
            + "    }\n"
            + "  }\n"
            + "}";

    WaitForManifestStableContext ctx = mapper.readValue(json, WaitForManifestStableContext.class);

    assertThat(ctx.getFailureMessages()).containsExactly("something failed");
  }
}
