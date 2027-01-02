package com.netflix.spinnaker.rosco.manifests.helm;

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
public class HelmBakeManifestService extends BakeManifestService<HelmBakeManifestRequest> {
  private final HelmTemplateUtils helmTemplateUtils;
  private static final String TYPE = "helm";
  private static final ImmutableSet<String> supportedTemplates =
      ImmutableSet.of(TemplateRenderer.HELM3.toString(), TemplateRenderer.HELM4.toString());

  public HelmBakeManifestService(
      HelmTemplateUtils helmTemplateUtils,
      JobExecutor jobExecutor,
      MeterRegistry registry,
      RoscoManifestConfigurationProperties manifestProperties) {
    super(jobExecutor, registry, manifestProperties);
    this.helmTemplateUtils = helmTemplateUtils;
  }

  @Override
  public Class<HelmBakeManifestRequest> requestType() {
    return HelmBakeManifestRequest.class;
  }

  @Override
  public boolean handles(String type) {
    return supportedTemplates.contains(type);
  }

  @Override
  public String getType() {
    return TYPE;
  }

  public Artifact bake(HelmBakeManifestRequest bakeManifestRequest) throws IOException {
    if (TemplateRenderer.HELM3.equals(bakeManifestRequest.getTemplateRenderer())) {
      log.warn(
          "The HELM3 template renderer is deprecated and will be removed in a future release. "
              + "Migrate to HELM4.");
    }

    try (BakeManifestEnvironment env = BakeManifestEnvironment.create()) {
      BakeRecipe recipe = helmTemplateUtils.buildBakeRecipe(env, bakeManifestRequest);

      String bakeResult = helmTemplateUtils.removeTestsDirectoryTemplates(doBake(recipe));
      return Artifact.builder()
          .type("embedded/base64")
          .name(bakeManifestRequest.getOutputArtifactName())
          .reference(Base64.getEncoder().encodeToString(bakeResult.getBytes()))
          .build();
    }
  }
}
