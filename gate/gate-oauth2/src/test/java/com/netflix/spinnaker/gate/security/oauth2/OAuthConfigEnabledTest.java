/*
 * Copyright 2025 OpsMx, Inc.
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

package com.netflix.spinnaker.gate.security.oauth2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.mock.env.MockEnvironment;

class OAuthConfigEnabledTest {

  private boolean matches(MockEnvironment environment) {
    ConditionContext context = mock(ConditionContext.class);
    when(context.getEnvironment()).thenReturn(environment);
    return new OAuthConfigEnabled().matches(context, mock(AnnotatedTypeMetadata.class));
  }

  @Test
  void matchesWhenAClientRegistrationExists() {
    assertThat(
            matches(
                new MockEnvironment()
                    .withProperty(
                        "spring.security.oauth2.client.registration.test-client.client-id", "id")))
        .isTrue();
  }

  @Test
  void doesNotMatchWithoutClientRegistrations() {
    assertThat(matches(new MockEnvironment().withProperty("some.other.property", "value")))
        .isFalse();
  }
}
