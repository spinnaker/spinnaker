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

package com.netflix.spinnaker.clouddriver.kubernetes.security;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.ImmutableSet.toImmutableSet;
import static lombok.EqualsAndHashCode.Include;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.netflix.spinnaker.clouddriver.data.task.Task;
import com.netflix.spinnaker.clouddriver.kubernetes.caching.agent.KubernetesCacheDataConverter;
import com.netflix.spinnaker.clouddriver.kubernetes.config.CustomKubernetesResource;
import com.netflix.spinnaker.clouddriver.kubernetes.config.KubernetesAccountProperties.ManagedAccount;
import com.netflix.spinnaker.clouddriver.kubernetes.config.KubernetesCachingPolicy;
import com.netflix.spinnaker.clouddriver.kubernetes.config.LinkedDockerRegistryConfiguration;
import com.netflix.spinnaker.clouddriver.kubernetes.config.RawResourcesEndpointConfig;
import com.netflix.spinnaker.clouddriver.kubernetes.description.AccountResourcePropertyRegistry;
import com.netflix.spinnaker.clouddriver.kubernetes.description.ApiResourceInfo;
import com.netflix.spinnaker.clouddriver.kubernetes.description.GlobalResourcePropertyRegistry;
import com.netflix.spinnaker.clouddriver.kubernetes.description.JsonPatch;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesCoordinates;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesPatchOptions;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesPodMetric;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesResourceProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesSpinnakerKindMap;
import com.netflix.spinnaker.clouddriver.kubernetes.description.ResourcePropertyRegistry;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKindProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.names.KubernetesNamerRegistry;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.CustomResourceStatusEvaluator;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.KubernetesCustomResourceHandler;
import com.netflix.spinnaker.clouddriver.kubernetes.op.handler.KubernetesHandler;
import com.netflix.spinnaker.clouddriver.kubernetes.op.job.KubectlJobExecutor;
import com.netflix.spinnaker.clouddriver.kubernetes.op.job.KubectlJobExecutor.KubectlException;
import com.netflix.spinnaker.clouddriver.kubernetes.op.job.KubectlJobExecutor.KubectlNotFoundException;
import com.netflix.spinnaker.kork.configserver.ConfigFileService;
import com.netflix.spinnaker.moniker.Namer;
import io.kubernetes.client.openapi.models.V1CustomResourceDefinition;
import io.kubernetes.client.openapi.models.V1DeleteOptions;
import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@EqualsAndHashCode(onlyExplicitlyIncluded = true)
public class KubernetesCredentials {
  private static final Logger log = LoggerFactory.getLogger(KubernetesCredentials.class);
  private static final int CRD_EXPIRY_SECONDS = 30;
  private static final int API_RESOURCES_EXPIRY_SECONDS = 300;
  private static final int NAMESPACE_EXPIRY_SECONDS = 30;

  private final MeterRegistry registry;
  private final Clock clock;
  private final KubectlJobExecutor jobExecutor;
  private final GlobalResourcePropertyRegistry globalResourcePropertyRegistry;
  private final CustomResourceStatusEvaluator customResourceStatusEvaluator;

  @Include @Getter @Nonnull private final String accountName;

  @Include @Getter private final ImmutableList<String> namespaces;

  @Include @Getter private final ImmutableList<String> omitNamespaces;

  @Include @Getter private final ImmutableSet<KubernetesKind> kinds;

  @Include @Getter private final ImmutableSet<KubernetesKind> omitKinds;

  @Include @Getter private final List<CustomKubernetesResource> customResources;

  @Include @Getter private final String kubectlExecutable;

  @Include @Getter private final Integer kubectlRequestTimeoutSeconds;

  @Getter private final String kubeconfigFile;

  @Include private final String kubeconfigFileHash;

  @Include @Getter private final boolean serviceAccount;

  @Include @Getter private final String context;

  @Include @Getter private final boolean onlySpinnakerManaged;

  @Include @Getter private final boolean cacheAllApplicationRelationships;

  @Include @Getter private final RawResourcesEndpointConfig rawResourcesEndpointConfig;

  @Include private final boolean checkPermissionsOnStartup;

  @Include @Getter private final List<KubernetesCachingPolicy> cachingPolicies;

  @Include @JsonIgnore @Getter private final String oAuthServiceAccount;

  @Include @JsonIgnore @Getter private final List<String> oAuthScopes;

  @Include private boolean metrics;

  @Include @Getter private final boolean debug;

