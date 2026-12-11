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
 *
 */

package com.netflix.spinnaker.clouddriver.kubernetes.validator.manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.netflix.spinnaker.clouddriver.deploy.ValidationErrors;
import com.netflix.spinnaker.clouddriver.kubernetes.config.KubernetesConfigurationProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.converter.manifest.KubernetesDeployManifestConverter;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesApiGroup;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesDeployManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKindProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesNamedAccountCredentials;
import com.netflix.spinnaker.clouddriver.security.AccountCredentials;
import com.netflix.spinnaker.clouddriver.security.AccountCredentialsProvider;
import com.netflix.spinnaker.credentials.CredentialsRepository;
import com.netflix.spinnaker.moniker.Moniker;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Pins the validator's behavior, including rejection of namespace-less namespaced manifests. */
final class KubernetesDeployManifestValidatorMissingNamespaceTest {
  private static final String ACCOUNT = "my-account";
  // KubernetesValidationUtil prefixes the context twice (once for the field, once for the code).
  private static final String CTX = "deployKubernetesManifest.deployKubernetesManifest";

  private static String deployMsg(String resource) {
    return "Deploy failed for "
        + resource
        + " in account "
        + ACCOUNT
        + ": no namespace specified. The manifest has no metadata.namespace and the stage has"
        + " no namespace override. Set one so the resource is not deployed into the account's"
        + " default namespace.";
  }

  private AccountCredentialsProvider provider;
  private KubernetesCredentials credentials;
  private KubernetesDeployManifestValidator validator;

  @BeforeEach
  void setUp() {
    provider = mock(AccountCredentialsProvider.class);
    credentials = mock(KubernetesCredentials.class);
    AccountCredentials<KubernetesCredentials> account = mockAccount(credentials);
    when(provider.getCredentials(ACCOUNT)).thenReturn(account);
    // Mirror the real registry: built-in scopes are known, anything else defaults to namespaced.
    when(credentials.getKindProperties(any(KubernetesKind.class)))
        .thenAnswer(
            invocation -> {
              KubernetesKind kind = invocation.getArgument(0);
              if (kind.equals(KubernetesKind.NAMESPACE)
                  || kind.equals(KubernetesKind.CLUSTER_ROLE)
                  || kind.equals(KubernetesKind.CUSTOM_RESOURCE_DEFINITION)) {
                return KubernetesKindProperties.create(kind, false);
              }
              return KubernetesKindProperties.withDefaultProperties(kind);
            });
    validator = new KubernetesDeployManifestValidator();
    validator.provider = provider;
    validator.configurationProperties = strict();
  }

  @Test
  void validAccountAndNamespacePasses() {
    when(credentials.getNamespaces()).thenReturn(ImmutableList.of("ns1", "ns2"));

    assertThat(rejections(ACCOUNT, manifest("ns1"), manifest("ns2"))).isEmpty();
  }

  @Test
  void unknownAccountIsRejected() {
    when(provider.getCredentials(ACCOUNT)).thenReturn(null);

    assertThat(rejections(ACCOUNT, manifest("ns1"), manifest("ns2")))
        .containsExactly(CTX + ".account.notFound");
  }

  @Test
  void nonKubernetesAccountIsRejected() {
    AccountCredentials<Object> other = mockAccount(new Object());
    when(provider.getCredentials(ACCOUNT)).thenReturn(other);

    assertThat(rejections(ACCOUNT, manifest("ns1"))).containsExactly(CTX + ".account.wrongVersion");
  }

  @Test
  void namespaceNotAllowedByAccountIsRejected() {
    when(credentials.getNamespaces()).thenReturn(ImmutableList.of("ns1"));

    assertThat(rejections(ACCOUNT, manifest("ns1"), manifest("other")))
        .containsExactly(CTX + ".other.wrongNamespace");
  }

  @Test
  void omittedNamespaceIsRejected() {
    when(credentials.getOmitNamespaces()).thenReturn(ImmutableList.of("omitted"));

    assertThat(rejections(ACCOUNT, manifest("omitted")))
        .containsExactly(CTX + ".omitted.omittedNamespace");
  }

  @Test
  void namespacedBuiltInWithoutNamespaceIsRejected() {
    assertThat(rejections(ACCOUNT, deployment("my-app", null)))
        .containsExactly(deployMsg("deployment my-app"));
  }

