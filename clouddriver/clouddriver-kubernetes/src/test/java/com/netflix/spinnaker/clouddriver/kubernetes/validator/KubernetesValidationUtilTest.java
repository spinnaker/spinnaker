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

package com.netflix.spinnaker.clouddriver.kubernetes.validator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.clouddriver.deploy.ValidationErrors;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKindProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import com.netflix.spinnaker.clouddriver.security.AccountCredentials;
import com.netflix.spinnaker.clouddriver.security.AccountCredentialsProvider;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class KubernetesValidationUtilTest {
  private static final String ACCOUNT = "my-account";
  private static final String CTX = "ctx.ctx";

  private AccountCredentialsProvider provider;
  private KubernetesCredentials credentials;
  private List<String> errors;
  private KubernetesValidationUtil util;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    provider = mock(AccountCredentialsProvider.class);
    credentials = mock(KubernetesCredentials.class);
    AccountCredentials<KubernetesCredentials> account = mock(AccountCredentials.class);
    when(account.getCredentials()).thenReturn(credentials);
    when(provider.getCredentials(ACCOUNT)).thenReturn(account);
    when(credentials.getKindProperties(any(KubernetesKind.class)))
        .thenAnswer(
            invocation -> {
              KubernetesKind kind = invocation.getArgument(0);
              if (kind.equals(KubernetesKind.NAMESPACE)
                  || kind.equals(KubernetesKind.CLUSTER_ROLE)) {
                return KubernetesKindProperties.create(kind, false);
              }
              return KubernetesKindProperties.withDefaultProperties(kind);
            });
    errors = new ArrayList<>();
    ValidationErrors validationErrors = mock(ValidationErrors.class);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              errors.add(invocation.getArgument(1));
              return null;
            })
        .when(validationErrors)
        .reject(anyString(), anyString());
    util = new KubernetesValidationUtil("ctx", validationErrors);
  }

  @Test
  void namespaceSetReturnsTrue() {
    assertThat(
            util.validateNamespaceForKind(
                "Op", ACCOUNT, credentials, KubernetesKind.DEPLOYMENT, "ns", "d"))
        .isTrue();
    assertThat(errors).isEmpty();
  }

  @Test
  void blankNamespaceWithNamespacedKindIsRejected() {
    for (String ns : new String[] {null, "", "   "}) {
      errors.clear();
      assertThat(
              util.validateNamespaceForKind(
                  "Op", ACCOUNT, credentials, KubernetesKind.DEPLOYMENT, ns, "app"))
          .isFalse();
      assertThat(errors)
          .containsExactly(
              "Op failed for deployment app in account my-account: no namespace specified. Set the"
                  + " namespace so the operation does not act on the account's default namespace.");
    }
  }

  @Test
  void blankNamespaceWithClusterScopedKindPasses() {
    assertThat(
            util.validateNamespaceForKind(
                "Op", ACCOUNT, credentials, KubernetesKind.NAMESPACE, "", "n"))
        .isTrue();
    assertThat(
            util.validateNamespaceForKind(
                "Op", ACCOUNT, credentials, KubernetesKind.CLUSTER_ROLE, null, "r"))
        .isTrue();
    assertThat(errors).isEmpty();
  }

  @Test
  void nullOrNoneKindPasses() {
    assertThat(util.validateNamespaceForKind("Op", ACCOUNT, credentials, null, "", "x")).isTrue();
    assertThat(
            util.validateNamespaceForKind("Op", ACCOUNT, credentials, KubernetesKind.NONE, "", "x"))
        .isTrue();
    assertThat(errors).isEmpty();
  }

  @Test
  void validateAndGetCredentialsResolvesKubernetesAccount() {
    assertThat(util.validateAndGetCredentials(provider, ACCOUNT)).isSameAs(credentials);
    assertThat(errors).isEmpty();
  }

  @Test
  void validateAndGetCredentialsRejectsEmptyUnknownAndNonKubernetesAccounts() {
    when(provider.getCredentials("missing")).thenReturn(null);
    @SuppressWarnings("unchecked")
    AccountCredentials<Object> other = mock(AccountCredentials.class);
    when(other.getCredentials()).thenReturn(new Object());
    when(provider.getCredentials("other")).thenReturn(other);

    assertThat(util.validateAndGetCredentials(provider, "")).isNull();
    assertThat(util.validateAndGetCredentials(provider, "missing")).isNull();
    assertThat(util.validateAndGetCredentials(provider, "other")).isNull();
    assertThat(errors)
        .containsExactly(
            "ctx.ctx.account.empty", "ctx.ctx.account.notFound", "ctx.ctx.account.wrongVersion");
  }

  @Test
  void emptyResourceNameAndAccountProduceCleanMessage() {
    assertThat(
            util.validateNamespaceForKind(
                "Op", null, credentials, KubernetesKind.DEPLOYMENT, "", ""))
        .isFalse();
    assertThat(errors)
        .containsExactly(
            "Op failed for deployment: no namespace specified. Set the namespace so the operation"
                + " does not act on the account's default namespace.");
    assertThat(errors.get(0)).doesNotContain("  ");
  }

  @Test
  void rejectWithMessageCodeIncludesErrorNameAndUsesMessage() {
    ValidationErrors validationErrors = mock(ValidationErrors.class);
    new KubernetesValidationUtil("ctx", validationErrors)
        .rejectWithMessage("someError", "Readable message.", "a", "b");
    org.mockito.Mockito.verify(validationErrors).reject("ctx.a.b.someError", "Readable message.");
  }
}
