/*
 * Copyright 2019 Armory, Inc.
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
 */

package com.netflix.spinnaker.rosco.manifests.kustomize;

import static com.netflix.spinnaker.rosco.manifests.BakeManifestRequest.TemplateRenderer;

import com.google.common.collect.ImmutableSet;
import com.netflix.spinnaker.kork.artifacts.model.Artifact;
import com.netflix.spinnaker.rosco.jobs.BakeRecipe;
import com.netflix.spinnaker.rosco.jobs.JobExecutor;
import com.netflix.spinnaker.rosco.manifests.BakeManifestEnvironment;
import com.netflix.spinnaker.rosco.manifests.BakeManifestService;
import com.netflix.spinnaker.rosco.manifests.config.RoscoManifestConfigurationProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.Base64;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class KustomizeBakeManifestService
    extends BakeManifestService<KustomizeBakeManifestRequest> {
  private final KustomizeTemplateUtils kustomizeTemplateUtils;

  private static final String TYPE = "kustomize";

  @SuppressWarnings("deprecation")
  private static final ImmutableSet<String> supportedTemplates =
      ImmutableSet.of(
          TemplateRenderer.KUSTOMIZE4.toString(), TemplateRenderer.KUSTOMIZE5.toString());

  public KustomizeBakeManifestService(
      KustomizeTemplateUtils kustomizeTemplateUtils,
      JobExecutor jobExecutor,
      MeterRegistry registry,
      RoscoManifestConfigurationProperties manifestProperties) {
    super(jobExecutor, registry, manifestProperties);
    this.kustomizeTemplateUtils = kustomizeTemplateUtils;
  }

  @Override
  public Class<KustomizeBakeManifestRequest> requestType() {
    return KustomizeBakeManifestRequest.class;
  }

  @Override
  public boolean handles(String type) {
    return supportedTemplates.contains(type.toUpperCase());
  }

  @Override
  public String getType() {
    return TYPE;
  }

  public Artifact bake(KustomizeBakeManifestRequest kustomizeBakeManifestRequest)
      throws IOException {
    if (TemplateRenderer.KUSTOMIZE4.equals(kustomizeBakeManifestRequest.getTemplateRenderer())) {
      log.warn(
          "The KUSTOMIZE4 template renderer is deprecated and will be removed in 2027.1.x. "
              + "Migrate to KUSTOMIZE5.");
    }

    try (BakeManifestEnvironment env = BakeManifestEnvironment.create()) {
      BakeRecipe recipe = kustomizeTemplateUtils.buildBakeRecipe(env, kustomizeBakeManifestRequest);

      String bakeResult = doBake(recipe);
      return Artifact.builder()
          .type("embedded/base64")
          .name(kustomizeBakeManifestRequest.getOutputArtifactName())
          .reference(Base64.getEncoder().encodeToString(bakeResult.getBytes()))
          .build();
    }
  }
}