  @Test
  void noNamespaceAndNoOverrideCodeEndsWithErrorName() {
    rejections(ACCOUNT, deployment("my-app", null));

    assertThat(codes).hasSize(1);
    assertThat(codes.get(0)).endsWith(".noNamespaceAndNoOverride");
  }

  @Test
  void overrideSetCodeEndsWithErrorName() {
    KubernetesManifest list =
        list("ConfigMapList", "team-a", resource("v1", "ConfigMap", "foo", null));
    assertThat(overrideRejections("team-a", list)).hasSize(1);

    assertThat(codes).hasSize(1);
    assertThat(codes.get(0)).endsWith(".noNamespaceOverrideNotApplied");
  }

  @Test
  void emptyResourceNameYieldsMessageWithoutDoubleSpaces() {
    KubernetesManifest noName = deployment("x", null);
    ((Map<String, Object>) noName.get("metadata")).remove("name");

    List<String> actual = rejections(ACCOUNT, noName);

    assertThat(actual)
        .containsExactly(
            "Deploy failed for deployment in account my-account: no namespace specified. The"
                + " manifest has no metadata.namespace and the stage has no namespace override."
                + " Set one so the resource is not deployed into the account's default"
                + " namespace.");
    assertThat(actual.get(0)).doesNotContain("  ");
  }

  @Test
  void blankNamespaceIsTreatedAsMissing() {
    assertThat(rejections(ACCOUNT, deployment("a", ""), deployment("b", "  ")))
        .containsExactly(deployMsg("deployment a"), deployMsg("deployment b"));
  }

  @Test
  void namespacedBuiltInWithNamespacePasses() {
    assertThat(rejections(ACCOUNT, deployment("my-app", "ns1"))).isEmpty();
  }

  @Test
  void clusterScopedBuiltInsWithoutNamespacePass() {
    assertThat(
            rejections(
                ACCOUNT,
                resource("v1", "Namespace", "ns", null),
                resource("rbac.authorization.k8s.io/v1", "ClusterRole", "cr", null)))
        .isEmpty();
  }

  @Test
  void registeredClusterScopedCrdKindWithoutNamespacePasses() {
    when(credentials.getKindProperties(
            KubernetesKind.from("Widget", KubernetesApiGroup.fromString("example.com"))))
        .thenReturn(
            KubernetesKindProperties.create(
                KubernetesKind.from("Widget", KubernetesApiGroup.fromString("example.com")),
                false));

    assertThat(rejections(ACCOUNT, resource("example.com/v1", "Widget", "w", null))).isEmpty();
  }

  @Test
  void batchClusterScopedCrdAllowsCustomResourceWithoutNamespace() {
    assertThat(
            rejections(
                ACCOUNT,
                crd("Widget", "example.com", "Cluster"),
                resource("example.com/v1", "Widget", "w", null)))
        .isEmpty();
  }

  @Test
  void batchClusterScopeIsCaseInsensitive() {
    assertThat(
            rejections(
                ACCOUNT,
                crd("Widget", "example.com", "cluster"),
                resource("example.com/v1", "Widget", "w", null)))
        .isEmpty();
  }

  @Test
  void batchNamespacedCrdRejectsCustomResourceWithoutNamespace() {
    assertThat(
            rejections(
                ACCOUNT,
                crd("Widget", "example.com", "Namespaced"),
                resource("example.com/v1", "Widget", "w", null)))
        .containsExactly(deployMsg("widget w"));
  }

  @Test
  void batchCrdScopeWinsOverRegistry() {
    KubernetesKind widget =
        KubernetesKind.from("Widget", KubernetesApiGroup.fromString("example.com"));
    when(credentials.getKindProperties(widget))
        .thenReturn(KubernetesKindProperties.create(widget, false));

    assertThat(
            rejections(
                ACCOUNT,
                crd("Widget", "example.com", "Namespaced"),
                resource("example.com/v1", "Widget", "w", null)))
        .hasSize(1);
  }

