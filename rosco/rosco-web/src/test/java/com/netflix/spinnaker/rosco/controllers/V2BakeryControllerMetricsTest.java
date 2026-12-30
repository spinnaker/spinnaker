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
package com.netflix.spinnaker.rosco.controllers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.kork.artifacts.model.Artifact;
import com.netflix.spinnaker.rosco.Main;
import com.netflix.spinnaker.rosco.executor.BakePoller;
import com.netflix.spinnaker.rosco.jobs.config.LocalJobConfigurationProperties;
import com.netflix.spinnaker.rosco.manifests.BakeManifestRequest.TemplateRenderer;
import com.netflix.spinnaker.rosco.manifests.config.RoscoManifestConfigurationProperties;
import com.netflix.spinnaker.rosco.manifests.helm.HelmBakeManifestRequest;
import com.netflix.spinnaker.rosco.manifests.helm.HelmBakeManifestService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(classes = Main.class)
@TestPropertySource(
    properties = {
      "spring.application.name = rosco",
      "rosco.jobs.local.timeoutMinutes = 30",
      "rosco.jobs.local.num-threads = 3",
      "rosco.jobs.local.startup-sleep-ms = 100",
      "rosco.manifest.poll-interval-ms = 50"
    })
class V2BakeryControllerMetricsTest {

  @Autowired private V2BakeryController controller;

  @Autowired private MeterRegistry registry;

  @Autowired private LocalJobConfigurationProperties localJobProperties;

  @Autowired private RoscoManifestConfigurationProperties manifestProperties;

  @MockitoBean private BakePoller bakePoller;

  @MockitoBean private HelmBakeManifestService helmBakeManifestService;

  @BeforeEach
  void init() {
    registry.clear();
    when(helmBakeManifestService.handles("HELM4")).thenReturn(true);
    when(helmBakeManifestService.requestType()).thenReturn(HelmBakeManifestRequest.class);
  }

  @Test
  void bindsSettings() {
    assertThat(localJobProperties.getTimeoutMinutes()).isEqualTo(30);
    assertThat(localJobProperties.getNumThreads()).isEqualTo(3);
    assertThat(localJobProperties.getStartupSleepMs()).isEqualTo(100);
    assertThat(manifestProperties.getPollIntervalMs()).isEqualTo(50);
  }

  @Test
  void recordsSuccessfulBake() throws Exception {
    Artifact baked = Artifact.builder().name("baked").build();
    when(helmBakeManifestService.bake(any())).thenReturn(baked);

    assertThat(controller.doBake("HELM4", Map.of())).isEqualTo(baked);

    assertThat(requested("helm4")).isEqualTo(1);
    assertThat(completed("helm4", "true")).isEqualTo(1);
  }

  @Test
  void recordsFailedBake() throws Exception {
    when(helmBakeManifestService.bake(any())).thenThrow(new IllegalStateException("Bake failed"));

    assertThatThrownBy(() -> controller.doBake("HELM4", Map.of()))
        .isInstanceOf(IllegalStateException.class);

    assertThat(requested("helm4")).isEqualTo(1);
    assertThat(completed("helm4", "false")).isEqualTo(1);
  }

  @Test
  void usesRendererFromUrlWhenMissingFromRequest() throws Exception {
    controller.doBake("HELM4", Map.of());

    assertThat(bakedRequest().getTemplateRenderer()).isEqualTo(TemplateRenderer.HELM4);
  }

  @Test
  void keepsRendererFromRequest() throws Exception {
    controller.doBake("HELM4", Map.of("templateRenderer", "HELM3"));

    assertThat(bakedRequest().getTemplateRenderer()).isEqualTo(TemplateRenderer.HELM3);
  }

  private HelmBakeManifestRequest bakedRequest() throws Exception {
    ArgumentCaptor<HelmBakeManifestRequest> request =
        ArgumentCaptor.forClass(HelmBakeManifestRequest.class);
    verify(helmBakeManifestService).bake(request.capture());
    return request.getValue();
  }

  private double requested(String type) {
    return registry.get("manifestBakesRequested").tags("type", type).counter().count();
  }

  private long completed(String type, String success) {
    return registry
        .get("manifestBakesCompleted")
        .tags("type", type, "success", success)
        .timer()
        .count();
  }
}
