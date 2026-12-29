/*
 * Copyright 2020 Armory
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

package com.netflix.spinnaker.clouddriver.kubernetes.caching.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import com.netflix.spinnaker.clouddriver.kubernetes.caching.Keys;
import com.netflix.spinnaker.clouddriver.kubernetes.client.LenientKubernetesJson;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import io.kubernetes.client.openapi.JSON;
import io.kubernetes.client.openapi.models.V1ReplicaSet;
import java.io.IOException;
import java.io.InputStream;
import java.time.OffsetDateTime;
import java.util.Set;
import org.junit.jupiter.api.Test;

public class KubernetesCacheDataConverterTest {

  @Test
  public void testOwnerRefUnregisteredKind() throws IOException {
    try (InputStream stream = KubernetesManifest.class.getResourceAsStream("owned-manifest.json")) {
      ObjectMapper objectMapper = new ObjectMapper();
      KubernetesManifest manifest = objectMapper.readValue(stream, KubernetesManifest.class);
      Set<Keys.CacheKey> ownerKeys =
          KubernetesCacheDataConverter.ownerReferenceRelationships(
              "account", "ns", manifest.getOwnerReferences());

      assertThat(ownerKeys).hasSize(1);
      ownerKeys.stream()
          .findFirst()
          .ifPresent(key -> assertThat(key.getGroup()).isEqualTo("Owner.group"));
    }
  }

  @Test
  public void getResourceIgnoresFieldsUnknownToTheClientModels() throws IOException {
    String json =
        "{\"apiVersion\":\"apps/v1\",\"kind\":\"ReplicaSet\",\"futureTopLevel\":1,"
            + "\"metadata\":{\"name\":\"rs\",\"creationTimestamp\":\"2026-01-02T03:04:05Z\","
            + "\"futureMetadataField\":\"x\"},"
            + "\"spec\":{\"replicas\":2,\"selector\":{\"matchLabels\":{\"app\":\"a\"}},"
            + "\"futureSpecField\":{\"nested\":true},"
            + "\"template\":{\"metadata\":{\"labels\":{\"app\":\"a\"}},"
            + "\"spec\":{\"containers\":[{\"name\":\"c\",\"image\":\"i\",\"futureContainerField\":[]}],"
            + "\"futurePodSpecField\":\"y\"}}},"
            + "\"status\":{\"replicas\":2,\"futureStatusField\":3}}";
    KubernetesManifest manifest = new ObjectMapper().readValue(json, KubernetesManifest.class);

    V1ReplicaSet replicaSet =
        KubernetesCacheDataConverter.getResource(manifest, V1ReplicaSet.class);

    assertThat(replicaSet.getMetadata().getName()).isEqualTo("rs");
    assertThat(replicaSet.getMetadata().getCreationTimestamp())
        .isEqualTo(OffsetDateTime.parse("2026-01-02T03:04:05Z"));
    assertThat(replicaSet.getSpec().getReplicas()).isEqualTo(2);
    assertThat(replicaSet.getSpec().getTemplate().getMetadata().getLabels())
        .containsEntry("app", "a");
    assertThat(replicaSet.getSpec().getTemplate().getSpec().getContainers().get(0).getImage())
        .isEqualTo("i");
    assertThat(replicaSet.getStatus().getReplicas()).isEqualTo(2);
  }

  @Test
  public void getResourceAcceptsManifestsMissingFieldsTheClientModelsRequire() throws IOException {
    // V1ReplicaSetSpec requires a selector, and V1Container a name
    String json =
        "{\"apiVersion\":\"apps/v1\",\"kind\":\"ReplicaSet\",\"metadata\":{\"name\":\"rs\"},"
            + "\"spec\":{\"template\":{\"spec\":{\"containers\":[{\"image\":\"i\"}]}}}}";
    KubernetesManifest manifest = new ObjectMapper().readValue(json, KubernetesManifest.class);

    V1ReplicaSet replicaSet =
        KubernetesCacheDataConverter.getResource(manifest, V1ReplicaSet.class);

    assertThat(replicaSet.getSpec().getSelector()).isNull();
    assertThat(replicaSet.getSpec().getTemplate().getSpec().getContainers().get(0).getImage())
        .isEqualTo("i");
  }

  @Test
  public void getResourceLeavesTheClientsOwnGsonAlone() {
    Gson before = JSON.getGson();
    KubernetesCacheDataConverter.getResource(new KubernetesManifest(), V1ReplicaSet.class);

    assertThat(JSON.getGson()).isSameAs(before).isNotSameAs(LenientKubernetesJson.gson());
  }
}