  @Getter private final ResourcePropertyRegistry resourcePropertyRegistry;
  private final KubernetesKindRegistry kindRegistry;
  @Getter private final KubernetesSpinnakerKindMap kubernetesSpinnakerKindMap;
  private final PermissionValidator permissionValidator;
  private final Supplier<ImmutableMap<KubernetesKind, KubernetesKindProperties>> crdSupplier =
      Suppliers.memoizeWithExpiration(this::crdSupplier, CRD_EXPIRY_SECONDS, TimeUnit.SECONDS);
  private final Supplier<ImmutableMap<KubernetesKind, KubernetesKindProperties>>
      apiResourcesSupplier =
          Suppliers.memoizeWithExpiration(
              this::apiResourcesSupplier, API_RESOURCES_EXPIRY_SECONDS, TimeUnit.SECONDS);
  private final Memoizer<ImmutableList<String>> liveNamespaceSupplier =
      Memoizer.memoizeWithExpiration(
          this::namespaceSupplier, NAMESPACE_EXPIRY_SECONDS, TimeUnit.SECONDS);
  @Getter private final Namer<KubernetesManifest> namer;

  public KubernetesCredentials(
      MeterRegistry registry,
      KubectlJobExecutor jobExecutor,
      ManagedAccount managedAccount,
      AccountResourcePropertyRegistry.Factory resourcePropertyRegistryFactory,
      KubernetesKindRegistry.Factory kindRegistryFactory,
      KubernetesSpinnakerKindMap kubernetesSpinnakerKindMap,
      String kubeconfigFile,
      Namer<KubernetesManifest> manifestNamer,
      GlobalResourcePropertyRegistry globalResourcePropertyRegistry,
      CustomResourceStatusEvaluator customResourceStatusEvaluator) {
    this.registry = registry;
    this.customResourceStatusEvaluator = customResourceStatusEvaluator;
    this.clock = registry.config().clock();
    this.jobExecutor = jobExecutor;
    this.kindRegistry =
        kindRegistryFactory.create(
            this::getCrdProperties,
            managedAccount.getCustomResources().stream()
                .map(
                    cr ->
                        KubernetesKindProperties.create(
                            KubernetesKind.fromString(cr.getKubernetesKind()), cr.isNamespaced()))
                .collect(toImmutableList()));

    this.accountName = Objects.requireNonNull(managedAccount.getName());
    this.namespaces = ImmutableList.copyOf(managedAccount.getNamespaces());
    this.omitNamespaces = ImmutableList.copyOf(managedAccount.getOmitNamespaces());
    this.kinds =
        managedAccount.getKinds().stream()
            .map(KubernetesKind::fromString)
            .collect(toImmutableSet());
    this.omitKinds =
        managedAccount.getOmitKinds().stream()
            .map(KubernetesKind::fromString)
            .collect(toImmutableSet());
    this.permissionValidator = new PermissionValidator();

    this.customResources = managedAccount.getCustomResources();
    this.resourcePropertyRegistry =
        resourcePropertyRegistryFactory.create(
            managedAccount.getCustomResources().stream()
                .map(
                    cr ->
                        KubernetesResourceProperties.fromCustomResource(
                            cr, customResourceStatusEvaluator))
                .collect(toImmutableList()),
            this::discoverResourceProperties);
    this.kubernetesSpinnakerKindMap = kubernetesSpinnakerKindMap;

    this.kubectlExecutable = managedAccount.getKubectlExecutable();
    this.kubectlRequestTimeoutSeconds = managedAccount.getKubectlRequestTimeoutSeconds();
    this.kubeconfigFile = kubeconfigFile;
    this.kubeconfigFileHash = KubeconfigFileHasher.hashKubeconfigFile(kubeconfigFile);
    this.serviceAccount = managedAccount.isServiceAccount();
    this.context = managedAccount.getContext();

    this.onlySpinnakerManaged = managedAccount.isOnlySpinnakerManaged();
    this.checkPermissionsOnStartup = managedAccount.isCheckPermissionsOnStartup();
    this.cachingPolicies = managedAccount.getCachingPolicies();

    this.oAuthServiceAccount = managedAccount.getOAuthServiceAccount();
    this.oAuthScopes = managedAccount.getOAuthScopes();

    this.metrics = managedAccount.isMetrics();

    this.debug = managedAccount.isDebug();
    this.namer = manifestNamer;
    this.cacheAllApplicationRelationships = managedAccount.isCacheAllApplicationRelationships();
    this.rawResourcesEndpointConfig = managedAccount.getRawResourcesEndpointConfig();
    this.globalResourcePropertyRegistry = globalResourcePropertyRegistry;
  }

