package com.netflix.spinnaker.rosco.controllers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.kork.artifacts.model.Artifact;
import com.netflix.spinnaker.rosco.manifests.BakeManifestRequest;
import com.netflix.spinnaker.rosco.manifests.BakeManifestService;
import groovy.util.logging.Slf4j;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Slf4j
public class V2BakeryController {
  private final List<BakeManifestService> bakeManifestServices;
  private final ObjectMapper objectMapper;
  private final MeterRegistry registry;

  public V2BakeryController(
      List<BakeManifestService> bakeManifestServices,
      ObjectMapper objectMapper,
      MeterRegistry registry) {
    this.bakeManifestServices = bakeManifestServices;
    this.objectMapper = objectMapper;
    this.registry = registry;
  }

  @RequestMapping(value = "/api/v2/manifest/bake/{type}", method = RequestMethod.POST)
  Artifact doBake(@PathVariable("type") String type, @RequestBody Map<String, Object> request)
      throws IOException {
    String normalizedType = type.toLowerCase();
    registry.counter("manifestBakesRequested", "type", normalizedType).increment();

    long startMs = registry.config().clock().wallTime();
    boolean success = false;
    try {
      BakeManifestService service =
          bakeManifestServices.stream()
              .filter(s -> s.handles(type))
              .findFirst()
              .orElseThrow(() -> new IllegalArgumentException(unsupportedRendererMessage(type)));

      BakeManifestRequest bakeManifestRequest =
          (BakeManifestRequest) objectMapper.convertValue(request, service.requestType());

      if (bakeManifestRequest.getTemplateRenderer() == null) {
        bakeManifestRequest.setTemplateRenderer(
            BakeManifestRequest.TemplateRenderer.valueOf(type.toUpperCase()));
      }

      Artifact result = service.bake(bakeManifestRequest);
      success = true;
      return result;
    } finally {
      long durationMs = registry.config().clock().wallTime() - startMs;
      registry
          .timer(
              "manifestBakesCompleted", "type", normalizedType, "success", String.valueOf(success))
          .record(durationMs, TimeUnit.MILLISECONDS);
    }
  }

  private static String unsupportedRendererMessage(String type) {
    if ("KUSTOMIZE".equalsIgnoreCase(type) || "KUSTOMIZE3".equalsIgnoreCase(type)) {
      return "Template renderer type "
          + type
          + " (Kustomize 3) is no longer supported. Use KUSTOMIZE4 or KUSTOMIZE5.";
    }
    return "Cannot bake manifest with template renderer type: " + type;
  }
}
