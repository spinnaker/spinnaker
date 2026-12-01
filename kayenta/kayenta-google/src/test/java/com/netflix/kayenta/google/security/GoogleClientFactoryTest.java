/*
 * Copyright 2026 spinnaker.io
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.kayenta.google.security;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.api.client.http.ByteArrayContent;
import com.google.api.client.http.HttpResponseException;
import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.http.LowLevelHttpResponse;
import com.google.api.client.json.jackson2.JacksonFactory;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpRequest;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import com.google.api.services.storage.Storage;
import com.google.api.services.storage.model.StorageObject;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GoogleClientFactoryTest {

  private final Deque<MockLowLevelHttpResponse> responses = new ArrayDeque<>();
  private final List<String> sentAuthHeaders = new ArrayList<>();

  private final MockHttpTransport transport =
      new MockHttpTransport() {
        @Override
        public LowLevelHttpRequest buildRequest(String method, String url) {
          return new MockLowLevelHttpRequest(url) {
            @Override
            public LowLevelHttpResponse execute() {
              sentAuthHeaders.add(getFirstHeaderValue("Authorization"));
              return responses.remove();
            }
          };
        }
      };

  @ParameterizedTest
  @ValueSource(ints = {429, 503})
  void retriesTransientErrorsOnUploadInitiation(int status) throws IOException {
    insert(GoogleCredentials.create(new AccessToken("token", null)), status(status));

    // failed initiation, retried initiation, upload
    assertThat(sentAuthHeaders).hasSize(3);
  }

  @Test
  void doesNotRetryClientErrors() {
    assertThatThrownBy(
            () -> insert(GoogleCredentials.create(new AccessToken("token", null)), status(403)))
        .isInstanceOf(HttpResponseException.class);
    assertThat(sentAuthHeaders).hasSize(1);
  }

  @Test
  void refreshesTokenOnUnauthorizedAndKeepsRetrying() throws IOException {
    GoogleCredentials credentials =
        new GoogleCredentials(new AccessToken("expired", null), null) {
          @Override
          public AccessToken refreshAccessToken() {
            return new AccessToken("refreshed", null);
          }
        };

    insert(credentials, status(401), status(503));

    // 401, initiation retried with the refreshed token gets a 503, retried again, upload
    assertThat(sentAuthHeaders)
        .containsExactly(
            "Bearer expired", "Bearer refreshed", "Bearer refreshed", "Bearer refreshed");
  }

  private void insert(GoogleCredentials credentials, MockLowLevelHttpResponse... failures)
      throws IOException {
    responses.addAll(List.of(failures));
    responses.add(status(200).addHeader("Location", "https://storage.googleapis.com/upload/1"));
    responses.add(status(200).setContentType("application/json").setContent("{}"));

    new Storage.Builder(
            transport,
            JacksonFactory.getDefaultInstance(),
            GoogleClientFactory.setHttpTimeout(credentials, true))
        .build()
        .objects()
        .insert(
            "bucket",
            new StorageObject().setName("object"),
            new ByteArrayContent("application/json", "{}".getBytes(UTF_8)))
        .execute();
  }

  private static MockLowLevelHttpResponse status(int code) {
    return new MockLowLevelHttpResponse().setStatusCode(code);
  }
}