  /**
   * Thin wrapper around a Caffeine cache that handles memoizing a supplier function with expiration
   */
  private static class Memoizer<T> implements Supplier<T> {
    private static final String CACHE_KEY = "key";
    private final LoadingCache<String, T> cache;

    private Memoizer(Supplier<T> supplier, long expirySeconds, TimeUnit timeUnit) {
      this.cache =
          Caffeine.newBuilder()
              .refreshAfterWrite(expirySeconds, timeUnit)
              .build(key -> supplier.get());
    }

    @Override
    public T get() {
      return cache.get(CACHE_KEY);
    }

    /** Return the value from the cache or null if there is no cached value */
    @Nullable
    public T getIfPresent() {
      return cache.getIfPresent(CACHE_KEY);
    }

    public static <U> Memoizer<U> memoizeWithExpiration(
        Supplier<U> supplier, long expirySeconds, TimeUnit timeUnit) {
      return new Memoizer<>(supplier, expirySeconds, timeUnit);
    }
  }

  public enum KubernetesKindStatus {
    VALID("Kind [%s] is a valid kind"),
    KIND_NONE("Kind [%s] is invalid"),
    EXPLICITLY_OMITTED_BY_CONFIGURATION(
        "Kind [%s] included in 'omitKinds' of kubernetes account configuration"),
    MISSING_FROM_ALLOWED_KINDS("Kind [%s] missing in 'kinds' of kubernetes account configuration"),
    UNKNOWN("Kind [%s] is has not been registered and is not a valid CRD installed in the cluster"),
    READ_ERROR(
        "Error reading kind [%s]. Please check connectivity and access permissions to the cluster");

    private final String errorMessage;

    KubernetesKindStatus(String errorMessage) {
      this.errorMessage = errorMessage;
    }

    public String getErrorMessage(KubernetesKind kind) {
      return String.format(this.errorMessage, kind);
    }
  }

  public boolean isValidKind(@Nonnull KubernetesKind kind) {
    return getKindStatus(kind) == KubernetesKindStatus.VALID;
  }

  /**
   * Returns the status of a given kubernetes kind with respect to the current account. Checks of
   * whether a kind is readable are cached for the lifetime of the process (and are only performed
   * when a kind is otherwise considered valid for the account).
   */
  @Nonnull
  public KubernetesKindStatus getKindStatus(@Nonnull KubernetesKind kind) {
    if (kind.equals(KubernetesKind.NONE)) {
      return KubernetesKindStatus.KIND_NONE;
    }

    if (!kinds.isEmpty()) {
      return kinds.contains(kind)
          ? KubernetesKindStatus.VALID
          : KubernetesKindStatus.MISSING_FROM_ALLOWED_KINDS;
    }

    if (omitKinds.contains(kind)) {
      return KubernetesKindStatus.EXPLICITLY_OMITTED_BY_CONFIGURATION;
    }

    if (!kindRegistry.isKindRegistered(kind)) {
      return KubernetesKindStatus.UNKNOWN;
    }

    if (!permissionValidator.isKindReadable(kind)) {
      return KubernetesKindStatus.READ_ERROR;
    }

    return KubernetesKindStatus.VALID;
  }

  private Optional<KubernetesKindProperties> getCrdProperties(
      @Nonnull KubernetesKind kubernetesKind) {
    // First try CRD discovery (more specific)
    Optional<KubernetesKindProperties> crdResult =
        Optional.ofNullable(crdSupplier.get().get(kubernetesKind));
    if (crdResult.isPresent()) {
      return crdResult;
    }

    // Fall back to API resources discovery (broader)
    return Optional.ofNullable(apiResourcesSupplier.get().get(kubernetesKind));
  }

  /**
   * Discovers resource properties for a given kind by triggering CRD and API resource discovery.
   * This method is called by AccountResourcePropertyRegistry when looking up a handler for a kind
   * that hasn't been discovered yet. It triggers the lazy suppliers which populate the global
   * registry maps as a side effect.
   *
   * @param kind the Kubernetes kind to discover
   */
  private void discoverResourceProperties(@Nonnull KubernetesKind kind) {
    // Trigger discovery by calling getCrdProperties, which calls both crdSupplier and
    // apiResourcesSupplier. These suppliers update the global registry maps as a side effect.
    getCrdProperties(kind);
  }

