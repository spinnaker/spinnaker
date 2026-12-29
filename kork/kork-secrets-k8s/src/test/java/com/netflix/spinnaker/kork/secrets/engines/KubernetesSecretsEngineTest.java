/*
 * Copyright 2026 McIntosh.farm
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
package com.netflix.spinnaker.kork.secrets.engines;

import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.spinnaker.kork.secrets.EncryptedSecret;
import com.sun.net.httpserver.HttpServer;
import io.kubernetes.client.ProtoClient;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.apis.CoreV1Api;
import io.kubernetes.client.openapi.models.V1Namespace;
import io.kubernetes.client.openapi.models.V1ObjectMeta;
import io.kubernetes.client.openapi.models.V1Secret;
import io.kubernetes.client.proto.V1;
import io.kubernetes.client.util.ClientBuilder;
import io.kubernetes.client.util.KubeConfig;
import java.io.IOException;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.k3s.K3sContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
public class KubernetesSecretsEngineTest {

  private static final String NAMESPACE = "default";

  private static KubernetesSecretEngine secretEngine;

  @Container
  static final K3sContainer k3s =
      new K3sContainer(DockerImageName.parse("rancher/k3s:v1.35.3-k3s1"));

  static CoreV1Api coreV1Api;

  @BeforeAll
  static void setup() throws Exception {
    ApiClient client =
        ClientBuilder.kubeconfig(
                KubeConfig.loadKubeConfig(new StringReader(k3s.getKubeConfigYaml())))
            .build();
    coreV1Api = new CoreV1Api(client);
    secretEngine = new KubernetesSecretEngine(NAMESPACE, coreV1Api);
  }

  @Test
  void testThatCanGetBasicScret() throws Exception {
    String expectedSecretValue = RandomStringUtils.randomAlphanumeric(16);
    createSecretInNamespace(expectedSecretValue, NAMESPACE, "somesecret", "secret");
    byte[] secretValue =
        secretEngine.decrypt(EncryptedSecret.parse("encrypted:k8s!n:somesecret!k:secret"));
    assertThat(new String(secretValue)).isEqualTo(expectedSecretValue);
  }

  @Test
  void testThatCanGetBasicScretInAnotherNamespace() throws Exception {
    String expectedSecretValue = RandomStringUtils.randomAlphanumeric(16);
    V1Namespace namespace = new V1Namespace();
    namespace.setMetadata(new V1ObjectMeta());
    namespace.getMetadata().setName("otherns");
    coreV1Api.createNamespace(namespace).execute();
    createSecretInNamespace(expectedSecretValue, "otherns", "somesecret", "secret");

    byte[] secretValue =
        secretEngine.decrypt(
            EncryptedSecret.parse("encrypted:k8s!ns:otherns!n:somesecret!k:secret"));
    assertThat(new String(secretValue)).isEqualTo(expectedSecretValue);
  }

  @Test
  void testThatToleratesFieldsUnknownToTheClientModels() throws Exception {
    byte[] body =
        """
        {"apiVersion": "v1", "kind": "Secret", "futureField": {"a": [1]},
         "metadata": {"name": "somesecret", "futureMetadataField": "x"},
         "data": {"secret": "c29tZXZhbHVl"}}
        """
            .getBytes(StandardCharsets.UTF_8);
    HttpServer server =
        HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/api/v1/namespaces/default/secrets/somesecret",
        exchange -> {
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    try {
      ApiClient client =
          new ClientBuilder()
              .setBasePath("http://localhost:" + server.getAddress().getPort())
              .build();
      byte[] secretValue =
          new KubernetesSecretEngine(NAMESPACE, new CoreV1Api(client))
              .decrypt(EncryptedSecret.parse("encrypted:k8s!n:somesecret!k:secret"));
      assertThat(new String(secretValue, StandardCharsets.UTF_8)).isEqualTo("somevalue");
    } finally {
      server.stop(0);
    }
  }

  /**
   * The client's protobuf classes are generated for a different protobuf release than the one
   * Spinnaker resolves. Read an object as protobuf to check that the two work together.
   */
  @Test
  void testThatClientProtobufClassesWorkWithTheResolvedProtobufRuntime() throws Exception {
    ProtoClient.ObjectOrStatus<V1.Namespace> result =
        new ProtoClient(coreV1Api.getApiClient())
            .get(V1.Namespace.newBuilder(), "/api/v1/namespaces/" + NAMESPACE);

    assertThat(result.object.getMetadata().getName()).isEqualTo(NAMESPACE);
    assertThat(V1.Namespace.parseFrom(result.object.toByteArray())).isEqualTo(result.object);
  }

  private static void createSecretInNamespace(
      String expectedSecretValue, String namespace, String secretName, String secretKey)
      throws IOException, ApiException {

    V1Secret secret = new V1Secret();
    secret.setMetadata(new V1ObjectMeta());
    secret.getMetadata().setName(secretName);
    secret.putStringDataItem(secretKey, expectedSecretValue);

    try {
      coreV1Api.createNamespacedSecret(namespace, secret).execute();
    } catch (ApiException e) {
      System.err.println("Status code: " + e.getCode());
      System.err.println("Response body: " + e.getResponseBody());
      e.printStackTrace();
      throw e;
    }
  }
}
