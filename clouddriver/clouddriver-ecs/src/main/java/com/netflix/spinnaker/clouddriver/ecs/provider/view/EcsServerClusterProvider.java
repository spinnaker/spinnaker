/*
 * Copyright 2017 Lookout, Inc.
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

package com.netflix.spinnaker.clouddriver.ecs.provider.view;

import com.google.common.collect.Sets;
import com.netflix.spinnaker.clouddriver.aws.security.AmazonCredentials;
import com.netflix.spinnaker.clouddriver.ecs.EcsCloudProvider;
import com.netflix.spinnaker.clouddriver.ecs.cache.Keys;
import com.netflix.spinnaker.clouddriver.ecs.cache.client.EcsCloudWatchAlarmCacheClient;
import com.netflix.spinnaker.clouddriver.ecs.cache.client.EcsLoadbalancerCacheClient;
import com.netflix.spinnaker.clouddriver.ecs.cache.client.ScalableTargetCacheClient;
import com.netflix.spinnaker.clouddriver.ecs.cache.client.ServiceCacheClient;
import com.netflix.spinnaker.clouddriver.ecs.cache.client.TaskCacheClient;
import com.netflix.spinnaker.clouddriver.ecs.cache.client.TaskDefinitionCacheClient;
import com.netflix.spinnaker.clouddriver.ecs.cache.model.EcsMetricAlarm;
import com.netflix.spinnaker.clouddriver.ecs.cache.model.Service;
import com.netflix.spinnaker.clouddriver.ecs.cache.model.Task;
import com.netflix.spinnaker.clouddriver.ecs.model.EcsServerCluster;
import com.netflix.spinnaker.clouddriver.ecs.model.EcsServerGroup;
import com.netflix.spinnaker.clouddriver.ecs.model.EcsTask;
import com.netflix.spinnaker.clouddriver.ecs.model.EcsTaskDefinitionRevision;
import com.netflix.spinnaker.clouddriver.ecs.model.TaskDefinition;
import com.netflix.spinnaker.clouddriver.ecs.names.EcsResource;
import com.netflix.spinnaker.clouddriver.ecs.names.EcsTagNamer;
import com.netflix.spinnaker.clouddriver.ecs.security.NetflixECSCredentials;
import com.netflix.spinnaker.clouddriver.ecs.services.ContainerInformationService;
import com.netflix.spinnaker.clouddriver.ecs.services.EcsTaskDefinitionRevisionService;
import com.netflix.spinnaker.clouddriver.ecs.services.SubnetSelector;
import com.netflix.spinnaker.clouddriver.model.ClusterProvider;
import com.netflix.spinnaker.clouddriver.model.Instance;
import com.netflix.spinnaker.clouddriver.model.LoadBalancer;
import com.netflix.spinnaker.clouddriver.model.ServerGroup;
import com.netflix.spinnaker.clouddriver.names.NamerRegistry;
import com.netflix.spinnaker.credentials.CredentialsRepository;
import com.netflix.spinnaker.moniker.Moniker;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ecs.model.ContainerDefinition;
import software.amazon.awssdk.services.ecs.model.NetworkInterface;

@Component
public class EcsServerClusterProvider implements ClusterProvider<EcsServerCluster> {

  private final TaskCacheClient taskCacheClient;
  private final ServiceCacheClient serviceCacheClient;
  private final ScalableTargetCacheClient scalableTargetCacheClient;
  private final TaskDefinitionCacheClient taskDefinitionCacheClient;
  private final EcsLoadbalancerCacheClient ecsLoadbalancerCacheClient;
  private final EcsCloudWatchAlarmCacheClient ecsCloudWatchAlarmCacheClient;
  private final CredentialsRepository<NetflixECSCredentials> credentialsRepository;
  private final ContainerInformationService containerInformationService;
  private final SubnetSelector subnetSelector;
  private final EcsTaskDefinitionRevisionService ecsTaskDefinitionRevisionService;

  private final Logger log = LoggerFactory.getLogger(getClass());

  @Autowired
  public EcsServerClusterProvider(
      CredentialsRepository<NetflixECSCredentials> credentialsRepository,
      ContainerInformationService containerInformationService,
      SubnetSelector subnetSelector,
      TaskCacheClient taskCacheClient,
      ServiceCacheClient serviceCacheClient,
      ScalableTargetCacheClient scalableTargetCacheClient,
      EcsLoadbalancerCacheClient ecsLoadbalancerCacheClient,
      TaskDefinitionCacheClient taskDefinitionCacheClient,
      EcsCloudWatchAlarmCacheClient ecsCloudWatchAlarmCacheClient,
      EcsTaskDefinitionRevisionService ecsTaskDefinitionRevisionService) {
    this.credentialsRepository = credentialsRepository;
    this.containerInformationService = containerInformationService;
    this.subnetSelector = subnetSelector;
    this.taskCacheClient = taskCacheClient;
    this.serviceCacheClient = serviceCacheClient;
    this.scalableTargetCacheClient = scalableTargetCacheClient;
    this.taskDefinitionCacheClient = taskDefinitionCacheClient;
    this.ecsLoadbalancerCacheClient = ecsLoadbalancerCacheClient;
    this.ecsCloudWatchAlarmCacheClient = ecsCloudWatchAlarmCacheClient;
    this.ecsTaskDefinitionRevisionService = ecsTaskDefinitionRevisionService;
  }

  private Map<String, Set<EcsServerCluster>> findClusters(
      Map<String, Set<EcsServerCluster>> clusterMap, AmazonCredentials credentials) {
    return findClusters(clusterMap, credentials, null, true, null);
  }

  private Map<String, Set<EcsServerCluster>> findClusters(
      Map<String, Set<EcsServerCluster>> clusterMap,
      AmazonCredentials credentials,
      String application,
      boolean includeDetails,
      Collection<Service> indexedServices) {
    return findClusters(
        clusterMap,
        credentials,
        null,
        application,
        serviceNamePatterns(credentials, application),
        includeDetails,
        indexedServices);
  }

  /**
   * The services of an application across all accounts and regions, read once through the cache's
   * application index. Without this every ECS account and region would be probed separately for the
   * application, which on a large installation is one query per account/region even when the
   * application does not exist there at all.
   *
   * @return null when the index is not enabled, so callers scan by service name instead. An empty
   *     result is trusted: it means the application has no services.
   */
  private Collection<Service> lookupByApplication(String application) {
    if (application == null || !serviceCacheClient.canFindByApplication()) {
      return null;
    }
    return serviceCacheClient.findByApplication(application);
  }

  /**
   * @param region when non-null, only this region is searched
   * @param serviceNamePatterns glob patterns for the service names to load; keeps the cache read
   *     scoped to the services that are actually wanted instead of every service in the account
   * @param indexedServices the application's services from {@link #lookupByApplication}, or null to
   *     scan by {@code serviceNamePatterns}
   */
  private Map<String, Set<EcsServerCluster>> findClusters(
      Map<String, Set<EcsServerCluster>> clusterMap,
      AmazonCredentials credentials,
      String region,
      String application,
      Collection<String> serviceNamePatterns,
      boolean includeDetails,
      Collection<Service> indexedServices) {
    for (AmazonCredentials.AWSRegion awsRegion : credentials.getRegions()) {
      if (region != null && !region.equals(awsRegion.getName())) {
        continue;
      }
      clusterMap =
          findClustersForRegion(
              clusterMap,
              credentials,
              awsRegion,
              application,
              serviceNamePatterns,
              includeDetails,
              indexedServices);
    }

    return clusterMap;
  }

  /**
   * Service names are the application name optionally followed by {@code -stack-detail-vNNN}, so
   * {@code app} and {@code app-*} cover every service of the application without also pulling in
   * unrelated applications that merely share a prefix (e.g. {@code app2}).
   *
   * <p>That only holds when the moniker is derived from the service name. With the tag naming
   * strategy the application comes from the service's tags and may bear no relation to its name,
   * and the cache key is the bare service name, so nothing can be scoped by name: fall back to
   * every service in the account/region and let the cached moniker filter.
   */
  private List<String> serviceNamePatterns(AmazonCredentials credentials, String application) {
    if (application == null || monikerFromTags(credentials)) {
      return List.of("*");
    }
    return List.of(application, application + "-*");
  }

  private boolean monikerFromTags(AmazonCredentials credentials) {
    return NamerRegistry.lookup()
            .withProvider(EcsCloudProvider.ID)
            .withAccount(credentials.getName())
            .withResource(EcsResource.class)
        instanceof EcsTagNamer;
  }

  private Map<String, Set<EcsServerCluster>> findClustersForRegion(
      Map<String, Set<EcsServerCluster>> clusterMap,
      AmazonCredentials credentials,
      AmazonCredentials.AWSRegion awsRegion,
      String application,
      Collection<String> serviceNamePatterns,
<<<<<<< HEAD
      boolean includeDetails) {

    Set<String> ecsServices = new HashSet<>();
    for (String pattern : serviceNamePatterns) {
      ecsServices.addAll(
          serviceCacheClient.filterIdentifiers(
              Keys.getServiceKey(credentials.getName(), awsRegion.getName(), pattern)));
=======
      boolean includeDetails,
      Collection<Service> indexedServices) {

    Collection<Service> services;
    if (indexedServices != null) {
      services =
          indexedServices.stream()
              .filter(
                  service ->
                      credentials.getName().equals(service.getAccount())
                          && awsRegion.getName().equals(service.getRegion()))
              .collect(Collectors.toList());
    } else {
      Set<String> ecsServices = new HashSet<>();
      for (String pattern : serviceNamePatterns) {
        ecsServices.addAll(
            serviceCacheClient.filterIdentifiers(
                Keys.getServiceKey(credentials.getName(), awsRegion.getName(), pattern)));
      }
      if (ecsServices.isEmpty()) {
        return clusterMap;
      }
      services = serviceCacheClient.getAll(ecsServices);
>>>>>>> 40fb800 (fix(ecs): look an application's services up once per request, not per account/region (#8382))
    }
    if (ecsServices.isEmpty()) {
      return clusterMap;
    }

    Collection<Service> services = serviceCacheClient.getAll(ecsServices);
    if (services.isEmpty()) {
      return clusterMap;
    }

    // Tasks are keyed by task id only (not by service), so they cannot be glob-scoped to the
    // services above. They are loaded once per region, and only when there are services to attach
    // them to.
    // TODO: relate tasks to their service in TaskCachingAgent so this can be an identifier lookup.
    Collection<Task> allTasks = taskCacheClient.getAll(credentials.getName(), awsRegion.getName());

    // Load balancers are per account/region, not per service.
    Set<LoadBalancer> loadBalancers =
        new HashSet<>(ecsLoadbalancerCacheClient.find(credentials.getName(), awsRegion.getName()));

    for (Service service : services) {
      final Moniker moniker = service.getMoniker();
      String applicationName = moniker.getApp();
      String serviceName = service.getServiceName();

      if (application != null && !applicationName.equals(application)) {
        continue;
      }

      String taskDefinitionKey =
          Keys.getTaskDefinitionKey(
              credentials.getName(), awsRegion.getName(), service.getTaskDefinition());
      software.amazon.awssdk.services.ecs.model.TaskDefinition taskDefinition =
          taskDefinitionCacheClient.get(taskDefinitionKey);
      if (taskDefinition == null) {
        continue;
      }

      // Per-service, not per-task: the service and its task definition are already in hand, so the
      // tasks must not look them up again.
      boolean hasHealthCheck =
          containerInformationService.taskDefinitionHasHealthCheck(taskDefinition);
      Set<Instance> instances =
          allTasks.stream()
              .filter(task -> task.getGroup().equals("service:" + serviceName))
              .map(
                  task ->
                      convertToEcsTask(
                          credentials.getName(),
                          awsRegion.getName(),
                          service,
                          hasHealthCheck,
                          task))
              .collect(Collectors.toSet());

      EcsServerGroup ecsServerGroup =
          buildEcsServerGroup(
              credentials.getName(),
              awsRegion.getName(),
              serviceName,
              moniker,
              service.getDesiredCount(),
              instances,
              service.getCreatedAt(),
              service.getClusterName(),
              taskDefinition,
              service.getSubnets(),
              service.getSecurityGroups(),
              service,
              includeDetails);

      if (ecsServerGroup == null) {
        continue;
      }

      if (clusterMap.containsKey(applicationName)) {
        String ecsServerClusterName = moniker.getCluster();
        boolean found = false;

        for (EcsServerCluster cluster : clusterMap.get(applicationName)) {
          if (StringUtils.equals(cluster.getName(), ecsServerClusterName)
              && StringUtils.equals(cluster.getAccountName(), credentials.getName())) {
            cluster.getServerGroups().add(ecsServerGroup);
            found = true;
            break;
          }
        }

        if (!found) {
          EcsServerCluster spinnakerCluster =
              buildSpinnakerServerCluster(credentials, loadBalancers, ecsServerGroup);
          clusterMap.get(applicationName).add(spinnakerCluster);
        }
      } else {
        EcsServerCluster spinnakerCluster =
            buildSpinnakerServerCluster(credentials, loadBalancers, ecsServerGroup);
        clusterMap.put(applicationName, Sets.newHashSet(spinnakerCluster));
      }
    }

    return clusterMap;
  }

  private EcsTask convertToEcsTask(
      String account, String region, Service service, boolean hasHealthCheck, Task task) {
    String taskId = task.getTaskId();
    Long launchTime = task.getStartedAt();

    String address = containerInformationService.getTaskPrivateAddress(account, region, task);
    List<Map<String, Object>> healthStatus =
        containerInformationService.getHealthStatus(
            taskId, task, service, hasHealthCheck, account, region);
    String availabilityZone = containerInformationService.getTaskZone(account, region, task);

    NetworkInterface networkInterface =
        !task.getContainers().isEmpty()
                && !task.getContainers().get(0).networkInterfaces().isEmpty()
            ? task.getContainers().get(0).networkInterfaces().get(0)
            : null;

    return new EcsTask(
        taskId,
        launchTime,
        task.getLastStatus(),
        task.getDesiredStatus(),
        task.getHealthStatus(),
        availabilityZone,
        healthStatus,
        address,
        networkInterface,
        hasHealthCheck);
  }

  private TaskDefinition buildTaskDefinition(
      software.amazon.awssdk.services.ecs.model.TaskDefinition taskDefinition) {
    String roleArn = taskDefinition.taskRoleArn();
    String iamRole = roleArn != null ? StringUtils.substringAfterLast(roleArn, "/") : "None";
    ContainerDefinition containerDefinition = taskDefinition.containerDefinitions().get(0);

    int cpu = 0;
    if (containerDefinition.cpu() != null) {
      cpu = containerDefinition.cpu();
    } else if (taskDefinition.cpu() != null) {
      cpu = Integer.parseInt(taskDefinition.cpu());
    }

    int memoryReservation = 0;
    if (containerDefinition.memoryReservation() != null) {
      memoryReservation = containerDefinition.memoryReservation();
    }

    int memoryLimit = 0;
    if (containerDefinition.memory() != null) {
      memoryLimit = containerDefinition.memory();
    } else if (taskDefinition.memory() != null) {
      memoryLimit = Integer.parseInt(taskDefinition.memory());
    }

    return new TaskDefinition()
        .setContainerImage(containerDefinition.image())
        .setContainerPort(
            containerDefinition.portMappings().isEmpty()
                ? 0
                : containerDefinition.portMappings().get(0).containerPort())
        .setCpuUnits(cpu)
        .setMemoryReservation(memoryReservation)
        .setMemoryLimit(memoryLimit)
        .setIamRole(iamRole)
        .setTaskName(StringUtils.substringAfterLast(taskDefinition.taskDefinitionArn(), "/"))
        .setEnvironmentVariables(containerDefinition.environment());
  }

  /**
   * Extracts the task-definition revision from a task-definition ARN. ECS ARNs end with {@code
   * family:revision} (e.g. {@code arn:aws:ecs:...:task-definition/my-family:42}), so the revision
   * is the integer after the final colon. Returns null if the ARN is null or not in that form.
   */
  private Integer parseTaskDefinitionRevision(String taskDefinitionArn) {
    if (taskDefinitionArn == null) {
      return null;
    }
    String revision = StringUtils.substringAfterLast(taskDefinitionArn, ":");
    if (StringUtils.isNumeric(revision)) {
      return Integer.valueOf(revision);
    }
    return null;
  }

  private ServerGroup.Capacity buildServerGroupCapacity(int desiredCount, ScalableTarget target) {
    ServerGroup.Capacity capacity = new ServerGroup.Capacity();
    capacity.setDesired(desiredCount);
    if (target != null) {
      capacity.setMin(target.minCapacity());
      capacity.setMax(target.maxCapacity());
    } else {
      // TODO: Min/Max should be based on (desired count * min/max precent).
      capacity.setMin(desiredCount);
      capacity.setMax(desiredCount);
    }
    return capacity;
  }

  private EcsServerCluster buildSpinnakerServerCluster(
      AmazonCredentials credentials,
      Set<LoadBalancer> loadBalancers,
      EcsServerGroup ecsServerGroup) {
    return new EcsServerCluster()
        .setAccountName(credentials.getName())
        .setName(ecsServerGroup.getMoniker().getCluster())
        .setLoadBalancers(loadBalancers)
        .setServerGroups(Sets.newHashSet(ecsServerGroup));
  }

  private EcsServerGroup buildEcsServerGroup(
      String account,
      String region,
      String serviceName,
      Moniker moniker,
      int desiredCount,
      Set<Instance> instances,
      long creationTime,
      String ecsClusterName,
      software.amazon.awssdk.services.ecs.model.TaskDefinition taskDefinition,
      List<String> eniSubnets,
      List<String> eniSecurityGroups,
      Service service,
      boolean includeDetails) {
    ServerGroup.InstanceCounts instanceCounts = buildInstanceCount(instances);
    String scalableTargetId = "service/" + ecsClusterName + "/" + serviceName;
    String scalableTargetKey = Keys.getScalableTargetKey(account, region, scalableTargetId);
    ScalableTarget scalableTarget = scalableTargetCacheClient.get(scalableTargetKey);
    if (scalableTarget == null) {
      return null;
    }

    ServerGroup.Capacity capacity = buildServerGroupCapacity(desiredCount, scalableTarget);

    String vpcId = "None";
    Set<String> securityGroups = new HashSet<>();

    if (!instances.isEmpty()) {
      if (eniSubnets != null
          && !eniSubnets.isEmpty()
          && eniSecurityGroups != null
          && !eniSecurityGroups.isEmpty()) {
        securityGroups = eniSecurityGroups.stream().collect(Collectors.toSet());

        Collection<String> vpcIds = subnetSelector.getSubnetVpcIds(account, region, eniSubnets);

        if (!vpcIds.isEmpty()) {
          if (vpcIds.size() > 1) {
            throw new IllegalArgumentException("Services with multiple VPCs are not supported");
          }

          vpcId = vpcIds.iterator().next();
        }
      } else {
        for (Instance instance : instances) {
          String taskId = instance.getName();
          String taskKey = Keys.getTaskKey(account, region, taskId);
          Task task = taskCacheClient.get(taskKey);

          if (task != null) {
            software.amazon.awssdk.services.ec2.model.Instance ec2Instance =
                containerInformationService.getEc2Instance(account, region, task);
            if (ec2Instance != null) {
              if (ec2Instance.vpcId() != null && !ec2Instance.vpcId().isEmpty()) {
                vpcId = ec2Instance.vpcId();
              }
              if (ec2Instance.securityGroups() != null) {
                securityGroups =
                    ec2Instance.securityGroups().stream()
                        .map(GroupIdentifier::groupId)
                        .collect(Collectors.toSet());
              }
              break;
            }
          }
        }
      }
    }
    Set<String> metricAlarmNames =
        ecsCloudWatchAlarmCacheClient
            .getMetricAlarms(serviceName, account, region, ecsClusterName)
            .stream()
            .map(EcsMetricAlarm::getAlarmName)
            .collect(Collectors.toSet());
    Integer taskDefinitionRevision =
        parseTaskDefinitionRevision(taskDefinition.taskDefinitionArn());
    EcsServerGroup serverGroup = new EcsServerGroup();
    if (includeDetails) {
      TaskDefinition ecsTaskDefinition = buildTaskDefinition(taskDefinition);
      EcsServerGroup.Image image = new EcsServerGroup.Image();
      image.setImageId(ecsTaskDefinition.getContainerImage());
      image.setName(ecsTaskDefinition.getContainerImage());
      serverGroup
          .setDisabled(capacity.getDesired() == 0)
          .setName(serviceName)
          .setCloudProvider(EcsCloudProvider.ID)
          .setType(EcsCloudProvider.ID)
          .setRegion(region)
          .setInstances(instances)
          .setCapacity(capacity)
          .setImage(image)
          .setInstanceCounts(instanceCounts)
          .setCreatedTime(creationTime)
          .setEcsCluster(ecsClusterName)
          .setTaskDefinition(ecsTaskDefinition)
          .setVpcId(vpcId)
          .setSecurityGroups(securityGroups)
          .setMetricAlarms(metricAlarmNames)
          .setMoniker(moniker);
    } else {
      serverGroup
          .setDisabled(capacity.getDesired() == 0)
          .setName(serviceName)
          .setCloudProvider(EcsCloudProvider.ID)
          .setType(EcsCloudProvider.ID)
          .setRegion(region)
          .setInstances(instances)
          .setCapacity(capacity)
          .setInstanceCounts(instanceCounts)
          .setCreatedTime(creationTime)
          .setEcsCluster(ecsClusterName)
          .setVpcId(vpcId)
          .setSecurityGroups(securityGroups)
          .setMetricAlarms(metricAlarmNames)
          .setMoniker(moniker);
    }

    // Task-def revision and ECS rollout state apply to both the summary (clusters listing) and the
    // detailed view, so set them regardless of includeDetails -- the clusters-view card header
    // reads them from the summary payload.
    serverGroup.setTaskDefinitionRevision(taskDefinitionRevision);
    // Name shape is not ownership evidence: external Terraform/CDK/hand-created services can also
    // be unversioned. Only the durable ECS service tag persisted by ecs-native marks ownership.
    if (service != null && service.isEcsNative()) {
      serverGroup.setIsNative(true);
    }
    if (service != null) {
      serverGroup
          .setDeploymentId(service.getDeploymentId())
          .setRolloutState(service.getRolloutState())
          .setRolloutStateReason(service.getRolloutStateReason());
    }
    EcsServerGroup.AutoScalingGroup asg =
        new EcsServerGroup.AutoScalingGroup()
            .setDesiredCapacity(scalableTarget.maxCapacity())
            .setMaxSize(scalableTarget.maxCapacity())
            .setMinSize(scalableTarget.minCapacity());

    // TODO: Update Deck to handle an asg. Current Deck implementation uses a EC2 AutoScaling Group
    // serverGroup.setAsg(asg);

    return serverGroup;
  }

  /**
   * Attaches the family's task-definition revisions to a single native server group for Deck's
   * rollback picker. This is a live {@code ListTaskDefinitions} call, so it is only made from
   * {@link #getServerGroup(String, String, String, boolean)} for the one requested server group,
   * never from cluster/application listings. Best-effort: any failure is logged and leaves the
   * revisions unset rather than failing the whole details view (the picker then simply shows no
   * options).
   */
  private void attachTaskDefinitionRevisions(
      EcsServerGroup serverGroup, NetflixECSCredentials credentials, String region) {
    if (!Boolean.TRUE.equals(serverGroup.getIsNative())) {
      return;
    }
    try {
      Service service =
          serviceCacheClient.get(
              Keys.getServiceKey(credentials.getName(), region, serverGroup.getName()));
      if (service == null) {
        return;
      }
      List<EcsTaskDefinitionRevision> revisions =
          ecsTaskDefinitionRevisionService.listRevisions(
              credentials, region, service.getTaskDefinition());
      serverGroup.setTaskDefinitionRevisions(revisions);
    } catch (Exception e) {
      log.warn(
          "Failed to list task-definition revisions for ecs-native service {} in {}/{}",
          serverGroup.getName(),
          credentials.getName(),
          region,
          e);
    }
  }

  private ServerGroup.InstanceCounts buildInstanceCount(Set<Instance> instances) {
    ServerGroup.InstanceCounts instanceCounts = new ServerGroup.InstanceCounts();
    for (Instance instance : instances) {
      switch (instance.getHealthState()) {
        case Up:
          instanceCounts.setUp(instanceCounts.getUp() + 1);
          break;
        case Down:
          instanceCounts.setDown(instanceCounts.getDown() + 1);
          break;
        case Failed:
          instanceCounts.setDown(instanceCounts.getDown() + 1);
          break;
        case Starting:
          instanceCounts.setOutOfService(instanceCounts.getOutOfService() + 1);
          break;
        case Unknown:
          instanceCounts.setUnknown(instanceCounts.getUnknown() + 1);
          break;
        case OutOfService:
          instanceCounts.setOutOfService(instanceCounts.getOutOfService() + 1);
          break;
        case Succeeded:
          instanceCounts.setUp(instanceCounts.getUp());
          break;
        default:
          throw new Error(
              String.format(
                  "Unexpected health state: %s.  Don't know how to proceed - update %s",
                  instance.getHealthState(), this.getClass().getSimpleName()));
      }
      instanceCounts.setTotal(instanceCounts.getTotal() + 1);
    }
    return instanceCounts;
  }

  private Set<NetflixECSCredentials> getEcsCredentials() {
    return credentialsRepository.getAll();
  }

  private NetflixECSCredentials getEcsCredentials(String account) {
    NetflixECSCredentials creds = credentialsRepository.getOne(account);
    if (creds == null) {
      throw new NoSuchElementException(
          String.format("There is no ECS account by the name of '%s'", account));
    }
    return creds;
  }

  @Override
  public Map<String, Set<EcsServerCluster>> getClusterSummaries(String application) {
    return getClusters0(application, false);
  }

  @Override
  public Map<String, Set<EcsServerCluster>> getClusterDetails(String application) {
    return getClusters0(application, true);
  }

  @Override
  public Map<String, Set<EcsServerCluster>> getClusters() {
    Map<String, Set<EcsServerCluster>> clusterMap = new HashMap<>();

    for (AmazonCredentials credentials : getEcsCredentials()) {
      clusterMap = findClusters(clusterMap, credentials);
    }
    return clusterMap;
  }

  private Map<String, Set<EcsServerCluster>> getClusters0(
      String application, boolean includeDetails) {
    Map<String, Set<EcsServerCluster>> clusterMap = new HashMap<>();

    Collection<Service> indexedServices = lookupByApplication(application);
    for (AmazonCredentials credentials : getEcsCredentials()) {
      clusterMap =
          findClusters(clusterMap, credentials, application, includeDetails, indexedServices);
    }
    return clusterMap;
  }

  /** Gets Spinnaker clusters for a given Spinnaker application and ECS account. */
  @Override
  public Set<EcsServerCluster> getClusters(String application, String account) {
    try {
      AmazonCredentials credentials = getEcsCredentials(account);
      return findClusters(
              new HashMap<>(), credentials, application, true, lookupByApplication(application))
          .get(application);
    } catch (NoSuchElementException exception) {
      log.info("No ECS Credentials were found for account " + account);
      return null;
    }
  }

  /**
   * Gets a Spinnaker clusters for a given Spinnaker application, ECS account, and the Spinnaker
   * cluster name.
   */
  @Override
  public EcsServerCluster getCluster(String application, String account, String name) {
    try {
      AmazonCredentials credentials = getEcsCredentials(account);
      // Only services of the requested cluster are loaded; the cluster name is the service name
      // minus its version suffix.
      Set<EcsServerCluster> ecsServerClusters =
          findClusters(
                  new HashMap<>(),
                  credentials,
                  null,
                  application,
                  monikerFromTags(credentials) ? List.of("*") : List.of(name, name + "-*"),
                  true,
                  clusterServices(lookupByApplication(application), name))
              .get(application);
      if (ecsServerClusters != null) {
        for (EcsServerCluster cluster : ecsServerClusters) {
          if (cluster.getName().equals(name)) {
            return cluster;
          }
        }
      }
    } catch (NoSuchElementException exception) {
      log.info("No ECS Credentials were found for account " + account);
    }
    return null;
  }

  private Collection<Service> clusterServices(Collection<Service> services, String clusterName) {
    return services == null
        ? null
        : services.stream()
            .filter(
                service ->
                    service.getMoniker() != null
                        && clusterName.equals(service.getMoniker().getCluster()))
            .collect(Collectors.toList());
  }

  /**
   * Gets a Spinnaker clusters for a given Spinnaker application, ECS account, and the Spinnaker
   * cluster name. TODO: Make includeDetails actually function.
   */
  @Override
  public EcsServerCluster getCluster(
      String application, String account, String name, boolean includeDetails) {
    return getCluster(application, account, name);
  }

  /**
   * Gets a Spinnaker server group for a given Spinnaker application, ECS account, and the Spinnaker
   * server group name.
   */
  @Override
  public ServerGroup getServerGroup(
      String account, String region, String serverGroupName, boolean includeDetails) {
    if (serverGroupName == null) {
      throw new Error("Invalid Server Group");
    }

    Map<String, Set<EcsServerCluster>> clusterMap = new HashMap<>();
    NetflixECSCredentials credentials = null;

    try {
      credentials = getEcsCredentials(account);
      // A server group is a single service, so look up exactly that service in the one region. No
      // application filter: the name-derived app need not match a tag-derived moniker, and the
      // exact service key already identifies the server group.
      clusterMap =
          findClusters(clusterMap, credentials, region, null, List.of(serverGroupName), true, null);
    } catch (NoSuchElementException exception) {
      /* This is ugly, but not sure how else to do it. If we don't have creds due
       *  to not being an ECS account, there's nothing to do here, and we should
       *  just continue on.
       */
      log.info("No ECS credentials were found for the account " + account);
    }

    for (Map.Entry<String, Set<EcsServerCluster>> entry : clusterMap.entrySet()) {
      for (EcsServerCluster ecsServerCluster : entry.getValue()) {
        for (ServerGroup serverGroup : ecsServerCluster.getServerGroups()) {
          if (region.equals(serverGroup.getRegion())
              && serverGroupName.equals(serverGroup.getName())) {
            // Deliberately not gated on includeDetails: Deck's server-group details pane (the
            // rollback picker's source) requests includeDetails=false, and this method has always
            // returned the full model regardless of the flag. Scoping the live call to the single
            // requested server group is what keeps it off listings and sibling services.
            attachTaskDefinitionRevisions((EcsServerGroup) serverGroup, credentials, region);
            return serverGroup;
          }
        }
      }
    }

    // I don't think this should throw an error.. other classes (such as the AmazonClusterProvider
    // return null
    // if it isn't found..)
    log.info("No ECS Server Groups were found with the name " + serverGroupName);
    return null;
  }

  public ServerGroup getServerGroup(String account, String region, String serverGroupName) {
    return getServerGroup(account, region, serverGroupName, true);
  }

  @Override
  public String getCloudProviderId() {
    return EcsCloudProvider.ID;
  }

  @Override
  public boolean supportsMinimalClusters() {
    // TODO: Implement if needed.
    return false;
  }
}
