/*
 * Copyright 2019 Armory, Inc.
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

package com.netflix.spinnaker.rosco.manifests;

import com.netflix.spinnaker.kork.artifacts.model.Artifact;
import com.netflix.spinnaker.rosco.api.BakeStatus;
import com.netflix.spinnaker.rosco.jobs.BakeRecipe;
import com.netflix.spinnaker.rosco.jobs.JobExecutor;
import com.netflix.spinnaker.rosco.jobs.JobRequest;
import com.netflix.spinnaker.rosco.manifests.config.RoscoManifestConfigurationProperties;
import com.netflix.spinnaker.security.AuthenticatedRequest;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public abstract class BakeManifestService<T extends BakeManifestRequest> {
  private final JobExecutor jobExecutor;
  private final MeterRegistry registry;
  private final RoscoManifestConfigurationProperties manifestProperties;

  public BakeManifestService(
      JobExecutor jobExecutor,
      MeterRegistry registry,
      RoscoManifestConfigurationProperties manifestProperties) {
    this.jobExecutor = jobExecutor;
    this.registry = registry;
    this.manifestProperties = manifestProperties;
  }

  public abstract Artifact bake(T bakeManifestRequest) throws IOException;

  public abstract Class<T> requestType();

  public abstract boolean handles(String type);

  /** Short identifier for the renderer (e.g. "helm", "kustomize") used in metrics. */
  public abstract String getType();

  protected String doBake(BakeRecipe recipe) {
    String rendererType = getType();
    long startMs = registry.config().clock().wallTime();
    boolean success = false;
    try {
      var jobRequest =
          new JobRequest(
              recipe.getCommand(),
              new ArrayList<>(),
              UUID.randomUUID().toString(),
              AuthenticatedRequest.getSpinnakerExecutionId().orElse(null),
              false,
              recipe.getEnv() != null ? recipe.getEnv() : Map.of());

      String jobId = jobExecutor.startJob(jobRequest);
      BakeStatus bakeStatus = jobExecutor.updateJob(jobId);
      while (bakeStatus == null || bakeStatus.getState() == BakeStatus.State.RUNNING) {
        try {
          Thread.sleep(manifestProperties.getPollIntervalMs());
        } catch (InterruptedException ie) {
          jobExecutor.cancelJob(jobId);
          Thread.currentThread().interrupt();
        }
        bakeStatus = jobExecutor.updateJob(jobId);
      }
      if (bakeStatus.getResult() != BakeStatus.Result.SUCCESS) {
        throw new IllegalStateException("Bake failed: " + bakeStatus.getLogsContent());
      }
      success = true;
      return bakeStatus.getOutputContent();
    } finally {
      long durationMs = registry.config().clock().wallTime() - startMs;
      registry
          .timer(
              "manifestBakeSubprocess",
              "type",
              rendererType.toLowerCase(),
              "status",
              success ? "success" : "failure")
          .record(durationMs, TimeUnit.MILLISECONDS);
    }
  }
}
