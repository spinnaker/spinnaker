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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.gate.services.internal.Front50Service;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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

    assertThat(record.getScope()).isNull();
    assertThat(record.getAllowedPipelines()).isNull();

    Front50Service front50Service = mock(Front50Service.class);
    ApiTokenScopeEnforcer enforcer =
        new ApiTokenScopeEnforcer(front50Service, ApiTokenScopeFixtures.scopes());
    assertThat(enforcer.isAllowed(new MockHttpServletRequest("POST", "/tasks"), record)).isTrue();
    verifyNoInteractions(front50Service);
  }

  @Test
  @DisplayName("scope round-trips, and is omitted from JSON when absent")
  void scopeRoundTrips() throws Exception {
    TokenRecord scoped = objectMapper.readValue(LEGACY_RECORD, TokenRecord.class);
    scoped.setScope("read-only");
    String json = objectMapper.writeValueAsString(scoped);
    assertThat(objectMapper.readValue(json, TokenRecord.class).getScope()).isEqualTo("read-only");

    TokenRecord pipelines = objectMapper.readValue(LEGACY_RECORD, TokenRecord.class);
    pipelines.setAllowedPipelines(List.of("deployToStaging"));
    assertThat(objectMapper.writeValueAsString(pipelines)).doesNotContain("\"scope\"");
  }
}
