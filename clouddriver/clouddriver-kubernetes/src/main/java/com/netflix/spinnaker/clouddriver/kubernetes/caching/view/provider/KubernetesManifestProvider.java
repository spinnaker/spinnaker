/*
 * Copyright 2017 Google, Inc.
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

import static com.google.common.collect.ImmutableList.toImmutableList;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.netflix.spinnaker.clouddriver.kubernetes.caching.view.model.KubernetesManifestContainer;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesCoordinates;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesPodMetric;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesPodMetric.ContainerMetric;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifestAnnotater;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class KubernetesManifestProvider {
  private static final Logger log = LoggerFactory.getLogger(KubernetesManifestProvider.class);
  private final KubernetesAccountResolver accountResolver;
  private final ExecutorService executorService =
      Executors.newCachedThreadPool(
          new ThreadFactoryBuilder().setNameFormat(getClass().getSimpleName() + "-%d").build());

  @Autowired
  public KubernetesManifestProvider(KubernetesAccountResolver accountResolver) {
    this.accountResolver = accountResolver;
  }

  @Nullable
  public KubernetesManifestContainer getManifest(
      String account, String location, String name, boolean includeEvents) {
    Optional<KubernetesCredentials> optionalCredentials = accountResolver.getCredentials(account);
    if (!optionalCredentials.isPresent()) {
      return null;
    }
    KubernetesCredentials credentials = optionalCredentials.get();

    KubernetesCoordinates coords;
    try {
      coords =
          KubernetesCoordinates.builder()
              .namespace(location)
              .fullResourceName(name)
              .build()
              .withDefaultedNamespace(credentials);
    } catch (IllegalArgumentException e) {
      return null;
    }

    if (!credentials.isNamespaceAllowed(coords.getNamespace())) {
      log.warn(
          "Refusing to read {} in account {}: namespace {} is not permitted by the account",
          name,
          account,
          coords.getNamespace());
      return null;
    }

    Future<List<KubernetesManifest>> events =
        includeEvents
            ? executorService.submit(() -> credentials.eventsFor(coords))
            : Futures.immediateFuture(ImmutableList.of());

    Future<List<ContainerMetric>> metrics =
        includeEvents
                && coords.getKind().equals(KubernetesKind.POD)
                && credentials.isMetricsEnabled()
            ? executorService.submit(() -> getPodMetrics(credentials, coords))
            : Futures.immediateFuture(ImmutableList.of());

    KubernetesManifest manifest = credentials.get(coords);
    if (manifest == null) {
      events.cancel(true);
      metrics.cancel(true);
      return null;
    }

    try {
      return KubernetesManifestContainerBuilder.buildManifest(
          credentials, manifest, events.get(), metrics.get());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      events.cancel(true);
      metrics.cancel(true);
      log.warn("Interrupted while fetching manifest: {}", coords);
      return null;
    } catch (ExecutionException e) {
      throw new RuntimeException(e.getCause());
    }
  }

  private ImmutableList<ContainerMetric> getPodMetrics(
      KubernetesCredentials credentials, KubernetesCoordinates coords) {
    return credentials.topPod(coords).stream()
        .map(KubernetesPodMetric::getContainerMetrics)
        .flatMap(Collection::stream)
        .collect(toImmutableList());
  }

  public List<KubernetesManifest> getClusterAndSortAscending(
      String account, String location, String kind, String cluster, String app, Sort sort) {
    KubernetesKind kubernetesKind = KubernetesKind.fromString(kind);
    return accountResolver
        .getCredentials(account)
        .map(
            credentials ->
                listPermitted(credentials, kubernetesKind, location).stream()
                    .filter(
                        m ->
                            cluster.equals(KubernetesManifestAnnotater.getManifestCluster(m))
                                && app.equals(
                                    KubernetesManifestAnnotater.getManifestApplication(m)))
                    .sorted(
                        (m1, m2) ->
                            credentials
                                .getResourcePropertyRegistry()
                                .get(kubernetesKind)
                                .getHandler()
                                .comparatorFor(sort)
                                .compare(m1, m2))
                    .collect(Collectors.toList()))
        .orElseThrow(() -> new IllegalArgumentException("Unable to resolve account: " + account));
  }

  public List<KubernetesCoordinates> getClusterManifestCoordinates(
      String account, String location, String kind, String app, String cluster) {
    KubernetesKind kubernetesKind = KubernetesKind.fromString(kind);
    return accountResolver
        .getCredentials(account)
        .map(
            credentials ->
                listPermitted(credentials, kubernetesKind, location).stream()
                    .filter(
                        m ->
                            cluster.equals(KubernetesManifestAnnotater.getManifestCluster(m))
                                && app.equals(
                                    KubernetesManifestAnnotater.getManifestApplication(m)))
                    .map(KubernetesCoordinates::fromManifest)
                    .collect(Collectors.toList()))
        .orElseThrow(() -> new IllegalArgumentException("Unable to resolve account: " + account));
  }

  /**
   * Lists the kind in the namespace, or returns nothing if the account doesn't permit access to the
   * namespace. An unset namespace of a namespaced kind is resolved to the default namespace rather
   * than listing every namespace.
   */
  private ImmutableList<KubernetesManifest> listPermitted(
      KubernetesCredentials credentials, KubernetesKind kind, String location) {
    String namespace =
        KubernetesCoordinates.builder()
            .kind(kind)
            .namespace(location)
            .build()
            .withDefaultedNamespace(credentials)
            .getNamespace();
    if (!credentials.isNamespaceAllowed(namespace)) {
      log.warn(
          "Refusing to list {} in account {}: namespace {} is not permitted by the account",
          kind,
          credentials.getAccountName(),
          namespace);
      return ImmutableList.of();
    }
    return credentials.list(kind, namespace);
  }

  public enum Sort {
    AGE,
    SIZE
  }
}
