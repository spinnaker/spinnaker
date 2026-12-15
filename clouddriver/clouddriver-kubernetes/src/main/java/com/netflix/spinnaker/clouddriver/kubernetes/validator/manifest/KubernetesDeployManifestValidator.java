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

package com.netflix.spinnaker.clouddriver.kubernetes.validator.manifest;

import static com.netflix.spinnaker.clouddriver.orchestration.AtomicOperations.DEPLOY_MANIFEST;

import com.google.common.base.Strings;
import com.netflix.spinnaker.clouddriver.deploy.DescriptionValidator;
import com.netflix.spinnaker.clouddriver.deploy.ValidationErrors;
import com.netflix.spinnaker.clouddriver.kubernetes.KubernetesOperation;
import com.netflix.spinnaker.clouddriver.kubernetes.config.KubernetesConfigurationProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesApiGroup;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesDeployManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import com.netflix.spinnaker.clouddriver.kubernetes.validator.KubernetesValidationUtil;
import com.netflix.spinnaker.clouddriver.security.AccountCredentialsProvider;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@KubernetesOperation(DEPLOY_MANIFEST)
@Component
public class KubernetesDeployManifestValidator
    extends DescriptionValidator<KubernetesDeployManifestDescription> {
  @Autowired AccountCredentialsProvider provider;
  @Autowired KubernetesConfigurationProperties configurationProperties;

  @Override
  public void validate(
      List<KubernetesDeployManifestDescription> priorDescriptions,
      KubernetesDeployManifestDescription description,
      ValidationErrors errors) {
    KubernetesValidationUtil util =
        new KubernetesValidationUtil("deployKubernetesManifest", errors);
    if (!util.validateNotEmpty("moniker", description)) {
      return;
    }

    List<KubernetesManifest> manifests = description.getManifests();
    if (manifests == null || manifests.isEmpty()) {
      // Match the operation's fallback for older callers that still submit a single manifest.
      @SuppressWarnings("deprecation")
      KubernetesManifest legacyManifest = description.getManifest();
      if (legacyManifest != null) {
        manifests = Collections.singletonList(legacyManifest);
      } else if (manifests == null) {
        errors.rejectValue(
            "manifests",
            "deployKubernetesManifest.manifests.empty",
            null,
            "No resolved manifests were provided. Check manifest artifact resolution.");
        return;
      }
    }

    // The converter resolves a blank namespace to "default" when the fallback is allowed, so only
    // when it is disallowed can a namespaced manifest still be blank here.
    if (!configurationProperties.isAllowDefaultNamespaceFallback()
        && !validateNamespacesPresent(util, description, manifests)) {
      return;
    }

    for (KubernetesManifest manifest : manifests) {
      // technically OK - sometimes manifest multi-docs are submitted with trailing `---` entries
      if (manifest == null) {
        continue;
      }

      if (!util.validateCredentials(provider, description.getAccount(), manifest)) {
        return;
      }
    }
  }

  /**
   * Rejects every resource of a namespaced kind that has no namespace, looking inside Lists since
   * kubectl ignores a List's own namespace for its items. Cluster-scoped kinds, including custom
   * resources whose CustomResourceDefinition is created in the same deploy, need none.
   *
   * @return false if the account's credentials could not be resolved
   */
  private boolean validateNamespacesPresent(
      KubernetesValidationUtil util,
      KubernetesDeployManifestDescription description,
      List<KubernetesManifest> manifests) {
    List<Leaf> blankLeaves = new ArrayList<>();
    List<KubernetesManifest> leaves = new ArrayList<>();
    List<Leaf> leafEntries = flattenLists(manifests);
    for (Leaf entry : leafEntries) {
      leaves.add(entry.manifest);
      String namespace = namespaceOrNull(entry.manifest);
      if (namespace != null && namespace.trim().isEmpty()) {
        blankLeaves.add(entry);
      }
    }
    if (blankLeaves.isEmpty()) {
      return true;
    }

    // Credentials are only resolved when needed to decide whether a kind is namespaced.
    KubernetesCredentials credentials =
        util.validateAndGetCredentials(provider, description.getAccount());
    if (credentials == null) {
      return false;
    }

    Map<KubernetesKind, Boolean> batchCrdScopes = namespacedByKindFromBatchCrds(leaves);
    boolean fromDeprecatedField = isFromDeprecatedManifestField(description);
    boolean hasOverride = !Strings.nullToEmpty(description.getNamespaceOverride()).isBlank();
    for (Leaf entry : blankLeaves) {
      KubernetesKind kind = kindOrNull(entry.manifest);
      if (kind == null || !isNamespaced(kind, credentials, batchCrdScopes)) {
        continue;
      }
      String resource = KubernetesValidationUtil.describe(entry.manifest);
      if (hasOverride) {
        util.rejectWithMessage(
            "noNamespaceOverrideNotApplied",
            KubernetesValidationUtil.noNamespaceMessage(
                "Deploy",
                resource,
                description.getAccount(),
                overrideNotAppliedHint(entry, fromDeprecatedField)),
            resource);
      } else {
        util.rejectNoNamespaceAndNoOverride(
            "noNamespaceAndNoOverride",
            "Deploy",
            resource,
            description.getAccount(),
            "Set one so the resource is not deployed into the account's default namespace.");
      }
    }
    return true;
  }

  private static boolean isNamespaced(
      KubernetesKind kind,
      KubernetesCredentials credentials,
      Map<KubernetesKind, Boolean> batchCrdScopes) {
    // A CRD in the same deploy isn't installed yet, so its scope can't be found in the registry.
    Boolean fromBatch = batchCrdScopes.get(kind);
    if (fromBatch != null) {
      return fromBatch;
    }
    return credentials.getKindProperties(kind).isNamespaced();
  }

  /**
   * A resource found while expanding list wrappers, with the kinds of the wrappers around it
   * (outermost first).
   */
  private static final class Leaf {
    final KubernetesManifest manifest;
    final List<String> wrapperKinds;

    Leaf(KubernetesManifest manifest, List<String> wrapperKinds) {
      this.manifest = manifest;
      this.wrapperKinds = wrapperKinds;
    }
  }

  /**
   * True when {@link KubernetesDeployManifestDescription#getEffectiveManifests} used `manifest`.
   */
  @SuppressWarnings("deprecation")
  private static boolean isFromDeprecatedManifestField(
      KubernetesDeployManifestDescription description) {
    List<KubernetesManifest> manifests = description.getManifests();
    return (manifests == null || manifests.isEmpty()) && description.getManifest() != null;
  }

  /**
   * Explains why the stage's namespace override did not reach a leaf. The converter runs first: it
   * applies the override to entries of `manifests` and unpacks top-level Lists of kind "List", so
   * any wrapper still present here is either not a plain List or a List nested in another List.
   */
  private static String overrideNotAppliedHint(Leaf leaf, boolean fromDeprecatedField) {
    if (fromDeprecatedField) {
      return "The stage's namespace override is not applied to the deprecated 'manifest' field."
          + " Set metadata.namespace on the manifest, or use 'manifests'.";
    }
    if (!leaf.wrapperKinds.isEmpty()) {
      String kind = leaf.wrapperKinds.get(0);
      String where =
          "List".equals(kind)
              ? "a List nested inside another List"
              : ("AEIOU".indexOf(kind.charAt(0)) >= 0 ? "an " : "a ") + kind;
      return "The stage's namespace override is not applied to items inside "
          + where
          + ". Set metadata.namespace on the item.";
    }
    return "The stage's namespace override was not applied to this resource."
        + " Set metadata.namespace on it.";
  }

  /**
   * Expands list wrappers (kind ending in "List", case-sensitive like kubectl) into their leaf
   * resources, recursively. Wrappers are dropped; non-map items and malformed lists are skipped.
   */
  private static List<Leaf> flattenLists(List<KubernetesManifest> manifests) {
    List<Leaf> leaves = new ArrayList<>();
    for (KubernetesManifest manifest : manifests) {
      addLeaves(manifest, List.of(), leaves);
    }
    return leaves;
  }

  @SuppressWarnings("unchecked")
  private static void addLeaves(Map<?, ?> resource, List<String> wrappers, List<Leaf> leaves) {
    if (resource == null) {
      return;
    }
    Object kind = resource.get("kind");
    Object items = resource.get("items");
    if (kind instanceof String && ((String) kind).endsWith("List") && items instanceof Collection) {
      List<String> inner = new ArrayList<>(wrappers);
      inner.add((String) kind);
      for (Object item : (Collection<?>) items) {
        if (item instanceof Map) {
          addLeaves((Map<?, ?>) item, inner, leaves);
        }
      }
    } else if (resource instanceof KubernetesManifest) {
      leaves.add(new Leaf((KubernetesManifest) resource, wrappers));
    } else {
      KubernetesManifest leaf = new KubernetesManifest();
      leaf.putAll((Map<String, Object>) resource);
      leaves.add(new Leaf(leaf, wrappers));
    }
  }

  /** Returns the manifest's namespace ("" if unset), or null if its metadata is malformed. */
  @Nullable
  private static String namespaceOrNull(KubernetesManifest manifest) {
    try {
      return manifest.getNamespace();
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** Returns the manifest's kind, or null if it can't be determined. */
  @Nullable
  private static KubernetesKind kindOrNull(KubernetesManifest manifest) {
    try {
      KubernetesKind kind = manifest.getKind();
      return kind == null || KubernetesKind.NONE.equals(kind) ? null : kind;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Maps the kind defined by each CustomResourceDefinition in the batch to whether it is
   * namespaced. Malformed CRDs are skipped.
   */
  @SuppressWarnings("unchecked")
  private static Map<KubernetesKind, Boolean> namespacedByKindFromBatchCrds(
      List<KubernetesManifest> manifests) {
    Map<KubernetesKind, Boolean> result = new HashMap<>();
    for (KubernetesManifest manifest : manifests) {
      if (manifest == null
          || !KubernetesKind.CUSTOM_RESOURCE_DEFINITION.equals(kindOrNull(manifest))) {
        continue;
      }
      try {
        Map<String, Object> spec = (Map<String, Object>) manifest.get("spec");
        Map<String, Object> names = (Map<String, Object>) spec.get("names");
        Object crKind = names.get("kind");
        Object group = spec.get("group");
        Object scope = spec.get("scope");
        if (!(crKind instanceof String)
            || ((String) crKind).isEmpty()
            || !(group instanceof String)
            || !(scope instanceof String)) {
          continue;
        }
        boolean namespaced;
        if ("namespaced".equalsIgnoreCase((String) scope)) {
          namespaced = true;
        } else if ("cluster".equalsIgnoreCase((String) scope)) {
          namespaced = false;
        } else {
          continue;
        }
        result.put(
            KubernetesKind.from((String) crKind, KubernetesApiGroup.fromString((String) group)),
            namespaced);
      } catch (RuntimeException e) {
        // malformed CRD (missing or wrongly-typed spec/names); ignore it
      }
    }
    return result;
  }
}
