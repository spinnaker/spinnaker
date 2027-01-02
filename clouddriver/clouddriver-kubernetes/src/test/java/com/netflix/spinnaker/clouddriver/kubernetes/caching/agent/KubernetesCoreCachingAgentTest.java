/*
 * Copyright 2019 Google, LLC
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

package com.netflix.spinnaker.clouddriver.kubernetes.caching.agent;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.netflix.spinnaker.cats.agent.AgentDataType.Authority.AUTHORITATIVE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.io.Resources;
import com.netflix.spinnaker.cats.agent.AgentDataType;
import com.netflix.spinnaker.cats.agent.CacheResult;
import com.netflix.spinnaker.cats.cache.CacheData;
import com.netflix.spinnaker.cats.cache.DefaultJsonCacheData;
import com.netflix.spinnaker.cats.mem.InMemoryCache;
import com.netflix.spinnaker.cats.provider.DefaultProviderCache;
import com.netflix.spinnaker.cats.provider.ProviderCache;
import com.netflix.spinnaker.clouddriver.core.services.Front50Service;
import com.netflix.spinnaker.clouddriver.kubernetes.caching.Keys;
import com.netflix.spinnaker.clouddriver.kubernetes.config.KubernetesAccountProperties.ManagedAccount;
import com.netflix.spinnaker.clouddriver.kubernetes.config.KubernetesConfigurationProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.description.GlobalResourcePropertyRegistry;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesCoordinates;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesSpinnakerKindMap;
import com.netflix.spinnaker.clouddriver.kubernetes.description.ResourcePropertyRegistry;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.*;
import com.netflix.spinnaker.clouddriver.kubernetes.names.KubernetesManifestNamer;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.*;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.CustomResourceStatusEvaluator;
import com.netflix.spinnaker.clouddriver.kubernetes.op.job.KubectlJobExecutor;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesNamedAccountCredentials;
import com.netflix.spinnaker.clouddriver.model.Front50Application;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.IntStream;
import lombok.Value;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import retrofit2.mock.Calls;

final class KubernetesCoreCachingAgentTest {
  private static final String ACCOUNT = "my-account";
  private static final String NAMESPACE1 = "test-namespace";
  private static final String NAMESPACE2 = "test-namespace2";
  private static final String DEPLOYMENT_NAME = "my-deployment";
  private static final String STORAGE_CLASS_NAME = "my-storage-class";

  private static final String DEPLOYMENT_KIND = KubernetesKind.DEPLOYMENT.toString();
  private static final String STORAGE_CLASS_KIND = KubernetesKind.STORAGE_CLASS.toString();

  private static final ImmutableMap<KubernetesKind, KubernetesKindProperties> kindProperties =
      ImmutableMap.<KubernetesKind, KubernetesKindProperties>builder()
          .put(
              KubernetesKind.DEPLOYMENT,
              KubernetesKindProperties.create(KubernetesKind.DEPLOYMENT, true))
          .put(
              KubernetesKind.STORAGE_CLASS,
              KubernetesKindProperties.create(KubernetesKind.STORAGE_CLASS, false))
          .put(
              KubernetesKind.NAMESPACE,
              KubernetesKindProperties.create(KubernetesKind.NAMESPACE, false))
          .put(KubernetesKind.POD, KubernetesKindProperties.create(KubernetesKind.POD, true))
          .put(
              KubernetesKind.REPLICA_SET,
              KubernetesKindProperties.create(KubernetesKind.REPLICA_SET, true))
          .build();

  private static final ObjectMapper objectMapper = new ObjectMapper();
  private static final ResourcePropertyRegistry resourcePropertyRegistry =
      new GlobalResourcePropertyRegistry(
          ImmutableList.of(),
          new KubernetesUnregisteredCustomResourceHandler(
              CustomResourceStatusEvaluator.disabled()));
  private static final ImmutableList<KubernetesHandler> handlers =
      ImmutableList.of(
          new KubernetesDeploymentHandler(),
          new KubernetesReplicaSetHandler(),
          new KubernetesServiceHandler(),
          new KubernetesPodHandler(),
          new KubernetesConfigMapHandler());
  private static final KubernetesSpinnakerKindMap kubernetesSpinnakerKindMap =
      new KubernetesSpinnakerKindMap(handlers);

  /** A test Deployment manifest */
  private static KubernetesManifest deploymentManifest(String deploymentName) {
    KubernetesManifest deployment = new KubernetesManifest();
    deployment.put("metadata", new HashMap<>());
    deployment.setNamespace(NAMESPACE1);
    deployment.setKind(KubernetesKind.DEPLOYMENT);
    deployment.setApiVersion(KubernetesApiVersion.APPS_V1);
    deployment.setName(deploymentName);
    return deployment;
  }

  /** A test StorageClass manifest object */
  private static KubernetesManifest storageClassManifest() {
    KubernetesManifest storageClass = new KubernetesManifest();
    storageClass.put("metadata", new HashMap<>());
    storageClass.setKind(KubernetesKind.STORAGE_CLASS);
    storageClass.setApiVersion(KubernetesApiVersion.fromString("storage.k8s.io/v1"));
    storageClass.setName(STORAGE_CLASS_NAME);
    return storageClass;
  }

  /**
   * Returns a mock KubernetesCredentials object. When {@code includeDeployment} is false, {@code
   * list()} never returns the test Deployment manifest -- simulating the account having zero live
   * Deployments this cycle (e.g. the last one was just deleted), while other kinds (StorageClass)
   * are still found.
   */
  private static KubernetesCredentials mockKubernetesCredentials(
      String deploymentName, boolean includeDeployment) {
    KubernetesCredentials credentials = mock(KubernetesCredentials.class);
    when(credentials.getGlobalKinds(any())).thenReturn(kindProperties.keySet().asList());
    when(credentials.getKindProperties(any(KubernetesKind.class)))
        .thenAnswer(invocation -> kindProperties.get(invocation.getArgument(0)));
    when(credentials.getDeclaredNamespaces()).thenReturn(ImmutableList.of(NAMESPACE1, NAMESPACE2));
    when(credentials.getResourcePropertyRegistry()).thenReturn(resourcePropertyRegistry);
    when(credentials.get(
            KubernetesCoordinates.builder()
                .kind(KubernetesKind.DEPLOYMENT)
                .namespace(NAMESPACE1)
                .name(deploymentName)
                .build()))
        .thenReturn(deploymentManifest(deploymentName));
    when(credentials.get(
            KubernetesCoordinates.builder()
                .kind(KubernetesKind.STORAGE_CLASS)
                .name(STORAGE_CLASS_NAME)
                .build()))
        .thenReturn(storageClassManifest());
    Answer<ImmutableList<KubernetesManifest>> listAnswer =
        invocation -> {
          Object[] args = invocation.getArguments();
          ImmutableSet<KubernetesKind> kinds = ImmutableSet.copyOf((List<KubernetesKind>) args[0]);
          String namespace = (String) args[1];
          ImmutableList.Builder<KubernetesManifest> result = new ImmutableList.Builder<>();
          if (includeDeployment
              && kinds.contains(KubernetesKind.DEPLOYMENT)
              && NAMESPACE1.equals(namespace)) {
            result.add(deploymentManifest(deploymentName));
          }
          if (kinds.contains(KubernetesKind.STORAGE_CLASS)) {
            result.add(storageClassManifest());
          }
          return result.build();
        };
    when(credentials.list(any(List.class), any())).thenAnswer(listAnswer);
    // KubernetesCachingAgent#loadResources calls listAuthoritative, not list, when driving cache
    // eviction -- see KubectlJobExecutor#listAuthoritative.
    when(credentials.listAuthoritative(any(List.class), any())).thenAnswer(listAnswer);
    when(credentials.getNamer()).thenReturn(new KubernetesManifestNamer());
    when(credentials.isValidKind(any(KubernetesKind.class))).thenReturn(true);
    when(credentials.getKubernetesSpinnakerKindMap())
        .thenReturn(
            new KubernetesSpinnakerKindMap(
                List.of(new KubernetesDeploymentHandler(), new KubernetesStorageClassHandler())));
    return credentials;
  }

  /**
   * Returns a KubernetesNamedAccountCredentials that contains a mock KubernetesCredentials object
   */
  private static KubernetesNamedAccountCredentials getNamedAccountCredentials() {
    return getNamedAccountCredentials(DEPLOYMENT_NAME);
  }

  /**
   * Returns a KubernetesNamedAccountCredentials with a custom deployment name that contains a mock
   * KubernetesCredentials object
   */
  private static KubernetesNamedAccountCredentials getNamedAccountCredentials(
      String deploymentName) {
    return getNamedAccountCredentials(deploymentName, true);
  }

  /**
   * Returns a KubernetesNamedAccountCredentials backed by a mock KubernetesCredentials object. When
   * {@code includeDeployment} is false, the account is set up to report zero live Deployments, as
   * though the last one was just deleted.
   */
  private static KubernetesNamedAccountCredentials getNamedAccountCredentials(
      String deploymentName, boolean includeDeployment) {
    ManagedAccount managedAccount = new ManagedAccount();
    managedAccount.setName(ACCOUNT);

    KubernetesCredentials mockCredentials =
        mockKubernetesCredentials(deploymentName, includeDeployment);
    KubernetesCredentials.Factory credentialFactory = mock(KubernetesCredentials.Factory.class);
    when(credentialFactory.build(managedAccount)).thenReturn(mockCredentials);
    return new KubernetesNamedAccountCredentials(managedAccount, credentialFactory);
  }

  /**
   * Given a KubernetesNamedAccountCredentials object and the number of caching agents to build,
   * builds a set of caching agents responsible for caching the account's data and returns a
   * collection of those agents.
   */
  private static ImmutableCollection<KubernetesCoreCachingAgent> createCachingAgents(
      KubernetesNamedAccountCredentials credentials,
      int agentCount,
      KubernetesConfigurationProperties configurationProperties) {
    return IntStream.range(0, agentCount)
        .mapToObj(
            i ->
                new KubernetesCoreCachingAgent(
                    credentials,
                    objectMapper,
                    new SimpleMeterRegistry(),
                    i,
                    agentCount,
                    10L,
                    configurationProperties,
                    kubernetesSpinnakerKindMap,
                    null))
        .collect(toImmutableList());
  }

  /**
   * Given a KubernetesNamedAccountCredentials object, the number of caching agents to build and
   * whether front50 needs to be queried for presence of an application, builds a set of caching
   * agents responsible for caching the account's data and returns a collection of those agents
   */
  private static ImmutableCollection<KubernetesCoreCachingAgent> createCachingAgents(
      KubernetesNamedAccountCredentials credentials,
      int agentCount,
      Front50ApplicationLoader front50ApplicationLoader,
      boolean checkApplicationInFront50) {
    KubernetesConfigurationProperties kubernetesConfigurationProperties =
        new KubernetesConfigurationProperties();
    if (!checkApplicationInFront50) {
      return createCachingAgents(credentials, agentCount, kubernetesConfigurationProperties);
    }

    kubernetesConfigurationProperties.getCache().setCheckApplicationInFront50(true);
    return IntStream.range(0, agentCount)
        .mapToObj(
            i ->
                new KubernetesCoreCachingAgent(
                    credentials,
                    objectMapper,
                    new SimpleMeterRegistry(),
                    i,
                    agentCount,
                    10L,
                    kubernetesConfigurationProperties,
                    kubernetesSpinnakerKindMap,
                    front50ApplicationLoader))
        .collect(toImmutableList());
  }

  /**
   * Given a collection of OnDemandAgent.OnDemandResult, return all cache results in these on-demand
   * results.
   */
  private static ImmutableMap<String, Collection<CacheData>> extractCacheResults(
      Collection<CacheResult> onDemandResults) {
    return onDemandResults.stream()
        .map(result -> result.getCacheResults().entrySet())
        .flatMap(Collection::stream)
        .collect(
            ImmutableSetMultimap.flatteningToImmutableSetMultimap(
                Map.Entry::getKey, e -> e.getValue().stream()))
        .asMap();
  }

  /** Given a collection of ProviderCache, return all on-demand entries in these caches. */
  private static ImmutableMap<String, Collection<DefaultJsonCacheData>> extractCacheEntries(
      Collection<ProviderCache> providerCaches) {
    return providerCaches.stream()
        .map(providerCache -> providerCache.getAll("onDemand"))
        .flatMap(Collection::stream)
        .filter(Objects::nonNull)
        .map(
            cacheData -> {
              try {
                return objectMapper.readValue(
                    (String) cacheData.getAttributes().get("cacheResults"),
                    new TypeReference<Map<String, Collection<DefaultJsonCacheData>>>() {});
              } catch (IOException e) {
                throw new RuntimeException(e);
              }
            })
        .map(Map::entrySet)
        .flatMap(Collection::stream)
        .collect(
            ImmutableSetMultimap.flatteningToImmutableSetMultimap(
                Map.Entry::getKey, e -> e.getValue().stream()))
        .asMap();
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 10})
  public void loadData(int numAgents) {
    String deploymentKey =
        Keys.InfrastructureCacheKey.createKey(
            KubernetesKind.DEPLOYMENT, ACCOUNT, NAMESPACE1, DEPLOYMENT_NAME);

    String storageClassKey =
        Keys.InfrastructureCacheKey.createKey(
            KubernetesKind.STORAGE_CLASS, ACCOUNT, "", STORAGE_CLASS_NAME);

    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    configurationProperties.getCache().setCacheAll(true);

    ImmutableCollection<KubernetesCoreCachingAgent> cachingAgents =
        createCachingAgents(getNamedAccountCredentials(), numAgents, configurationProperties);
    LoadDataResult loadDataResult = processLoadData(cachingAgents, ImmutableMap.of());

    assertThat(loadDataResult.getResults()).containsKey(DEPLOYMENT_KIND);
    Collection<CacheData> deployments = loadDataResult.getResults().get(DEPLOYMENT_KIND);
    assertThat(deployments).extracting(CacheData::getId).containsExactly(deploymentKey);
    assertThat(deployments)
        .extracting(deployment -> deployment.getAttributes().get("name"))
        .containsExactly(DEPLOYMENT_NAME);

    // storage class kind should be cached
    validateStorageClassInCacheResult(storageClassKey, loadDataResult.getResults());
  }

  /**
   * Regression test for a stale-cache bug: if the last live resource of an authoritative kind (e.g.
   * the last Deployment in a namespace) is deleted, that kind must still show up in the CacheResult
   * with an empty entry. Downstream caches (SqlCache in particular) only run their
   * existingIds-minus-currentIds eviction diff for types present in the CacheResult; if the kind is
   * silently absent instead, the deleted resource's row is never cleaned up until a resource of
   * that same kind reappears in the namespace in a later cycle.
   */
  @ParameterizedTest
  @ValueSource(ints = {1, 2, 10})
  public void loadDataStillReportsAuthoritativeKindWhenNoLiveResourcesFound(int numAgents) {
    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    configurationProperties.getCache().setCacheAll(true);

    KubernetesNamedAccountCredentials namedAccountCredentials =
        getNamedAccountCredentials(DEPLOYMENT_NAME, /* includeDeployment= */ false);

    ImmutableCollection<KubernetesCoreCachingAgent> cachingAgents =
        createCachingAgents(namedAccountCredentials, numAgents, configurationProperties);

    // Inspect each agent's raw CacheResult directly: a Guava Multimap (used by the
    // extractCacheResults test helper elsewhere in this file) cannot represent a key with zero
    // values, so it isn't suitable for asserting presence of an empty entry -- go straight to
    // CacheResult#getCacheResults() instead.
    for (KubernetesCoreCachingAgent cachingAgent : cachingAgents) {
      ProviderCache providerCache = new DefaultProviderCache(new InMemoryCache());
      CacheResult result = cachingAgent.loadData(providerCache);
      assertThat(result.getCacheResults()).containsKey(DEPLOYMENT_KIND);
      assertThat(result.getCacheResults().get(DEPLOYMENT_KIND)).isEmpty();
    }
  }

  /**
   * Same as above, but with {@code cacheKinds} limited to a kind that has no live resources, so
   * that nothing at all is listed. The kind must still be reported with an empty entry, or its
   * stale rows are never evicted.
   */
  @Test
  public void loadDataReportsConfiguredCacheKindWhenNothingIsListed() {
    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    configurationProperties.getCache().setCacheAll(false);
    configurationProperties.getCache().setCacheKinds(List.of(DEPLOYMENT_KIND));

    KubernetesNamedAccountCredentials namedAccountCredentials =
        getNamedAccountCredentials(DEPLOYMENT_NAME, /* includeDeployment= */ false);
    KubernetesCoreCachingAgent cachingAgent =
        createCachingAgents(namedAccountCredentials, 1, configurationProperties).asList().get(0);

    CacheResult result = cachingAgent.loadData(new DefaultProviderCache(new InMemoryCache()));

    assertThat(result.getCacheResults()).containsOnlyKeys(DEPLOYMENT_KIND);
    assertThat(result.getCacheResults().get(DEPLOYMENT_KIND)).isEmpty();
  }

  @Test
  public void cacheKindsFilterIsOnlySetWhenCacheKindsApply() {
    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    KubernetesCoreCachingAgent cachingAgent =
        createCachingAgents(getNamedAccountCredentials(), 1, configurationProperties)
            .asList()
            .get(0);

    configurationProperties.getCache().setCacheAll(false);
    assertThat(cachingAgent.getCacheKindsFilter()).isNull();

    configurationProperties.getCache().setCacheKinds(List.of(DEPLOYMENT_KIND));
    assertThat(cachingAgent.getCacheKindsFilter()).containsExactly(KubernetesKind.DEPLOYMENT);

    configurationProperties.getCache().setCacheAll(true);
    assertThat(cachingAgent.getCacheKindsFilter()).isNull();
  }

  /**
   * Regression test for a follow-up gap: a kind absent from a cycle's listing because kubectl hit a
   * permission ("forbidden") error looks identical, from loadPrimaryResourceList's perspective, to
   * that kind genuinely having zero live resources. If treated the same as a real empty kind, the
   * empty-cache backfill above would make SqlCache evict any previously cached entries for it --
   * even though we simply failed to observe them, not confirmed they're gone.
   *
   * <p>KubernetesCachingAgent#loadResources must instead catch {@link
   * KubectlJobExecutor.KubectlForbiddenException} and exclude every kind in that failed batch from
   * the backfill, leaving their cache entries untouched, while kinds fetched via a separate,
   * successful call (e.g. cluster-scoped StorageClass here) are unaffected.
   */
  @Test
  public void loadDataDoesNotBackfillKindsDeniedByPermissionError() {
    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    configurationProperties.getCache().setCacheAll(true);

    KubernetesCredentials credentials = mock(KubernetesCredentials.class);
    when(credentials.getGlobalKinds(any())).thenReturn(kindProperties.keySet().asList());
    when(credentials.getKindProperties(any(KubernetesKind.class)))
        .thenAnswer(invocation -> kindProperties.get(invocation.getArgument(0)));
    when(credentials.getDeclaredNamespaces()).thenReturn(ImmutableList.of(NAMESPACE1, NAMESPACE2));
    when(credentials.getResourcePropertyRegistry()).thenReturn(resourcePropertyRegistry);
    when(credentials.getNamer()).thenReturn(new KubernetesManifestNamer());
    when(credentials.isValidKind(any(KubernetesKind.class))).thenReturn(true);
    when(credentials.getKubernetesSpinnakerKindMap())
        .thenReturn(
            new KubernetesSpinnakerKindMap(
                List.of(new KubernetesDeploymentHandler(), new KubernetesStorageClassHandler())));
    // Namespace-scoped kinds (Deployment, Pod, ReplicaSet) are all requested together in one
    // batch per namespace; simulate the account lacking permission to list that batch entirely.
    // Cluster-scoped kinds (StorageClass, Namespace) are requested separately and still succeed.
    when(credentials.listAuthoritative(any(List.class), any()))
        .thenAnswer(
            invocation -> {
              Object[] args = invocation.getArguments();
              List<KubernetesKind> kinds = (List<KubernetesKind>) args[0];
              String namespace = (String) args[1];
              if (namespace != null) {
                throw new KubectlJobExecutor.KubectlForbiddenException(
                    "simulated permission error listing " + kinds + " in " + namespace,
                    ImmutableList.copyOf(kinds),
                    ImmutableList.of());
              }
              ImmutableList.Builder<KubernetesManifest> result = new ImmutableList.Builder<>();
              if (kinds.contains(KubernetesKind.STORAGE_CLASS)) {
                result.add(storageClassManifest());
              }
              return result.build();
            });

    ManagedAccount managedAccount = new ManagedAccount();
    managedAccount.setName(ACCOUNT);
    KubernetesCredentials.Factory credentialFactory = mock(KubernetesCredentials.Factory.class);
    when(credentialFactory.build(managedAccount)).thenReturn(credentials);
    KubernetesNamedAccountCredentials namedAccountCredentials =
        new KubernetesNamedAccountCredentials(managedAccount, credentialFactory);

    KubernetesCoreCachingAgent cachingAgent =
        createCachingAgents(namedAccountCredentials, 1, configurationProperties).asList().get(0);

    ProviderCache providerCache = new DefaultProviderCache(new InMemoryCache());
    CacheResult result = cachingAgent.loadData(providerCache);

    // The namespace-scoped kinds hit the simulated permission error, so their live/dead state is
    // unconfirmed this cycle -- they must not appear at all (neither with data nor as an empty
    // placeholder), since either would let SqlCache's eviction diff run against them.
    assertThat(result.getCacheResults()).doesNotContainKey(DEPLOYMENT_KIND);
    assertThat(result.getCacheResults()).doesNotContainKey(KubernetesKind.POD.toString());
    assertThat(result.getCacheResults()).doesNotContainKey(KubernetesKind.REPLICA_SET.toString());

    // The cluster-scoped StorageClass call succeeded independently and is unaffected.
    assertThat(result.getCacheResults()).containsKey(STORAGE_CLASS_KIND);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  public void testCheckingOfApplicationsInFront50ForLoadData(boolean checkApplicationInFront50)
      throws JsonProcessingException {
    // setup:
    String deploymentKey =
        Keys.InfrastructureCacheKey.createKey(
            KubernetesKind.DEPLOYMENT, ACCOUNT, NAMESPACE1, DEPLOYMENT_NAME);

    Front50Service front50Service = mock(Front50Service.class);
    Front50ApplicationLoader front50ApplicationLoader =
        new Front50ApplicationLoader(front50Service);

    ImmutableCollection<KubernetesCoreCachingAgent> cachingAgents =
        createCachingAgents(
            getNamedAccountCredentials(), 1, front50ApplicationLoader, checkApplicationInFront50);

    when(front50Service.getAllApplicationsUnrestricted())
        .thenReturn(
            Calls.response(getApplicationsFromFront50("applications-response-from-front50.json")));
    front50ApplicationLoader.refreshCache();
    verify(front50Service).getAllApplicationsUnrestricted();

    // when:
    LoadDataResult loadDataResult = processLoadData(cachingAgents, ImmutableMap.of());

    // then:
    verifyNoMoreInteractions(front50Service);

    assertThat(loadDataResult.getResults()).containsKey(DEPLOYMENT_KIND);
    Collection<CacheData> deployments = loadDataResult.getResults().get(DEPLOYMENT_KIND);
    assertThat(deployments).extracting(CacheData::getId).containsExactly(deploymentKey);
    assertThat(deployments)
        .extracting(deployment -> deployment.getAttributes().get("name"))
        .containsExactly(DEPLOYMENT_NAME);
  }

  @Test
  public void testK8sManifestWithNoApplicationInFront50ShouldNotBeCachedInLoadData()
      throws JsonProcessingException {
    // setup:
    String deploymentName = "some-name-not-in-front50";

    Front50Service front50Service = mock(Front50Service.class);
    Front50ApplicationLoader front50ApplicationLoader =
        new Front50ApplicationLoader(front50Service);

    ImmutableCollection<KubernetesCoreCachingAgent> cachingAgents =
        createCachingAgents(
            getNamedAccountCredentials(deploymentName), 1, front50ApplicationLoader, true);

    when(front50Service.getAllApplicationsUnrestricted())
        .thenReturn(
            Calls.response(getApplicationsFromFront50("applications-response-from-front50.json")));

    front50ApplicationLoader.refreshCache();
    verify(front50Service).getAllApplicationsUnrestricted();

    // when:
    LoadDataResult loadDataResult = processLoadData(cachingAgents, ImmutableMap.of());

    // then:
    verifyNoMoreInteractions(front50Service);

    // the deployment should not be cached as its application is not known to front50
    assertThat(loadDataResult.getResults()).doesNotContainKey(DEPLOYMENT_KIND);
    Collection<CacheData> deployments = loadDataResult.getResults().get(DEPLOYMENT_KIND);
    assertThat(deployments).isNullOrEmpty();
  }

  /**
   * Given an on-demand cache request, constructs a set of caching agents and sends the on-demand
   * request to those agents, returning a collection of all non-null results of handing those
   * requests. Any cache entries in primeCacheData will be added to each agent's backing cache
   * before processing the request.
   */
  private static LoadDataResult processLoadData(
      Collection<KubernetesCoreCachingAgent> cachingAgents,
      Map<String, Collection<CacheData>> primeCacheData) {
    ImmutableList.Builder<CacheResult> resultBuilder = new ImmutableList.Builder<>();
    ImmutableList.Builder<ProviderCache> providerCacheBuilder = new ImmutableList.Builder<>();
    cachingAgents.forEach(
        cachingAgent -> {
          ProviderCache providerCache = new DefaultProviderCache(new InMemoryCache());
          providerCacheBuilder.add(providerCache);
          for (String type : primeCacheData.keySet()) {
            for (CacheData cacheData : primeCacheData.get(type)) {
              providerCache.putCacheData(type, cacheData);
            }
          }
          CacheResult result = cachingAgent.loadData(providerCache);
          if (result != null) {
            resultBuilder.add(result);
          }
        });
    return new LoadDataResult(resultBuilder.build(), providerCacheBuilder.build());
  }

  @Value
  private static class LoadDataResult {
    Map<String, Collection<CacheData>> results;
    Map<String, Collection<DefaultJsonCacheData>> cacheEntries;

    LoadDataResult(
        Collection<CacheResult> loadDataResults, Collection<ProviderCache> providerCaches) {
      this.results = extractCacheResults(loadDataResults);
      this.cacheEntries = extractCacheEntries(providerCaches);
    }
  }

  /**
   * See comment in {@link KubernetesCoreCachingAgent#getProvidedDataTypes()} for why we are
   * continuing to use the deprecated Keys.Kind.ARTIFACT.
   */
  @SuppressWarnings("deprecation")
  @ParameterizedTest
  @ValueSource(ints = {1, 2, 10})
  public void authoritativeForLogicalTypes(int numAgents) {
    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    configurationProperties.getCache().setCacheAll(true);

    ImmutableCollection<KubernetesCoreCachingAgent> cachingAgents =
        createCachingAgents(getNamedAccountCredentials(), numAgents, configurationProperties);
    cachingAgents.forEach(
        cachingAgent ->
            assertThat(getAuthoritativeTypes(cachingAgent.getProvidedDataTypes()))
                .containsAll(
                    ImmutableList.of(
                        Keys.LogicalKind.APPLICATIONS.toString(),
                        Keys.LogicalKind.CLUSTERS.toString(),
                        Keys.Kind.ARTIFACT.toString())));
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 10})
  public void authoritativeForKubernetesKinds(int numAgents) {
    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    configurationProperties.getCache().setCacheAll(true);

    ImmutableCollection<KubernetesCoreCachingAgent> cachingAgents =
        createCachingAgents(getNamedAccountCredentials(), numAgents, configurationProperties);
    cachingAgents.forEach(
        cachingAgent ->
            assertThat(getAuthoritativeTypes(cachingAgent.getProvidedDataTypes()))
                .containsAll(
                    ImmutableList.of(
                        KubernetesKind.NAMESPACE.toString(),
                        KubernetesKind.POD.toString(),
                        KubernetesKind.REPLICA_SET.toString())));
  }

  /**
   * filteredPrimaryKinds returns all registered core kinds, coming from {@link
   * KubernetesCoreCachingAgentTest#kindProperties}
   */
  @Test
  public void filteredPrimaryKindsAll() {
    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    configurationProperties.getCache().setCacheAll(true);
    KubernetesNamedAccountCredentials namedAccountCredentials = getNamedAccountCredentials();
    KubernetesCoreCachingAgent cachingAgent =
        createCachingAgents(namedAccountCredentials, 1, configurationProperties).asList().get(0);

    List<KubernetesKind> filteredPrimaryKinds = cachingAgent.filteredPrimaryKinds();

    KubernetesKind[] expected = kindProperties.keySet().toArray(new KubernetesKind[0]);
    assertThat(filteredPrimaryKinds)
        .containsExactlyInAnyOrder(expected); // has everything in global kinds
  }

  /**
   * filteredPrimaryKinds returns only core kinds specified in {@link
   * KubernetesConfigurationProperties.Cache#getCacheKinds()}
   */
  @Test
  public void filteredPrimaryKindsFromConfig() {
    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    configurationProperties.getCache().setCacheAll(false);
    configurationProperties
        .getCache()
        .setCacheKinds(Arrays.asList("deployment", "myCustomKind.my.group"));
    KubernetesCoreCachingAgent cachingAgent =
        createCachingAgents(getNamedAccountCredentials(), 1, configurationProperties)
            .asList()
            .get(0);

    List<KubernetesKind> filteredPrimaryKinds = cachingAgent.filteredPrimaryKinds();

    assertThat(filteredPrimaryKinds)
        .containsExactlyInAnyOrder(KubernetesKind.fromString("deployment")); // only has core kinds
  }

  /**
   * filteredPrimaryKinds returns only core kinds mapped to SpinnakerKinds that show in classic
   * infrastructure screens {@link KubernetesCachingAgent#SPINNAKER_UI_KINDS}
   */
  @Test
  public void filteredPrimaryKindsSpinnakerUI() {
    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    KubernetesCoreCachingAgent cachingAgent =
        createCachingAgents(getNamedAccountCredentials(), 1, configurationProperties)
            .asList()
            .get(0);

    List<KubernetesKind> filteredPrimaryKinds = cachingAgent.filteredPrimaryKinds();

    KubernetesKind[] expected =
        KubernetesCachingAgent.SPINNAKER_UI_KINDS.stream()
            .map(kubernetesSpinnakerKindMap::translateSpinnakerKind)
            .flatMap(Collection::stream)
            .filter(kindProperties::containsKey)
            .toArray(KubernetesKind[]::new);
    assertThat(filteredPrimaryKinds).containsExactlyInAnyOrder(expected); // only has UI kinds
  }

  /**
   * filteredPrimaryKinds doesn't include kinds specified in {@link
   * KubernetesConfigurationProperties.Cache#getCacheOmitKinds()}
   */
  @Test
  public void filteredPrimaryKindsOmitKind() {
    KubernetesConfigurationProperties configurationProperties =
        new KubernetesConfigurationProperties();
    configurationProperties.getCache().setCacheOmitKinds(Collections.singletonList("deployment"));
    KubernetesCoreCachingAgent cachingAgent =
        createCachingAgents(getNamedAccountCredentials(), 1, configurationProperties)
            .asList()
            .get(0);

    List<KubernetesKind> filteredPrimaryKinds = cachingAgent.filteredPrimaryKinds();

    KubernetesKind[] expected =
        KubernetesCachingAgent.SPINNAKER_UI_KINDS.stream()
            .map(kubernetesSpinnakerKindMap::translateSpinnakerKind)
            .flatMap(Collection::stream)
            .filter(kindProperties::containsKey)
            .filter(k -> !k.equals(KubernetesKind.DEPLOYMENT))
            .toArray(KubernetesKind[]::new);
    assertThat(filteredPrimaryKinds).containsExactlyInAnyOrder(expected); // excludes Deployment
  }

  private static ImmutableList<String> getAuthoritativeTypes(
      Collection<AgentDataType> agentDataTypes) {
    return agentDataTypes.stream()
        .filter(dataType -> dataType.getAuthority() == AUTHORITATIVE)
        .map(AgentDataType::getTypeName)
        .collect(toImmutableList());
  }

  private void validateStorageClassInCacheResult(
      String storageClassKey, Map<String, Collection<CacheData>> cacheResults) {
    assertThat(cacheResults).containsKey(STORAGE_CLASS_KIND);
    Collection<CacheData> storageClasses = cacheResults.get(STORAGE_CLASS_KIND);
    assertThat(storageClasses).extracting(CacheData::getId).contains(storageClassKey);
    assertThat(storageClasses)
        .extracting(storageClass -> storageClass.getAttributes().get("name"))
        .containsExactly(STORAGE_CLASS_NAME);
  }

  private Set<Front50Application> getApplicationsFromFront50(String fileName)
      throws JsonProcessingException {
    return objectMapper.readValue(
        getResource(fileName), new TypeReference<Set<Front50Application>>() {});
  }

  private String getResource(String name) {
    try {
      return Resources.toString(
          KubernetesCoreCachingAgentTest.class.getResource(name), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
