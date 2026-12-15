/*
 * Copyright 2026 Harness, Inc.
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

package com.netflix.spinnaker.clouddriver.kubernetes.caching.view.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesCoordinates;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKindProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The live read paths must apply the account's namespace restrictions: the cache only holds
 * namespaces the account allows, but these read from the cluster using a caller-supplied namespace.
 */
class KubernetesManifestProviderTest {
  private static final String ACCOUNT = "team-a-account";

  private KubernetesCredentials credentials;
  private KubernetesManifestProvider provider;

  @BeforeEach
  void setup() {
    credentials = mock(KubernetesCredentials.class);
    when(credentials.isNamespaceAllowed("team-a")).thenReturn(true);
    when(credentials.isNamespaceAllowed("")).thenReturn(true);
    when(credentials.getKindProperties(any()))
        .thenAnswer(invocation -> KubernetesKindProperties.create(invocation.getArgument(0), true));
    KubernetesAccountResolver accountResolver = mock(KubernetesAccountResolver.class);
    when(accountResolver.getCredentials(ACCOUNT)).thenReturn(Optional.of(credentials));
    provider = new KubernetesManifestProvider(accountResolver);
  }

  @Test
  void aManifestInAForbiddenNamespaceIsNotRead() {
    assertThat(provider.getManifest(ACCOUNT, "spinnaker", "secret some-token", false)).isNull();

    verify(credentials, never()).get(any(KubernetesCoordinates.class));
  }

  @Test
  void aManifestInAnAllowedNamespaceIsRead() {
    KubernetesManifest manifest = mock(KubernetesManifest.class);
    when(credentials.get(any(KubernetesCoordinates.class))).thenReturn(null);

    assertThat(provider.getManifest(ACCOUNT, "team-a", "secret some-token", false)).isNull();

    verify(credentials).get(any(KubernetesCoordinates.class));
  }

  @Test
  void aNamespacedKindWithoutALocationIsCheckedAgainstTheDefaultNamespace() {
    when(credentials.isNamespaceAllowed("default")).thenReturn(false);

    assertThat(provider.getManifest(ACCOUNT, "", "secret some-token", false)).isNull();

    verify(credentials).isNamespaceAllowed("default");
    verify(credentials, never()).get(any(KubernetesCoordinates.class));
  }

  @Test
  void clusterListingsInAForbiddenNamespaceAreEmpty() {
    assertThat(
            provider.getClusterAndSortAscending(
                ACCOUNT,
                "spinnaker",
                "deployment",
                "app-cluster",
                "app",
                KubernetesManifestProvider.Sort.AGE))
        .isEmpty();
    assertThat(
            provider.getClusterManifestCoordinates(
                ACCOUNT, "spinnaker", "deployment", "app", "app-cluster"))
        .isEmpty();

    verify(credentials, never()).list(any(KubernetesKind.class), any(String.class));
  }

  @Test
  void clusterListingsInAnAllowedNamespaceAreRead() {
    when(credentials.list(KubernetesKind.DEPLOYMENT, "team-a")).thenReturn(ImmutableList.of());

    List<KubernetesCoordinates> coordinates =
        provider.getClusterManifestCoordinates(
            ACCOUNT, "team-a", "deployment", "app", "app-cluster");

    assertThat(coordinates).isEmpty();
    verify(credentials).list(KubernetesKind.DEPLOYMENT, "team-a");
  }
}
