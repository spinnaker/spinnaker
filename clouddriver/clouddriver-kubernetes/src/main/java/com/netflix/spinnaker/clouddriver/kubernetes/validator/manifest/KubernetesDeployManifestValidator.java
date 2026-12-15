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

import com.netflix.spinnaker.clouddriver.deploy.DescriptionValidator;
import com.netflix.spinnaker.clouddriver.deploy.ValidationErrors;
import com.netflix.spinnaker.clouddriver.kubernetes.KubernetesOperation;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesDeployManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.validator.KubernetesValidationUtil;
import com.netflix.spinnaker.clouddriver.security.AccountCredentialsProvider;
import java.util.Collections;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@KubernetesOperation(DEPLOY_MANIFEST)
@Component
public class KubernetesDeployManifestValidator
    extends DescriptionValidator<KubernetesDeployManifestDescription> {
  @Autowired AccountCredentialsProvider provider;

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

    for (KubernetesManifest manifest : manifests) {
      // technically OK - sometimes manifest multi-docs are submitted with trailing `---` entries
      if (manifest == null) {
        continue;
      }

      if (!util.validateCredentials(provider, description.getAccount(), manifest)) {
        return;
      }

      if (!util.validateListItemNamespaces(provider, description.getAccount(), manifest)) {
        return;
      }
    }
  }
}