  @Test
  void malformedBatchCrdsDoNotThrow() {
    KubernetesManifest noSpec =
        resource("apiextensions.k8s.io/v1", "CustomResourceDefinition", "a", null);
    KubernetesManifest noNames =
        resource("apiextensions.k8s.io/v1", "CustomResourceDefinition", "b", null);
    noNames.put("spec", new HashMap<String, Object>());
    KubernetesManifest noScope = crd("Widget", "example.com", null);
    KubernetesManifest badScope = crd("Widget", "example.com", "Galactic");
    KubernetesManifest badTypes =
        resource("apiextensions.k8s.io/v1", "CustomResourceDefinition", "c", null);
    badTypes.put("spec", "not-a-map");

    // The malformed CRDs are skipped, so the CR falls back to the registry default (namespaced).
    assertThat(
            rejections(
                ACCOUNT,
                noSpec,
                noNames,
                noScope,
                badScope,
                badTypes,
                resource("example.com/v1", "Widget", "w", null)))
        .containsExactly(deployMsg("widget w"));
  }

  @Test
  void manifestWithoutKindIsNotNewlyRejected() {
    KubernetesManifest noKind = new KubernetesManifest();
    Map<String, Object> metadata = new HashMap<>();
    metadata.put("name", "x");
    noKind.put("metadata", metadata);

    assertThat(rejections(ACCOUNT, noKind)).isEmpty();
  }

  @Test
  void emptyAccountIsRejectedEvenWhenManifestHasNoNamespace() {
    assertThat(rejections("", manifest(null))).containsExactly(CTX + ".account.empty");
    assertThat(rejections(null, manifest("ns1"))).containsExactly(CTX + ".account.empty");
  }

  @Test
  void nullManifestsAreSkipped() {
    assertThat(rejections(ACCOUNT, null, manifest("ns1"))).isEmpty();
    assertThat(rejections(ACCOUNT, (KubernetesManifest) null)).isEmpty();
  }

  @Test
  void mixedBatchWithOneBadManifestIsRejected() {
    assertThat(
            rejections(
                ACCOUNT,
                deployment("good", "ns1"),
                resource("v1", "Namespace", "ns", null),
                deployment("bad", null)))
        .containsExactly(deployMsg("deployment bad"));
  }

  @Test
  void legacyManifestWithoutNamespaceIsRejectedWhenManifestsIsNull() {
    assertThat(legacyRejections(null, deployment("legacy", null)))
        .containsExactly(deployMsg("deployment legacy"));
  }

  @Test
  void legacyManifestWithoutNamespaceIsRejectedWhenManifestsIsEmpty() {
    assertThat(legacyRejections(new ArrayList<>(), deployment("legacy", null)))
        .containsExactly(deployMsg("deployment legacy"));
  }

  @Test
  void legacyManifestWithNamespacePasses() {
    assertThat(legacyRejections(null, deployment("legacy", "ns1"))).isEmpty();
  }

  @Test
  void legacyClusterScopedManifestWithoutNamespacePasses() {
    assertThat(
            legacyRejections(
                null, resource("rbac.authorization.k8s.io/v1", "ClusterRole", "cr", null)))
        .isEmpty();
  }

  @Test
  void noManifestsAndNoLegacyManifestIsNotRejected() {
    assertThat(legacyRejections(null, null)).isEmpty();
    assertThat(legacyRejections(new ArrayList<>(), null)).isEmpty();
  }

  @Test
  void legacyManifestIsIgnoredWhenManifestsIsNonEmpty() {
    assertThat(
            legacyRejections(
                new ArrayList<>(Arrays.asList(deployment("good", "ns1"))),
                deployment("legacy", null)))
        .isEmpty();
  }

  @Test
  void defaultModeAcceptsNamespacelessManifestsWithoutConsultingTheAccount() {
    validator.configurationProperties = new KubernetesConfigurationProperties();

    assertThat(rejections(ACCOUNT, manifest(null), manifest(""))).isEmpty();
    assertThat(rejections(ACCOUNT, deployment("my-app", null))).isEmpty();
  }

  @Test
  void defaultModeStillValidatesNamespacedManifestsAgainstTheAccount() {
    validator.configurationProperties = new KubernetesConfigurationProperties();
    when(credentials.getNamespaces()).thenReturn(ImmutableList.of("ns1"));

    assertThat(rejections(ACCOUNT, deployment("a", null), manifest("other")))
        .containsExactly(CTX + ".other.wrongNamespace");
  }

  @Test
  void defaultModeLegacyManifestWithoutNamespaceIsAcceptedWithoutLookup() {
    validator.configurationProperties = new KubernetesConfigurationProperties();

    assertThat(legacyRejections(null, deployment("legacy", null))).isEmpty();
    assertThat(provider).isNotNull();
    org.mockito.Mockito.verifyNoInteractions(provider);
  }

