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

package com.netflix.spinnaker.gate.security.apitoken;

import com.netflix.spinnaker.gate.Main;
import com.netflix.spinnaker.gate.security.oauth.config.OAuth2TestConfiguration;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

@AutoConfigureTestRestTemplate
@SpringBootTest(
    classes = {Main.class, AbstractApiTokenWithLoginFlowTest.TestConfiguration.class},
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(
    properties = {
      "spring.config.location=classpath:gate-test.yml",
      "api-tokens.enabled=true",
      "spring.security.oauth2.client.registration.github.client-id=client-id",
      "spring.security.oauth2.client.registration.github.client-secret=client-secret",
      "spring.security.oauth2.client.registration.github.scope=user,email",
      "spring.security.oauth2.client.registration.userInfoMapping.email=email",
      "spring.security.oauth2.client.registration.userInfoMapping.username=preferred_username",
    })
@Import(OAuth2TestConfiguration.class)
class OAuth2WithApiTokenIntegrationTest extends AbstractApiTokenWithLoginFlowTest {}
