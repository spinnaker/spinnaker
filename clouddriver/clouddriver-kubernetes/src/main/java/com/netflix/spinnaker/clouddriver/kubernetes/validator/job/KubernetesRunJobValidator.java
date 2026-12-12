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

package com.netflix.spinnaker.clouddriver.kubernetes.validator.job;

import static com.netflix.spinnaker.clouddriver.orchestration.AtomicOperations.RUN_JOB;

import com.netflix.spinnaker.clouddriver.deploy.DescriptionValidator;
import com.netflix.spinnaker.clouddriver.deploy.ValidationErrors;
import com.netflix.spinnaker.clouddriver.kubernetes.KubernetesOperation;
import com.netflix.spinnaker.clouddriver.kubernetes.config.KubernetesConfigurationProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.description.job.KubernetesRunJobOperationDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.validator.KubernetesValidationUtil;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Rejects a Run Job whose namespace is set neither on the description nor on the manifest, which
 * would otherwise be applied into the account's default namespace.
 */
@KubernetesOperation(RUN_JOB)
@Component
public class KubernetesRunJobValidator
    extends DescriptionValidator<KubernetesRunJobOperationDescription> {
  @Autowired KubernetesConfigurationProperties configurationProperties;

  @Override
  public void validate(
      List<KubernetesRunJobOperationDescription> priorDescriptions,
      KubernetesRunJobOperationDescription description,
      ValidationErrors errors) {
    if (configurationProperties.isAllowDefaultNamespaceFallback()) {
      return;
    }

    KubernetesValidationUtil util = new KubernetesValidationUtil("runKubernetesJob", errors);

    KubernetesManifest manifest = description.getManifest();
    if (manifest == null) {
      // The operation fails on a missing manifest; nothing to validate here.
      return;
    }

    if (isBlank(description.getNamespace()) && isBlank(manifestNamespace(manifest))) {
      util.rejectNoNamespaceAndNoOverride(
          "noNamespaceAndNoOverride",
          "Run Job",
          KubernetesValidationUtil.describe(manifest),
          description.getAccount(),
          "Set one so the job does not run in the account's default namespace.");
    }
  }

  private static String manifestNamespace(KubernetesManifest manifest) {
    try {
      return manifest.getNamespace();
    } catch (RuntimeException e) {
      // e.g. a manifest with no metadata; treat as having no namespace
      return null;
    }
  }

  private static boolean isBlank(String s) {
    return s == null || s.trim().isEmpty();
  }
}