  @Test
  void defaultModeLegacyManifestNamespaceIsStillChecked() {
    validator.configurationProperties = new KubernetesConfigurationProperties();
    when(credentials.getNamespaces()).thenReturn(ImmutableList.of("ns1"));

    assertThat(legacyRejections(null, deployment("legacy", "other")))
        .containsExactly(CTX + ".other.wrongNamespace");
  }

  @Test
  void legacyListWrapperHidesNamespacelessChild() {
    KubernetesManifest list =
        list("List", "team-a", resource("v1", "ConfigMap", "my-config", null));

    assertThat(legacyRejections(null, list)).containsExactly(deployMsg("configmap my-config"));
  }

  @Test
  void nestedListWrapperHidesNamespacelessChild() {
    KubernetesManifest inner =
        list("List", "team-a", resource("v1", "ConfigMap", "my-config", null));
    KubernetesManifest outer = list("List", "team-a", inner);

    assertThat(rejections(ACCOUNT, outer)).containsExactly(deployMsg("configmap my-config"));
  }

  @Test
  void typedListKindIsFlattenedLikeKubectl() {
    KubernetesManifest list =
        list("ConfigMapList", "team-a", resource("v1", "ConfigMap", "my-config", null));

    assertThat(rejections(ACCOUNT, list)).containsExactly(deployMsg("configmap my-config"));
  }

  @Test
  void listChildWithOwnNamespaceAndWrapperWithoutNamespacePasses() {
    KubernetesManifest list =
        list(
            "List",
            null,
            resource("v1", "ConfigMap", "cm", "ns1"),
            resource("v1", "Namespace", "ns", null),
            resource("rbac.authorization.k8s.io/v1", "ClusterRole", "cr", null));

    assertThat(rejections(ACCOUNT, list)).isEmpty();
  }

  @Test
  void listRejectsOnlyTheOffendingChildren() {
    KubernetesManifest list =
        list(
            "List",
            "team-a",
            resource("v1", "ConfigMap", "bad1", null),
            resource("v1", "ConfigMap", "ok", "ns1"),
            resource("v1", "ConfigMap", "bad2", " "));

    assertThat(rejections(ACCOUNT, list))
        .containsExactly(deployMsg("configmap bad1"), deployMsg("configmap bad2"));
  }

  @Test
  void clusterScopedCrdInsideListAllowsNamespacelessCustomResource() {
    KubernetesManifest list = list("List", null, crd("Widget", "example.com", "Cluster"));

    assertThat(rejections(ACCOUNT, list, resource("example.com/v1", "Widget", "w", null)))
        .isEmpty();
  }

  @Test
  void namespacedCrdInsideListRejectsNamespacelessCustomResource() {
    KubernetesManifest list = list("List", null, crd("Widget", "example.com", "Namespaced"));

    assertThat(rejections(ACCOUNT, list, resource("example.com/v1", "Widget", "w", null)))
        .containsExactly(deployMsg("widget w"));
  }

  @Test
  void lowercaseListSuffixKindIsNotFlattened() {
    KubernetesManifest wishlist =
        list("Wishlist", null, resource("v1", "ConfigMap", "child", "ns1"));

    assertThat(rejections(ACCOUNT, wishlist)).containsExactly(deployMsg("wishlist batch"));
  }

  @Test
  void malformedListsDoNotThrow() {
    KubernetesManifest nullItems = list("List", "ns1");
    nullItems.put("items", null);
    KubernetesManifest notCollection = list("List", "ns1");
    notCollection.put("items", "oops");
    KubernetesManifest oddItems = list("List", "ns1");
    oddItems.put("items", Arrays.asList("not-a-map", null, 5, new HashMap<String, Object>()));
    KubernetesManifest noItems = list("List", "ns1");
    noItems.remove("items");

    assertThat(rejections(ACCOUNT, nullItems, notCollection, oddItems, noItems)).isEmpty();
  }

  @Test
  void defaultModeLegacyListWithNamespacelessChildIsAcceptedWithoutLookup() {
    validator.configurationProperties = new KubernetesConfigurationProperties();
    KubernetesManifest list = list("List", null, resource("v1", "ConfigMap", "cm", null));

    assertThat(legacyRejections(null, list)).isEmpty();
    org.mockito.Mockito.verifyNoInteractions(provider);
  }

  private static String notAppliedMsg(String resource, String hint) {
    return "Deploy failed for "
        + resource
        + " in account "
        + ACCOUNT
        + ": no namespace specified. "
        + hint;
  }

