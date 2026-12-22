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
 * What a user may mint as a personal API token.
 *
 * @param canMint whether the user may mint personal tokens at all
 * @param allowedPipelines {@code null} when the user may mint tokens with any access; otherwise
 *     every token they mint must be scoped to a non-empty subset of these pipeline names
 */
public record MintingPolicy(boolean canMint, List<String> allowedPipelines) {

  public static final MintingPolicy NONE = new MintingPolicy(false, null);
  public static final MintingPolicy UNRESTRICTED = new MintingPolicy(true, null);

  public static MintingPolicy restrictedTo(List<String> allowedPipelines) {
    return new MintingPolicy(true, List.copyOf(allowedPipelines));
  }

  public boolean isRestricted() {
    return canMint && allowedPipelines != null;
  }
}
