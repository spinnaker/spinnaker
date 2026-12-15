/*
 * Copyright 2020 Discovery, Inc.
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

package com.netflix.spinnaker.clouddriver.kubernetes.caching.view.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.Lists;
import com.netflix.spinnaker.cats.cache.CacheData;
import com.netflix.spinnaker.clouddriver.kubernetes.KubernetesCloudProvider;
import com.netflix.spinnaker.clouddriver.kubernetes.caching.Keys;
import com.netflix.spinnaker.clouddriver.kubernetes.caching.view.model.KubernetesInstance;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesCoordinates;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.model.ContainerLog;
import com.netflix.spinnaker.clouddriver.kubernetes.op.job.KubectlJobExecutor;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import io.kubernetes.client.openapi.JSON;
import io.kubernetes.client.openapi.models.V1Container;
import io.kubernetes.client.openapi.models.V1ObjectMeta;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.openapi.models.V1PodSpec;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class KubernetesInstanceProviderTest {

  private KubernetesInstanceProvider provider;
  private KubernetesCredentials credentials;
  private KubernetesAccountResolver accountResolver;
  private KubernetesCacheUtils cacheUtils;

  private static final JSON json = new JSON();
  private static final KubernetesKind KIND = KubernetesKind.POD;
  private static final String ACCOUNT = "account";
  private static final String NAMESPACE = "namespace";
  private static final String POD_NAME = "mypod";
  private static final String POD_FULL_NAME = KIND + " " + POD_NAME;
  private static final String CONTAINER = "container";
  private static final String INIT_CONTAINER = "initContainer";
  private static final String LOG_OUTPUT = "logs";
  private static final String CACHE_KEY =
      Keys.InfrastructureCacheKey.createKey(KIND, ACCOUNT, NAMESPACE, POD_NAME);

  @BeforeEach
  public void setup() {
    accountResolver = mock(KubernetesAccountResolver.class);
    cacheUtils = mock(KubernetesCacheUtils.class);
    credentials = mock(KubernetesCredentials.class);
    provider = new KubernetesInstanceProvider(cacheUtils, accountResolver);
    when(accountResolver.getCredentials(ACCOUNT)).thenReturn(Optional.of(credentials));
    when(credentials.isNamespaceAllowed(NAMESPACE)).thenReturn(true);
  }

  @Test
  void getConsoleOutputInANamespaceTheAccountDoesNotPermitReadsNothing() {
    when(credentials.isNamespaceAllowed("forbidden")).thenReturn(false);

    List<ContainerLog> logs = provider.getConsoleOutput(ACCOUNT, "forbidden", POD_FULL_NAME);

    assertThat(logs).isNull();
    verify(credentials, never()).get(any(KubernetesCoordinates.class));
    verify(credentials, never()).logs(anyString(), anyString(), anyString());
  }

  @Test
  void getCloudProvider() {
    assertThat(provider.getCloudProvider()).isEqualTo(KubernetesCloudProvider.ID);
  }

  @Test
  void getInstanceSuccess() {
    CacheData cacheData = mock(CacheData.class);
    Map<String, Object> attributes = new HashMap<>();
    KubernetesManifest manifest = getKubernetesManifest();
    attributes.put("manifest", manifest);
    when(cacheData.getAttributes()).thenReturn(attributes);
    when(cacheUtils.getSingleEntry(ACCOUNT, NAMESPACE, POD_FULL_NAME))
        .thenReturn(Optional.of(cacheData));
    when(cacheData.getId()).thenReturn(CACHE_KEY);

    KubernetesInstance instance = provider.getInstance(ACCOUNT, NAMESPACE, POD_FULL_NAME);

    assertThat(instance.getName()).isEqualTo(manifest.getUid());
    assertThat(instance.getDisplayName()).isEqualTo(manifest.getName());
    assertThat(instance.getZone()).isEqualTo(manifest.getNamespace());
    assertThat(instance.getKind()).isEqualTo(manifest.getKind());
    assertThat(instance.getApiVersion()).isEqualTo(manifest.getApiVersion());
  }

  @Test
  void getInstanceBadPodNameShouldReturnNull() {
    KubernetesInstance instance = provider.getInstance(ACCOUNT, NAMESPACE, "badname");

    assertThat(instance).isNull();
  }

  @Test
  void getInstancePodNotFoundShouldReturnNull() {
    when(cacheUtils.getSingleEntry(KIND.toString(), CACHE_KEY)).thenReturn(Optional.empty());

    KubernetesInstance instance = provider.getInstance(ACCOUNT, NAMESPACE, POD_FULL_NAME);

    assertThat(instance).isNull();
  }

  @Test
  void getConsoleOutputSuccess() {
    KubernetesManifest manifest = getKubernetesManifest();
    when(credentials.get(
            KubernetesCoordinates.builder()
                .kind(KubernetesKind.POD)
                .namespace(NAMESPACE)
                .name(POD_NAME)
                .build()))
        .thenReturn(manifest);
    when(credentials.logs(anyString(), anyString(), anyString())).thenReturn(LOG_OUTPUT);

    List<ContainerLog> logs = provider.getConsoleOutput(ACCOUNT, NAMESPACE, POD_FULL_NAME);

    assertThat(logs).isNotEmpty();
    assertThat(logs).hasSize(2);
    assertThat(logs.get(0).getName()).isEqualTo(INIT_CONTAINER);
    assertThat(logs.get(0).getOutput()).isEqualTo(LOG_OUTPUT);
    assertThat(logs.get(1).getName()).isEqualTo(CONTAINER);
    assertThat(logs.get(1).getOutput()).isEqualTo(LOG_OUTPUT);
  }

  @Test
  void getConsoleOutputNoInitContainer() {
    V1Pod pod = getPod();
    pod.getSpec().setInitContainers(null);
    KubernetesManifest manifest = json.deserialize(json.serialize(pod), KubernetesManifest.class);

    when(credentials.get(
            KubernetesCoordinates.builder()
                .kind(KubernetesKind.POD)
                .namespace(NAMESPACE)
                .name(POD_NAME)
                .build()))
        .thenReturn(manifest);
    when(credentials.logs(anyString(), anyString(), anyString())).thenReturn(LOG_OUTPUT);

    List<ContainerLog> logs = provider.getConsoleOutput(ACCOUNT, NAMESPACE, POD_FULL_NAME);

    assertThat(logs).isNotEmpty();
    assertThat(logs).hasSize(1);
    assertThat(logs.get(0).getName()).isEqualTo(CONTAINER);
    assertThat(logs.get(0).getOutput()).isEqualTo(LOG_OUTPUT);
  }

  @Test
  void getConsoleOutputKubectlException() {
    KubernetesManifest manifest = getKubernetesManifest();
    when(credentials.get(
            KubernetesCoordinates.builder()
                .kind(KubernetesKind.POD)
                .namespace(NAMESPACE)
                .name(POD_NAME)
                .build()))
        .thenReturn(manifest);
    when(credentials.logs(anyString(), anyString(), anyString()))
        .thenThrow(new KubectlJobExecutor.KubectlException(LOG_OUTPUT, null));

    List<ContainerLog> logs = provider.getConsoleOutput(ACCOUNT, NAMESPACE, POD_FULL_NAME);

    assertThat(logs).isNotEmpty();
    assertThat(logs).hasSize(2);
    assertThat(logs.get(0).getName()).isEqualTo(INIT_CONTAINER);
    assertThat(logs.get(0).getOutput()).isEqualTo(LOG_OUTPUT);
    assertThat(logs.get(1).getName()).isEqualTo(CONTAINER);
    assertThat(logs.get(1).getOutput()).isEqualTo(LOG_OUTPUT);
  }

  private V1Pod getPod() {
    V1Pod pod = new V1Pod();
    pod.setApiVersion("v1");
    pod.setKind("Pod");
    V1PodSpec podSpec = new V1PodSpec();
    V1ObjectMeta metadata = new V1ObjectMeta();
    V1Container container = new V1Container();
    V1Container initContainer = new V1Container();

    metadata.setName(POD_NAME);
    metadata.setNamespace(NAMESPACE);
    container.setName(CONTAINER);
    initContainer.setName(INIT_CONTAINER);
    pod.setMetadata(metadata);
    pod.setSpec(podSpec);
    podSpec.setContainers(Lists.newArrayList(container));
    podSpec.setInitContainers(Lists.newArrayList(initContainer));

    return pod;
  }

  private KubernetesManifest getKubernetesManifest() {
    V1Pod pod = getPod();
    return json.deserialize(json.serialize(pod), KubernetesManifest.class);
  }

  @Test
  void getConsoleOutputAccountNotFoundShouldReturnNull() {
    when(accountResolver.getCredentials(ACCOUNT)).thenReturn(Optional.empty());

    List<ContainerLog> logs = provider.getConsoleOutput(ACCOUNT, NAMESPACE, POD_FULL_NAME);

    assertThat(logs).isNull();
  }

  @Test
  void getConsoleOutputBadPodNameShouldReturnNull() {
    List<ContainerLog> logs = provider.getConsoleOutput(ACCOUNT, NAMESPACE, "badname");

    assertThat(logs).isNull();
  }

  @Test
  void getConsoleOutputPodNotFoundShouldReturnErrorContainerLog() {
    when(credentials.get(
            KubernetesCoordinates.builder()
                .kind(KubernetesKind.POD)
                .namespace(NAMESPACE)
                .name(POD_NAME)
                .build()))
        .thenReturn(null);

    List<ContainerLog> logs = provider.getConsoleOutput(ACCOUNT, NAMESPACE, POD_FULL_NAME);

    assertThat(logs).isNotEmpty();
    assertThat(logs).hasSize(1);
    assertThat(logs.get(0).getName()).isEqualTo("Error");
    assertThat(logs.get(0).getOutput())
        .isEqualTo("Failed to retrieve pod data; pod may have been deleted.");
  }
}
