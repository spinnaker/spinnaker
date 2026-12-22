/*
 * Copyright 2026 Spinnaker.io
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

package com.netflix.spinnaker.gate.security.oauth2;

import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Gate-specific settings for authenticating {@code Authorization: Bearer} requests.
 *
 * <p>Gate acts as an OAuth2 resource server. How a JWT is validated (issuer, JWK set, audiences,
 * algorithms) is configured with the standard Spring Boot {@code
 * spring.security.oauth2.resourceserver.jwt.*} properties; this class holds only what Spring Boot
 * has no property for.
 */
@ConfigurationProperties(prefix = "security.oauth2.resource-server")
@Data
public class BearerTokenProperties {

  /** Connection timeout in milliseconds for the user-info endpoint HTTP client. */
  private long connectTimeoutMs = 5000;

  /** Read timeout in milliseconds for the user-info endpoint HTTP client. */
  private long readTimeoutMs = 5000;

  /**
   * Scopes a JWT must have, read from its {@code scp} or {@code scope} claim (a space-separated
   * string or a list). Empty means no scope check.
   */
  private List<String> requiredScopes = new ArrayList<>();

  /**
   * Whether a bearer token that is not a valid JWT for this Gate is still sent to the user-info
   * endpoint. Keep this on while clients still send tokens that only the user-info endpoint accepts
   * (for example opaque tokens or personal access tokens). Turn it off to accept only JWTs issued
   * for this Gate. Without a configured JWT decoder, the user-info endpoint is always used.
   */
  private boolean userInfoFallback = true;
}
