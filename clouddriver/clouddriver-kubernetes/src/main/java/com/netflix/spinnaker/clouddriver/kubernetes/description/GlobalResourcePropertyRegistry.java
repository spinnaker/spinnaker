/*
 * Copyright 2019 Google, Inc.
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
 *
 */

package com.netflix.spinnaker.clouddriver.kubernetes.description;

import static com.google.common.collect.ImmutableMap.toImmutableMap;

import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableMap;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.KubernetesHandler;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.KubernetesUnregisteredCustomResourceHandler;
import java.util.List;
import javax.annotation.Nonnull;
import javax.annotation.ParametersAreNonnullByDefault;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
@ParametersAreNonnullByDefault
public class GlobalResourcePropertyRegistry implements ResourcePropertyRegistry {
  private final ImmutableMap<KubernetesKind, KubernetesResourceProperties> globalProperties;
  private ImmutableMap<KubernetesKind, KubernetesResourceProperties> crdProperties =
      ImmutableMap.of();
  private ImmutableMap<KubernetesKind, KubernetesResourceProperties> apiResourceProperties =
      ImmutableMap.of();
  private KubernetesResourceProperties defaultProperties;

  @Autowired
  public GlobalResourcePropertyRegistry(
      List<KubernetesHandler> handlers,
      KubernetesUnregisteredCustomResourceHandler defaultHandler) {
    this.globalProperties =
        handlers.stream()
            .collect(
                toImmutableMap(
                    KubernetesHandler::kind,
                    h -> new KubernetesResourceProperties(h, h.versioned())));
    this.defaultProperties =
        new KubernetesResourceProperties(defaultHandler, defaultHandler.versioned());
  }

  public void setDefaultHandler(
      @Nonnull KubernetesUnregisteredCustomResourceHandler defaultHandler) {
    this.defaultProperties =
        new KubernetesResourceProperties(defaultHandler, defaultHandler.versioned());
  }

  public void updateCrdProperties(List<KubernetesHandler> handlers) {
    this.crdProperties =
        handlers.stream()
            .collect(
                toImmutableMap(
                    KubernetesHandler::kind,
                    h -> new KubernetesResourceProperties(h, h.versioned())));
  }

  /**
   * Updates the registry with handlers for API resources discovered via kubectl api-resources.
   * These are registered separately from CRDs to allow for different caching strategies.
   *
   * @param handlers List of handlers for auto-discovered API resources
   */
  public void updateApiResourceProperties(List<KubernetesHandler> handlers) {
    this.apiResourceProperties =
        handlers.stream()
            .collect(
                toImmutableMap(
                    KubernetesHandler::kind,
                    h -> new KubernetesResourceProperties(h, h.versioned())));
  }

  @Override
  @Nonnull
  public KubernetesResourceProperties get(KubernetesKind kind) {
    // Priority order: globalProperties (built-in) > crdProperties (CRD discovery) >
    // apiResourceProperties (kubectl api-resources) > defaultProperties (fallback)
    KubernetesResourceProperties result = globalProperties.get(kind);
    if (result != null) {
      return result;
    }

    result = crdProperties.get(kind);
    if (result != null) {
      return result;
    }

    result = apiResourceProperties.get(kind);
    if (result != null) {
      return result;
    }

    return defaultProperties;
  }

  @Override
  @Nonnull
  public ImmutableCollection<KubernetesResourceProperties> values() {
    return globalProperties.values();
  }

  /**
   * Checks if a kind has a built-in handler registered in globalProperties.
   *
   * @param kind The KubernetesKind to check
   * @return true if the kind has a built-in handler, false otherwise
   */
  public boolean hasGlobalHandler(KubernetesKind kind) {
    return globalProperties.containsKey(kind);
  }
}