  /**
   * Whether this account's {@code namespaces} and {@code omitNamespaces} configuration permits
   * access to the given namespace. An empty namespace (a cluster-scoped resource) is not restricted
   * by either setting. Callers acting for a user must resolve an unset namespace of a namespaced
   * kind first, see {@link KubernetesCoordinates#withDefaultedNamespace}.
   */
  public boolean isNamespaceAllowed(@Nonnull String namespace) {
    if (namespace.isEmpty()) {
      return true;
    }
    if (!namespaces.isEmpty() && !namespaces.contains(namespace)) {
      return false;
    }
    return !omitNamespaces.contains(namespace);
  }

  @Nonnull
  public ImmutableList<KubernetesKind> getGlobalKinds() {
    return kindRegistry.getGlobalKinds().stream()
        .filter(this::isValidKind)
        .collect(toImmutableList());
  }

  @Nonnull
  public KubernetesKindProperties getKindProperties(@Nonnull KubernetesKind kind) {
    return kindRegistry.getKindPropertiesOrDefault(kind);
  }

  @Nonnull
  public ImmutableList<KubernetesKind> getCrds() {
    return crdSupplier.get().keySet().stream().filter(this::isValidKind).collect(toImmutableList());
  }

  @Nonnull
  private ImmutableMap<KubernetesKind, KubernetesKindProperties> crdSupplier() {
    // Short-circuit if CRD kind is not in the allowed kinds list or is explicitly omitted
    // Note: We can't use isValidKind() here because it would create a circular dependency
    // (isValidKind -> getKindStatus -> kindRegistry.isKindRegistered -> crdLookup -> crdSupplier ->
    // isValidKind)
    if (!kinds.isEmpty() && !kinds.contains(KubernetesKind.CUSTOM_RESOURCE_DEFINITION)) {
      return ImmutableMap.of();
    }
    if (omitKinds.contains(KubernetesKind.CUSTOM_RESOURCE_DEFINITION)) {
      return ImmutableMap.of();
    }

    try {
      ImmutableMap<KubernetesKind, KubernetesKindProperties> crds =
          list(KubernetesKind.CUSTOM_RESOURCE_DEFINITION, "").stream()
              .map(
                  manifest ->
                      KubernetesCacheDataConverter.getResource(
                          manifest, V1CustomResourceDefinition.class))
              .map(KubernetesKindProperties::fromCustomResourceDefinition)
              .collect(
                  toImmutableMap(KubernetesKindProperties::getKubernetesKind, Function.identity()));

      List<KubernetesHandler> crdHandlers =
          crds.keySet().stream()
              .map(kind -> new KubernetesCustomResourceHandler(kind, customResourceStatusEvaluator))
              .collect(toImmutableList());
      this.globalResourcePropertyRegistry.updateCrdProperties(crdHandlers);

      return crds;
    } catch (KubectlException e) {
      // not logging here -- it will generate a lot of noise in cases where crds aren't
      // available/registered in the first place
      return ImmutableMap.of();
    }
  }

  /**
   * Auto-discovers all available Kubernetes API resources using kubectl api-resources and registers
   * them for use in Spinnaker operations. Only registers resources that don't already have built-in
   * handlers.
   *
   * @return Map of KubernetesKind to KubernetesKindProperties for all discovered API resources
   */
  private ImmutableMap<KubernetesKind, KubernetesKindProperties> apiResourcesSupplier() {
    try {
      log.debug("Auto-discovering API resources for account {}", accountName);
      List<ApiResourceInfo> apiResources = jobExecutor.getApiResourcesWithMetadata(this);

      // Filter out resources that already have built-in handlers
      ImmutableMap<KubernetesKind, KubernetesKindProperties> apiResourceMap =
          apiResources.stream()
              .map(
                  info ->
                      KubernetesKindProperties.create(info.toKubernetesKind(), info.isNamespaced()))
              .filter(
                  props ->
                      !globalResourcePropertyRegistry.hasGlobalHandler(props.getKubernetesKind()))
              .collect(
                  toImmutableMap(KubernetesKindProperties::getKubernetesKind, Function.identity()));

      List<KubernetesHandler> apiResourceHandlers =
          apiResourceMap.keySet().stream()
              .map(kind -> new KubernetesCustomResourceHandler(kind, customResourceStatusEvaluator))
              .collect(toImmutableList());
      this.globalResourcePropertyRegistry.updateApiResourceProperties(apiResourceHandlers);

      log.info(
          "Auto-discovered {} API resources for account {} (excluding {} built-in resources)",
          apiResourceMap.size(),
          accountName,
          apiResources.size() - apiResourceMap.size());
      return apiResourceMap;
    } catch (Exception e) {
      log.warn(
          "Failed to auto-discover API resources for account {}: {}", accountName, e.getMessage());
      return ImmutableMap.of();
    }
  }

