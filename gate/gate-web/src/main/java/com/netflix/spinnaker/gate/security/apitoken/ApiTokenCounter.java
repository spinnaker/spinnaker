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

import jakarta.servlet.http.HttpServletResponse;

/**
 * Counts one API-token request against a principal's bucket. Kept as a Java type so the token
 * limiter can be compiled before Gate's Groovy rate limiter. {@link RedisApiTokenCounter} is the
 * Redis implementation and delegates to that limiter.
 */
public interface ApiTokenCounter {

  /**
   * Records one request. Throws when the backing store cannot count it, so the caller can allow the
   * request and record an error instead of treating the failure as an allowed request.
   */
  Count increment(String bucket, int rateSeconds, int capacity, boolean learning);

  /** The result of one increment, including the headers Gate already sends for other limits. */
  final class Count {
    private final int capacity;
    private final int remaining;
    private final long reset;
    private final boolean throttled;
    private final boolean firstThrottled;
    private final long retryAfterSeconds;

    public Count(
        int capacity,
        int remaining,
        long reset,
        boolean throttled,
        boolean firstThrottled,
        long retryAfterSeconds) {
      this.capacity = capacity;
      this.remaining = remaining;
      this.reset = reset;
      this.throttled = throttled;
      this.firstThrottled = firstThrottled;
      this.retryAfterSeconds = retryAfterSeconds;
    }

    public boolean throttled() {
      return throttled;
    }

    public boolean firstThrottled() {
      return firstThrottled;
    }

    public long retryAfterSeconds() {
      return retryAfterSeconds;
    }

    public void assignHttpHeaders(HttpServletResponse response, boolean learning) {
      response.setIntHeader("X-RateLimit-Capacity", capacity);
      response.setIntHeader("X-RateLimit-Remaining", remaining);
      response.setDateHeader("X-RateLimit-Reset", reset);
      response.setHeader("X-RateLimit-Learning", Boolean.toString(learning));
    }
  }
}