  @Test
  void overrideSetAndConfigMapListItemGetsWrapperSpecificMessage() {
    KubernetesManifest list =
        list("ConfigMapList", "team-a", resource("v1", "ConfigMap", "foo", null));

    assertThat(overrideRejections("team-a", list))
        .containsExactly(
            notAppliedMsg(
                "configmap foo",
                "The stage's namespace override is not applied to items inside a ConfigMapList."
                    + " Set metadata.namespace on the item."));
  }

  @Test
  void overrideSetAndNestedListItemGetsNestedListMessage() {
    KubernetesManifest inner = list("List", null, resource("v1", "ConfigMap", "foo", null));
    KubernetesManifest outer = list("List", null, inner);

    assertThat(overrideRejections("team-a", outer))
        .containsExactly(
            notAppliedMsg(
                "configmap foo",
                "The stage's namespace override is not applied to items inside a List nested"
                    + " inside another List. Set metadata.namespace on the item."));
  }

  @Test
  void overrideSetAndDeprecatedManifestGetsDeprecatedFieldMessage() {
    assertThat(legacyOverrideRejections("team-a", null, deployment("legacy", null)))
        .containsExactly(
            notAppliedMsg(
                "deployment legacy",
                "The stage's namespace override is not applied to the deprecated 'manifest'"
                    + " field. Set metadata.namespace on the manifest, or use 'manifests'."));
  }

  @Test
  void overrideSetAndEmptyManifestsStillReportsDeprecatedField() {
    assertThat(legacyOverrideRejections("team-a", new ArrayList<>(), deployment("legacy", null)))
        .hasSize(1)
        .allMatch(m -> m.contains("deprecated 'manifest' field"));
  }

  @Test
  void overrideSetAndNonEmptyManifestsIgnoresLegacyFieldReason() {
    KubernetesManifest bad = deployment("bad", null);
    List<String> actual =
        legacyOverrideRejections(
            "team-a", new ArrayList<>(List.of(bad)), deployment("legacy", "ns"));

    assertThat(actual)
        .containsExactly(
            notAppliedMsg(
                "deployment bad",
                "The stage's namespace override was not applied to this resource."
                    + " Set metadata.namespace on it."));
  }

  @Test
  void overrideSetAndBatchNamespacedCrdFallsBackToGenericMessage() {
    // The converter sees the CR's kind as cluster-scoped (CRD not installed yet) but the
    // validator uses the batch CRD's scope.
    List<String> actual =
        overrideRejections(
            "team-a",
            crd("Widget", "example.com", "Namespaced"),
            resource("example.com/v1", "Widget", "w", null));

    assertThat(actual)
        .containsExactly(
            notAppliedMsg(
                "widget w",
                "The stage's namespace override was not applied to this resource."
                    + " Set metadata.namespace on it."));
  }

  @Test
  void overrideBlankKeepsOriginalMessage() {
    KubernetesManifest list =
        list("ConfigMapList", "team-a", resource("v1", "ConfigMap", "my-config", null));

    assertThat(overrideRejections(null, list)).containsExactly(deployMsg("configmap my-config"));
    assertThat(overrideRejections("  ", list)).containsExactly(deployMsg("configmap my-config"));
  }

  @Test
  void realConverterLeavesConfigMapListItemsWithoutNamespaceAndValidatorExplainsWhy() {
    KubernetesDeployManifestDescription description =
        convert(
            Map.of(
                "manifests",
                List.of(
                    asMap(list("ConfigMapList", null, resource("v1", "ConfigMap", "foo", null))))));

    assertThat(description.getManifests()).hasSize(1);
    assertThat(validate(description))
        .containsExactly(
            notAppliedMsg(
                "configmap foo",
                "The stage's namespace override is not applied to items inside a ConfigMapList."
                    + " Set metadata.namespace on the item."));
  }

  @Test
  void realConverterAppliesOverrideToTopLevelListItemsSoTheyPass() {
    KubernetesDeployManifestDescription description =
        convert(
            Map.of(
                "manifests",
                List.of(asMap(list("List", null, resource("v1", "ConfigMap", "foo", null))))));

    assertThat(description.getManifests().get(0).getNamespace()).isEqualTo("team-a");
    assertThat(validate(description)).isEmpty();
  }