  @Nonnull
  private ImmutableList<String> namespaceSupplier() {
    try {
      return jobExecutor
          .list(this, ImmutableList.of(KubernetesKind.NAMESPACE), "", new KubernetesSelectorList())
          .stream()
          .map(KubernetesManifest::getName)
          .collect(toImmutableList());
    } catch (KubectlException e) {
      log.error("Could not list namespaces for account {}: {}", accountName, e.getMessage());
      return ImmutableList.of();
    }
  }

  @Nonnull
  public ImmutableList<String> filterNamespaces(@Nonnull ImmutableList<String> namespaces) {
    ImmutableList<String> result = namespaces;
    if (!omitNamespaces.isEmpty()) {
      result =
          result.stream()
              .filter(n -> !omitNamespaces.contains(n))
              .collect(ImmutableList.toImmutableList());
    }

    return result;
  }

  /** Get declared namespaces without making a call to the kubernetes cluster */
  @Nonnull
  public ImmutableList<String> getDeclaredNamespacesFromCache() {
    ImmutableList<String> result;
    if (!namespaces.isEmpty()) {
      result = namespaces;
    } else {
      result = liveNamespaceSupplier.getIfPresent();
      if (result == null) {
        // There's nothing in the cache, so return an empty list
        log.warn("No cached namespaces for account {}", accountName);
        result = ImmutableList.of();
      }
    }

    return filterNamespaces(result);
  }

  /**
   * Get declared namespaces, making a call to the kubernetes cluster if there's no cached value, or
   * the cache is stale. Note that this is a best-effort call. If there's an error communicating to
   * the kubernetes cluster, this routine may return an empty list.
   */
  @Nonnull
  public ImmutableList<String> getDeclaredNamespaces() {
    ImmutableList<String> result;
    if (!namespaces.isEmpty()) {
      result = namespaces;
    } else {
      result = liveNamespaceSupplier.get();
    }

    return filterNamespaces(result);
  }

  public boolean isMetricsEnabled() {
    return metrics && permissionValidator.isMetricsReadable();
  }

  public Map<String, String> getSpinnakerKindMap() {
    Map<String, String> kindMap =
        new HashMap<>(kubernetesSpinnakerKindMap.kubernetesToSpinnakerKindStringMap());
    getCustomResources()
        .forEach(
            customResource ->
                kindMap.put(customResource.getKubernetesKind(), customResource.getSpinnakerKind()));
    return kindMap;
  }

  public ImmutableList<LinkedDockerRegistryConfiguration> getDockerRegistries() {
    return ImmutableList.of();
  }

  /** Deprecated in favor of {@link KubernetesCredentials#get(KubernetesCoordinates)}. */
  @Deprecated
  @Nullable
  public KubernetesManifest get(KubernetesKind kind, String namespace, String name) {
    return get(KubernetesCoordinates.builder().kind(kind).namespace(namespace).name(name).build());
  }

  @Nullable
  public KubernetesManifest get(KubernetesCoordinates coords) {
    return runAndRecordMetrics(
        "get",
        coords.getKind(),
        coords.getNamespace(),
        () -> jobExecutor.get(this, coords.getKind(), coords.getNamespace(), coords.getName()));
  }

  @Nonnull
  public ImmutableList<KubernetesManifest> list(KubernetesKind kind, String namespace) {
    return runAndRecordMetrics(
        "list",
        kind,
        namespace,
        () ->
            jobExecutor.list(
                this, ImmutableList.of(kind), namespace, new KubernetesSelectorList()));
  }

  @Nonnull
  public ImmutableList<KubernetesManifest> list(
      KubernetesKind kind, String namespace, KubernetesSelectorList selectors) {
    return runAndRecordMetrics(
        "list",
        kind,
        namespace,
        () -> jobExecutor.list(this, ImmutableList.of(kind), namespace, selectors));
  }

  @Nonnull
  public ImmutableList<KubernetesManifest> list(List<KubernetesKind> kinds, String namespace) {
    if (kinds.isEmpty()) {
      return ImmutableList.of();
    } else {
      return runAndRecordMetrics(
          "list",
          kinds,
          namespace,
          () -> jobExecutor.list(this, kinds, namespace, new KubernetesSelectorList()));
    }
  }

