package com.netflix.spinnaker.rosco.manifests.kustomize;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.kork.artifacts.model.Artifact;
import com.netflix.spinnaker.rosco.jobs.BakeRecipe;
import com.netflix.spinnaker.rosco.manifests.ArtifactDownloader;
import com.netflix.spinnaker.rosco.manifests.BakeManifestEnvironment;
import com.netflix.spinnaker.rosco.manifests.BakeManifestRequest;
import com.netflix.spinnaker.rosco.manifests.config.RoscoKustomizeConfigurationProperties;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

public class KustomizeTemplateUtilsTest {
  // Kustomize is only given the staging directory; the request's outputName isn't part of the
  // command.
  @ParameterizedTest
  @EnumSource(
      value = BakeManifestRequest.TemplateRenderer.class,
      names = {"KUSTOMIZE4", "KUSTOMIZE5"})
  public void outputNameNeverReachesTheCommandLine(BakeManifestRequest.TemplateRenderer renderer)
      throws IOException {
    assertCommandIgnoresOutputName(renderer, "--some-flag", "dir/kustomization.yaml");
  }

  @ParameterizedTest
  @ValueSource(strings = {"-x/kustomization.yaml", "--other-flag/kustomization.yaml"})
  public void leadingDashKustomizeFilePathIsResolvedToAnAbsoluteDirectory(String filePath)
      throws IOException {
    assertCommandIgnoresOutputName(
        BakeManifestRequest.TemplateRenderer.KUSTOMIZE5, "name", filePath);
  }

  private void assertCommandIgnoresOutputName(
      BakeManifestRequest.TemplateRenderer renderer, String outputName, String kustomizeFilePath)
      throws IOException {
    ArtifactDownloader downloader = mock(ArtifactDownloader.class);
    ByteArrayOutputStream tar = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(tar)) {
      gzip.write(new byte[1024]); // an empty tar archive is just zero blocks
    }
    when(downloader.downloadArtifact(any()))
        .thenReturn(new ByteArrayInputStream(tar.toByteArray()));

    KustomizeTemplateUtils utils =
        new KustomizeTemplateUtils(
            mock(KustomizationFileReader.class),
            downloader,
            new RoscoKustomizeConfigurationProperties());

    KustomizeBakeManifestRequest request = new KustomizeBakeManifestRequest();
    request.setTemplateRenderer(renderer);
    request.setOutputName(outputName);
    request.setKustomizeFilePath(kustomizeFilePath);
    request.setInputArtifact(Artifact.builder().type("git/repo").reference("ref").build());

    try (BakeManifestEnvironment env = BakeManifestEnvironment.create()) {
      BakeRecipe recipe = utils.buildBakeRecipe(env, request);
      List<String> command = recipe.getCommand();
      assertThat(command).hasSize(3);
      assertThat(command.get(1)).isEqualTo("build");
      assertThat(command).doesNotContain(outputName);
      assertThat(command.get(2)).startsWith("/");
    }
  }
}
