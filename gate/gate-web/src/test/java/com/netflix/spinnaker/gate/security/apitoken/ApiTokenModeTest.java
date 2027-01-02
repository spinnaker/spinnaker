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

package com.netflix.spinnaker.gate.security.apitoken;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.mock.env.MockEnvironment;

/**
 * Pins the SpEL guards in {@link ApiTokenMode} to the mode semantics they are meant to express.
 *
 * <p>Bean registration is driven by the {@code *_ENABLED_EXPRESSION} strings rather than by the
 * enum methods, because annotations need compile-time constants. That leaves two encodings of the
 * same rule which could otherwise drift apart silently, so these tests evaluate the strings the
 * same way {@code OnExpressionCondition} does — resolve placeholders against the environment, then
 * evaluate as SpEL — and compare the result against the mode.
 */
class ApiTokenModeTest {

  @Test
  @DisplayName("authentication guard is false only for ui")
  void authenticationGuardMatchesMode() {
    for (ApiTokenMode mode : ApiTokenMode.values()) {
      assertThat(evaluate(ApiTokenMode.AUTHENTICATION_ENABLED_EXPRESSION, mode.name()))
          .as("authentication enabled for mode %s", mode)
          .isEqualTo(mode != ApiTokenMode.UI);
    }
  }

  @Test
  @DisplayName("management guard agrees with isManagementEnabled() for every mode")
  void managementGuardMatchesMode() {
    for (ApiTokenMode mode : ApiTokenMode.values()) {
      assertThat(evaluate(ApiTokenMode.MANAGEMENT_ENABLED_EXPRESSION, mode.name()))
          .as("management enabled for mode %s", mode)
          .isEqualTo(mode.isManagementEnabled());
    }
  }

  @Test
  @DisplayName(
      "with the property unset both guards fall back to the same mode as ApiTokenProperties, so the"
          + " placeholder default and the field default cannot drift")
  void defaultsAgreeWithPropertiesDefault() {
    ApiTokenMode fieldDefault = new ApiTokenProperties().getMode();

    assertThat(evaluate(ApiTokenMode.AUTHENTICATION_ENABLED_EXPRESSION, null))
        .isEqualTo(fieldDefault != ApiTokenMode.UI);
    assertThat(evaluate(ApiTokenMode.MANAGEMENT_ENABLED_EXPRESSION, null))
        .isEqualTo(fieldDefault.isManagementEnabled());
  }

  @Test
  @DisplayName("guards match the mode case-insensitively, as relaxed binding does")
  void guardsAreCaseInsensitive() {
    for (String written : new String[] {"ui", "UI", "Ui"}) {
      assertThat(evaluate(ApiTokenMode.AUTHENTICATION_ENABLED_EXPRESSION, written))
          .as("api-tokens.mode=%s must disable token authentication", written)
          .isFalse();
    }
  }

  /**
   * Mirrors {@code OnExpressionCondition}: resolve {@code ${...}} against the environment first,
   * then evaluate what is left as SpEL.
   *
   * @param mode value for {@code api-tokens.mode}, or {@code null} to leave the property unset
   */
  private static boolean evaluate(String expression, String mode) {
    MockEnvironment environment = new MockEnvironment();
    if (mode != null) {
      environment.setProperty("api-tokens.mode", mode);
    }
    String resolved = environment.resolvePlaceholders(expression);
    return Boolean.TRUE.equals(
        new SpelExpressionParser().parseExpression(resolved).getValue(Boolean.class));
  }
}
