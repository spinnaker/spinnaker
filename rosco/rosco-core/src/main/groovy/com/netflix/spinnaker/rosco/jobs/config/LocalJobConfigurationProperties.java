/*
 * Copyright 2026 DoorDash, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License")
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

package com.netflix.spinnaker.rosco.jobs.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("rosco.jobs.local")
@Data
public class LocalJobConfigurationProperties {
  /** Number of threads for the job executor scheduler. null = available processors (default). */
  private Integer numThreads;

  /** Minutes before a job is killed by the watchdog. */
  private long timeoutMinutes = 10;

  /** Milliseconds to sleep after starting a subprocess to let it spin up. */
  private long startupSleepMs = 500;
}
