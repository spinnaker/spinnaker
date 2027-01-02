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

package com.netflix.spinnaker.rosco.manifests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.kork.artifacts.model.Artifact;
import com.netflix.spinnaker.rosco.api.BakeStatus;
import com.netflix.spinnaker.rosco.jobs.BakeRecipe;
import com.netflix.spinnaker.rosco.jobs.JobExecutor;
import com.netflix.spinnaker.rosco.jobs.JobRequest;
import com.netflix.spinnaker.rosco.manifests.config.RoscoManifestConfigurationProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BakeManifestServiceTest {

  private static final String JOB_ID = "job-id";

  private final JobExecutor jobExecutor = mock(JobExecutor.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final RoscoManifestConfigurationProperties manifestProperties =
      new RoscoManifestConfigurationProperties();
  private final TestBakeManifestService service = new TestBakeManifestService();
  private final BakeRecipe recipe = new BakeRecipe();

  @BeforeEach
  void init() {
    recipe.setCommand(List.of("helm", "template"));
    when(jobExecutor.startJob(any(JobRequest.class))).thenReturn(JOB_ID);
  }

  @Test
  void pollIntervalDefaultsToOneSecond() {
    assertThat(manifestProperties.getPollIntervalMs()).isEqualTo(1000);
  }

  @Test
  void waitsForTheConfiguredIntervalBetweenPolls() {
    manifestProperties.setPollIntervalMs(10);
    BakeStatus running = status(BakeStatus.State.RUNNING, null);
    BakeStatus completed = status(BakeStatus.State.COMPLETED, BakeStatus.Result.SUCCESS);
    when(jobExecutor.updateJob(JOB_ID)).thenReturn(null, running, running, running, completed);

    long start = System.nanoTime();
    String output = service.doBake(recipe);
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

    assertThat(output).isEqualTo("output");
    // Four polls at the default interval would take four seconds
    assertThat(elapsedMs).isBetween(40L, 2000L);
  }

  @Test
  void recordsSuccessfulSubprocess() {
    BakeStatus completed = status(BakeStatus.State.COMPLETED, BakeStatus.Result.SUCCESS);
    when(jobExecutor.updateJob(JOB_ID)).thenReturn(completed);

    service.doBake(recipe);

    assertThat(subprocessCount("success")).isEqualTo(1);
  }

  @Test
  void recordsFailedSubprocess() {
    BakeStatus failed = status(BakeStatus.State.CANCELED, BakeStatus.Result.FAILURE);
    when(jobExecutor.updateJob(JOB_ID)).thenReturn(failed);

    assertThatThrownBy(() -> service.doBake(recipe))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Bake failed: logs");

    assertThat(subprocessCount("failure")).isEqualTo(1);
  }

  private long subprocessCount(String status) {
    return registry
        .get("manifestBakeSubprocess")
        .tags("type", "test", "status", status)
        .timer()
        .count();
  }

  private static BakeStatus status(BakeStatus.State state, BakeStatus.Result result) {
    BakeStatus status = new BakeStatus();
    status.setId(JOB_ID);
    status.setState(state);
    status.setResult(result);
    status.setOutputContent("output");
    status.setLogsContent("logs");
    return status;
  }

  private class TestBakeManifestService extends BakeManifestService<BakeManifestRequest> {
    TestBakeManifestService() {
      super(jobExecutor, registry, manifestProperties);
    }

    @Override
    public Artifact bake(BakeManifestRequest bakeManifestRequest) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Class<BakeManifestRequest> requestType() {
      return BakeManifestRequest.class;
    }

    @Override
    public boolean handles(String type) {
      return true;
    }

    @Override
    public String getType() {
      return "TEST";
    }
  }
}
