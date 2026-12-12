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
 */

package com.netflix.spinnaker.clouddriver.kubernetes.validator.manifest;

import static com.netflix.spinnaker.clouddriver.kubernetes.validator.NamespaceTestSupport.ACCOUNT;
import static com.netflix.spinnaker.clouddriver.kubernetes.validator.NamespaceTestSupport.lenient;
import static com.netflix.spinnaker.clouddriver.kubernetes.validator.NamespaceTestSupport.strict;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ImmutableList;
import com.netflix.spinnaker.clouddriver.deploy.DescriptionValidator;
import com.netflix.spinnaker.clouddriver.kubernetes.config.KubernetesConfigurationProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesAtomicOperationDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesPatchOptions;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesDeleteManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesEnableDisableManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifestOperationDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesPatchManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesPauseRolloutManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesResumeRolloutManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesRollingRestartManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesScaleManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesUndoRolloutManifestDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.description.servergroup.KubernetesResizeServerGroupDescription;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesNamedAccountCredentials;
import com.netflix.spinnaker.clouddriver.kubernetes.validator.NamespaceTestSupport;
import com.netflix.spinnaker.clouddriver.kubernetes.validator.NamespaceTestSupport.Recorded;
import com.netflix.spinnaker.clouddriver.kubernetes.validator.servergroup.KubernetesResizeServerGroupValidator;
import com.netflix.spinnaker.clouddriver.model.ServerGroup.Capacity;
import com.netflix.spinnaker.clouddriver.security.AccountCredentialsProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Covers every operation that acts on an existing resource, in both modes of {@code
 * kubernetes.allowDefaultNamespaceFallback}.
 *
 * <p>With the default ({@code true}) a blank namespace is resolved to "default" and checked against
 * the account's namespace allow-list, exactly as without the flag. With {@code false} a blank
 * namespace on a namespaced kind is rejected instead.
 */
final class KubernetesMissingNamespaceValidatorsTest {
  /** Runs one operation's validator against a resource "kind name" in a location. */
  private interface Case {
    String label();

    String operation();

    Recorded run(
        String resource, String location, KubernetesConfigurationProperties props, String... allow);
  }

  private static <D extends KubernetesAtomicOperationDescription> Case operationCase(
      String label,
      String operation,
      Supplier<D> factory,
      Consumer<D> prepare,
      BiConsumer<D, String[]> target,
      ValidatorFactory<D> validators) {
    return new Case() {
      @Override
      public String label() {
        return label;
      }

      @Override
      public String operation() {
        return operation;
      }

      @Override
      public Recorded run(
          String resource,
          String location,
          KubernetesConfigurationProperties props,
          String... allow) {
        KubernetesCredentials credentials = NamespaceTestSupport.credentials(List.of(allow));
        KubernetesNamedAccountCredentials account = NamespaceTestSupport.account(credentials);
        AccountCredentialsProvider provider = NamespaceTestSupport.provider(account);
        D description = factory.get();
        description.setAccount(ACCOUNT);
        description.setCredentials(account);
        prepare.accept(description);
        target.accept(description, new String[] {resource, location});
        Recorded recorded = new Recorded();
        validators
            .create(provider, props)
            .validate(ImmutableList.of(), description, NamespaceTestSupport.recorder(recorded));
        return recorded;
      }
    };
  }

  private interface ValidatorFactory<D> {
    DescriptionValidator<D> create(
        AccountCredentialsProvider provider, KubernetesConfigurationProperties props);
  }

  private static <D extends KubernetesManifestOperationDescription> Case manifestCase(
      String label,
      String operation,
      Supplier<D> factory,
      Consumer<D> prepare,
      ValidatorFactory<D> validators) {
    return operationCase(
        label,
        operation,
        factory,
        prepare,
        (d, target) -> {
          d.setManifestName(target[0]);
          d.setLocation(target[1]);
        },
        validators);
  }

