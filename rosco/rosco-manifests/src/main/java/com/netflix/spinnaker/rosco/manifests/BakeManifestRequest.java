package com.netflix.spinnaker.rosco.manifests;

import com.fasterxml.jackson.annotation.JsonCreator;
import jakarta.annotation.Nullable;
import java.util.Map;
import lombok.Data;

@Data
public class BakeManifestRequest {
  TemplateRenderer templateRenderer;
  String outputName;
  String outputArtifactName;
  @Nullable Map<String, Object> overrides;

  public enum TemplateRenderer {
    /** Deprecated: use HELM4. */
    HELM3,
    HELM4,
    /** Deprecated, to be removed in 2027.1.x: use KUSTOMIZE5. */
    KUSTOMIZE4,
    KUSTOMIZE5,
    HELMFILE,
    CF;

    @JsonCreator
    @Nullable
    public TemplateRenderer fromString(@Nullable String value) {
      if (value == null) {
        return null;
      }
      try {
        return TemplateRenderer.valueOf(value.toUpperCase());
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("The value '" + value + "' is not a supported renderer");
      }
    }
  }
}
