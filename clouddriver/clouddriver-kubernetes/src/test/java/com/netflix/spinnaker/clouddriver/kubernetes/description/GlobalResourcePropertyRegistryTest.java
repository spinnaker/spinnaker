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

package com.netflix.spinnaker.clouddriver.kubernetes.description;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableList;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesApiGroup;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.CustomResourceStatusEvaluator;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.KubernetesCustomResourceHandler;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.KubernetesDeploymentHandler;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.KubernetesHandler;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.KubernetesUnregisteredCustomResourceHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class GlobalResourcePropertyRegistryTest {

  private GlobalResourcePropertyRegistry registry;
  private KubernetesDeploymentHandler deploymentHandler;

  @BeforeEach
  void setup() {
    deploymentHandler = new KubernetesDeploymentHandler();
    registry =
        new GlobalResourcePropertyRegistry(
            ImmutableList.of(deploymentHandler),
            new KubernetesUnregisteredCustomResourceHandler(
                CustomResourceStatusEvaluator.disabled()));
  }

  @Test
  void returnsBuiltInKindProperties() {
    KubernetesResourceProperties properties = registry.get(KubernetesKind.DEPLOYMENT);

    assertThat(properties).isNotNull();
    assertThat(properties.getHandler().kind()).isEqualTo(KubernetesKind.DEPLOYMENT);
  }

  @Test
  void updatesCrdPropertiesAndReturnsThemOnLookup() {
    // given
    KubernetesKind customKind =
        KubernetesKind.from("CronTab", KubernetesApiGroup.fromString("stable.example.com/v1"));
    KubernetesHandler handler =
        new KubernetesCustomResourceHandler(customKind, CustomResourceStatusEvaluator.disabled());

    // when
    registry.updateCrdProperties(ImmutableList.of(handler));
    KubernetesResourceProperties properties = registry.get(customKind);

    // then
    assertThat(properties).isNotNull();
    assertThat(properties.getHandler().kind()).isEqualTo(customKind);
  }

  @Test
  void updatesApiResourcePropertiesAndReturnsThemOnLookup() {
    // given
    KubernetesKind customKind =
        KubernetesKind.from("Workflow", KubernetesApiGroup.fromString("argoproj.io/v1alpha1"));
    KubernetesHandler handler =
        new KubernetesCustomResourceHandler(customKind, CustomResourceStatusEvaluator.disabled());

    // when
    registry.updateApiResourceProperties(ImmutableList.of(handler));
    KubernetesResourceProperties properties = registry.get(customKind);

    // then
    assertThat(properties).isNotNull();
    assertThat(properties.getHandler().kind()).isEqualTo(customKind);
  }

  @Test
  void crdPropertiesTakePriorityOverApiResourceProperties() {
    // given
    KubernetesKind customKind =
        KubernetesKind.from("CronTab", KubernetesApiGroup.fromString("stable.example.com/v1"));
    KubernetesHandler crdHandler =
        new KubernetesCustomResourceHandler(customKind, CustomResourceStatusEvaluator.disabled());
    KubernetesHandler apiResourceHandler =
        new KubernetesCustomResourceHandler(customKind, CustomResourceStatusEvaluator.disabled());

    // when - register the same kind in both registries
    registry.updateApiResourceProperties(ImmutableList.of(apiResourceHandler));
    registry.updateCrdProperties(ImmutableList.of(crdHandler));
    KubernetesResourceProperties properties = registry.get(customKind);

    // then - CRD properties should be returned (higher priority)
    assertThat(properties).isNotNull();
    assertThat(properties.getHandler()).isEqualTo(crdHandler);
  }

  @Test
  void builtInKindsTakePriorityOverCrdProperties() {
    // given
    KubernetesHandler customHandler =
        new KubernetesCustomResourceHandler(
            KubernetesKind.DEPLOYMENT, CustomResourceStatusEvaluator.disabled());

    // when - try to override a built-in kind with CRD properties
    registry.updateCrdProperties(ImmutableList.of(customHandler));
    KubernetesResourceProperties properties = registry.get(KubernetesKind.DEPLOYMENT);

    // then - built-in properties should be returned (highest priority)
    assertThat(properties).isNotNull();
    assertThat(properties.getHandler()).isEqualTo(deploymentHandler);
    assertThat(properties.getHandler()).isNotEqualTo(customHandler);
  }

  @Test
  void returnsDefaultPropertiesForUnknownKind() {
    // given
    KubernetesKind unknownKind =
        KubernetesKind.from("Unknown", KubernetesApiGroup.fromString("unknown.io/v1"));

    // when
    KubernetesResourceProperties properties = registry.get(unknownKind);

    // then - should return default properties
    assertThat(properties).isNotNull();
    assertThat(properties.getHandler().kind()).isEqualTo(KubernetesKind.NONE);
  }

  @Test
  void updatingCrdPropertiesReplacesExistingEntries() {
    // given
    KubernetesKind kind1 =
        KubernetesKind.from("Kind1", KubernetesApiGroup.fromString("example.com/v1"));
    KubernetesKind kind2 =
        KubernetesKind.from("Kind2", KubernetesApiGroup.fromString("example.com/v1"));
    KubernetesHandler handler1 =
        new KubernetesCustomResourceHandler(kind1, CustomResourceStatusEvaluator.disabled());
    KubernetesHandler handler2 =
        new KubernetesCustomResourceHandler(kind2, CustomResourceStatusEvaluator.disabled());

    // when - first update with kind1
    registry.updateCrdProperties(ImmutableList.of(handler1));
    assertThat(registry.get(kind1).getHandler()).isEqualTo(handler1);

    // then - second update with kind2 (should replace, not append)
    registry.updateCrdProperties(ImmutableList.of(handler2));
    assertThat(registry.get(kind2).getHandler()).isEqualTo(handler2);
    // kind1 should no longer be in CRD properties (replaced)
    assertThat(registry.get(kind1).getHandler().kind()).isEqualTo(KubernetesKind.NONE);
  }

  @Test
  void updatingApiResourcePropertiesReplacesExistingEntries() {
    // given
    KubernetesKind kind1 =
        KubernetesKind.from("Kind1", KubernetesApiGroup.fromString("example.com/v1"));
    KubernetesKind kind2 =
        KubernetesKind.from("Kind2", KubernetesApiGroup.fromString("example.com/v1"));
    KubernetesHandler handler1 =
        new KubernetesCustomResourceHandler(kind1, CustomResourceStatusEvaluator.disabled());
    KubernetesHandler handler2 =
        new KubernetesCustomResourceHandler(kind2, CustomResourceStatusEvaluator.disabled());

    // when - first update with kind1
    registry.updateApiResourceProperties(ImmutableList.of(handler1));
    assertThat(registry.get(kind1).getHandler()).isEqualTo(handler1);

    // then - second update with kind2 (should replace, not append)
    registry.updateApiResourceProperties(ImmutableList.of(handler2));
    assertThat(registry.get(kind2).getHandler()).isEqualTo(handler2);
    // kind1 should no longer be in API resource properties (replaced)
    assertThat(registry.get(kind1).getHandler().kind()).isEqualTo(KubernetesKind.NONE);
  }

  @Test
  void hasGlobalHandlerReturnsTrueForBuiltInKinds() {
    // when/then
    assertThat(registry.hasGlobalHandler(KubernetesKind.DEPLOYMENT)).isTrue();
  }

  @Test
  void hasGlobalHandlerReturnsFalseForCustomKinds() {
    // given
    KubernetesKind customKind =
        KubernetesKind.from("CronTab", KubernetesApiGroup.fromString("stable.example.com"));

    // when/then
    assertThat(registry.hasGlobalHandler(customKind)).isFalse();
  }
}