  private static List<Case> cases() {
    List<Case> cases = new ArrayList<>();
    cases.add(
        manifestCase(
            "scale",
            "Scale",
            KubernetesScaleManifestDescription::new,
            d -> {},
            (provider, props) -> {
              KubernetesScaleManifestValidator v = new KubernetesScaleManifestValidator();
              v.provider = provider;
              v.configurationProperties = props;
              return v;
            }));
    cases.add(
        manifestCase(
            "enable",
            "Enable",
            KubernetesEnableDisableManifestDescription::new,
            d -> {},
            (provider, props) -> {
              KubernetesEnableManifestValidator v = new KubernetesEnableManifestValidator();
              v.provider = provider;
              v.configurationProperties = props;
              return v;
            }));
    cases.add(
        manifestCase(
            "disable",
            "Disable",
            KubernetesEnableDisableManifestDescription::new,
            d -> {},
            (provider, props) -> {
              KubernetesDisableManifestValidator v = new KubernetesDisableManifestValidator();
              v.provider = provider;
              v.configurationProperties = props;
              return v;
            }));
    cases.add(
        manifestCase(
            "pause rollout",
            "Pause Rollout",
            KubernetesPauseRolloutManifestDescription::new,
            d -> {},
            (provider, props) -> {
              KubernetesPauseRolloutManifestValidator v =
                  new KubernetesPauseRolloutManifestValidator();
              v.provider = provider;
              v.configurationProperties = props;
              return v;
            }));
    cases.add(
        manifestCase(
            "resume rollout",
            "Resume Rollout",
            KubernetesResumeRolloutManifestDescription::new,
            d -> {},
            (provider, props) -> {
              KubernetesResumeRolloutManifestValidator v =
                  new KubernetesResumeRolloutManifestValidator();
              v.provider = provider;
              v.configurationProperties = props;
              return v;
            }));
    cases.add(
        manifestCase(
            "undo rollout",
            "Undo Rollout",
            KubernetesUndoRolloutManifestDescription::new,
            d -> d.setNumRevisionsBack(1),
            (provider, props) -> {
              KubernetesUndoRolloutManifestValidator v =
                  new KubernetesUndoRolloutManifestValidator();
              v.provider = provider;
              v.configurationProperties = props;
              return v;
            }));
    cases.add(
        manifestCase(
            "rolling restart",
            "Rolling Restart",
            KubernetesRollingRestartManifestDescription::new,
            d -> {},
            KubernetesRollingRestartManifestValidator::new));
    cases.add(
        operationCase(
            "patch",
            "Patch",
            KubernetesPatchManifestDescription::new,
            d -> {
              d.setPatchBody("{}");
              d.setOptions(
                  new KubernetesPatchOptions()
                      .setMergeStrategy(KubernetesPatchOptions.MergeStrategy.strategic));
            },
            (d, target) -> {
              d.setManifestName(target[0]);
              d.setLocation(target[1]);
            },
            (provider, props) -> {
              KubernetesPatchManifestValidator v = new KubernetesPatchManifestValidator();
              v.provider = provider;
              v.configurationProperties = props;
              return v;
            }));
    cases.add(
        operationCase(
            "delete",
            "Delete",
            KubernetesDeleteManifestDescription::new,
            d -> {},
            (d, target) -> {
              d.setManifestName(target[0]);
              d.setLocation(target[1]);
            },
            (provider, props) -> {
              KubernetesDeleteManifestValidator v = new KubernetesDeleteManifestValidator();
              v.provider = provider;
              v.configurationProperties = props;
              return v;
            }));
    cases.add(
        operationCase(
            "resize",
            "Resize",
            KubernetesResizeServerGroupDescription::new,
            d -> d.setCapacity(new Capacity()),
            (d, target) -> {
              d.setServerGroupName(target[0]);
              d.setRegion(target[1]);
            },
            (provider, props) -> {
              KubernetesResizeServerGroupValidator v = new KubernetesResizeServerGroupValidator();
              ReflectionTestUtils.setField(v, "provider", provider);
              ReflectionTestUtils.setField(v, "configurationProperties", props);
              return v;
            }));
    return cases;
  }

  private static String missingNamespaceMessage(Case c, String resource) {
    return c.operation()
        + " failed for "
        + resource
        + " in account my-account: no namespace specified. Set the namespace so the operation does"
        + " not act on the account's default namespace.";
  }

  @Test
  void rejectedWhenFallbackDisallowedAndNamespacedKindHasNoNamespace() {
    for (Case c : cases()) {
      for (String blank : new String[] {null, "", "  "}) {
        Recorded recorded = c.run("deployment app", blank, strict());
        assertThat(recorded.messages)
            .as(c.label() + " with namespace '" + blank + "'")
            .containsExactly(missingNamespaceMessage(c, "deployment app"));
      }
    }
  }

  @Test
  void clusterScopedKindsAreAcceptedWhenFallbackDisallowed() {
    for (Case c : cases()) {
      assertThat(c.run("namespace ns", "", strict()).isEmpty()).as(c.label()).isTrue();
      assertThat(c.run("clusterRole cr", null, strict()).isEmpty()).as(c.label()).isTrue();
    }
  }

  @Test
  void explicitNamespaceIsStillCheckedAgainstAllowListWhenFallbackDisallowed() {
    for (Case c : cases()) {
      assertThat(c.run("deployment app", "ns1", strict()).isEmpty()).as(c.label()).isTrue();
      assertThat(c.run("deployment app", "ns1", strict(), "ns1").isEmpty()).as(c.label()).isTrue();
      assertThat(c.run("deployment app", "ns2", strict(), "ns1").messages)
          .as(c.label())
          .hasSize(1)
          .allMatch(message -> message.endsWith(".ns2.wrongNamespace"));
    }
  }

  // Default mode: behavior is unchanged, including the allow-list check on the resolved "default".

  @Test
  void defaultModeResolvesBlankNamespaceToDefaultAndAcceptsItWithoutAllowList() {
    for (Case c : cases()) {
      assertThat(c.run("deployment app", null, lenient()).isEmpty()).as(c.label()).isTrue();
      assertThat(c.run("deployment app", " ", lenient()).isEmpty()).as(c.label()).isTrue();
    }
  }

  @Test
  void defaultModeChecksResolvedDefaultNamespaceAgainstAllowList() {
    for (Case c : cases()) {
      assertThat(c.run("deployment app", null, lenient(), "ns1").messages)
          .as(c.label())
          .hasSize(1)
          .allMatch(message -> message.endsWith(".default.wrongNamespace"));
      assertThat(c.run("deployment app", "", lenient(), "default", "ns1").isEmpty())
          .as(c.label())
          .isTrue();
    }
  }

  @Test
  void defaultModeLeavesClusterScopedKindsUntouchedByAllowList() {
    for (Case c : cases()) {
      assertThat(c.run("namespace ns", null, lenient(), "ns1").isEmpty()).as(c.label()).isTrue();
    }
  }
}
