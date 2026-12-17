/*
 * Copyright 2020 Netflix, Inc.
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
package com.netflix.spinnaker.orca.clouddriver.pipeline.job;

import com.netflix.spinnaker.kork.annotations.NonnullByDefault;
import com.netflix.spinnaker.orca.api.pipeline.Task;
import com.netflix.spinnaker.orca.api.pipeline.graph.TaskNode;
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution;
import com.netflix.spinnaker.orca.clouddriver.pipeline.job.model.JobStatus;
import com.netflix.spinnaker.orca.clouddriver.tasks.manifest.DeleteManifestTask;
import com.netflix.spinnaker.orca.clouddriver.tasks.manifest.PromoteManifestKatoOutputsTask;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
@NonnullByDefault
public class KubernetesRunJobStageDecorator implements RunJobStageDecorator {
  private static final Set<String> FINISHED_JOB_STATES = Set.of("Succeeded", "Failed");

  /** Clouddriver names a deployed job "job <name>" (kind, a space, then the name). */
  private static final String JOB_KIND_PREFIX = "job ";

  private final DeleteManifestTask deleteManifestTask;

  public KubernetesRunJobStageDecorator(DeleteManifestTask deleteManifestTask) {
    this.deleteManifestTask = deleteManifestTask;
  }

  @Override
  public boolean supports(String cloudProvider) {
    return "kubernetes".equalsIgnoreCase(cloudProvider);
  }

  @Override
  public void afterRunJobTaskGraph(StageExecution stageExecution, TaskNode.Builder builder) {
    final Map<String, Object> context = stageExecution.getContext();
    boolean manifestBasedRunJob = context.containsKey("source") || context.containsKey("manifest");

    if (manifestBasedRunJob) {
      builder.withTask("promoteOutputs", PromoteManifestKatoOutputsTask.class);
    }
  }

  /**
   * The Kubernetes provider has no destroyJob operation, so the job is deleted with deleteManifest.
   * Cascading deletion removes the job's pods too.
   */
  @Override
  public void modifyDestroyJobContext(
      RunJobStageContext context, Map<String, Object> destroyContext) {
    getDeployedJob(context)
        .ifPresent(
            job -> {
              destroyContext.put("manifestName", job.name);
              destroyContext.put("location", job.namespace);
              destroyContext.put("options", Map.of("cascading", "true"));
            });

    String account = context.getCredentials();
    if (account == null && context.other().get("account") instanceof String contextAccount) {
      account = contextAccount;
    }
    if (account == null) {
      account = context.getJobStatus().getAccount();
    }
    destroyContext.put("account", account);
    destroyContext.put("credentials", account);
  }

  @Override
  public Optional<Task> getDestroyJobTask(RunJobStageContext context, Task defaultTask) {
    JobStatus jobStatus = context.getJobStatus();
    if (jobStatus != null
        && jobStatus.getJobState() != null
        && FINISHED_JOB_STATES.contains(jobStatus.getJobState())) {
      // The stage halted for another reason (e.g. the job failed); keep the finished job and its
      // pods so their logs stay available.
      return Optional.empty();
    }
    if (getDeployedJob(context).isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(deleteManifestTask);
  }

  /**
   * Returns the job from "deploy.jobs", which maps the namespace to the job's full resource name,
   * e.g. {"my-namespace": ["job my-job-abc12"]}. Any other kind is ignored, so cancel never deletes
   * a resource that is not a Job.
   */
  private static Optional<DeployedJob> getDeployedJob(RunJobStageContext context) {
    if (!(context.other().get("deploy.jobs") instanceof Map<?, ?> jobs) || jobs.size() != 1) {
      return Optional.empty();
    }
    Map.Entry<?, ?> entry = jobs.entrySet().iterator().next();
    if (entry.getKey() instanceof String namespace
        && entry.getValue() instanceof List<?> names
        && names.size() == 1
        && names.get(0) instanceof String name
        && isJob(name)) {
      return Optional.of(new DeployedJob(namespace, name));
    }
    return Optional.empty();
  }

  private static boolean isJob(String fullResourceName) {
    return fullResourceName.regionMatches(true, 0, JOB_KIND_PREFIX, 0, JOB_KIND_PREFIX.length())
        && !fullResourceName.substring(JOB_KIND_PREFIX.length()).isBlank();
  }

  private record DeployedJob(String namespace, String name) {}
}