  @Test
  void realConverterLeavesNestedListItemsWithoutNamespaceAndValidatorExplainsWhy() {
    KubernetesManifest inner = list("List", null, resource("v1", "ConfigMap", "foo", null));
    KubernetesDeployManifestDescription description =
        convert(Map.of("manifests", List.of(asMap(list("List", null, inner)))));

    assertThat(validate(description))
        .containsExactly(
            notAppliedMsg(
                "configmap foo",
                "The stage's namespace override is not applied to items inside a List nested"
                    + " inside another List. Set metadata.namespace on the item."));
  }

  @Test
  void realConverterUnpacksOuterListAndValidatorNamesTheInnerTypedWrapper() {
    KubernetesManifest inner =
        list("ConfigMapList", null, resource("v1", "ConfigMap", "foo", null));
    KubernetesDeployManifestDescription description =
        convert(Map.of("manifests", List.of(asMap(list("List", null, inner)))));

    assertThat(validate(description))
        .containsExactly(
            notAppliedMsg(
                "configmap foo",
                "The stage's namespace override is not applied to items inside a ConfigMapList."
                    + " Set metadata.namespace on the item."));
  }

  @Test
  void realConverterIgnoresDeprecatedManifestFieldAndValidatorExplainsWhy() {
    KubernetesDeployManifestDescription description =
        convert(Map.of("manifest", asMap(deployment("legacy", null))));

    assertThat(description.getManifests()).isNull();
    assertThat(validate(description))
        .containsExactly(
            notAppliedMsg(
                "deployment legacy",
                "The stage's namespace override is not applied to the deprecated 'manifest'"
                    + " field. Set metadata.namespace on the manifest, or use 'manifests'."));
  }

  // Interplay with the converter, which resolves a blank namespace to "default" when the fallback
  // is allowed.

  @Test
  void realConverterLeavesBlankNamespaceWhenFallbackDisallowedAndValidatorRejectsIt() {
    KubernetesDeployManifestDescription description =
        convert(strict(), null, Map.of("manifests", List.of(asMap(deployment("app", null)))));

    assertThat(description.getManifests().get(0).getNamespace()).isEmpty();
    assertThat(validate(description)).containsExactly(deployMsg("deployment app"));
  }

  @Test
  void realConverterDefaultsBlankNamespaceWhenFallbackAllowedAndValidatorChecksAllowList() {
    when(credentials.getNamespaces()).thenReturn(ImmutableList.of("ns1"));
    validator.configurationProperties = new KubernetesConfigurationProperties();
    KubernetesDeployManifestDescription description =
        convert(
            new KubernetesConfigurationProperties(),
            null,
            Map.of("manifests", List.of(asMap(deployment("app", null)))));

    assertThat(description.getManifests().get(0).getNamespace()).isEqualTo("default");
    assertThat(validate(description)).containsExactly(CTX + ".default.wrongNamespace");
  }

  @Test
  void realConverterKeepsClusterScopedBlankNamespaceWhenFallbackDisallowed() {
    KubernetesDeployManifestDescription description =
        convert(
            strict(),
            null,
            Map.of(
                "manifests",
                List.of(
                    asMap(resource("v1", "Namespace", "ns", null)),
                    asMap(crd("Widget", "example.com", "Cluster")),
                    asMap(resource("example.com/v1", "Widget", "w", null)))));

    assertThat(validate(description)).isEmpty();
  }

  private KubernetesDeployManifestDescription convert(Map<String, Object> extraInput) {
    return convert(strict(), "team-a", extraInput);
  }

  private KubernetesDeployManifestDescription convert(
      KubernetesConfigurationProperties props, String override, Map<String, Object> extraInput) {
    @SuppressWarnings("unchecked")
    CredentialsRepository<KubernetesNamedAccountCredentials> repository =
        mock(CredentialsRepository.class);
    KubernetesNamedAccountCredentials named = mock(KubernetesNamedAccountCredentials.class);
    when(named.getCredentials()).thenReturn(credentials);
    when(repository.getOne(ACCOUNT)).thenReturn(named);
    KubernetesDeployManifestConverter converter =
        new KubernetesDeployManifestConverter(repository, null, props);
    Map<String, Object> input = new HashMap<>(extraInput);
    input.put("account", ACCOUNT);
    if (override != null) {
      input.put("namespaceOverride", override);
    }
    KubernetesDeployManifestDescription description = converter.convertDescription(input);
    description.setMoniker(new Moniker());
    return description;
  }

