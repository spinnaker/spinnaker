/*
 * Copyright 2025 DoorDash, Inc.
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

package com.netflix.spinnaker.clouddriver.kubernetes.description;

import com.google.gson.JsonObject;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesApiGroup;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import lombok.Value;

/**
 * Represents information about a Kubernetes API resource discovered via `kubectl api-resources`.
 * This includes the resource name, API group/version, and whether it's namespaced.
 */
@Value
public class ApiResourceInfo {
  @Nonnull String name;
  @Nonnull String groupVersion;
  boolean namespaced;
  @Nonnull String kind;

  /**
   * Parses a JSON object from `kubectl api-resources -o=json` output. Expected JSON structure: {
   * "name": "deployments", "singularName": "deployment", "namespaced": true, "group": "apps",
   * "version": "v1", "kind": "Deployment", "verbs": ["create", "delete", "deletecollection", "get",
   * "list", "patch", "update", "watch"], "shortNames": ["deploy"], "categories": ["all"] }
   *
   * @param json A JSON object representing an API resource
   * @return ApiResourceInfo if the JSON is valid, null otherwise
   */
  @Nullable
  public static ApiResourceInfo fromJson(JsonObject json) {
    if (json == null) {
      return null;
    }

    try {
      String name = json.get("name").getAsString();
      String kind = json.get("kind").getAsString();
      boolean namespaced = json.get("namespaced").getAsBoolean();

      // Construct groupVersion from group and version
      // For core resources, group is empty, so groupVersion is just the version (e.g., "v1")
      String group = json.has("group") ? json.get("group").getAsString() : "";
      String version = json.get("version").getAsString();
      String groupVersion = group.isEmpty() ? version : group + "/" + version;

      return new ApiResourceInfo(name, groupVersion, namespaced, kind);
    } catch (Exception e) {
      // If any required field is missing or invalid, return null
      return null;
    }
  }

  /** Converts this API resource info to a KubernetesKind. */
  public KubernetesKind toKubernetesKind() {
    // Extract the API group from the groupVersion (e.g., "apps" from "apps/v1")
    // For core resources like "v1", this will return an empty string which maps to CORE
    int slashIndex = groupVersion.indexOf('/');
    String groupName = slashIndex > 0 ? groupVersion.substring(0, slashIndex) : "";

    // Empty group name means core API group (v1 resources)
    KubernetesApiGroup apiGroup =
        groupName.isEmpty() ? KubernetesApiGroup.CORE : KubernetesApiGroup.fromString(groupName);

    return KubernetesKind.from(kind, apiGroup);
  }
}