  /**
   * Like {@link #list(List, String)}, but for callers that use the absence of a kind from the
   * result to drive cache eviction. See {@link KubectlJobExecutor#listAuthoritative} for why this
   * throws {@link KubectlJobExecutor.KubectlForbiddenException} on a permission error instead of
   * silently returning partial results.
   */
  @Nonnull
  public ImmutableList<KubernetesManifest> listAuthoritative(
      List<KubernetesKind> kinds, String namespace) {
    if (kinds.isEmpty()) {
      return ImmutableList.of();
    } else {
      return runAndRecordMetrics(
          "list",
          kinds,
          namespace,
          () ->
              jobExecutor.listAuthoritative(this, kinds, namespace, new KubernetesSelectorList()));
    }
  }

  /** Deprecated in favor of {@link KubernetesCredentials#eventsFor(KubernetesCoordinates)}. */
  @Deprecated
  @Nonnull
  public ImmutableList<KubernetesManifest> eventsFor(
      KubernetesKind kind, String namespace, String name) {
    return eventsFor(
        KubernetesCoordinates.builder().kind(kind).namespace(namespace).name(name).build());
  }

  @Nonnull
  public ImmutableList<KubernetesManifest> eventsFor(KubernetesCoordinates coords) {
    return runAndRecordMetrics(
        "list",
        KubernetesKind.EVENT,
        coords.getNamespace(),
        () ->
            jobExecutor.eventsFor(this, coords.getKind(), coords.getNamespace(), coords.getName()));
  }

  public String logs(String namespace, String podName, String containerName) {
    return runAndRecordMetrics(
        "logs",
        KubernetesKind.POD,
        namespace,
        () -> jobExecutor.logs(this, namespace, podName, containerName));
  }

  public String jobLogs(String namespace, String jobName, String containerName) {
    return runAndRecordMetrics(
        "logs",
        KubernetesKind.JOB,
        namespace,
        () -> jobExecutor.jobLogs(this, namespace, jobName, containerName));
  }

  public void scale(
      KubernetesKind kind, String namespace, String name, int replicas, Task task, String opName) {
    runAndRecordMetrics(
        "scale",
        kind,
        namespace,
        () -> jobExecutor.scale(this, kind, namespace, name, replicas, task, opName));
  }

  public List<String> delete(
      KubernetesKind kind,
      String namespace,
      String name,
      KubernetesSelectorList labelSelectors,
      V1DeleteOptions options,
      Task task,
      String opName) {
    return runAndRecordMetrics(
        "delete",
        kind,
        namespace,
        () ->
            jobExecutor.delete(this, kind, namespace, name, labelSelectors, options, task, opName));
  }

  /** Deprecated in favor of {@link KubernetesCredentials#topPod(KubernetesCoordinates)} */
  @Deprecated
  public Collection<KubernetesPodMetric> topPod(String namespace, String pod) {
    return topPod(
        KubernetesCoordinates.builder()
            .kind(KubernetesKind.POD)
            .namespace(namespace)
            .name(pod)
            .build());
  }

  public Collection<KubernetesPodMetric> topPod(KubernetesCoordinates coords) {
    Preconditions.checkState(
        coords.getKind().equals(KubernetesKind.POD), "Metrics are only available for pods.");
    return runAndRecordMetrics(
        "top",
        KubernetesKind.POD,
        coords.getNamespace(),
        () -> jobExecutor.topPod(this, coords.getNamespace(), coords.getName()));
  }

  public KubernetesManifest deploy(
      KubernetesManifest manifest,
      Task task,
      String opName,
      KubernetesSelectorList selectorList,
      String... cmdArgs) {
    return runAndRecordMetrics(
        "deploy",
        manifest.getKind(),
        manifest.getNamespace(),
        () -> jobExecutor.deploy(this, manifest, task, opName, selectorList, cmdArgs));
  }

  private KubernetesManifest replace(KubernetesManifest manifest, Task task, String opName) {
    return runAndRecordMetrics(
        "replace",
        manifest.getKind(),
        manifest.getNamespace(),
        () -> jobExecutor.replace(this, manifest, task, opName));
  }

  public KubernetesManifest createOrReplace(KubernetesManifest manifest, Task task, String opName) {
    try {
      return replace(manifest, task, opName);
    } catch (KubectlNotFoundException e) {
      // Although create supports label selectors, replace doesn't.  Assume that
      // some higher-level logic prevents this operation in combination with
      // label selectors.
      return create(manifest, task, opName, new KubernetesSelectorList());
    }
  }

