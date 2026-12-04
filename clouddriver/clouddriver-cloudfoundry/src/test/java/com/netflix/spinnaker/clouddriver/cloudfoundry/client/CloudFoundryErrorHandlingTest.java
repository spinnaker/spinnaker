/*
 * Copyright 2026 Harness, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.clouddriver.cloudfoundry.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.netflix.spinnaker.clouddriver.cloudfoundry.client.model.ErrorDescription;
import com.netflix.spinnaker.clouddriver.cloudfoundry.client.model.RouteId;
import com.netflix.spinnaker.clouddriver.cloudfoundry.client.model.v2.CreateServiceBinding;
import com.netflix.spinnaker.clouddriver.cloudfoundry.client.model.v3.Process;
import com.netflix.spinnaker.clouddriver.cloudfoundry.config.CloudFoundryConfigurationProperties;
import com.netflix.spinnaker.clouddriver.cloudfoundry.model.CloudFoundryLoadBalancer;
import com.netflix.spinnaker.clouddriver.cloudfoundry.model.CloudFoundrySpace;
import com.netflix.spinnaker.kork.retrofit.exceptions.SpinnakerHttpException;
import java.util.Optional;
import java.util.concurrent.ForkJoinPool;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import ru.lanwen.wiremock.ext.WiremockResolver;

/**
 * Verifies, against real HTTP responses, how errors returned by the Cloud Foundry API surface from
 * the client. The retrofit clients throw {@link SpinnakerHttpException} for any non-2xx response,
 * and callers depend on the client turning that back into: an empty result for a 404, {@code
 * Unauthorized} for a 401, and a {@link CloudFoundryApiException} carrying the Cloud Foundry error
 * code (e.g. {@code CF-RouteHostTaken}) otherwise.
 */
@ExtendWith({WiremockResolver.class})
class CloudFoundryErrorHandlingTest {
  private static final String SPACE_GUID = "space-guid";
  private static final String ORG_GUID = "org-guid";
  private static final String DOMAIN_GUID = "domain-guid";
  private static final String ROUTE_GUID = "route-guid";

  private static final String V3_ROUTE_HOST_TAKEN =
      "{\"errors\":[{\"code\":10008,\"title\":\"CF-RouteHostTaken\","
          + "\"detail\":\"Route already exists with host 'myhost' for domain 'example.com'.\"}]}";
  private static final String V2_ROUTE_HOST_TAKEN =
      "{\"description\":\"The host is taken: myhost\","
          + "\"error_code\":\"CF-RouteHostTaken\",\"code\":210003}";

  private static final String V2_ALREADY_BOUND =
      "{\"description\":\"The app is already bound to the service instance\","
          + "\"error_code\":\"CF-ServiceBindingAppServiceTaken\",\"code\":90003}";

  private WireMockServer server;

  @BeforeEach
  void stubToken(@WiremockResolver.Wiremock WireMockServer server) {
    this.server = server;
    server.stubFor(
        post(urlPathEqualTo("/oauth/token"))
            .willReturn(jsonResponse(200, "{\"access_token\":\"token\",\"expires_in\":1000000}")));
  }

  @Test
  void successfulResponseIsReturned() {
    stubProcess(200, "{\"guid\":\"p1\",\"type\":\"web\",\"instances\":2}");

    Optional<Process> process = createClient().getProcesses().findProcessById("p1");

    assertThat(process).isPresent();
    assertThat(process.get().getGuid()).isEqualTo("p1");
  }

  @Test
  void notFoundIsAnEmptyResult() {
    stubProcess(
        404,
        "{\"errors\":[{\"code\":10010,\"title\":\"CF-ResourceNotFound\","
            + "\"detail\":\"Process not found\"}]}");

    assertThat(createClient().getProcesses().findProcessById("p1")).isEmpty();
  }

  @Test
  void notFoundWithoutABodyIsAnEmptyResult() {
    stubProcess(404, "");

    assertThat(createClient().getProcesses().findProcessById("p1")).isEmpty();
  }