  private List<String> validate(KubernetesDeployManifestDescription description) {
    List<String> actual = new ArrayList<>();
    validator.validate(ImmutableList.of(), description, recorder(actual));
    return actual;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(KubernetesManifest manifest) {
    return new HashMap<>((Map<String, Object>) manifest);
  }

  @SuppressWarnings("deprecation")
  private List<String> legacyOverrideRejections(
      String namespaceOverride, List<KubernetesManifest> manifests, KubernetesManifest legacy) {
    KubernetesDeployManifestDescription description = new KubernetesDeployManifestDescription();
    description.setAccount(ACCOUNT);
    description.setMoniker(new Moniker());
    description.setNamespaceOverride(namespaceOverride);
    description.setManifests(manifests);
    description.setManifest(legacy);
    return validate(description);
  }

  private List<String> overrideRejections(
      String namespaceOverride, KubernetesManifest... manifests) {
    return legacyOverrideRejections(
        namespaceOverride, new ArrayList<>(Arrays.asList(manifests)), null);
  }

  @SuppressWarnings("deprecation")
  private List<String> legacyRejections(
      List<KubernetesManifest> manifests, KubernetesManifest legacy) {
    List<String> actual = new ArrayList<>();
    KubernetesDeployManifestDescription description = new KubernetesDeployManifestDescription();
    description.setAccount(ACCOUNT);
    description.setMoniker(new Moniker());
    description.setManifests(manifests);
    description.setManifest(legacy);
    validator.validate(ImmutableList.of(), description, recorder(actual));
    return actual;
  }

  private List<String> rejections(String account, KubernetesManifest... manifests) {
    List<String> actual = new ArrayList<>();
    KubernetesDeployManifestDescription description = new KubernetesDeployManifestDescription();
    description.setAccount(account);
    description.setMoniker(new Moniker());
    description.setManifests(Arrays.asList(manifests));
    validator.validate(ImmutableList.of(), description, recorder(actual));
    return actual;
  }

  private static KubernetesConfigurationProperties strict() {
    KubernetesConfigurationProperties properties = new KubernetesConfigurationProperties();
    properties.setAllowDefaultNamespaceFallback(false);
    return properties;
  }

  private final List<String> codes = new ArrayList<>();

  private ValidationErrors recorder(List<String> errors) {
    ValidationErrors validationErrors = mock(ValidationErrors.class);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              codes.add(invocation.getArgument(0));
              errors.add(invocation.getArgument(1));
              return null;
            })
        .when(validationErrors)
        .reject(anyString(), anyString());
    return validationErrors;
  }

  @SuppressWarnings("unchecked")
  private static <T> AccountCredentials<T> mockAccount(T inner) {
    AccountCredentials<T> account = mock(AccountCredentials.class);
    when(account.getCredentials()).thenReturn(inner);
    return account;
  }

  private static KubernetesManifest manifest(String namespace) {
    return resource("v1", "ConfigMap", "cm", namespace);
  }

  private static KubernetesManifest deployment(String name, String namespace) {
    return resource("apps/v1", "Deployment", name, namespace);
  }

  private static KubernetesManifest resource(
      String apiVersion, String kind, String name, String namespace) {
    KubernetesManifest manifest = new KubernetesManifest();
    manifest.put("apiVersion", apiVersion);
    manifest.put("kind", kind);
    Map<String, Object> metadata = new HashMap<>();
    metadata.put("name", name);
    if (namespace != null) {
      metadata.put("namespace", namespace);
    }
    manifest.put("metadata", metadata);
    return manifest;
  }

  private static KubernetesManifest list(
      String kind, String namespace, KubernetesManifest... items) {
    KubernetesManifest list = resource("v1", kind, "batch", namespace);
    list.put("items", new ArrayList<Object>(Arrays.asList(items)));
    return list;
  }

  private static KubernetesManifest crd(String kind, String group, String scope) {
    KubernetesManifest manifest =
        resource(
            "apiextensions.k8s.io/v1",
            "CustomResourceDefinition",
            kind.toLowerCase() + "s." + group,
            null);
    Map<String, Object> names = new HashMap<>();
    names.put("kind", kind);
    Map<String, Object> spec = new HashMap<>();
    spec.put("group", group);
    spec.put("names", names);
    if (scope != null) {
      spec.put("scope", scope);
    }
    manifest.put("spec", spec);
    return manifest;
  }
}
