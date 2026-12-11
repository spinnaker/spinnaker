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
 */

package com.netflix.spinnaker.clouddriver.kubernetes.description;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesApiGroup;
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesKind;
import org.junit.jupiter.api.Test;

final class ApiResourceInfoTest {

  @Test
  void parsesValidJsonForAppsResource() {
    String json =
        "{"
            + "\"name\": \"deployments\","
            + "\"singularName\": \"deployment\","
            + "\"namespaced\": true,"
            + "\"group\": \"apps\","
            + "\"version\": \"v1\","
            + "\"kind\": \"Deployment\","
            + "\"verbs\": [\"create\", \"delete\", \"get\", \"list\", \"patch\", \"update\"],"
            + "\"shortNames\": [\"deploy\"]"
            + "}";
    JsonObject jsonObj = JsonParser.parseString(json).getAsJsonObject();
    ApiResourceInfo info = ApiResourceInfo.fromJson(jsonObj);

    assertThat(info).isNotNull();
    assertThat(info.getName()).isEqualTo("deployments");
    assertThat(info.getGroupVersion()).isEqualTo("apps/v1");
    assertThat(info.isNamespaced()).isTrue();
    assertThat(info.getKind()).isEqualTo("Deployment");
  }

  @Test
  void parsesJsonForCoreResource() {
    String json =
        "{"
            + "\"name\": \"pods\","
            + "\"singularName\": \"pod\","
            + "\"namespaced\": true,"
            + "\"version\": \"v1\","
            + "\"kind\": \"Pod\","
            + "\"verbs\": [\"create\", \"delete\", \"get\", \"list\", \"patch\", \"update\"],"
            + "\"shortNames\": [\"po\"]"
            + "}";
    JsonObject jsonObj = JsonParser.parseString(json).getAsJsonObject();
    ApiResourceInfo info = ApiResourceInfo.fromJson(jsonObj);

    assertThat(info).isNotNull();
    assertThat(info.getName()).isEqualTo("pods");
    assertThat(info.getGroupVersion()).isEqualTo("v1"); // No group for core resources
    assertThat(info.isNamespaced()).isTrue();
    assertThat(info.getKind()).isEqualTo("Pod");
  }

  @Test
  void parsesJsonForClusterScopedResource() {
    String json =
        "{"
            + "\"name\": \"namespaces\","
            + "\"singularName\": \"namespace\","
            + "\"namespaced\": false,"
            + "\"version\": \"v1\","
            + "\"kind\": \"Namespace\","
            + "\"verbs\": [\"create\", \"delete\", \"get\", \"list\", \"patch\", \"update\"],"
            + "\"shortNames\": [\"ns\"]"
            + "}";
    JsonObject jsonObj = JsonParser.parseString(json).getAsJsonObject();
    ApiResourceInfo info = ApiResourceInfo.fromJson(jsonObj);

    assertThat(info).isNotNull();
    assertThat(info.getName()).isEqualTo("namespaces");
    assertThat(info.getGroupVersion()).isEqualTo("v1");
    assertThat(info.isNamespaced()).isFalse();
    assertThat(info.getKind()).isEqualTo("Namespace");
  }

  @Test
  void parsesJsonForCustomResource() {
    String json =
        "{"
            + "\"name\": \"crontabs\","
            + "\"singularName\": \"crontab\","
            + "\"namespaced\": true,"
            + "\"group\": \"stable.example.com\","
            + "\"version\": \"v1\","
            + "\"kind\": \"CronTab\","
            + "\"verbs\": [\"create\", \"delete\", \"get\", \"list\", \"patch\", \"update\"]"
            + "}";
    JsonObject jsonObj = JsonParser.parseString(json).getAsJsonObject();
    ApiResourceInfo info = ApiResourceInfo.fromJson(jsonObj);

    assertThat(info).isNotNull();
    assertThat(info.getName()).isEqualTo("crontabs");
    assertThat(info.getGroupVersion()).isEqualTo("stable.example.com/v1");
    assertThat(info.isNamespaced()).isTrue();
    assertThat(info.getKind()).isEqualTo("CronTab");
  }

  @Test
  void returnsNullForInvalidJson() {
    JsonObject json = new JsonObject();
    json.addProperty("invalid", "data");
    ApiResourceInfo info = ApiResourceInfo.fromJson(json);

    assertThat(info).isNull();
  }

  @Test
  void returnsNullForNullJson() {
    ApiResourceInfo info = ApiResourceInfo.fromJson(null);

    assertThat(info).isNull();
  }

  @Test
  void convertsToKubernetesKindForCoreResource() {
    String json =
        "{"
            + "\"name\": \"pods\","
            + "\"namespaced\": true,"
            + "\"version\": \"v1\","
            + "\"kind\": \"Pod\""
            + "}";
    JsonObject jsonObj = JsonParser.parseString(json).getAsJsonObject();
    ApiResourceInfo info = ApiResourceInfo.fromJson(jsonObj);
    KubernetesKind kind = info.toKubernetesKind();

    assertThat(kind).isNotNull();
    assertThat(kind.toString()).isEqualTo("pod"); // lowercase from aliasMap
    assertThat(kind.getApiGroup()).isEqualTo(KubernetesApiGroup.CORE); // CORE for v1
  }

  @Test
  void convertsToKubernetesKindForAppsResource() {
    String json =
        "{"
            + "\"name\": \"deployments\","
            + "\"namespaced\": true,"
            + "\"group\": \"apps\","
            + "\"version\": \"v1\","
            + "\"kind\": \"Deployment\""
            + "}";
    JsonObject jsonObj = JsonParser.parseString(json).getAsJsonObject();
    ApiResourceInfo info = ApiResourceInfo.fromJson(jsonObj);
    KubernetesKind kind = info.toKubernetesKind();

    assertThat(kind).isNotNull();
    assertThat(kind.toString()).isEqualTo("deployment"); // lowercase from aliasMap
    assertThat(kind.getApiGroup().toString()).isEqualTo("apps");
  }

  @Test
  void convertsToKubernetesKindForCustomResource() {
    String json =
        "{"
            + "\"name\": \"crontabs\","
            + "\"namespaced\": true,"
            + "\"group\": \"stable.example.com\","
            + "\"version\": \"v1\","
            + "\"kind\": \"CronTab\""
            + "}";
    JsonObject jsonObj = JsonParser.parseString(json).getAsJsonObject();
    ApiResourceInfo info = ApiResourceInfo.fromJson(jsonObj);
    KubernetesKind kind = info.toKubernetesKind();

    assertThat(kind).isNotNull();
    assertThat(kind.toString()).isEqualTo("CronTab.stable.example.com");
    assertThat(kind.getApiGroup().toString()).isEqualTo("stable.example.com");
  }
}
