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
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest;
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials;
import com.netflix.spinnaker.clouddriver.security.AccountCredentials;
import com.netflix.spinnaker.clouddriver.security.AccountCredentialsProvider;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class KubernetesValidationUtil {
  private static final Logger log = LoggerFactory.getLogger(KubernetesValidationUtil.class);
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

  /**
   * As {@link #reject}, but with a human-readable message. The error code is
   * "&lt;context&gt;.&lt;attributes&gt;.&lt;errorName&gt;"; the message is what users see.
   */
  public void rejectWithMessage(String errorName, String message, String... attributes) {
    String field = joinAttributeChain(attributes);
    errors.reject(field + "." + errorName, message);
  }

  /**
   * Builds "{operation} failed for {resource} in account {account}: no namespace specified. {hint}"
   * tolerating an empty resource name or account without leaving stray spaces.
   *
   * @param resource a "kind name" description as produced by {@link #describe}; may have a trailing
   *     space when the name is empty
   */
  public static String noNamespaceMessage(
      String operation, String resource, @Nullable String account, String hint) {
    StringBuilder sb = new StringBuilder(operation).append(" failed");
    String trimmedResource = Strings.nullToEmpty(resource).trim();
    if (!trimmedResource.isEmpty()) {
      sb.append(" for ").append(trimmedResource);
    }
    if (!isBlank(account)) {
      sb.append(" in account ").append(account.trim());
    }
    return sb.append(": no namespace specified. ").append(hint).toString();
  }

  /** Rejects a namespaced resource that has neither a manifest namespace nor a stage override. */
  public void rejectNoNamespaceAndNoOverride(
      String errorName,
      String operation,
      String resource,
      @Nullable String account,
      String consequence) {
    rejectWithMessage(
        errorName,
        noNamespaceMessage(
            operation,
            resource,
            account,
            "The manifest has no metadata.namespace and the stage has no namespace override. "
                + consequence),
        resource);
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

  /**
   * Rejects an operation on an existing resource of a namespaced kind when no namespace was given.
   * Without one the operation would act on the account's default namespace. Cluster-scoped kinds
   * legitimately have no namespace.
   *
   * <p>Callers must pass the namespace as submitted: the description getters resolve a blank
   * namespace to "default" for the allow-list check, which would hide the omission here.
   *
   * @return false (with a rejection registered) if the kind is namespaced and the namespace is
   *     blank
   */
  public boolean validateNamespaceForKind(
      String operation,
      @Nullable String accountName,
      KubernetesCredentials credentials,
      @Nullable KubernetesKind kind,
      @Nullable String namespace,
      @Nullable String resourceName) {
    if (!isBlank(namespace) || kind == null || KubernetesKind.NONE.equals(kind)) {
      return true;
    }
    if (credentials.getKindProperties(kind).isNamespaced()) {
      String resource = describe(kind, resourceName);
      rejectWithMessage(
          "noNamespace",
          noNamespaceMessage(
              operation,
              resource,
              accountName,
              "Set the namespace so the operation does not act on the account's default namespace."),
          resource);
      return false;
    }
    return true;
  }

  private static boolean isBlank(@Nullable String s) {
    return s == null || s.trim().isEmpty();
  }

  /** Describes a kind and name as "kind-lowercase name". */
  public static String describe(KubernetesKind kind, @Nullable String name) {
    return kind.toString().toLowerCase(Locale.ROOT) + " " + Strings.nullToEmpty(name);
  }

  /** Describes a manifest as "kind-lowercase name-or-generateName" for error attributes. */
  public static String describe(KubernetesManifest manifest) {
    String name = null;
    String kindName = "";
    try {
      kindName = manifest.getKindName();
      name = manifest.getName();
      if (Strings.isNullOrEmpty(name)) {
        name = manifest.getGenerateName();
      }
    } catch (RuntimeException e) {
      // fall through with whatever we have
    }
    return kindName.toLowerCase(Locale.ROOT) + " " + Strings.nullToEmpty(name);
  }
}