  public KubernetesManifest create(
      KubernetesManifest manifest, Task task, String opName, KubernetesSelectorList selectorList) {
    return runAndRecordMetrics(
        "create",
        manifest.getKind(),
        manifest.getNamespace(),
        () -> jobExecutor.create(this, manifest, task, opName, selectorList));
  }

  public List<Integer> historyRollout(KubernetesKind kind, String namespace, String name) {
    return runAndRecordMetrics(
        "historyRollout",
        kind,
        namespace,
        () -> jobExecutor.historyRollout(this, kind, namespace, name));
  }

  public void undoRollout(KubernetesKind kind, String namespace, String name, int revision) {
    runAndRecordMetrics(
        "undoRollout",
        kind,
        namespace,
        () -> jobExecutor.undoRollout(this, kind, namespace, name, revision));
  }

  public void pauseRollout(KubernetesKind kind, String namespace, String name) {
    runAndRecordMetrics(
        "pauseRollout",
        kind,
        namespace,
        () -> jobExecutor.pauseRollout(this, kind, namespace, name));
  }

  public void resumeRollout(
      KubernetesKind kind, String namespace, String name, Task task, String opName) {
    runAndRecordMetrics(
        "resumeRollout",
        kind,
        namespace,
        () -> jobExecutor.resumeRollout(this, kind, namespace, name, task, opName));
  }

  public void rollingRestart(
      KubernetesKind kind, String namespace, String name, Task task, String opName) {
    runAndRecordMetrics(
        "rollingRestart",
        kind,
        namespace,
        () -> jobExecutor.rollingRestart(this, kind, namespace, name, task, opName));
  }

  public void patch(
      KubernetesKind kind,
      String namespace,
      String name,
      KubernetesPatchOptions options,
      KubernetesManifest manifest,
      Task task,
      String opName) {
    runAndRecordMetrics(
        "patch",
        kind,
        namespace,
        () -> jobExecutor.patch(this, kind, namespace, name, options, manifest, task, opName));
  }

  public void patch(
      KubernetesKind kind,
      String namespace,
      String name,
      KubernetesPatchOptions options,
      List<JsonPatch> patches,
      Task task,
      String opName) {
    runAndRecordMetrics(
        "patch",
        kind,
        namespace,
        () -> jobExecutor.patch(this, kind, namespace, name, options, patches, task, opName));
  }

  private <T> T runAndRecordMetrics(
      String action, KubernetesKind kind, String namespace, Supplier<T> op) {
    return runAndRecordMetrics(action, ImmutableList.of(kind), namespace, op);
  }

  private <T> T runAndRecordMetrics(
      String action, List<KubernetesKind> kinds, String namespace, Supplier<T> op) {
    Map<String, String> tags = new HashMap<>();
    tags.put("action", action);
    tags.put(
        "kinds",
        kinds.stream().map(KubernetesKind::toString).sorted().collect(Collectors.joining(",")));
    tags.put("account", accountName);
    tags.put("namespace", Strings.isNullOrEmpty(namespace) ? "none" : namespace);
    tags.put("success", "true");
    long startTime = clock.monotonicTime();
    try {
      return op.get();
    } catch (RuntimeException e) {
      tags.put("success", "false");
      tags.put("reason", e.getClass().getSimpleName());
      throw e;
    } finally {
      registry
          .timer("kubernetes.api", toTags(tags))
          .record(clock.monotonicTime() - startTime, TimeUnit.NANOSECONDS);
    }
  }

  private static Tags toTags(Map<String, String> tags) {
    return Tags.of(
        tags.entrySet().stream()
            .map(e -> Tag.of(e.getKey(), e.getValue()))
            .collect(Collectors.toList()));
  }

  /**
   * Handles validating which kubernetes kinds the current account has permission to read, as well
   * as whether the current account has permission to read pod metrics.
   */
  private class PermissionValidator {
    private final Supplier<String> checkNamespace = Suppliers.memoize(this::computeCheckNamespace);
    private final Map<KubernetesKind, Boolean> readableKinds = new ConcurrentHashMap<>();
    private final Supplier<Boolean> metricsReadable = Suppliers.memoize(this::checkMetricsReadable);

    private String getCheckNamespace() {
      return checkNamespace.get();
    }

