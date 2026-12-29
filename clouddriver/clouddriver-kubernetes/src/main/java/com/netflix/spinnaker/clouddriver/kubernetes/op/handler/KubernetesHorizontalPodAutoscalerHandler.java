/*
 * Copyright 2018 Google, Inc.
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

package com.netflix.spinnaker.clouddriver.kubernetes.op.handler;

import static com.netflix.spinnaker.clouddriver.kubernetes.op.handler.KubernetesHandler.DeployPriority.WORKLOAD_ATTACHMENT_PRIORITY;

import com.google.common.collect.ImmutableList;
import com.netflix.spinnaker.clouddriver.kubernetes.artifact.Replacer;
import com.netflix.spinnaker.clouddriver.kubernetes.caching.agent.KubernetesCacheDataConverter;
import com.netflix.spinnaker.clouddriver.kubernetes.caching.agent.KubernetesCachingAgentFactory;
import com.netflix.spinnaker.clouddriver.kubernetes.caching.agent.KubernetesCoreCachingAgent;
import com.netflix.spinnaker.clouddriver.kubernetes.description.SpinnakerKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesApiVersion;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.model.Manifest.Status;
import io.kubernetes.client.openapi.models.V1HorizontalPodAutoscaler;
import io.kubernetes.client.openapi.models.V1HorizontalPodAutoscalerStatus;
import io.kubernetes.client.openapi.models.V2HorizontalPodAutoscaler;
import io.kubernetes.client.openapi.models.V2HorizontalPodAutoscalerStatus;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.springframework.stereotype.Component;

@Component
public class KubernetesHorizontalPodAutoscalerHandler extends KubernetesHandler {
  private static final KubernetesApiVersion AUTOSCALING_V1 =
      KubernetesApiVersion.fromString("autoscaling/v1");

  @Nonnull
  @Override
  protected ImmutableList<Replacer> artifactReplacers() {
    return ImmutableList.of(Replacer.hpaDeployment(), Replacer.hpaReplicaSet());
  }

  @Override
  public int deployPriority() {
    return WORKLOAD_ATTACHMENT_PRIORITY.getValue();
  }

  @Nonnull
  @Override
  public KubernetesKind kind() {
    return KubernetesKind.HORIZONTAL_POD_AUTOSCALER;
  }

  @Override
  public boolean versioned() {
    return false;
  }

  @Nonnull
  @Override
  public SpinnakerKind spinnakerKind() {
    return SpinnakerKind.UNCLASSIFIED;
  }

  @Override
  public Status status(KubernetesManifest manifest) {
    if (AUTOSCALING_V1.equals(manifest.getApiVersion())) {
      V1HorizontalPodAutoscalerStatus status =
          KubernetesCacheDataConverter.getResource(manifest, V1HorizontalPodAutoscaler.class)
              .getStatus();
      return status == null
          ? Status.noneReported()
          : status(status.getDesiredReplicas(), status.getCurrentReplicas());
    }

    V2HorizontalPodAutoscalerStatus status =
        KubernetesCacheDataConverter.getResource(manifest, V2HorizontalPodAutoscaler.class)
            .getStatus();
    return status == null
        ? Status.noneReported()
        : status(status.getDesiredReplicas(), status.getCurrentReplicas());
  }

  private static Status status(@Nullable Integer desired, @Nullable Integer current) {
    int desiredReplicas = defaultToZero(desired);
    int existing = defaultToZero(current);
    if (desiredReplicas > existing) {
      return Status.defaultStatus()
          .unstable(
              String.format(
                  "Waiting for HPA to complete a scale up, current: %d desired: %d",
                  existing, desiredReplicas));
    }

    if (desiredReplicas < existing) {
      return Status.defaultStatus()
          .unstable(
              String.format(
                  "Waiting for HPA to complete a scale down, current: %d desired: %d",
                  existing, desiredReplicas));
    }
    // desiredReplicas == existing, this is now stable
    return Status.defaultStatus();
  }

  // Unboxes an Integer, returning 0 if the input is null
  private static int defaultToZero(@Nullable Integer input) {
    return input == null ? 0 : input;
  }

  @Override
  protected KubernetesCachingAgentFactory cachingAgentFactory() {
    return KubernetesCoreCachingAgent::new;
  }
}
