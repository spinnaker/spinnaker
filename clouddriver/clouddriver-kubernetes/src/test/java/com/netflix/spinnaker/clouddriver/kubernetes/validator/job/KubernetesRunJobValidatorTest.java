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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;

import com.google.common.collect.ImmutableList;
import com.netflix.spinnaker.clouddriver.deploy.ValidationErrors;
import com.netflix.spinnaker.clouddriver.kubernetes.KubernetesOperation;
import com.netflix.spinnaker.clouddriver.kubernetes.config.KubernetesConfigurationProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.description.job.KubernetesRunJobOperationDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.orchestration.AtomicOperations;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class KubernetesRunJobValidatorTest {
  private static final String CTX = "runKubernetesJob.runKubernetesJob";

  private static String jobMsg(String resource) {
    return "Run Job failed for "
        + resource
        + " in account my-account: no namespace specified. The manifest has no"
        + " metadata.namespace and the stage has no namespace override. Set one so the job does"
        + " not run in the account's default namespace.";
  }

  private final KubernetesRunJobValidator validator = new KubernetesRunJobValidator();

  KubernetesRunJobValidatorTest() {
    KubernetesConfigurationProperties properties = new KubernetesConfigurationProperties();
    properties.setAllowDefaultNamespaceFallback(false);
    validator.configurationProperties = properties;
  }

  @Test
  void defaultModeAcceptsJobWithNoNamespace() {
    validator.configurationProperties = new KubernetesConfigurationProperties();

    assertThat(rejections("", job("my-job", null, null))).isEmpty();
    assertThat(rejections(null, job(null, null, "my-job-"))).isEmpty();
  }

  @Test
  void descriptionNamespaceWithoutManifestNamespacePasses() {
    assertThat(rejections("ns1", job("my-job", null, null))).isEmpty();
    assertThat(rejections("ns1", job("my-job", "", null))).isEmpty();
  }

  @Test
  void manifestNamespaceWithEmptyDescriptionNamespacePasses() {
    assertThat(rejections("", job("my-job", "ns1", null))).isEmpty();
  }

  @Test
  void bothNamespacesMissingIsRejected() {
    assertThat(rejections("", job("my-job", null, null))).containsExactly(jobMsg("job my-job"));
  }

  @Test
  void blankOrNullDescriptionNamespaceWithoutManifestNamespaceIsRejected() {
    assertThat(rejections("  ", job("my-job", null, null))).containsExactly(jobMsg("job my-job"));
    assertThat(rejections(null, job("my-job", null, null))).containsExactly(jobMsg("job my-job"));
  }

  @Test
  void blankManifestNamespaceWithEmptyDescriptionNamespaceIsRejected() {
    assertThat(rejections("", job("my-job", "  ", null))).containsExactly(jobMsg("job my-job"));
  }

  @Test
  void generateNameOnlyJobIsRejectedWithGenerateNameInAttribute() {
    assertThat(rejections("", job(null, null, "my-job-"))).containsExactly(jobMsg("job my-job-"));
  }

  @Test
  void emptyJobNameYieldsMessageWithoutDoubleSpaces() {
    KubernetesManifest noName = job("x", null, null);
    ((Map<String, Object>) noName.get("metadata")).remove("name");

    List<String> actual = rejections("", noName);

    assertThat(actual)
        .containsExactly(
            "Run Job failed for job in account my-account: no namespace specified. The manifest"
                + " has no metadata.namespace and the stage has no namespace override. Set one so"
                + " the job does not run in the account's default namespace.");
    assertThat(actual.get(0)).doesNotContain("  ");
  }

  @Test
  void nullManifestIsNotRejected() {
    assertThat(rejections("", null)).isEmpty();
  }

  @Test
  void validatorIsRegisteredForRunJob() {
    KubernetesOperation annotation =
        KubernetesRunJobValidator.class.getAnnotation(KubernetesOperation.class);
    assertThat(annotation).isNotNull();
    assertThat(annotation.value()).isEqualTo(AtomicOperations.RUN_JOB);
  }

  private List<String> rejections(String namespace, KubernetesManifest manifest) {
    List<String> actual = new ArrayList<>();
    KubernetesRunJobOperationDescription description = new KubernetesRunJobOperationDescription();
    description.setAccount("my-account");
    description.setNamespace(namespace);
    description.setManifest(manifest);
    validator.validate(ImmutableList.of(), description, recorder(actual));
    return actual;
  }

  private static ValidationErrors recorder(List<String> errors) {
    ValidationErrors validationErrors = mock(ValidationErrors.class);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              errors.add(invocation.getArgument(1));
              return null;
            })
        .when(validationErrors)
        .reject(anyString(), anyString());
    return validationErrors;
  }

  private static KubernetesManifest job(String name, String namespace, String generateName) {
    KubernetesManifest manifest = new KubernetesManifest();
    manifest.put("apiVersion", "batch/v1");
    manifest.put("kind", "Job");
    Map<String, Object> metadata = new HashMap<>();
    if (name != null) {
      metadata.put("name", name);
    }
    if (generateName != null) {
      metadata.put("generateName", generateName);
    }
    if (namespace != null) {
      metadata.put("namespace", namespace);
    }
    manifest.put("metadata", metadata);
    return manifest;
  }
}
