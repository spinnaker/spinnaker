/*
 * Copyright 2026 DoorDash, Inc.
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

package com.netflix.spinnaker.gate.security.apitoken;

/**
 * Which halves of the API-token subsystem this Gate turns on: <em>management</em> (minting, listing
 * and revoking tokens via {@code /auth/apiTokens}) and <em>authentication</em> (honouring a token
 * on an incoming request). Only consulted when {@code api-tokens.enabled=true}.
 *
 * <p>Splitting the two lets a UI Gate mint tokens that only a separate API Gate honours. No mode
 * restricts the <em>other</em> ways in to a Gate; disabling basic-auth or SSO on an API Gate is up
 * to the operator (e.g. {@code security.basicform.enabled=false}).
 */
public enum ApiTokenMode {

  /**
   * UI-serving Gate: tokens can be managed here but are never authenticated here — a token-bearing
   * request falls through to the normal session-login chain. Use when a separate {@link #AUTH} Gate
   * is the only place tokens are honoured.
   */
  UI,

  /**
   * API-only Gate: tokens authenticate here, but they cannot be minted or managed here — the {@code
   * /auth/apiTokens} endpoints are not registered. Pair with a {@link #UI} Gate that issues the
   * tokens.
   */
  AUTH,

  /**
   * Both halves: tokens are managed and authenticated on the same Gate. The default, and the right
   * choice for a single-Gate deployment.
   */
  BOTH;

  /**
   * SpEL guard for beans that only make sense on a Gate that authenticates API tokens. Kept as an
   * expression rather than {@code @ConditionalOnProperty} because the condition covers two of the
   * three modes.
   *
   * <p>Bean registration is driven by these strings, not by the methods below, since annotations
   * need compile-time constants. {@code ApiTokenModeTest} pins the two encodings together.
   */
  public static final String AUTHENTICATION_ENABLED_EXPRESSION =
      "!'ui'.equalsIgnoreCase('${api-tokens.mode:both}')";

  /** SpEL counterpart to {@link #AUTHENTICATION_ENABLED_EXPRESSION} for the management half. */
  public static final String MANAGEMENT_ENABLED_EXPRESSION =
      "!'auth'.equalsIgnoreCase('${api-tokens.mode:both}')";

  /** Whether tokens can be minted, listed and revoked on this Gate. */
  public boolean isManagementEnabled() {
    return this != AUTH;
  }
}
