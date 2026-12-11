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

package com.netflix.spinnaker.clouddriver.kubernetes.validator;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.netflix.spinnaker.clouddriver.deploy.ValidationErrors;
import com.netflix.spinnaker.clouddriver.kubernetes.config.KubernetesConfigurationProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKindProperties;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesNamedAccountCredentials;
import com.netflix.spinnaker.clouddriver.security.AccountCredentialsProvider;
import java.util.ArrayList;
import java.util.List;

/** Shared fixtures for tests of the missing-namespace validation. */
public final class NamespaceTestSupport {
  public static final String ACCOUNT = "my-account";

  private NamespaceTestSupport() {}

  /** Default behavior: a missing namespace falls back to "default". */
  public static KubernetesConfigurationProperties lenient() {
    return new KubernetesConfigurationProperties();
  }

  /** {@code allowDefaultNamespaceFallback: false}. */
  public static KubernetesConfigurationProperties strict() {
    KubernetesConfigurationProperties properties = new KubernetesConfigurationProperties();
    properties.setAllowDefaultNamespaceFallback(false);
    return properties;
  }

  /**
   * Credentials for an account whose {@code namespace} and {@code clusterRole} kinds are
   * cluster-scoped and everything else is namespaced, restricted to {@code allowedNamespaces}
   * (empty means unrestricted).
   */
  public static KubernetesCredentials credentials(List<String> allowedNamespaces) {
    KubernetesCredentials credentials = mock(KubernetesCredentials.class);
    when(credentials.getNamespaces()).thenReturn(ImmutableList.copyOf(allowedNamespaces));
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
    return credentials;
  }

  public static KubernetesNamedAccountCredentials account(KubernetesCredentials credentials) {
    KubernetesNamedAccountCredentials account = mock(KubernetesNamedAccountCredentials.class);
    when(account.getCredentials()).thenReturn(credentials);
    return account;
  }

  public static AccountCredentialsProvider provider(KubernetesNamedAccountCredentials account) {
    AccountCredentialsProvider provider = mock(AccountCredentialsProvider.class);
    when(provider.getCredentials(ACCOUNT)).thenReturn(account);
    return provider;
  }

  /** Captures the error code and message of every rejection. */
  public static final class Recorded {
    public final List<String> codes = new ArrayList<>();
    public final List<String> messages = new ArrayList<>();

    public boolean isEmpty() {
      return codes.isEmpty();
    }
  }

  public static ValidationErrors recorder(Recorded recorded) {
    ValidationErrors errors = mock(ValidationErrors.class);
    doAnswer(
            invocation -> {
              recorded.codes.add(invocation.getArgument(0));
              recorded.messages.add(invocation.getArgument(1));
              return null;
            })
        .when(errors)
        .reject(anyString(), anyString());
    return errors;
  }
}
