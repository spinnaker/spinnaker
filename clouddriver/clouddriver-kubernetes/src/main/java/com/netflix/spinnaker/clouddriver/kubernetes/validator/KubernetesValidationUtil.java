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

package com.netflix.spinnaker.clouddriver.kubernetes.validator;

import com.google.common.base.Strings;
import com.netflix.spinnaker.clouddriver.deploy.ValidationErrors;
import com.netflix.spinnaker.clouddriver.kubernetes.description.KubernetesCoordinates;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import com.netflix.spinnaker.clouddriver.security.AccountCredentials;
import com.netflix.spinnaker.clouddriver.security.AccountCredentialsProvider;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class KubernetesValidationUtil {
  private static final Logger log = LoggerFactory.getLogger(KubernetesValidationUtil.class);
  private static final String ITEMS_KEY = "items";
  private final String context;
  private final ValidationErrors errors;

  public KubernetesValidationUtil(String context, ValidationErrors errors) {
    this.context = context;
    this.errors = errors;
  }

  private String joinAttributeChain(String... attributes) {
    List<String> chain = new ArrayList<>();
    chain.add(context);
    Collections.addAll(chain, attributes);
    return String.join(".", chain);
  }

  public void reject(String errorName, String... attributes) {
    String field = joinAttributeChain(attributes);
    String error = joinAttributeChain(field, errorName);
    errors.reject(field, error);
  }

  public boolean validateNotEmpty(String attribute, Object value) {
    if (value == null) {
      reject("empty", attribute);
      return false;
    }

    return true;
  }

  public boolean validateCredentials(
      AccountCredentialsProvider provider, String accountName, KubernetesManifest manifest) {
    String namespace = manifest.getNamespace();
    return validateCredentials(provider, accountName, namespace);
  }

  public boolean validateCredentials(
      AccountCredentialsProvider provider, String accountName, String namespace) {
    log.info("Validating credentials for {} {}", accountName, namespace);
    if (Strings.isNullOrEmpty(accountName)) {
      reject("empty", "account");
      return false;
    }

    if (Strings.isNullOrEmpty(namespace)) {
      return true;
    }

    KubernetesCredentials credentials = validateAndGetCredentials(provider, accountName);
    if (credentials == null) {
      return false;
    }

    return validateNamespace(namespace, credentials);
  }

  /**
   * Resolves the account's Kubernetes credentials, registering a rejection and returning null when
   * the account is empty, unknown, or not a Kubernetes account.
   */
  @Nullable
  public KubernetesCredentials validateAndGetCredentials(
      AccountCredentialsProvider provider, String accountName) {
    if (Strings.isNullOrEmpty(accountName)) {
      reject("empty", "account");
      return null;
    }

    AccountCredentials<?> credentials = provider.getCredentials(accountName);
    if (credentials == null) {
      reject("notFound", "account");
      return null;
    }

    if (!(credentials.getCredentials() instanceof KubernetesCredentials)) {
      reject("wrongVersion", "account");
      return null;
    }

    return (KubernetesCredentials) credentials.getCredentials();
  }

  /**
   * Validates the namespace of every object nested in the {@code items} of a manifest.
   *
   * <p>kubectl decodes any document with an {@code items} array as a List, whatever its kind, and
   * applies each item in the namespace the item names. The namespace of the enclosing document is
   * ignored for its items, so checking it says nothing about where they end up. Items are walked
   * iteratively and to any depth, since nested documents may carry their own {@code items}.
   *
   * @return true if the manifest has no items, or every item is allowed in the account
   */
  public boolean validateListItemNamespaces(
      AccountCredentialsProvider provider, String accountName, KubernetesManifest manifest) {
    if (manifest.get(ITEMS_KEY) == null) {
      return true;
    }

    KubernetesCredentials credentials = validateAndGetCredentials(provider, accountName);
    if (credentials == null) {
      return false;
    }

    Deque<Map<?, ?>> pending = new ArrayDeque<>();
    pending.push(manifest);
    while (!pending.isEmpty()) {
      Object items = pending.pop().get(ITEMS_KEY);
      if (items == null) {
        continue;
      }
      if (!(items instanceof Collection)) {
        reject("invalidItems", ITEMS_KEY);
        return false;
      }

      for (Object item : (Collection<?>) items) {
        if (!(item instanceof Map)) {
          reject("invalidItems", ITEMS_KEY);
          return false;
        }

        Map<?, ?> document = (Map<?, ?>) item;
        boolean isList = document.get(ITEMS_KEY) != null;
        if (isList) {
          pending.push(document);
        }

        String namespace = namespaceOf(document);
        if (namespace.isBlank() && !isList && isNamespaced(credentials, document)) {
          // kubectl puts a namespaced item without a namespace into the kubeconfig context's
          // namespace. Check the same default the deploy converter applies to top-level manifests.
          namespace = KubernetesCoordinates.DEFAULT_NAMESPACE;
        }

        if (!namespace.isBlank() && !validateNamespace(namespace, credentials)) {
          return false;
        }
      }
    }

    return true;
  }

  private static String namespaceOf(Map<?, ?> document) {
    Object metadata = document.get("metadata");
    Object namespace = metadata instanceof Map ? ((Map<?, ?>) metadata).get("namespace") : null;
    return namespace == null ? "" : namespace.toString();
  }

  @SuppressWarnings("unchecked")
  private static boolean isNamespaced(KubernetesCredentials credentials, Map<?, ?> document) {
    KubernetesManifest manifest = new KubernetesManifest();
    manifest.putAll((Map<String, Object>) document);
    try {
      return credentials.getKindProperties(manifest.getKind()).isNamespaced();
    } catch (RuntimeException e) {
      // An item whose kind can't be determined can't be applied by kubectl either; assume it is
      // namespaced so that it is checked against the default namespace.
      return true;
    }
  }

  protected boolean validateNamespace(String namespace, KubernetesCredentials credentials) {
    final List<String> configuredNamespaces = credentials.getNamespaces();
    if (configuredNamespaces != null
        && !configuredNamespaces.isEmpty()
        && !configuredNamespaces.contains(namespace)) {
      reject("wrongNamespace", namespace);
      return false;
    }

    final List<String> omitNamespaces = credentials.getOmitNamespaces();
    if (omitNamespaces != null && omitNamespaces.contains(namespace)) {
      reject("omittedNamespace", namespace);
      return false;
    }
    return true;
  }
}
