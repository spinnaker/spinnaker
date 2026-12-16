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

package com.netflix.spinnaker.kork.expressions.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class ExpressionPropertiesTest {

  @Test
  void legacyEvaluationSummaryIsDisabledByDefault() {
    assertThat(bind(Map.of()).getLegacyEvaluationSummary().isEnabled()).isFalse();
  }

  @Test
  void legacyEvaluationSummaryBindsFromConfiguration() {
    ExpressionProperties properties =
        bind(Map.of("expression.legacy-evaluation-summary.enabled", "true"));

    assertThat(properties.getLegacyEvaluationSummary().isEnabled()).isTrue();
  }

  private static ExpressionProperties bind(Map<String, String> config) {
    ExpressionProperties properties = new ExpressionProperties();
    new Binder(new MapConfigurationPropertySource(config))
        .bind("expression", Bindable.ofInstance(properties));
    return properties;
  }
}