  @Test
  void unauthorizedIsReported() {
    // Bad credentials: the token request is rejected too, so there is nothing to retry with.
    server.stubFor(post(urlPathEqualTo("/oauth/token")).willReturn(jsonResponse(401, "{}")));
    stubProcess(401, "{\"errors\":[{\"detail\":\"Invalid Auth Token\"}]}");

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () -> createClient().getProcesses().findProcessById("p1"));

    assertThat(thrown.getMessage()).contains("Unauthorized");
    assertThat(thrown.getErrorCode()).isNull();
  }

  @Test
  void v3ErrorKeepsCloudFoundryErrorCodeAndDescription() {
    stubProcess(400, V3_ROUTE_HOST_TAKEN);

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () -> createClient().getProcesses().findProcessById("p1"));

    assertThat(thrown.getErrorCode()).isEqualTo(ErrorDescription.Code.ROUTE_HOST_TAKEN);
    assertThat(thrown.getMessage())
        .startsWith("Cloud Foundry API returned with error(s): Status: 400")
        .contains("Route already exists with host 'myhost'");
    assertThat(thrown.getCause()).isInstanceOf(SpinnakerHttpException.class);
  }

  @Test
  void v2ErrorKeepsCloudFoundryErrorCodeAndDescription() {
    stubProcess(400, V2_ROUTE_HOST_TAKEN);

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () -> createClient().getProcesses().findProcessById("p1"));

    assertThat(thrown.getErrorCode()).isEqualTo(ErrorDescription.Code.ROUTE_HOST_TAKEN);
    assertThat(thrown.getMessage()).contains("Status: 400").contains("The host is taken: myhost");
  }

  @Test
  void unrecognizedErrorCodeStillReportsTheDescription() {
    stubProcess(
        422,
        "{\"errors\":[{\"code\":10008,\"title\":\"CF-UnprocessableEntity\","
            + "\"detail\":\"Something is wrong with the request\"}]}");

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () -> createClient().getProcesses().findProcessById("p1"));

    assertThat(thrown.getErrorCode()).isNull();
    assertThat(thrown.getMessage())
        .contains("Status: 422")
        .contains("Something is wrong with the request");
  }

  @Test
  void forbiddenReportsNotAuthorizedCode() {
    stubProcess(
        403,
        "{\"errors\":[{\"code\":10003,\"title\":\"CF-NotAuthorized\","
            + "\"detail\":\"You are not authorized to perform the requested action\"}]}");

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () -> createClient().getProcesses().findProcessById("p1"));

    assertThat(thrown.getErrorCode()).isEqualTo(ErrorDescription.Code.NOT_AUTHORIZED);
  }

  @Test
  void errorWithANonJsonBodyFallsBackToTheHttpError() {
    stubProcess(400, "<html><body>Bad Request</body></html>");

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () -> createClient().getProcesses().findProcessById("p1"));

    assertThat(thrown.getErrorCode()).isNull();
    assertThat(thrown.getMessage())
        .contains("Status: 400")
        .contains("Method: GET")
        .contains("/v3/processes/p1");
    assertThat(thrown.getCause()).isInstanceOf(SpinnakerHttpException.class);
  }

  @Test
  void errorWithAnEmptyBodyFallsBackToTheHttpError() {
    stubProcess(400, "");

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () -> createClient().getProcesses().findProcessById("p1"));

    assertThat(thrown.getErrorCode()).isNull();
    assertThat(thrown.getMessage()).contains("Status: 400");
  }

  @Test
  void errorWithAJsonBodyThatIsNotACloudFoundryErrorFallsBackToTheHttpError() {
    stubProcess(400, "{\"unexpected\":\"shape\",\"code\":\"not-a-number\"}");

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () -> createClient().getProcesses().findProcessById("p1"));

    assertThat(thrown.getErrorCode()).isNull();
    assertThat(thrown.getMessage()).contains("Status: 400");
  }

  @Test
  void createServiceBindingIgnoresAnAlreadyBoundServiceInstance() {
    server.stubFor(
        post(urlPathEqualTo("/v2/service_bindings"))
            .willReturn(jsonResponse(422, V2_ALREADY_BOUND)));

    createClient()
        .getServiceInstances()
        .createServiceBinding(new CreateServiceBinding("si-guid", "app-guid", "name", null));

    server.verify(1, postRequestedFor(urlPathEqualTo("/v2/service_bindings")));
  }

  @Test
  void createServiceBindingFailsForOtherErrors() {
    server.stubFor(
        post(urlPathEqualTo("/v2/service_bindings"))
            .willReturn(
                jsonResponse(
                    422,
                    "{\"description\":\"Binding is invalid\","
                        + "\"error_code\":\"CF-UnprocessableEntity\",\"code\":10008}")));

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () ->
                createClient()
                    .getServiceInstances()
                    .createServiceBinding(
                        new CreateServiceBinding("si-guid", "app-guid", "name", null)));

    assertThat(thrown.getMessage()).contains("Status: 422").contains("Binding is invalid");
  }

  @Test
  void createRouteReturnsTheNewRoute() {
    stubSpaceAndDomain();
    server.stubFor(post(urlPathEqualTo("/v2/routes")).willReturn(jsonResponse(201, routeJson())));

    CloudFoundryLoadBalancer created =
        createClient().getRoutes().createRoute(routeId(), SPACE_GUID);

    assertThat(created.getId()).isEqualTo(ROUTE_GUID);
    assertThat(created.getHost()).isEqualTo("myhost");
    server.verify(1, postRequestedFor(urlPathEqualTo("/v2/routes")));
  }

  @Test
  void createRouteFindsTheExistingRouteWhenTheHostIsTaken() {
    assertExistingRouteIsFoundAfterCreateFails(V3_ROUTE_HOST_TAKEN);
  }

  @Test
  void createRouteFindsTheExistingRouteWhenTheHostIsTakenReportedInV2Format() {
    assertExistingRouteIsFoundAfterCreateFails(V2_ROUTE_HOST_TAKEN);
  }

  @Test
  void createRouteFindsTheExistingRouteWhenThePathIsTaken() {
    assertExistingRouteIsFoundAfterCreateFails(
        "{\"description\":\"The path is taken\","
            + "\"error_code\":\"CF-RoutePathTaken\",\"code\":210004}");
  }

  @Test
  void createRouteFindsTheExistingRouteWhenThePortIsTaken() {
    assertExistingRouteIsFoundAfterCreateFails(
        "{\"description\":\"The port is taken\","
            + "\"error_code\":\"CF-RoutePortTaken\",\"code\":210005}");
  }

  @Test
  void createRouteFailsWithTheCloudFoundryDescriptionForOtherErrors() {
    stubSpaceAndDomain();
    server.stubFor(
        post(urlPathEqualTo("/v2/routes"))
            .willReturn(
                jsonResponse(
                    422,
                    "{\"description\":\"Host is required for shared-domains\","
                        + "\"error_code\":\"CF-UnprocessableEntity\",\"code\":10008}")));

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () -> createClient().getRoutes().createRoute(routeId(), SPACE_GUID));

    assertThat(thrown.getMessage())
        .contains("Status: 422")
        .contains("Method: POST")
        .contains("/v2/routes")
        .contains("Host is required for shared-domains");
    // Only a taken route is looked up again.
    server.verify(0, getRequestedFor(urlPathEqualTo("/v2/routes")));
  }

  @Test
  void createRouteFailsWhenTheErrorBodyIsNotJson() {
    stubSpaceAndDomain();
    server.stubFor(
        post(urlPathEqualTo("/v2/routes"))
            .willReturn(
                aResponse()
                    .withStatus(400)
                    .withHeader("Content-Type", "text/html")
                    .withBody("<html>Bad Request</html>")));

    CloudFoundryApiException thrown =
        assertThrows(
            CloudFoundryApiException.class,
            () -> createClient().getRoutes().createRoute(routeId(), SPACE_GUID));

    assertThat(thrown.getMessage()).contains("Status: 400").contains("Method: POST");
    server.verify(0, getRequestedFor(urlPathEqualTo("/v2/routes")));
  }

  private void assertExistingRouteIsFoundAfterCreateFails(String createErrorBody) {
    stubSpaceAndDomain();
    server.stubFor(
        post(urlPathEqualTo("/v2/routes")).willReturn(jsonResponse(400, createErrorBody)));
    server.stubFor(
        get(urlPathEqualTo("/v2/routes"))
            .willReturn(
                jsonResponse(
                    200,
                    "{\"total_results\":1,\"total_pages\":1,\"resources\":["
                        + routeJson()
                        + "]}")));

    CloudFoundryLoadBalancer found = createClient().getRoutes().createRoute(routeId(), SPACE_GUID);

    assertThat(found).isNotNull();
    assertThat(found.getId()).isEqualTo(ROUTE_GUID);
    assertThat(found.getHost()).isEqualTo("myhost");
    CloudFoundrySpace space = found.getSpace();
    assertThat(space.getId()).isEqualTo(SPACE_GUID);
    server.verify(1, postRequestedFor(urlPathEqualTo("/v2/routes")));
    server.verify(1, getRequestedFor(urlPathEqualTo("/v2/routes")));
  }

  private void stubSpaceAndDomain() {
    server.stubFor(
        get(urlEqualTo("/v3/spaces/" + SPACE_GUID))
            .willReturn(
                jsonResponse(
                    200,
                    "{\"guid\":\""
                        + SPACE_GUID
                        + "\",\"name\":\"space\",\"relationships\":{\"organization\":"
                        + "{\"data\":{\"guid\":\""
                        + ORG_GUID
                        + "\"}}}}")));
    server.stubFor(
        get(urlEqualTo("/v3/organizations/" + ORG_GUID))
            .willReturn(jsonResponse(200, "{\"guid\":\"" + ORG_GUID + "\",\"name\":\"org\"}")));
    server.stubFor(
        get(urlEqualTo("/v2/shared_domains/" + DOMAIN_GUID))
            .willReturn(
                jsonResponse(
                    200,
                    "{\"metadata\":{\"guid\":\""
                        + DOMAIN_GUID
                        + "\"},\"entity\":{\"name\":\"example.com\"}}")));
    server.stubFor(
        get(urlPathEqualTo("/v2/routes/" + ROUTE_GUID + "/route_mappings"))
            .willReturn(
                jsonResponse(200, "{\"total_results\":0,\"total_pages\":1,\"resources\":[]}")));
  }

  private static String routeJson() {
    return "{\"metadata\":{\"guid\":\""
        + ROUTE_GUID
        + "\"},\"entity\":{\"host\":\"myhost\",\"path\":\"\",\"port\":null,"
        + "\"space_guid\":\""
        + SPACE_GUID
        + "\",\"domain_guid\":\""
        + DOMAIN_GUID
        + "\"}}";
  }

  private static RouteId routeId() {
    return new RouteId("myhost", "", null, DOMAIN_GUID);
  }

  private void stubProcess(int status, String body) {
    server.stubFor(get(urlPathEqualTo("/v3/processes/p1")).willReturn(jsonResponse(status, body)));
  }

  private static ResponseDefinitionBuilder jsonResponse(int status, String body) {
    return aResponse()
        .withStatus(status)
        .withHeader("Content-Type", "application/json")
        .withBody(body);
  }

  private HttpCloudFoundryClient createClient() {
    return new HttpCloudFoundryClient(
        "account",
        "appsManUri",
        "metricsUri",
        "localhost:" + server.port() + "/",
        "user",
        "password",
        false,
        true,
        false,
        500,
        ForkJoinPool.commonPool(),
        new OkHttpClient.Builder(),
        new CloudFoundryConfigurationProperties.ClientConfig(),
        new CloudFoundryConfigurationProperties.LocalCacheConfig());
  }
}
