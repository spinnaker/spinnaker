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

import java.util.List;

/**
 * What access a caller may give a token they mint, either for themselves or for a service account.
 *
 * <p>Both lists are {@code null} when any access is allowed. Otherwise neither is {@code null}, and
 * every token must be limited to either one of {@code allowedScopes} or a non-empty subset of
 * {@code allowedPipelines}. An empty list permits nothing of that kind.
 *
 * @param canMint whether a token may be minted at all
 */
public record MintingPolicy(
    boolean canMint, List<String> allowedPipelines, List<String> allowedScopes) {

  public static final MintingPolicy NONE = new MintingPolicy(false, null, null);
  public static final MintingPolicy UNRESTRICTED = new MintingPolicy(true, null, null);

  public static MintingPolicy restrictedTo(
      List<String> allowedPipelines, List<String> allowedScopes) {
    return new MintingPolicy(true, List.copyOf(allowedPipelines), List.copyOf(allowedScopes));
  }

  public boolean isRestricted() {
    return canMint && allowedPipelines != null;
  }
}
