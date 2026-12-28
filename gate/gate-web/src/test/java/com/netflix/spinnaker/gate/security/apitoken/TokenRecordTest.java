/*
 * Copyright 2026 DoorDash, Inc.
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

package com.netflix.spinnaker.gate.security.apitoken;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.mock.web.MockHttpServletRequest;

class TokenRecordTest {

  private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json().build();

  private static final String LEGACY_RECORD =
      "{\"id\":\"tok-1\",\"name\":\"ci\",\"hashRef\":\"abc\",\"principalId\":\"ci-bot\","
          + "\"principalType\":\"SERVICE_ACCOUNT\",\"createdAt\":\"2026-01-01T00:00:00Z\"}";

  @Test
  @DisplayName("a record written before scopes existed deserializes as unrestricted")
  void legacyRecordIsUnrestricted() throws Exception {
    TokenRecord record = objectMapper.readValue(LEGACY_RECORD, TokenRecord.class);

    assertThat(record.hasRestriction()).isFalse();
    assertThat(isAllowed(record, "POST", "/tasks")).isTrue();
  }

  @Test
  @DisplayName("scopes round-trip, and are omitted from JSON when absent")
  void scopesRoundTrip() throws Exception {
    TokenRecord record = objectMapper.readValue(LEGACY_RECORD, TokenRecord.class);
    assertThat(objectMapper.writeValueAsString(record)).doesNotContain("cope", "estriction");

    record.setScopes(List.of("read-only", "canary-analysis"));
    TokenRecord reread =
        objectMapper.readValue(objectMapper.writeValueAsString(record), TokenRecord.class);
    assertThat(reread.getScopes()).containsExactly("read-only", "canary-analysis");
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"scope\":\"read-only\"", "\"allowedPipelines\":[\"deployToStaging\"]"})
  @DisplayName("a pre-release restriction survives being rewritten and still denies everything")
  void retiredRestrictionSurvivesRewrite(String field) throws Exception {
    String json = LEGACY_RECORD.replace("}", "," + field + "}");
    TokenRecord record = objectMapper.readValue(json, TokenRecord.class);
    record.setLastUsedAt("2026-01-02T00:00:00Z");
    TokenRecord reread =
        objectMapper.readValue(objectMapper.writeValueAsString(record), TokenRecord.class);

    assertThat(reread.hasRestriction()).isTrue();
    assertThat(isAllowed(reread, "GET", "/auth/user")).isFalse();
  }

  private static boolean isAllowed(TokenRecord record, String method, String path) {
    return new ApiTokenScopeEnforcer(ApiTokenScopeFixtures.scopes())
        .isAllowed(new MockHttpServletRequest(method, path), record);
  }
}
