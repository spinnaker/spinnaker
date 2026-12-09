/*
 * Copyright 2026 Harness, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.rosco.manifests.kustomize;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.netflix.spinnaker.rosco.api.BakeStatus;
import com.netflix.spinnaker.rosco.jobs.BakeRecipe;
import com.netflix.spinnaker.rosco.jobs.JobExecutor;
import com.netflix.spinnaker.rosco.manifests.BakeManifestRequest.TemplateRenderer;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class KustomizeBakeManifestServiceTest {
  private final KustomizeTemplateUtils templateUtils = mock(KustomizeTemplateUtils.class);
  private final JobExecutor jobExecutor = mock(JobExecutor.class);
  private final KustomizeBakeManifestService service =
      new KustomizeBakeManifestService(templateUtils, jobExecutor);

  private final Logger serviceLogger =
      (Logger) LoggerFactory.getLogger(KustomizeBakeManifestService.class);
  private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();

  @BeforeEach
  void setUp() throws Exception {
    BakeRecipe recipe = new BakeRecipe();
    recipe.setCommand(List.of("kustomize", "build", "/tmp/dir"));
    when(templateUtils.buildBakeRecipe(any(), any())).thenReturn(recipe);

    BakeStatus status = new BakeStatus();
    status.setState(BakeStatus.State.COMPLETED);
    status.setResult(BakeStatus.Result.SUCCESS);
    status.setOutputContent("kind: ConfigMap");
    when(jobExecutor.startJob(any())).thenReturn("job-id");
    when(jobExecutor.updateJob("job-id")).thenReturn(status);

    logAppender.start();
    serviceLogger.addAppender(logAppender);
  }

  @AfterEach
  void tearDown() {
    serviceLogger.detachAppender(logAppender);
  }

  @Test
  void bakingWithKustomize4LogsADeprecationWarning() throws Exception {
    service.bake(request(TemplateRenderer.KUSTOMIZE4));

    assertThat(logAppender.list)
        .filteredOn(event -> event.getLevel() == Level.WARN)
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.getFormattedMessage())
                    .contains("KUSTOMIZE4")
                    .contains("deprecated")
                    .contains("2027.1.x")
                    .contains("KUSTOMIZE5"));
  }

  @Test
  void bakingWithKustomize5DoesNotLogAWarning() throws Exception {
    service.bake(request(TemplateRenderer.KUSTOMIZE5));

    assertThat(logAppender.list).filteredOn(event -> event.getLevel() == Level.WARN).isEmpty();
  }

  private static KustomizeBakeManifestRequest request(TemplateRenderer renderer) {
    KustomizeBakeManifestRequest request = new KustomizeBakeManifestRequest();
    request.setTemplateRenderer(renderer);
    request.setOutputName("name");
    request.setOutputArtifactName("artifact");
    return request;
  }
}