    private String computeCheckNamespace() {
      List<String> namespaces = getDeclaredNamespaces();

      if (namespaces.isEmpty()) {
        log.warn(
            "There are no namespaces configured (or loadable) -- please check that the list of"
                + " 'omitNamespaces' for account '{}' doesn't prevent access from all namespaces"
                + " in this cluster, or that the cluster is reachable.",
            accountName);
        return null;
      }

      // we are making the assumption that the roles granted to spinnaker for this account in all
      // namespaces are identical.
      // otherwise, checking all namespaces for all kinds is too expensive in large clusters
      // (imagine a cluster with 100s of namespaces).
      return namespaces.get(0);
    }

    private boolean skipPermissionChecks() {
      // checkPermissionsOnStartup exists from when permission checks were done at startup (and took
      // a long time); this flag was added to skip the checks and assume all kinds were readable.
      // Now that permissions are checked on-the-fly, this flag is probably not necessary, but for
      // now we'll continue to support the prior behavior, which is to short-circuit and assume all
      // kinds are readable before checking.
      // Before removing this flag, we'll need to check that nobody is depending on Spinnaker
      // skipping permission checks for reasons other than performance.  (For example, users may
      // be relying on the skipped permission checks because of differences in permissions between
      // namespaces.)
      return !checkPermissionsOnStartup;
    }

    private boolean canReadKind(KubernetesKind kind) {
      if (skipPermissionChecks()) {
        return true;
      }
      log.info("Checking if {} is readable in account '{}'...", kind, accountName);
      try {
        if (kindRegistry.getKindPropertiesOrDefault(kind).isNamespaced()) {
          list(kind, checkNamespace.get());
        } else {
          list(kind, null);
        }
        return true;
      } catch (Exception e) {
        log.info(
            "Kind {} will not be cached in account '{}' because it cannot be listed.",
            kind,
            accountName);
        return false;
      }
    }

    private boolean checkMetricsReadable() {
      if (skipPermissionChecks()) {
        return true;
      }
      try {
        log.info("Checking if pod metrics are readable for account {}...", accountName);
        topPod(getCheckNamespace(), null);
        return true;
      } catch (Exception e) {
        log.warn(
            "Could not read pod metrics in account '{}' for reason: {}",
            accountName,
            e.getMessage());
        log.debug("Reading logs for account '{}' failed with exception: ", accountName, e);
        return false;
      }
    }

    /**
     * Returns whether the given kind is readable for the current kubernetes account. This check is
     * cached for each kind for the lifetime of the process, and subsequent calls return the cached
     * value.
     */
    boolean isKindReadable(@Nonnull KubernetesKind kind) {
      return readableKinds.computeIfAbsent(kind, this::canReadKind);
    }

    /**
     * Returns whether metrics are readable for the current kubernetes account. This check is cached
     * for the lifetime of the process, and subsequent calls return the cached value.
     */
    boolean isMetricsReadable() {
      return metricsReadable.get();
    }
  }

  @Component
  @RequiredArgsConstructor
  public static class Factory {
    private final MeterRegistry meterRegistry;
    private final KubernetesNamerRegistry kubernetesNamerRegistry;
    private final KubectlJobExecutor jobExecutor;
    private final ConfigFileService configFileService;
    private final AccountResourcePropertyRegistry.Factory resourcePropertyRegistryFactory;
    private final KubernetesKindRegistry.Factory kindRegistryFactory;
    private final KubernetesSpinnakerKindMap kubernetesSpinnakerKindMap;
    private final GlobalResourcePropertyRegistry globalResourcePropertyRegistry;
    private final CustomResourceStatusEvaluator customResourceStatusEvaluator;

    public KubernetesCredentials build(ManagedAccount managedAccount) {
      Namer<KubernetesManifest> manifestNamer =
          kubernetesNamerRegistry.get(managedAccount.getNamingStrategy());
      return new KubernetesCredentials(
          meterRegistry,
          jobExecutor,
          managedAccount,
          resourcePropertyRegistryFactory,
          kindRegistryFactory,
          kubernetesSpinnakerKindMap,
          getKubeconfigFile(configFileService, managedAccount),
          manifestNamer,
          globalResourcePropertyRegistry,
          customResourceStatusEvaluator);
    }

    private String getKubeconfigFile(
        ConfigFileService configFileService, ManagedAccount managedAccount) {
      if (StringUtils.isNotEmpty(managedAccount.getKubeconfigFile())) {
        return configFileService.getLocalPath(managedAccount.getKubeconfigFile());
      }

      if (StringUtils.isNotEmpty(managedAccount.getKubeconfigContents())) {
        return configFileService.getLocalPathForContents(
            managedAccount.getKubeconfigContents(), managedAccount.getName());
      }

      return "";
    }
  }
}
