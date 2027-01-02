/*
 * Copyright 2024 Harness, Inc.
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

package com.netflix.spinnaker.clouddriver.google.deploy.handlers;

import static com.netflix.spinnaker.clouddriver.google.deploy.GCEUtil.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.api.services.compute.Compute;
import com.google.api.services.compute.model.AttachedDisk;
import com.google.api.services.compute.model.AttachedDiskInitializeParams;
import com.google.api.services.compute.model.Autoscaler;
import com.google.api.services.compute.model.Backend;
import com.google.api.services.compute.model.BackendService;
import com.google.api.services.compute.model.DistributionPolicy;
import com.google.api.services.compute.model.DistributionPolicyZoneConfiguration;
import com.google.api.services.compute.model.Image;
import com.google.api.services.compute.model.InstanceGroupManager;
import com.google.api.services.compute.model.InstanceGroupManagerAutoHealingPolicy;
import com.google.api.services.compute.model.InstanceGroupManagerInstanceFlexibilityPolicy;
import com.google.api.services.compute.model.InstanceGroupManagerInstanceFlexibilityPolicyInstanceSelection;
import com.google.api.services.compute.model.InstanceProperties;
import com.google.api.services.compute.model.InstanceTemplate;
import com.google.api.services.compute.model.Metadata;
import com.google.api.services.compute.model.NamedPort;
import com.google.api.services.compute.model.NetworkInterface;
import com.google.api.services.compute.model.Operation;
import com.google.api.services.compute.model.Scheduling;
import com.google.api.services.compute.model.ServiceAccount;
import com.google.api.services.compute.model.Tags;
import com.netflix.frigga.Names;
import com.netflix.spinnaker.cats.cache.Cache;
import com.netflix.spinnaker.clouddriver.data.task.Task;
import com.netflix.spinnaker.clouddriver.data.task.TaskRepository;
import com.netflix.spinnaker.clouddriver.deploy.DeployDescription;
import com.netflix.spinnaker.clouddriver.deploy.DeployHandler;
import com.netflix.spinnaker.clouddriver.deploy.DeploymentResult;
import com.netflix.spinnaker.clouddriver.google.GoogleCloudProvider;
import com.netflix.spinnaker.clouddriver.google.GoogleExecutorTraits;
import com.netflix.spinnaker.clouddriver.google.config.GoogleConfigurationProperties;
import com.netflix.spinnaker.clouddriver.google.deploy.GCEServerGroupNameResolver;
import com.netflix.spinnaker.clouddriver.google.deploy.GCEUtil;
import com.netflix.spinnaker.clouddriver.google.deploy.GoogleOperationPoller;
import com.netflix.spinnaker.clouddriver.google.deploy.GoogleRmigRedistributionContract;
import com.netflix.spinnaker.clouddriver.google.deploy.SafeRetry;
import com.netflix.spinnaker.clouddriver.google.deploy.description.BasicGoogleDeployDescription;
import com.netflix.spinnaker.clouddriver.google.deploy.exception.GoogleOperationException;
import com.netflix.spinnaker.clouddriver.google.deploy.ops.GoogleUserDataProvider;
import com.netflix.spinnaker.clouddriver.google.model.GoogleHealthCheck;
import com.netflix.spinnaker.clouddriver.google.model.GoogleLabeledResource;
import com.netflix.spinnaker.clouddriver.google.model.GoogleNetwork;
import com.netflix.spinnaker.clouddriver.google.model.GoogleServerGroup;
import com.netflix.spinnaker.clouddriver.google.model.GoogleSubnet;
import com.netflix.spinnaker.clouddriver.google.model.callbacks.Utils;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleBackendService;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleExternalHttpLoadBalancer;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleHttpLoadBalancingPolicy;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleInternalHttpLoadBalancer;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleInternalLoadBalancer;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleLoadBalancerType;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleLoadBalancerView;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleLoadBalancingPolicy;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleNetworkLoadBalancer;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleRegionalExternalNetworkLoadBalancer;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleSslLoadBalancer;
import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleTcpLoadBalancer;
import com.netflix.spinnaker.clouddriver.google.provider.view.GoogleClusterProvider;
import com.netflix.spinnaker.clouddriver.google.provider.view.GoogleLoadBalancerProvider;
import com.netflix.spinnaker.clouddriver.google.provider.view.GoogleNetworkProvider;
import com.netflix.spinnaker.clouddriver.google.provider.view.GoogleSubnetProvider;
import com.netflix.spinnaker.clouddriver.google.security.GoogleNamedAccountCredentials;
import com.netflix.spinnaker.clouddriver.googlecommon.deploy.GoogleApiException;
import com.netflix.spinnaker.clouddriver.names.NamerRegistry;
import com.netflix.spinnaker.config.GoogleConfiguration;
import com.netflix.spinnaker.kork.exceptions.SpinnakerException;
import com.netflix.spinnaker.moniker.Moniker;
import com.netflix.spinnaker.moniker.Namer;
import groovy.lang.Closure;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import lombok.Data;
import lombok.extern.log4j.Log4j2;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

@Component
@Log4j2
public class BasicGoogleDeployHandler
    implements DeployHandler<BasicGoogleDeployDescription>, GoogleExecutorTraits {

  private static final String BASE_PHASE = "DEPLOY";
  private static final String DEFAULT_NETWORK_NAME = "default";
  private static final String ACCESS_CONFIG_NAME = "External NAT";
  private static final String ACCESS_CONFIG_TYPE = "ONE_TO_ONE_NAT";
  private static final Integer MAX_NAME_SIZE = 64;
  private static final Integer TEMPLATE_UUID_SIZE = 8;
  // AttachedDisk.type is a String in the Java client; the API enum values are PERSISTENT/SCRATCH.
  // https://cloud.google.com/compute/docs/reference/rest/v1/instances (disks[].type)
  private static final String SCRATCH_DISK_TYPE = "SCRATCH";

  @Autowired private GoogleConfigurationProperties googleConfigurationProperties;

  @Autowired private GoogleClusterProvider googleClusterProvider;

  @Autowired private GoogleConfiguration.DeployDefaults googleDeployDefaults;

  @Autowired private GoogleOperationPoller googleOperationPoller;

  @Autowired private GoogleUserDataProvider googleUserDataProvider;

  @Autowired GoogleLoadBalancerProvider googleLoadBalancerProvider;

  @Autowired GoogleNetworkProvider googleNetworkProvider;

  @Autowired GoogleSubnetProvider googleSubnetProvider;

  @Autowired String clouddriverUserAgentApplicationName;

  @Autowired Cache cacheView;

  @Autowired ObjectMapper objectMapper;

  @Autowired SafeRetry safeRetry;

  @Autowired MeterRegistry registry;

  private static Task getTask() {
    return TaskRepository.threadLocalTask.get();
  }

  @Override
  public DeploymentResult handle(BasicGoogleDeployDescription description, List priorOutputs) {
    Task task = getTask();

    try {
      String region = getRegionFromInput(description);
      String location = getLocationFromInput(description, region);
      GCEServerGroupNameResolver nameResolver = getServerGroupNameResolver(description, region);
      String clusterName =
          nameResolver.getClusterName(
              description.getApplication(),
              description.getStack(),
              description.getFreeFormDetails());

      task.updateStatus(
          BASE_PHASE,
          String.format(
              "Initializing creation of server group for cluster %s in %s...",
              clusterName, location));
      task.updateStatus(BASE_PHASE, "Looking up next sequence...");

      String nextServerGroupName =
          nameResolver.resolveNextServerGroupName(
              description.getApplication(),
              description.getStack(),
              description.getFreeFormDetails(),
              false);
      task.updateStatus(
          BASE_PHASE, String.format("Produced server group name: %s", nextServerGroupName));

      String machineTypeName = getMachineTypeNameFromInput(description, task, location);
      GoogleNetwork network = buildNetworkFromInput(description, task);
      GoogleSubnet subnet = buildSubnetFromInput(description, task, network, region);
      LoadBalancerInfo lbToUpdate = getLoadBalancerToUpdateFromInput(description, task);

      task.updateStatus(
          BASE_PHASE, String.format("Composing server group %s...", nextServerGroupName));

      description.setBaseDeviceName(
          nextServerGroupName); // I left this because I assumed GCEUtils use it at some point.
      Image bootImage = buildBootImage(description, task);
      List<AttachedDisk> attachedDisks = buildAttachedDisks(description, task, bootImage);
      NetworkInterface networkInterface = buildNetworkInterface(description, network, subnet);

      // Initialize load balancing policy from deployment description or defaults.
      // This policy contains configuration such as balancing mode, capacity scaler, and max
      // utilization that will be applied to backend services when the server group is added to load
      // balancers.
      GoogleHttpLoadBalancingPolicy lbPolicy = buildLoadBalancerPolicyFromInput(description);
      List<BackendService> backendServicesToUpdate =
          getBackendServiceToUpdate(description, nextServerGroupName, lbToUpdate, lbPolicy, region);
      List<BackendService> regionBackendServicesToUpdate =
          getRegionBackendServicesToUpdate(
              description, nextServerGroupName, lbToUpdate, lbPolicy, region);
      recordRegionalExternalLoadBalancerNames(description, lbToUpdate);

      String now = String.valueOf(System.currentTimeMillis());
      String suffix = now.substring(now.length() - TEMPLATE_UUID_SIZE);
      String instanceTemplateName = String.format("%s-%s", nextServerGroupName, suffix);
      if (instanceTemplateName.length() > MAX_NAME_SIZE) {
        throw new IllegalArgumentException(
            "Max name length ${MAX_NAME_SIZE} exceeded in resolved instance template name ${instanceTemplateName}.");
      }

      addUserDataToInstanceMetadata(description, nextServerGroupName, instanceTemplateName, task);
      addSelectZonesToInstanceMetadata(description);

      Metadata metadata = buildMetadataFromInstanceMetadata(description);
      Tags tags = buildTagsFromInput(description);
      List<ServiceAccount> serviceAccounts = buildServiceAccountFromInput(description);
      Scheduling scheduling = buildSchedulingFromInput(description);
      Map<String, String> labels = buildLabelsFromInput(description, nextServerGroupName, region);

      setupMonikerForOperation(description, nextServerGroupName, clusterName);
      validateAcceleratorConfig(description);

      InstanceProperties instanceProperties =
          buildInstancePropertiesFromInput(
              description,
              machineTypeName,
              attachedDisks,
              networkInterface,
              metadata,
              tags,
              serviceAccounts,
              scheduling,
              labels);
      addShieldedInstanceConfigToInstanceProperties(description, instanceProperties, bootImage);
      addMinCpuPlatformToInstanceProperties(description, instanceProperties);
      InstanceTemplate instanceTemplate =
          buildInstanceTemplate(instanceTemplateName, instanceProperties);

      String instanceTemplateUrl = "";
      instanceTemplateUrl =
          createInstanceTemplateAndWait(description.getCredentials(), instanceTemplate, task);

      setCapacityFromInput(description);
      setAutoscalerCapacityFromInput(description);
      setCapacityFromSource(description, task);

      List<InstanceGroupManagerAutoHealingPolicy> autoHealingPolicy =
          buildAutoHealingPolicyFromInput(description, task);
      InstanceGroupManager instanceGroupManager =
          buildInstanceGroupFromInput(
              description,
              nextServerGroupName,
              instanceTemplateUrl,
              lbToUpdate.targetPools,
              autoHealingPolicy);
      setNamedPortsToInstanceGroup(description, lbToUpdate, instanceGroupManager);

      createInstanceGroupManagerFromInput(
          description,
          instanceGroupManager,
          lbToUpdate,
          nextServerGroupName,
          region,
          attachedDisks,
          task);

      task.updateStatus(
          BASE_PHASE,
          String.format("Done creating server group %s in %s.", nextServerGroupName, location));

      updateBackendServices(
          description, lbToUpdate, nextServerGroupName, backendServicesToUpdate, task);
      updateRegionalBackendServices(
          description,
          lbToUpdate,
          nextServerGroupName,
          region,
          regionBackendServicesToUpdate,
          task);

      DeploymentResult deploymentResult = new DeploymentResult();
      deploymentResult.setServerGroupNames(
          List.of(String.format("%s:%s", region, nextServerGroupName)));
      deploymentResult.setServerGroupNameByRegion(Map.of(region, nextServerGroupName));
      return deploymentResult;

    } catch (IOException e) {
      throw new IllegalStateException("Unexpected error in handler: " + e.getMessage());
    }
  }

  protected GCEServerGroupNameResolver getServerGroupNameResolver(
      BasicGoogleDeployDescription description, String region) {
    GoogleNamedAccountCredentials credentials = description.getCredentials();
    return new GCEServerGroupNameResolver(
        credentials.getProject(), region, credentials, googleClusterProvider, safeRetry, this);
  }

  protected String getRegionFromInput(BasicGoogleDeployDescription description) {
    return StringUtils.isNotBlank(description.getRegion())
        ? description.getRegion()
        : description.getCredentials().regionFromZone(description.getZone());
  }

  protected String getLocationFromInput(BasicGoogleDeployDescription description, String region) {
    return Boolean.TRUE.equals(description.getRegional()) ? region : description.getZone();
  }

  protected String getMachineTypeNameFromInput(
      BasicGoogleDeployDescription description, Task task, String location) {
    if (description.getInstanceType() != null
        && description.getInstanceType().contains("custom-")) {
      return description.getInstanceType();
    } else {
      List<String> queryZone = Collections.singletonList(location);
      if (Boolean.TRUE.equals(description.getRegional())
          && Boolean.TRUE.equals(description.getSelectZones())
          && description.getDistributionPolicy() != null
          && description.getDistributionPolicy().getZones() != null) {
        queryZone = description.getDistributionPolicy().getZones();
      }

      String machineTypeName = "";
      for (String zoneOrLocation : queryZone) {
        try {
          machineTypeName =
              GCEUtil.queryMachineType(
                  description.getInstanceType(),
                  zoneOrLocation,
                  description.getCredentials(),
                  task,
                  BASE_PHASE);
        } catch (GoogleOperationException e) {
          String msg;
          if (Boolean.TRUE.equals(description.getRegional())) {
            if (Boolean.TRUE.equals(description.getSelectZones())) {
              msg =
                  "Machine type "
                      + description.getInstanceType()
                      + " not found in zone "
                      + zoneOrLocation
                      + ". When using selectZones, the machine type must be available in all selected zones.";
            } else {
              msg =
                  "Machine type "
                      + description.getInstanceType()
                      + " not found in zone "
                      + zoneOrLocation
                      + ". When using Regional distribution without explicit selection of Zones, the machine type must be available in all zones of the region.";
            }
          } else {
            msg =
                "Machine type "
                    + description.getInstanceType()
                    + " not found in region "
                    + zoneOrLocation
                    + ".";
          }
          throw new GoogleOperationException(msg);
        }
      }
      return machineTypeName;
    }
  }

  protected GoogleNetwork buildNetworkFromInput(
      BasicGoogleDeployDescription description, Task task) {
    String networkName =
        StringUtils.isNotBlank(description.getNetwork())
            ? description.getNetwork()
            : DEFAULT_NETWORK_NAME;
    return GCEUtil.queryNetwork(
        description.getAccountName(), networkName, task, BASE_PHASE, googleNetworkProvider);
  }

  protected GoogleSubnet buildSubnetFromInput(
      BasicGoogleDeployDescription description, Task task, GoogleNetwork network, String region) {
    GoogleSubnet subnet =
        StringUtils.isNotBlank(description.getSubnet())
            ? GCEUtil.querySubnet(
                description.getAccountName(),
                region,
                description.getSubnet(),
                task,
                BASE_PHASE,
                googleSubnetProvider)
            : null;

    // If no subnet is passed and the network is both an xpn host network and an auto-subnet
    // network, then we need to set the subnet ourselves here.
    // This shouldn't be required, but GCE complains otherwise.
    if (subnet != null
        && network.getId().contains("/")
        && Boolean.TRUE.equals(network.getAutoCreateSubnets())) {
      // Auto-created subnets have the same name as the containing network.
      subnet =
          GCEUtil.querySubnet(
              description.getAccountName(),
              region,
              network.getId(),
              task,
              BASE_PHASE,
              googleSubnetProvider);
    }
    return subnet;
  }

  protected LoadBalancerInfo getLoadBalancerToUpdateFromInput(
      BasicGoogleDeployDescription description, Task task) {
    // We need the full url for each referenced network load balancer, and also to check that the
    // HTTP(S)
    // load balancers exist.
    LoadBalancerInfo info = new LoadBalancerInfo();
    if (description.getLoadBalancers() == null || description.getLoadBalancers().isEmpty()) {
      return info;
    }
    // GCEUtil.queryAllLoadBalancers() will throw an exception if a referenced load balancer cannot
    // be resolved.
    List<GoogleLoadBalancerView> foundLB =
        GCEUtil.queryAllLoadBalancers(
            googleLoadBalancerProvider, description.getLoadBalancers(), task, BASE_PHASE);
    // Queue ILBs to update, but wait to update metadata until Https LBs are calculated.
    info.internalLoadBalancers =
        foundLB.stream()
            .filter(lb -> lb.getLoadBalancerType() == GoogleLoadBalancerType.INTERNAL)
            .collect(Collectors.toList());
    info.internalHttpLoadBalancers =
        foundLB.stream()
            .filter(lb -> lb.getLoadBalancerType() == GoogleLoadBalancerType.INTERNAL_MANAGED)
            .collect(Collectors.toList());
    info.externalHttpLoadBalancers =
        foundLB.stream()
            .filter(lb -> lb.getLoadBalancerType() == GoogleLoadBalancerType.EXTERNAL_MANAGED)
            .collect(Collectors.toList());
    info.regionalExternalNetworkLoadBalancers =
        foundLB.stream()
            .filter(
                lb -> lb.getLoadBalancerType() == GoogleLoadBalancerType.REGIONAL_EXTERNAL_NETWORK)
            .collect(Collectors.toList());
    // Queue SSL LBs to update.
    info.sslLoadBalancers =
        foundLB.stream()
            .filter(lb -> lb.getLoadBalancerType() == GoogleLoadBalancerType.SSL)
            .collect(Collectors.toList());
    // Queue TCP LBs to update.
    info.tcpLoadBalancers =
        foundLB.stream()
            .filter(lb -> lb.getLoadBalancerType() == GoogleLoadBalancerType.TCP)
            .collect(Collectors.toList());

    if (!Boolean.TRUE.equals(description.getDisableTraffic())) {
      info.targetPools =
          foundLB.stream()
              .filter(lb -> lb.getLoadBalancerType() == GoogleLoadBalancerType.NETWORK)
              .map(lb -> (GoogleNetworkLoadBalancer.View) lb)
              .map(GoogleNetworkLoadBalancer.View::getTargetPool)
              .distinct()
              .collect(Collectors.toList());
    }
    return info;
  }

  protected Image buildBootImage(BasicGoogleDeployDescription description, Task task) {
    return GCEUtil.getBootImage(
        description,
        task,
        BASE_PHASE,
        clouddriverUserAgentApplicationName,
        googleConfigurationProperties.getBaseImageProjects(),
        safeRetry,
        this);
  }

  protected List<AttachedDisk> buildAttachedDisks(
      BasicGoogleDeployDescription description, Task task, Image bootImage) {
    return GCEUtil.buildAttachedDisks(
        description,
        null,
        false,
        googleDeployDefaults,
        task,
        BASE_PHASE,
        clouddriverUserAgentApplicationName,
        googleConfigurationProperties.getBaseImageProjects(),
        bootImage,
        safeRetry,
        this);
  }

  protected NetworkInterface buildNetworkInterface(
      BasicGoogleDeployDescription description, GoogleNetwork network, GoogleSubnet subnet) {
    boolean associatePublicIpAddress =
        description.getAssociatePublicIpAddress() == null
            || description.getAssociatePublicIpAddress();
    return GCEUtil.buildNetworkInterface(
        network, subnet, associatePublicIpAddress, ACCESS_CONFIG_NAME, ACCESS_CONFIG_TYPE);
  }

  protected boolean hasBackedServiceFromInput(
      BasicGoogleDeployDescription description, LoadBalancerInfo loadBalancerInfo) {
    Map<String, String> instanceMetadata = description.getInstanceMetadata();
    // We must wait for the managed-instance-group (MIG) creation whenever any
    // backend-service mapping will be updated later in the handler.
    return (instanceMetadata != null
            && !instanceMetadata.isEmpty()
            && (instanceMetadata.containsKey(BACKEND_SERVICE_NAMES)
                || instanceMetadata.containsKey(REGION_BACKEND_SERVICE_NAMES)))
        || !loadBalancerInfo.getSslLoadBalancers().isEmpty()
        || !loadBalancerInfo.getTcpLoadBalancers().isEmpty()
        || !loadBalancerInfo.getInternalLoadBalancers().isEmpty()
        || !loadBalancerInfo.getInternalHttpLoadBalancers().isEmpty()
        || !CollectionUtils.isEmpty(loadBalancerInfo.getRegionalExternalNetworkLoadBalancers())
        || !CollectionUtils.isEmpty(loadBalancerInfo.getExternalHttpLoadBalancers());
  }

  protected GoogleHttpLoadBalancingPolicy buildLoadBalancerPolicyFromInput(
      BasicGoogleDeployDescription description) throws JsonProcessingException {
    Map<String, String> instanceMetadata = ensureInstanceMetadata(description);
    String sourcePolicyJson = instanceMetadata.get(LOAD_BALANCING_POLICY);
    if (description.getLoadBalancingPolicy() != null
        && description.getLoadBalancingPolicy().getBalancingMode() != null) {
      return description.getLoadBalancingPolicy();
    } else if (StringUtils.isNotBlank(sourcePolicyJson)) {
      return objectMapper.readValue(sourcePolicyJson, GoogleHttpLoadBalancingPolicy.class);
    } else {
      log.warn(
          "No load balancing policy found in the operation description or the source server group, adding defaults");
      GoogleHttpLoadBalancingPolicy policy = new GoogleHttpLoadBalancingPolicy();
      policy.setBalancingMode(GoogleLoadBalancingPolicy.BalancingMode.UTILIZATION);
      policy.setMaxUtilization(0.80f);
      policy.setCapacityScaler(1.0f);
      NamedPort namedPort = new NamedPort();
      namedPort.setName(GoogleHttpLoadBalancingPolicy.HTTP_DEFAULT_PORT_NAME);
      namedPort.setPort(GoogleHttpLoadBalancingPolicy.getHTTP_DEFAULT_PORT());
      policy.setNamedPorts(List.of(namedPort));
      return policy;
    }
  }

  protected List<BackendService> getBackendServiceToUpdate(
      BasicGoogleDeployDescription description,
      String serverGroupName,
      LoadBalancerInfo lbInfo,
      GoogleHttpLoadBalancingPolicy policy,
      String region) {
    validateLoadBalancingPolicyCompatibility(description, lbInfo, policy);
    // Resolve and queue the backend service updates, but don't execute yet.
    // We need to resolve this information to set metadata in the template so enable can know about
    // the
    // load balancing policy this server group was configured with.
    // If we try to execute the update, GCP will fail since the MIG is not created yet.
    if (hasBackedServiceFromInput(description, lbInfo)) {
      List<BackendService> backendServicesToUpdate = new ArrayList<>();
      Map<String, String> instanceMetadata = ensureInstanceMetadata(description);
      List<String> backendServices =
          instanceMetadata.get(BACKEND_SERVICE_NAMES) != null
              ? new ArrayList<>(
                  Arrays.asList(instanceMetadata.get(BACKEND_SERVICE_NAMES).split(",")))
              : new ArrayList<>();
      backendServices.addAll(
          lbInfo.getSslLoadBalancers().stream()
              .map(lb -> (GoogleSslLoadBalancer.View) lb)
              .map(it -> it.getBackendService().getName())
              .collect(Collectors.toList()));
      backendServices.addAll(
          lbInfo.getTcpLoadBalancers().stream()
              .map(lb -> (GoogleTcpLoadBalancer.View) lb)
              .map(it -> it.getBackendService().getName())
              .collect(Collectors.toList()));

      // Set the load balancer name metadata.
      List<String> globalLbNames =
          lbInfo.getSslLoadBalancers().stream()
              .map(GoogleLoadBalancerView::getName)
              .collect(Collectors.toList());
      globalLbNames.addAll(
          lbInfo.getTcpLoadBalancers().stream()
              .map(GoogleLoadBalancerView::getName)
              .collect(Collectors.toList()));
      globalLbNames.addAll(
          GCEUtil.resolveHttpLoadBalancerNamesMetadata(
              backendServices,
              description.getCredentials().getCompute(),
              description.getCredentials().getProject(),
              BASE_PHASE,
              safeRetry,
              this));
      instanceMetadata.put(GLOBAL_LOAD_BALANCER_NAMES, String.join(",", globalLbNames));

      // Retrieve and configure each backend service that this server group should be added to.
      // Backend services define how traffic is distributed to instance groups for load balancers.
      backendServices.forEach(
          backendServiceName -> {
            try {
              BackendService backendService =
                  getBackendServiceFromProvider(description.getCredentials(), backendServiceName);
              GCEUtil.updateMetadataWithLoadBalancingPolicy(policy, instanceMetadata, objectMapper);
              Backend backendToAdd = GCEUtil.backendFromLoadBalancingPolicy(policy);
              if (Boolean.TRUE.equals(description.getRegional())) {
                backendToAdd.setGroup(
                    GCEUtil.buildRegionalServerGroupUrl(
                        description.getCredentials().getProject(), region, serverGroupName));
              } else {
                backendToAdd.setGroup(
                    GCEUtil.buildZonalServerGroupUrl(
                        description.getCredentials().getProject(),
                        description.getZone(),
                        serverGroupName));
              }
              if (backendService.getBackends() == null) {
                backendService.setBackends(new ArrayList<>());
              }
              backendService.getBackends().add(backendToAdd);
              backendServicesToUpdate.add(backendService);
            } catch (IOException e) {
              // Only a missing (404) backend service reaches here; transient errors are retried
              // and anything else fails the deploy rather than silently skipping the backend.
              log.warn("Skipping backend service {}: {}", backendServiceName, e.getMessage());
            }
          });
      return backendServicesToUpdate;
    }
    return Collections.emptyList();
  }

  protected List<BackendService> getRegionBackendServicesToUpdate(
      BasicGoogleDeployDescription description,
      String serverGroupName,
      LoadBalancerInfo lbInfo,
      GoogleHttpLoadBalancingPolicy policy,
      String region) {
    if (!CollectionUtils.isEmpty(lbInfo.getInternalLoadBalancers())
        || !CollectionUtils.isEmpty(lbInfo.getInternalHttpLoadBalancers())
        || !CollectionUtils.isEmpty(lbInfo.getExternalHttpLoadBalancers())
        || !CollectionUtils.isEmpty(lbInfo.getRegionalExternalNetworkLoadBalancers())) {
      List<BackendService> regionBackendServicesToUpdate = new ArrayList<>();
      Map<String, String> instanceMetadata = ensureInstanceMetadata(description);
      List<String> existingRegionalLbs =
          instanceMetadata.get(REGIONAL_LOAD_BALANCER_NAMES) != null
              ? new ArrayList<>(
                  Arrays.asList(instanceMetadata.get(REGIONAL_LOAD_BALANCER_NAMES).split(",")))
              : new ArrayList<>();
      List<String> regionBackendServices =
          instanceMetadata.get(REGION_BACKEND_SERVICE_NAMES) != null
              ? new ArrayList<>(
                  Arrays.asList(instanceMetadata.get(REGION_BACKEND_SERVICE_NAMES).split(",")))
              : new ArrayList<>();
      List<String> ilbServices =
          Stream.concat(
                  lbInfo.getInternalLoadBalancers().stream()
                      .map(lb -> (GoogleInternalLoadBalancer.View) lb)
                      .map(it -> it.getBackendService().getName()),
                  regionBackendServices.stream())
              .distinct()
              .collect(Collectors.toCollection(ArrayList::new));
      List<String> ilbNames =
          lbInfo.getInternalLoadBalancers().stream()
              .map(GoogleLoadBalancerView::getName)
              .collect(Collectors.toList());
      ilbNames.addAll(
          lbInfo.getInternalHttpLoadBalancers().stream()
              .map(GoogleLoadBalancerView::getName)
              .collect(Collectors.toList()));
      ilbNames.addAll(
          CollectionUtils.isEmpty(lbInfo.getExternalHttpLoadBalancers())
              ? Collections.emptyList()
              : lbInfo.getExternalHttpLoadBalancers().stream()
                  .map(GoogleLoadBalancerView::getName)
                  .collect(Collectors.toList()));
      ilbNames.addAll(
          CollectionUtils.isEmpty(lbInfo.getRegionalExternalNetworkLoadBalancers())
              ? Collections.emptyList()
              : lbInfo.getRegionalExternalNetworkLoadBalancers().stream()
                  .map(GoogleLoadBalancerView::getName)
                  .collect(Collectors.toList()));

      ilbNames.forEach(
          ilbName -> {
            if (!existingRegionalLbs.contains(ilbName)) {
              existingRegionalLbs.add(ilbName);
            }
          });
      instanceMetadata.put(REGIONAL_LOAD_BALANCER_NAMES, String.join(",", existingRegionalLbs));

      List<String> internalHttpLbBackendServices =
          lbInfo.getInternalHttpLoadBalancers().stream()
              .map(lb -> (GoogleInternalHttpLoadBalancer.InternalHttpLbView) lb)
              .map(Utils::getBackendServicesFromInternalHttpLoadBalancerView)
              .flatMap(Collection::stream)
              .map(GoogleBackendService::getName)
              .collect(Collectors.toList());
      List<String> externalHttpLbBackendServices =
          CollectionUtils.isEmpty(lbInfo.getExternalHttpLoadBalancers())
              ? Collections.emptyList()
              : lbInfo.getExternalHttpLoadBalancers().stream()
                  .map(lb -> (GoogleExternalHttpLoadBalancer.ExternalHttpLbView) lb)
                  .map(Utils::getBackendServicesFromExternalHttpLoadBalancerView)
                  .flatMap(Collection::stream)
                  .map(GoogleBackendService::getName)
                  .distinct()
                  .collect(Collectors.toList());
      List<String> regionalExternalNetworkLbBackendServices =
          CollectionUtils.isEmpty(lbInfo.getRegionalExternalNetworkLoadBalancers())
              ? Collections.emptyList()
              : lbInfo.getRegionalExternalNetworkLoadBalancers().stream()
                  .map(lb -> (GoogleRegionalExternalNetworkLoadBalancer.View) lb)
                  .map(it -> it.getBackendService().getName())
                  .distinct()
                  .collect(Collectors.toList());
      if (!externalHttpLbBackendServices.isEmpty()
          || !regionalExternalNetworkLbBackendServices.isEmpty()) {
        // Regional external LBs attach every backend service of the selected LB; enable, disable,
        // and destroy find those backend services again through this metadata key. Clones carry
        // the same names in metadata, so each backend service is added once.
        Stream.concat(
                externalHttpLbBackendServices.stream(),
                regionalExternalNetworkLbBackendServices.stream())
            .filter(name -> !ilbServices.contains(name))
            .forEach(ilbServices::add);
        Set<String> recordedBackendServices = new LinkedHashSet<>(regionBackendServices);
        recordedBackendServices.addAll(externalHttpLbBackendServices);
        recordedBackendServices.addAll(regionalExternalNetworkLbBackendServices);
        instanceMetadata.put(
            REGION_BACKEND_SERVICE_NAMES, String.join(",", recordedBackendServices));
      }
      if (!externalHttpLbBackendServices.isEmpty()) {
        // Enable reconstructs managed backend settings from instance-template metadata after a
        // disable. Persist the selected external-managed policy while composing that template.
        GCEUtil.updateMetadataWithLoadBalancingPolicy(policy, instanceMetadata, objectMapper);
      }

      // Process each regional backend service for internal load balancers.
      // Regional backend services handle traffic within a specific GCP region.
      ilbServices.forEach(
          backendServiceName -> {
            try {
              BackendService backendService =
                  getRegionBackendServiceFromProvider(
                      description.getCredentials(), region, backendServiceName);
              Backend backendToAdd;
              if (internalHttpLbBackendServices.contains(backendServiceName)
                  || externalHttpLbBackendServices.contains(backendServiceName)) {
                backendToAdd = GCEUtil.backendFromLoadBalancingPolicy(policy);
              } else {
                backendToAdd = new Backend();
                // Regional external passthrough backend services only accept CONNECTION.
                if (regionalExternalNetworkLbBackendServices.contains(backendServiceName)
                    || "EXTERNAL".equals(backendService.getLoadBalancingScheme())) {
                  backendToAdd.setBalancingMode("CONNECTION");
                }
              }
              if (Boolean.TRUE.equals(description.getRegional())) {
                backendToAdd.setGroup(
                    GCEUtil.buildRegionalServerGroupUrl(
                        description.getCredentials().getProject(), region, serverGroupName));
              } else {
                backendToAdd.setGroup(
                    GCEUtil.buildZonalServerGroupUrl(
                        description.getCredentials().getProject(),
                        description.getZone(),
                        serverGroupName));
              }

              if (backendService.getBackends() == null) {
                backendService.setBackends(new ArrayList<>());
              }
              backendService.getBackends().add(backendToAdd);
              regionBackendServicesToUpdate.add(backendService);
            } catch (IOException e) {
              // Only a missing (404) backend service reaches here; transient errors are retried
              // and anything else fails the deploy rather than silently skipping the backend.
              log.warn("Skipping backend service {}: {}", backendServiceName, e.getMessage());
            }
          });
      return regionBackendServicesToUpdate;
    }
    return Collections.emptyList();
  }

  /**
   * A regional external passthrough backend requires CONNECTION, so every other backend the same
   * instance group joins must use a balancing mode GCP allows alongside it.
   */
  protected void validateLoadBalancingPolicyCompatibility(
      BasicGoogleDeployDescription description,
      LoadBalancerInfo lbInfo,
      GoogleHttpLoadBalancingPolicy policy) {
    if (CollectionUtils.isEmpty(lbInfo.getRegionalExternalNetworkLoadBalancers())) {
      return;
    }
    Map<String, String> instanceMetadata = description.getInstanceMetadata();
    boolean hasHttpBackend =
        (instanceMetadata != null
                && StringUtils.isNotBlank(instanceMetadata.get(BACKEND_SERVICE_NAMES)))
            || !CollectionUtils.isEmpty(lbInfo.getInternalHttpLoadBalancers())
            || !CollectionUtils.isEmpty(lbInfo.getExternalHttpLoadBalancers());
    boolean hasConnectionProxyBackend =
        !CollectionUtils.isEmpty(lbInfo.getSslLoadBalancers())
            || !CollectionUtils.isEmpty(lbInfo.getTcpLoadBalancers());
    if (hasHttpBackend && hasConnectionProxyBackend) {
      throw new IllegalArgumentException(
          "The same instance group cannot attach HTTP backends, SSL/TCP proxy backends, and regional passthrough backends because they have no compatible balancing mode.");
    }
    GoogleLoadBalancingPolicy.BalancingMode balancingMode =
        policy == null ? null : policy.getBalancingMode();
    if (balancingMode == null && (hasHttpBackend || hasConnectionProxyBackend)) {
      throw new IllegalArgumentException(
          String.format(
              "No balancing mode was specified, but the same instance group must use %s when it also attaches to a regional passthrough load balancer backend.",
              hasHttpBackend ? "RATE for HTTP backends" : "CONNECTION for SSL/TCP proxy backends"));
    }
    // The deploy's single load-balancing policy applies to every HTTP backend this group joins, so
    // it must be a mode that can sit alongside the passthrough backend's CONNECTION mode.
    if (hasHttpBackend && balancingMode != GoogleLoadBalancingPolicy.BalancingMode.RATE) {
      throw new IllegalArgumentException(
          "The same instance group must use RATE for HTTP backends when it also uses CONNECTION for a regional passthrough load balancer backend.");
    }
    if (hasConnectionProxyBackend
        && balancingMode != GoogleLoadBalancingPolicy.BalancingMode.CONNECTION) {
      throw new IllegalArgumentException(
          "The same instance group must use CONNECTION for SSL/TCP proxy backends when it also attaches to a regional passthrough load balancer backend.");
    }
  }

  /**
   * Tags which regional load balancer names are EXTERNAL_MANAGED or REGIONAL_EXTERNAL_NETWORK, so
   * enable can skip them in the other load balancer types' strict lookups after a listener is
   * removed. Names carried from a clone source are kept only while they are still regional names.
   */
  protected void recordRegionalExternalLoadBalancerNames(
      BasicGoogleDeployDescription description, LoadBalancerInfo lbInfo) {
    Map<String, String> instanceMetadata = ensureInstanceMetadata(description);
    Set<String> regionalExternalNames = new LinkedHashSet<>();
    if (instanceMetadata.get(REGIONAL_EXTERNAL_LOAD_BALANCER_NAMES) != null
        && instanceMetadata.get(REGIONAL_LOAD_BALANCER_NAMES) != null) {
      regionalExternalNames.addAll(
          Arrays.asList(instanceMetadata.get(REGIONAL_EXTERNAL_LOAD_BALANCER_NAMES).split(",")));
      regionalExternalNames.retainAll(
          Arrays.asList(instanceMetadata.get(REGIONAL_LOAD_BALANCER_NAMES).split(",")));
    }
    Stream.of(
            lbInfo.getExternalHttpLoadBalancers(), lbInfo.getRegionalExternalNetworkLoadBalancers())
        .filter(Objects::nonNull)
        .flatMap(Collection::stream)
        .map(GoogleLoadBalancerView::getName)
        .forEach(regionalExternalNames::add);

    if (regionalExternalNames.isEmpty()) {
      instanceMetadata.remove(REGIONAL_EXTERNAL_LOAD_BALANCER_NAMES);
    } else {
      instanceMetadata.put(
          REGIONAL_EXTERNAL_LOAD_BALANCER_NAMES, String.join(",", regionalExternalNames));
    }
  }

  private Map<String, String> ensureInstanceMetadata(BasicGoogleDeployDescription description) {
    Map<String, String> instanceMetadata = description.getInstanceMetadata();
    if (instanceMetadata == null) {
      instanceMetadata = new HashMap<>();
      description.setInstanceMetadata(instanceMetadata);
    }
    return instanceMetadata;
  }

  protected void addUserDataToInstanceMetadata(
      BasicGoogleDeployDescription description,
      String serverGroupName,
      String instanceTemplateName,
      Task task) {
    Map<String, String> userDataMap =
        getUserData(description, serverGroupName, instanceTemplateName, task);
    Map<String, String> instanceMetadata = description.getInstanceMetadata();
    if (!CollectionUtils.isEmpty(instanceMetadata)) {
      instanceMetadata.putAll(userDataMap);
    } else {
      instanceMetadata = userDataMap;
    }
    description.setInstanceMetadata(instanceMetadata);
  }

  protected Map<String, String> getUserData(
      BasicGoogleDeployDescription description,
      String serverGroupName,
      String instanceTemplateName,
      Task task) {
    String customUserData =
        StringUtils.isNotBlank(description.getUserData()) ? description.getUserData() : "";
    Map<String, String> userData =
        googleUserDataProvider.getUserData(
            serverGroupName,
            instanceTemplateName,
            description,
            description.getCredentials(),
            customUserData);
    task.updateStatus(BASE_PHASE, "Resolved user data.");
    return userData;
  }

  protected void addSelectZonesToInstanceMetadata(BasicGoogleDeployDescription description) {
    boolean explicitlySelectedZones =
        Boolean.TRUE.equals(description.getRegional())
            && Boolean.TRUE.equals(description.getSelectZones());
    Map<String, String> sourceMetadata = description.getInstanceMetadata();

    if (sourceMetadata == null) {
      if (explicitlySelectedZones) {
        description.setInstanceMetadata(new HashMap<>(Map.of(SELECT_ZONES, "true")));
      }
      return;
    }

    // Only this marker represents explicit user intent; observed GCP distribution zones do not.
    if (explicitlySelectedZones || sourceMetadata.containsKey(SELECT_ZONES)) {
      Map<String, String> instanceMetadata = new HashMap<>(sourceMetadata);
      if (explicitlySelectedZones) {
        instanceMetadata.put(SELECT_ZONES, "true");
      } else {
        instanceMetadata.remove(SELECT_ZONES);
      }
      description.setInstanceMetadata(instanceMetadata);
    }
  }

  protected Metadata buildMetadataFromInstanceMetadata(BasicGoogleDeployDescription description) {
    return GCEUtil.buildMetadataFromMap(description.getInstanceMetadata());
  }

  protected Tags buildTagsFromInput(BasicGoogleDeployDescription description) {
    return GCEUtil.buildTagsFromList(description.getTags());
  }

  protected List<ServiceAccount> buildServiceAccountFromInput(
      BasicGoogleDeployDescription description) {
    List<String> authScopes = description.getAuthScopes();
    if (!CollectionUtils.isEmpty(authScopes)
        && StringUtils.isBlank(description.getServiceAccountEmail())) {
      description.setServiceAccountEmail("default");
    }

    return GCEUtil.buildServiceAccount(description.getServiceAccountEmail(), authScopes);
  }

  protected Scheduling buildSchedulingFromInput(BasicGoogleDeployDescription description) {
    return GCEUtil.buildScheduling(description);
  }

  protected Map<String, String> buildLabelsFromInput(
      BasicGoogleDeployDescription description, String serverGroupName, String region) {
    Map<String, String> labels = description.getLabels();
    if (labels == null) {
      labels = new HashMap<>();
      description.setLabels(labels);
    }

    // Used to group instances when querying for metrics from kayenta.
    labels.put("spinnaker-region", region);
    labels.put("spinnaker-server-group", serverGroupName);
    return labels;
  }

  private void setupMonikerForOperation(
      BasicGoogleDeployDescription description, String serverGroupName, String clusterName) {
    Namer<GoogleLabeledResource> namer =
        NamerRegistry.lookup()
            .withProvider(GoogleCloudProvider.getID())
            .withAccount(description.getAccountName())
            .withResource(GoogleLabeledResource.class);

    Integer sequence = Names.parseName(serverGroupName).getSequence();

    Moniker moniker =
        Moniker.builder()
            .app(description.getApplication())
            .cluster(clusterName)
            .detail(description.getFreeFormDetails())
            .stack(description.getStack())
            .sequence(sequence)
            .build();

    // Apply moniker to labels which are subsequently recorded in the instance template.
    GoogleInstanceTemplate googleInstanceTemplate = new GoogleInstanceTemplate();
    googleInstanceTemplate.labels = description.getLabels();
    namer.applyMoniker(googleInstanceTemplate, moniker);
  }

  protected void validateAcceleratorConfig(BasicGoogleDeployDescription description) {
    // Accelerators are supported for zonal server groups only.
    if (description.getAcceleratorConfigs() != null
        && !description.getAcceleratorConfigs().isEmpty()) {
      if (Boolean.TRUE.equals(description.getSelectZones())
          || Boolean.FALSE.equals(description.getRegional())) {
        throw new IllegalArgumentException(
            "Accelerators are only supported with regional server groups if the zones are specified by the user.");
      }
    }
  }

  protected InstanceProperties buildInstancePropertiesFromInput(
      BasicGoogleDeployDescription description,
      String machineTypeName,
      List<AttachedDisk> attachedDisks,
      NetworkInterface networkInterface,
      Metadata metadata,
      Tags tags,
      List<ServiceAccount> serviceAccounts,
      Scheduling scheduling,
      Map<String, String> labels) {
    return new InstanceProperties()
        .setMachineType(machineTypeName)
        .setDisks(attachedDisks)
        .setGuestAccelerators(
            description.getAcceleratorConfigs() != null
                    && !description.getAcceleratorConfigs().isEmpty()
                ? description.getAcceleratorConfigs()
                : Collections.emptyList())
        .setNetworkInterfaces(List.of(networkInterface))
        .setCanIpForward(description.getCanIpForward())
        .setMetadata(metadata)
        .setTags(tags)
        .setLabels(labels)
        .setScheduling(scheduling)
        .setServiceAccounts(serviceAccounts)
        .setWorkloadIdentityConfig(
            GCEUtil.buildWorkloadIdentityConfig(description.getWorkloadIdentityConfig()))
        .setResourceManagerTags(description.getResourceManagerTags());
  }

  protected void addShieldedInstanceConfigToInstanceProperties(
      BasicGoogleDeployDescription description,
      InstanceProperties instanceProperties,
      Image bootImage) {
    if (GCEUtil.isShieldedVmCompatible(bootImage)) {
      instanceProperties.setShieldedInstanceConfig(
          GCEUtil.buildShieldedInstanceConfig(description));
    }
  }

  protected void addMinCpuPlatformToInstanceProperties(
      BasicGoogleDeployDescription description, InstanceProperties instanceProperties) {
    if (StringUtils.isNotBlank(description.getMinCpuPlatform())) {
      instanceProperties.setMinCpuPlatform(description.getMinCpuPlatform());
    }
  }

  protected InstanceTemplate buildInstanceTemplate(String name, InstanceProperties properties) {
    return new InstanceTemplate().setName(name).setProperties(properties);
  }

  protected void setCapacityFromInput(BasicGoogleDeployDescription description) {
    if (description.getCapacity() != null) {
      description.setTargetSize(description.getCapacity().getDesired());
    }
  }

  protected void setAutoscalerCapacityFromInput(BasicGoogleDeployDescription description) {
    if (autoscalerIsSpecified(description)) {
      if (description.getCapacity() != null) {
        description.getAutoscalingPolicy().setMinNumReplicas(description.getCapacity().getMin());
        description.getAutoscalingPolicy().setMaxNumReplicas(description.getCapacity().getMax());
      }
      GCEUtil.calibrateTargetSizeWithAutoscaler(description);
    }
  }

  protected boolean autoscalerIsSpecified(BasicGoogleDeployDescription description) {
    return description.getAutoscalingPolicy() != null
        && (description.getAutoscalingPolicy().getCpuUtilization() != null
            || description.getAutoscalingPolicy().getLoadBalancingUtilization() != null
            || description.getAutoscalingPolicy().getCustomMetricUtilizations() != null
            || description.getAutoscalingPolicy().getScalingSchedules() != null);
  }

  protected void setCapacityFromSource(BasicGoogleDeployDescription description, Task task) {
    BasicGoogleDeployDescription.Source source = description.getSource();
    if (source != null
        && Boolean.TRUE.equals(source.getUseSourceCapacity())
        && StringUtils.isNotBlank(source.getRegion())
        && StringUtils.isNotBlank(source.getServerGroupName())) {
      task.updateStatus(
          BASE_PHASE,
          String.format(
              "Looking up server group %s in %s in order to copy the current capacity...",
              source.getServerGroupName(), source.getRegion()));

      // Locate the ancestor server group.
      GoogleServerGroup.View ancestorServerGroup =
          GCEUtil.queryServerGroup(
              googleClusterProvider,
              description.getAccountName(),
              source.getRegion(),
              source.getServerGroupName());
      description.setTargetSize(ancestorServerGroup.getCapacity().getDesired());
      description.setAutoscalingPolicy(ancestorServerGroup.getAutoscalingPolicy());
    }
  }

  /**
   * Build auto healing policy from the deployment description input.
   *
   * <p>This method queries the health check specified in the deployment description and constructs
   * the appropriate auto healing policy for the instance group manager.
   *
   * <p>Note: GCEUtil.queryHealthCheck() may return a LinkedHashMap when data comes from cache, so
   * we need to handle both typed objects and raw maps properly.
   *
   * @param description The deployment description containing auto healing configuration
   * @param task The task for status updates
   * @return List of auto healing policies, or null if not configured
   */
  protected List<InstanceGroupManagerAutoHealingPolicy> buildAutoHealingPolicyFromInput(
      BasicGoogleDeployDescription description, Task task) {
    GoogleHealthCheck autoHealingHealthCheck = null;
    if (description.getAutoHealingPolicy() != null
        && StringUtils.isNotBlank(description.getAutoHealingPolicy().getHealthCheck())) {
      Object healthCheckResult =
          GCEUtil.queryHealthCheck(
              description.getCredentials().getProject(),
              description.getAccountName(),
              description.getAutoHealingPolicy().getHealthCheck(),
              description.getAutoHealingPolicy().getHealthCheckKind(),
              description.getCredentials().getCompute(),
              cacheView,
              task,
              BASE_PHASE,
              this);

      // Handle both typed GoogleHealthCheck objects and LinkedHashMap from cache
      if (healthCheckResult != null) {
        if (healthCheckResult instanceof GoogleHealthCheck healthCheck) {
          autoHealingHealthCheck = healthCheck;
        } else if (healthCheckResult instanceof Map) {
          try {
            // Convert LinkedHashMap to GoogleHealthCheck using ObjectMapper
            autoHealingHealthCheck =
                objectMapper.convertValue(healthCheckResult, GoogleHealthCheck.class);
          } catch (Exception e) {
            log.warn(
                "Failed to convert health check data to GoogleHealthCheck: {}", e.getMessage());
            task.updateStatus(
                BASE_PHASE, "Warning: Failed to parse health check data - " + e.getMessage());
          }
        } else {
          log.warn(
              "Unexpected health check result type: {}", healthCheckResult.getClass().getName());
          task.updateStatus(
              BASE_PHASE,
              "Warning: Unexpected health check data type - "
                  + healthCheckResult.getClass().getName());
        }
      }
    }
    List<InstanceGroupManagerAutoHealingPolicy> autoHealingPolicy = null;
    if (autoHealingHealthCheck != null) {
      InstanceGroupManagerAutoHealingPolicy policy = new InstanceGroupManagerAutoHealingPolicy();
      policy.setHealthCheck(autoHealingHealthCheck.getSelfLink());
      if (description.getAutoHealingPolicy() != null) {
        policy.setInitialDelaySec(description.getAutoHealingPolicy().getInitialDelaySec());
      }
      autoHealingPolicy = List.of(policy);
    }

    // maxUnavailable is retained on the Spinnaker description for API compatibility, but
    // stable Compute v1 autoHealingPolicies only supports healthCheck/initialDelaySec.
    // maxUnavailable belongs to updatePolicy and must not be sent in this patch body.
    return autoHealingPolicy;
  }

  protected InstanceGroupManager buildInstanceGroupFromInput(
      BasicGoogleDeployDescription description,
      String serverGroupName,
      String instanceTemplateUrl,
      List<String> targetPools,
      List<InstanceGroupManagerAutoHealingPolicy> autoHealingPolicy) {
    return new InstanceGroupManager()
        .setName(serverGroupName)
        .setBaseInstanceName(serverGroupName)
        .setInstanceTemplate(instanceTemplateUrl)
        .setTargetSize(description.getTargetSize())
        .setTargetPools(targetPools)
        .setAutoHealingPolicies(autoHealingPolicy);
  }

  protected void setNamedPortsToInstanceGroup(
      BasicGoogleDeployDescription description,
      LoadBalancerInfo lbInfo,
      InstanceGroupManager instanceGroupManager) {
    if (description.getSource() != null
        && (hasBackedServiceFromInput(description, lbInfo)
            || !CollectionUtils.isEmpty(lbInfo.getInternalHttpLoadBalancers())
            || !CollectionUtils.isEmpty(lbInfo.getExternalHttpLoadBalancers()))
        && (description.getLoadBalancingPolicy() != null
            || (description.getSource() != null
                && StringUtils.isNotBlank(description.getSource().getServerGroupName())))) {
      List<NamedPort> namedPorts = new ArrayList<>();
      String sourceGroupName = description.getSource().getServerGroupName();

      // Note: this favors the explicitly specified load balancing policy over the source server
      // group.
      if (StringUtils.isNotBlank(sourceGroupName) && description.getLoadBalancingPolicy() == null) {
        GoogleServerGroup.View sourceServerGroup =
            googleClusterProvider.getServerGroup(
                description.getAccountName(), description.getSource().getRegion(), sourceGroupName);
        if (sourceServerGroup == null) {
          log.warn(
              String.format(
                  "Could not locate source server group %s to update named port.",
                  sourceGroupName));
        } else {
          namedPorts =
              sourceServerGroup.getNamedPorts().entrySet().stream()
                  .map(entry -> new NamedPort().setName(entry.getKey()).setPort(entry.getValue()))
                  .collect(Collectors.toList());
        }
      } else {
        if (description.getLoadBalancingPolicy().getNamedPorts() != null) {
          namedPorts = description.getLoadBalancingPolicy().getNamedPorts();
        } else if (description.getLoadBalancingPolicy().getListeningPort() != null) {
          log.warn(
              "Deriving named ports from deprecated 'listeningPort' attribute. Please update your deploy description to use 'namedPorts'.");
          namedPorts.add(
              new NamedPort()
                  .setName(GoogleHttpLoadBalancingPolicy.HTTP_DEFAULT_PORT_NAME)
                  .setPort(description.getLoadBalancingPolicy().getListeningPort()));
        }
      }

      if (namedPorts.isEmpty()) {
        log.warn(
            "Could not locate named port on either load balancing policy or source server group. Setting default named port.");
        namedPorts.add(
            new NamedPort()
                .setName(GoogleHttpLoadBalancingPolicy.HTTP_DEFAULT_PORT_NAME)
                .setPort(GoogleHttpLoadBalancingPolicy.getHTTP_DEFAULT_PORT()));
      }
      instanceGroupManager.setNamedPorts(namedPorts);
    }
  }

  protected void createInstanceGroupManagerFromInput(
      BasicGoogleDeployDescription description,
      InstanceGroupManager instanceGroupManager,
      LoadBalancerInfo lbInfo,
      String serverGroupName,
      String region,
      Task task)
      throws IOException {
    createInstanceGroupManagerFromInput(
        description, instanceGroupManager, lbInfo, serverGroupName, region, null, task);
  }

  /**
   * @param templateDisks the disks of the instance template backing this server group; required to
   *     resolve instance flexibility selection disk overrides, may be null otherwise.
   */
  protected void createInstanceGroupManagerFromInput(
      BasicGoogleDeployDescription description,
      InstanceGroupManager instanceGroupManager,
      LoadBalancerInfo lbInfo,
      String serverGroupName,
      String region,
      @Nullable List<AttachedDisk> templateDisks,
      Task task)
      throws IOException {
    if (Boolean.TRUE.equals(description.getRegional())) {
      setDistributionPolicyToInstanceGroup(description, instanceGroupManager);
      applyInstanceSelectionDiskOverrides(description, instanceGroupManager, templateDisks);
      GoogleRmigRedistributionContract.enforce(instanceGroupManager);
      String targetLink =
          createRegionalInstanceGroupManagerAndWait(
              description, lbInfo, serverGroupName, region, instanceGroupManager, task);
      createRegionalAutoscaler(description, serverGroupName, targetLink, region, task);
    } else {
      String targetLink =
          createInstanceGroupManagerAndWait(
              description, lbInfo, serverGroupName, instanceGroupManager, task);
      createAutoscaler(description, serverGroupName, targetLink, task);
    }
  }

  protected void setDistributionPolicyToInstanceGroup(
      BasicGoogleDeployDescription description, InstanceGroupManager instanceGroupManager) {
    if (description.getDistributionPolicy() != null) {
      DistributionPolicy distributionPolicy = new DistributionPolicy();

      if (Boolean.TRUE.equals(description.getSelectZones())
          && !CollectionUtils.isEmpty(description.getDistributionPolicy().getZones())) {
        log.info(
            String.format(
                "Configuring explicit zones selected for regional server group: %s",
                String.join(", ", description.getDistributionPolicy().getZones())));
        List<DistributionPolicyZoneConfiguration> selectedZones =
            description.getDistributionPolicy().getZones().stream()
                .map(
                    it ->
                        new DistributionPolicyZoneConfiguration()
                            .setZone(
                                GCEUtil.buildZoneUrl(
                                    description.getCredentials().getProject(), it)))
                .collect(Collectors.toList());
        distributionPolicy.setZones(selectedZones);
      }

      if (StringUtils.isNotBlank(description.getDistributionPolicy().getTargetShape())) {
        // Canonicalize before the GCP call so Deck/API casing and whitespace cannot produce
        // rejected or inconsistently stored distribution shapes.
        distributionPolicy.setTargetShape(
            GCEUtil.canonicalizeTargetShape(description.getDistributionPolicy().getTargetShape()));
      }

      if (!CollectionUtils.isEmpty(distributionPolicy.getZones())
          || StringUtils.isNotBlank(distributionPolicy.getTargetShape())) {
        instanceGroupManager.setDistributionPolicy(distributionPolicy);
      }
    }
    setInstanceFlexibilityPolicyToInstanceGroup(description, instanceGroupManager);
  }

  /**
   * Maps the Spinnaker flexibility policy model to the GCE v1 {@code
   * InstanceGroupManagerInstanceFlexibilityPolicy}. Malformed entries (null key, null selection, or
   * empty machineTypes) are silently filtered out as a defense-in-depth measure. Rank is optional
   * for one or multiple selections; omitted ranks are left unset so GCP applies equal/default
   * preference.
   *
   * @see <a href="https://cloud.google.com/compute/docs/reference/rest/v1/instanceGroupManagers">
   *     InstanceGroupManager resource — instanceFlexibilityPolicy field (v1)</a>
   * @see <a
   *     href="https://cloud.google.com/compute/docs/instance-groups/about-instance-flexibility">
   *     Instance flexibility policy constraints (GCP docs)</a>
   */
  protected void setInstanceFlexibilityPolicyToInstanceGroup(
      BasicGoogleDeployDescription description, InstanceGroupManager instanceGroupManager) {
    if (description.getInstanceFlexibilityPolicy() == null) {
      return;
    }
    if (!Boolean.TRUE.equals(description.getRegional())) {
      log.warn(
          "Instance flexibility policy is only supported for regional MIGs; skipping for {}",
          description.getApplication());
      return;
    }
    Map<
            String,
            com.netflix.spinnaker.clouddriver.google.model.GoogleInstanceFlexibilityPolicy
                .InstanceSelection>
        rawSelections = description.getInstanceFlexibilityPolicy().getInstanceSelections();
    if (rawSelections == null || rawSelections.isEmpty()) {
      return;
    }
    int totalEntries = rawSelections.size();
    Map<String, InstanceGroupManagerInstanceFlexibilityPolicyInstanceSelection> selections =
        rawSelections.entrySet().stream()
            .filter(entry -> entry.getKey() != null)
            .filter(entry -> entry.getValue() != null)
            .filter(entry -> !CollectionUtils.isEmpty(entry.getValue().getMachineTypes()))
            .collect(
                Collectors.toMap(
                    Map.Entry::getKey,
                    entry -> {
                      InstanceGroupManagerInstanceFlexibilityPolicyInstanceSelection selection =
                          new InstanceGroupManagerInstanceFlexibilityPolicyInstanceSelection()
                              .setMachineTypes(
                                  entry.getValue().getMachineTypes().stream()
                                      .map(
                                          machineType ->
                                              machineType == null ? null : machineType.trim())
                                      .collect(Collectors.toList()));
                      // Omit null rank so the serialized GCP body does not send an explicit null.
                      if (entry.getValue().getRank() != null) {
                        selection.setRank(entry.getValue().getRank());
                      }
                      if (StringUtils.isNotBlank(entry.getValue().getMinCpuPlatform())) {
                        selection.setMinCpuPlatform(entry.getValue().getMinCpuPlatform().trim());
                      }
                      return selection;
                    }));
    int droppedEntries = totalEntries - selections.size();
    if (droppedEntries > 0) {
      log.warn(
          "Dropped {} of {} instance flexibility selections due to null key, null value, "
              + "or empty machineTypes",
          droppedEntries,
          totalEntries);
    }
    if (selections.isEmpty()) {
      return;
    }
    InstanceGroupManagerInstanceFlexibilityPolicy flexPolicy =
        new InstanceGroupManagerInstanceFlexibilityPolicy();
    flexPolicy.setInstanceSelections(selections);
    instanceGroupManager.setInstanceFlexibilityPolicy(flexPolicy);
    log.debug("Configured instance flexibility policy with {} selection groups", selections.size());
  }

  /**
   * Resolves per-selection disk overrides against the instance template disks and sets them on the
   * already-mapped GCE instance selections.
   *
   * <p>GCE replaces a template disk when an instance selection disk has the same {@code
   * deviceName}; otherwise it attaches an extra disk. Spinnaker generates template device names
   * from the server group name ({@code <serverGroup>-<index>}), so callers cannot know them up
   * front. Overrides therefore target a disk by {@code boot} or persistent-disk {@code index}, and
   * the full template disk is copied (source image, labels, auto-delete, device name) before
   * applying the overridden type/size.
   *
   * @see <a
   *     href="https://cloud.google.com/compute/docs/instance-groups/about-instance-flexibility">How
   *     minCpuPlatform and disks overrides work (GCP docs)</a>
   */
  protected void applyInstanceSelectionDiskOverrides(
      BasicGoogleDeployDescription description,
      InstanceGroupManager instanceGroupManager,
      @Nullable List<AttachedDisk> templateDisks) {
    if (description.getInstanceFlexibilityPolicy() == null
        || description.getInstanceFlexibilityPolicy().getInstanceSelections() == null
        || instanceGroupManager.getInstanceFlexibilityPolicy() == null
        || instanceGroupManager.getInstanceFlexibilityPolicy().getInstanceSelections() == null) {
      return;
    }
    Map<String, InstanceGroupManagerInstanceFlexibilityPolicyInstanceSelection> gceSelections =
        instanceGroupManager.getInstanceFlexibilityPolicy().getInstanceSelections();
    description
        .getInstanceFlexibilityPolicy()
        .getInstanceSelections()
        .forEach(
            (name, selection) -> {
              InstanceGroupManagerInstanceFlexibilityPolicyInstanceSelection gceSelection =
                  name == null ? null : gceSelections.get(name);
              if (gceSelection == null
                  || selection == null
                  || CollectionUtils.isEmpty(selection.getDisks())) {
                return;
              }
              if (templateDisks == null) {
                throw new IllegalArgumentException(
                    String.format(
                        "Instance selection '%s' defines disk overrides but the instance template"
                            + " disks are unavailable.",
                        name));
              }
              gceSelection.setDisks(
                  selection.getDisks().stream()
                      .map(override -> resolveDiskOverride(name, override, templateDisks))
                      .collect(Collectors.toList()));
            });
  }

  private static AttachedDisk resolveDiskOverride(
      String selectionName,
      com.netflix.spinnaker.clouddriver.google.model.GoogleInstanceFlexibilityPolicy.DiskOverride
          override,
      List<AttachedDisk> templateDisks) {
    List<AttachedDisk> persistentDisks =
        templateDisks.stream()
            .filter(disk -> !SCRATCH_DISK_TYPE.equalsIgnoreCase(disk.getType()))
            .collect(Collectors.toList());
    AttachedDisk target;
    if (Boolean.TRUE.equals(override.getBoot())) {
      target =
          persistentDisks.stream()
              .filter(disk -> Boolean.TRUE.equals(disk.getBoot()))
              .findFirst()
              .orElse(null);
    } else if (override.getIndex() != null
        && override.getIndex() >= 0
        && override.getIndex() < persistentDisks.size()) {
      target = persistentDisks.get(override.getIndex());
    } else {
      target = null;
    }
    if (target == null) {
      throw new IllegalArgumentException(
          String.format(
              "Instance selection '%s' disk override %s does not match any of the %d persistent"
                  + " disks of the instance template.",
              selectionName, override, persistentDisks.size()));
    }

    // Shallow copies: GenericJson#clone deep-copies nested values and fails on immutable maps
    // (e.g. labels), and only the top-level type/size fields are replaced here.
    AttachedDisk resolved = new AttachedDisk();
    resolved.putAll(target);
    AttachedDiskInitializeParams params = new AttachedDiskInitializeParams();
    if (target.getInitializeParams() != null) {
      params.putAll(target.getInitializeParams());
    }
    if (StringUtils.isNotBlank(override.getType())) {
      params.setDiskType(override.getType().trim());
    }
    if (override.getSizeGb() != null) {
      params.setDiskSizeGb(override.getSizeGb());
    }
    resolved.setInitializeParams(params);
    return resolved;
  }

  private void updateBackendServices(
      BasicGoogleDeployDescription description,
      LoadBalancerInfo lbInfo,
      String serverGroupName,
      List<BackendService> backendServicesToUpdate,
      Task task) {
    if (!Boolean.TRUE.equals(description.getDisableTraffic())
        && hasBackedServiceFromInput(description, lbInfo)) {
      backendServicesToUpdate.forEach(
          backendService -> {
            Operation backendServiceOperation =
                (Operation)
                    safeRetry.doRetry(
                        updateBackendServices(
                            description.getCredentials().getCompute(),
                            description.getCredentials().getProject(),
                            backendService.getName(),
                            backendService),
                        "Load balancer backend service",
                        task,
                        List.of(400, 412, 500, 503),
                        Collections.emptyList(),
                        Map.of(
                            "action",
                            "update",
                            "phase",
                            BASE_PHASE,
                            "operation",
                            "updateBackendServices",
                            TAG_SCOPE,
                            SCOPE_GLOBAL),
                        registry);
            if (backendServiceOperation != null) {
              task.updateStatus(
                  BASE_PHASE,
                  String.format(
                      "Waiting for backend service %s update to complete...",
                      backendService.getName()));

              if (googleDeployDefaults.getEnableAsyncOperationWait()) {
                // Wait for the global backend service update to complete
                googleOperationPoller.waitForGlobalOperation(
                    description.getCredentials().getCompute(),
                    description.getCredentials().getProject(),
                    backendServiceOperation.getName(),
                    null,
                    task,
                    "backend service " + backendService.getName(),
                    BASE_PHASE);
              }
            }

            task.updateStatus(
                BASE_PHASE,
                String.format(
                    "Done associating server group %s with backend service %s.",
                    serverGroupName, backendService.getName()));
          });
    }
  }

  private void updateRegionalBackendServices(
      BasicGoogleDeployDescription description,
      LoadBalancerInfo lbInfo,
      String serverGroupName,
      String region,
      List<BackendService> regionBackendServicesToUpdate,
      Task task) {
    if (!Boolean.TRUE.equals(description.getDisableTraffic())
        && (!lbInfo.internalLoadBalancers.isEmpty()
            || !lbInfo.internalHttpLoadBalancers.isEmpty()
            || !lbInfo.externalHttpLoadBalancers.isEmpty()
            || !lbInfo.regionalExternalNetworkLoadBalancers.isEmpty())) {
      regionBackendServicesToUpdate.forEach(
          backendService -> {
            Operation backendServiceOperation =
                (Operation)
                    safeRetry.doRetry(
                        updateBackendServices(
                            description.getCredentials().getCompute(),
                            description.getCredentials().getProject(),
                            backendService.getName(),
                            backendService,
                            region),
                        "Internal load balancer backend service",
                        task,
                        List.of(400, 412, 500, 503),
                        Collections.emptyList(),
                        Map.of(
                            "action",
                            "update",
                            "phase",
                            BASE_PHASE,
                            "operation",
                            "updateRegionBackendServices",
                            TAG_SCOPE,
                            SCOPE_REGIONAL,
                            TAG_REGION,
                            region),
                        registry);
            if (backendServiceOperation != null) {
              task.updateStatus(
                  BASE_PHASE,
                  String.format(
                      "Waiting for regional backend service %s update to complete...",
                      backendService.getName()));

              if (googleDeployDefaults.getEnableAsyncOperationWait()) {
                // Wait for the regional backend service update to complete
                googleOperationPoller.waitForRegionalOperation(
                    description.getCredentials().getCompute(),
                    description.getCredentials().getProject(),
                    region,
                    backendServiceOperation.getName(),
                    null,
                    task,
                    "backend service " + backendService.getName(),
                    BASE_PHASE);
              }
            }

            task.updateStatus(
                BASE_PHASE,
                String.format(
                    "Done associating server group %s with backend service %s.",
                    serverGroupName, backendService.getName()));
          });
    }
  }

  /**
   * Retrieves a global backend service, retrying transient GCE errors (e.g. 503 backendError).
   *
   * @throws IOException if the backend service does not exist (404), so callers can skip it
   * @throws GoogleOperationException if the request still fails after retries, or fails with a
   *     non-retryable error other than 404
   */
  protected BackendService getBackendServiceFromProvider(
      GoogleNamedAccountCredentials credentials, String backendServiceName) throws IOException {
    return getBackendServiceWithRetry(
        "Backend service " + backendServiceName,
        Map.of(
            "action",
            "get",
            "phase",
            BASE_PHASE,
            "operation",
            "compute.backendServices.get",
            TAG_SCOPE,
            SCOPE_GLOBAL),
        () ->
            timeExecute(
                credentials
                    .getCompute()
                    .backendServices()
                    .get(credentials.getProject(), backendServiceName),
                "compute.backendServices.get",
                TAG_SCOPE,
                SCOPE_GLOBAL));
  }

  /**
   * Retrieves a regional backend service, retrying transient GCE errors (e.g. 503 backendError).
   *
   * @throws IOException if the backend service does not exist (404), so callers can skip it
   * @throws GoogleOperationException if the request still fails after retries, or fails with a
   *     non-retryable error other than 404
   */
  protected BackendService getRegionBackendServiceFromProvider(
      GoogleNamedAccountCredentials credentials, String region, String backendServiceName)
      throws IOException {
    return getBackendServiceWithRetry(
        "Region backend service " + backendServiceName,
        Map.of(
            "action",
            "get",
            "phase",
            BASE_PHASE,
            "operation",
            "compute.regionBackendServices.get",
            TAG_SCOPE,
            SCOPE_REGIONAL,
            TAG_REGION,
            region),
        () ->
            timeExecute(
                credentials
                    .getCompute()
                    .regionBackendServices()
                    .get(credentials.getProject(), region, backendServiceName),
                "compute.regionBackendServices.get",
                TAG_SCOPE,
                SCOPE_REGIONAL,
                TAG_REGION,
                region));
  }

  @FunctionalInterface
  private interface BackendServiceRequest {
    BackendService execute() throws IOException;
  }

  private BackendService getBackendServiceWithRetry(
      String resource, Map<String, String> tags, BackendServiceRequest request) throws IOException {
    try {
      return safeRetry.doRetry(
          new Closure<BackendService>(this, this) {
            @Override
            public BackendService call() {
              try {
                return request.execute();
              } catch (IOException e) {
                // SafeRetry unwraps UncheckedIOException, so retry codes still apply.
                throw new UncheckedIOException(e);
              }
            }
          },
          resource,
          null,
          GCEUtil.TRANSIENT_READ_RETRY_ERROR_CODES,
          Collections.emptyList(),
          tags,
          registry);
    } catch (GoogleOperationException e) {
      if (e.getCause() instanceof GoogleApiException.NotFoundException) {
        // Keep the existing behavior for missing backend services: the caller logs and skips them.
        throw (IOException) e.getCause();
      }
      throw e;
    }
  }

  private String createInstanceTemplateAndWait(
      GoogleNamedAccountCredentials credentials, InstanceTemplate template, Task task)
      throws IOException {
    Operation instanceTemplateCreateOperation =
        timeExecute(
            credentials.getCompute().instanceTemplates().insert(credentials.getProject(), template),
            "compute.instanceTemplates.insert",
            TAG_SCOPE,
            SCOPE_GLOBAL);
    String instanceTemplateUrl = instanceTemplateCreateOperation.getTargetLink();

    // Before building the managed instance group we must check and wait until the instance template
    // is built.
    googleOperationPoller.waitForGlobalOperation(
        credentials.getCompute(),
        credentials.getProject(),
        instanceTemplateCreateOperation.getName(),
        null,
        task,
        "instance template " + GCEUtil.getLocalName(instanceTemplateUrl),
        BASE_PHASE);
    return instanceTemplateUrl;
  }

  /**
   * Returns whether dependent backend-service or autoscaler operations require the MIG insert to
   * complete first. An omitted {@code disableTraffic} value preserves the traffic-enabled default.
   */
  protected boolean shouldWaitForInstanceGroupManagerCreation(
      BasicGoogleDeployDescription description, LoadBalancerInfo lbInfo) {
    return autoscalerIsSpecified(description)
        || (!Boolean.TRUE.equals(description.getDisableTraffic())
            && hasBackedServiceFromInput(description, lbInfo));
  }

  protected String createRegionalInstanceGroupManagerAndWait(
      BasicGoogleDeployDescription description,
      LoadBalancerInfo lbInfo,
      String serverGroupName,
      String region,
      InstanceGroupManager instanceGroupManager,
      Task task)
      throws IOException {
    Operation migCreateOperation =
        timeExecute(
            description
                .getCredentials()
                .getCompute()
                .regionInstanceGroupManagers()
                .insert(description.getCredentials().getProject(), region, instanceGroupManager),
            "compute.regionInstanceGroupManagers.insert",
            TAG_SCOPE,
            SCOPE_REGIONAL,
            TAG_REGION,
            region);

    if (shouldWaitForInstanceGroupManagerCreation(description, lbInfo)) {
      // Before updating the Backend Services or creating the Autoscaler we must wait until the
      // managed instance group is created.
      googleOperationPoller.waitForRegionalOperation(
          description.getCredentials().getCompute(),
          description.getCredentials().getProject(),
          region,
          migCreateOperation.getName(),
          null,
          task,
          String.format("managed instance group %s", serverGroupName),
          BASE_PHASE);
    }
    return migCreateOperation.getTargetLink();
  }

  protected void createRegionalAutoscaler(
      BasicGoogleDeployDescription description,
      String serverGroupName,
      String targetLink,
      String region,
      Task task)
      throws IOException {
    if (autoscalerIsSpecified(description)) {
      task.updateStatus(
          BASE_PHASE, String.format("Creating regional autoscaler for %s...", serverGroupName));

      // Build autoscaler configuration from the deployment description
      // The autoscaler will manage the instance group created above (targetLink)
      Autoscaler autoscaler =
          GCEUtil.buildAutoscaler(serverGroupName, targetLink, description.getAutoscalingPolicy());

      Operation autoscalerOperation =
          timeExecute(
              description
                  .getCredentials()
                  .getCompute()
                  .regionAutoscalers()
                  .insert(description.getCredentials().getProject(), region, autoscaler),
              "compute.regionAutoscalers.insert",
              TAG_SCOPE,
              SCOPE_REGIONAL,
              TAG_REGION,
              region);

      if (googleDeployDefaults.getEnableAsyncOperationWait()) {
        // Wait for regional autoscaler creation to complete before proceeding with deployment
        googleOperationPoller.waitForRegionalOperation(
            description.getCredentials().getCompute(),
            description.getCredentials().getProject(),
            region,
            autoscalerOperation.getName(),
            null,
            task,
            "regional autoscaler " + serverGroupName,
            BASE_PHASE);
      }
    }
  }

  protected String createInstanceGroupManagerAndWait(
      BasicGoogleDeployDescription description,
      LoadBalancerInfo lbInfo,
      String serverGroupName,
      InstanceGroupManager instanceGroupManager,
      Task task)
      throws IOException {
    Operation createOperation =
        timeExecute(
            description
                .getCredentials()
                .getCompute()
                .instanceGroupManagers()
                .insert(
                    description.getCredentials().getProject(),
                    description.getZone(),
                    instanceGroupManager),
            "compute.instanceGroupManagers.insert",
            TAG_SCOPE,
            SCOPE_ZONAL,
            TAG_ZONE,
            description.getZone());

    if (shouldWaitForInstanceGroupManagerCreation(description, lbInfo)) {
      // Before updating the Backend Services or creating the Autoscaler we must wait until the
      // managed instance group is created.
      googleOperationPoller.waitForZonalOperation(
          description.getCredentials().getCompute(),
          description.getCredentials().getProject(),
          description.getZone(),
          createOperation.getName(),
          null,
          task,
          String.format("managed instance group %s", serverGroupName),
          BASE_PHASE);
    }
    return createOperation.getTargetLink();
  }

  protected void createAutoscaler(
      BasicGoogleDeployDescription description,
      String serverGroupName,
      String targetLink,
      Task task)
      throws IOException {
    if (autoscalerIsSpecified(description)) {
      task.updateStatus(
          BASE_PHASE, String.format("Creating zonal autoscaler for %s...", serverGroupName));

      // Build autoscaler configuration from the deployment description
      // The autoscaler will manage the instance group created above (targetLink)
      Autoscaler autoscaler =
          GCEUtil.buildAutoscaler(serverGroupName, targetLink, description.getAutoscalingPolicy());

      Operation autoscalerOperation =
          timeExecute(
              description
                  .getCredentials()
                  .getCompute()
                  .autoscalers()
                  .insert(
                      description.getCredentials().getProject(), description.getZone(), autoscaler),
              "compute.autoscalers.insert",
              TAG_SCOPE,
              SCOPE_ZONAL,
              TAG_ZONE,
              description.getZone());

      if (googleDeployDefaults.getEnableAsyncOperationWait()) {
        // Wait for zonal autoscaler creation to complete before proceeding with deployment
        googleOperationPoller.waitForZonalOperation(
            description.getCredentials().getCompute(),
            description.getCredentials().getProject(),
            description.getZone(),
            autoscalerOperation.getName(),
            null,
            task,
            "autoscaler " + serverGroupName,
            BASE_PHASE);
      }
    }
  }

  /**
   * Creates a closure to update global backend services with new instance groups.
   *
   * <p>Per Google Cloud documentation: "Backend service operations are asynchronous and return an
   * Operation resource. You can use an operation resource to manage asynchronous API requests.
   * Operations can be global, regional or zonal. For global operations, use the globalOperations
   * resource."
   *
   * <p>The returned Operation object must be polled until completion to ensure the backend service
   * update has been fully applied before proceeding with subsequent deployment steps. This prevents
   * race conditions where health checks or traffic routing occurs before the backend service knows
   * about the new instance group.
   *
   * @param compute GCP Compute API client
   * @param project GCP project ID
   * @param backendServiceName Name of the backend service to update
   * @param backendService Backend service configuration with new backends to add
   * @return Closure that returns an Operation object for the update request
   */
  private Closure updateBackendServices(
      Compute compute, String project, String backendServiceName, BackendService backendService) {
    return new Closure<>(this, this) {
      @Override
      public Object call() {
        BackendService serviceToUpdate = null;
        try {
          serviceToUpdate =
              timeExecute(
                  compute.backendServices().get(project, backendServiceName),
                  "compute.backendServices.get",
                  TAG_SCOPE,
                  SCOPE_GLOBAL);
        } catch (IOException e) {
          log.error(
              "Failed to retrieve backend service {}: {}", backendServiceName, e.getMessage());
        }
        if (serviceToUpdate == null) {
          throw new SpinnakerException(
              "Unable to find a service to update LIKELY to retrieval of backend service information OR a mismatch between project/backend service name.  Check clouddriver logs look for errors, or check your configuration.");
        }
        if (serviceToUpdate.getBackends() == null) {
          serviceToUpdate.setBackends(new ArrayList<>());
        }

        // Add the new backend (instance group) to the existing backend service configuration.
        // This allows the load balancer to route traffic to instances in the new server group.
        BackendService finalServiceToUpdate = serviceToUpdate;
        backendService.getBackends().forEach(it -> finalServiceToUpdate.getBackends().add(it));

        // Deduplicate backends by group URL to avoid adding the same instance group multiple times.
        Set<String> seenGroup = new HashSet<>();
        List<Backend> uniqueBackends =
            serviceToUpdate.getBackends().stream()
                .filter(backend -> seenGroup.add(backend.getGroup()))
                .collect(Collectors.toList());
        serviceToUpdate.setBackends(uniqueBackends);

        // Execute the backend service update and return the Operation for async polling.
        // The caller can use this Operation to wait until the update is fully applied.
        try {
          return timeExecute(
              compute.backendServices().update(project, backendServiceName, serviceToUpdate),
              "compute.backendServices.update",
              TAG_SCOPE,
              SCOPE_GLOBAL);
        } catch (IOException e) {
          log.error("Failed to update backend service {}: {}", backendServiceName, e.getMessage());
          throw new UncheckedIOException(e);
        }
      }
    };
  }

  /**
   * Creates a closure to update regional backend services with new instance groups.
   *
   * <p>Regional backend services are used by internal passthrough, internal/external managed
   * HTTP(S), and regional external passthrough load balancers. The returned Operation object must
   * be polled until completion to ensure the backend service update has been fully applied before
   * proceeding with subsequent deployment steps.
   *
   * @param compute GCP Compute API client
   * @param project GCP project ID
   * @param backendServiceName Name of the regional backend service to update
   * @param backendService Backend service configuration with new backends to add
   * @param region GCP region where the backend service is located
   * @return Closure that returns the update Operation. A failed update request is rethrown as an
   *     {@link UncheckedIOException} so the surrounding safe-retry wrapper can retry it; once
   *     retries are exhausted, or for a non-retryable error, the deploy fails
   */
  private Closure updateBackendServices(
      Compute compute,
      String project,
      String backendServiceName,
      BackendService backendService,
      String region) {
    return new Closure<>(this, this) {
      @Override
      public Object call() {
        BackendService serviceToUpdate = null;
        try {
          serviceToUpdate =
              timeExecute(
                  compute.regionBackendServices().get(project, region, backendServiceName),
                  "compute.regionBackendServices.get",
                  TAG_SCOPE,
                  SCOPE_REGIONAL,
                  TAG_REGION,
                  region);
        } catch (IOException e) {
          log.error(
              "Failed to retrieve regional backend service {}: {}",
              backendServiceName,
              e.getMessage());
        }
        if (serviceToUpdate == null) {
          throw new SpinnakerException(
              "Failed to find a service to update.  This is likely due to a fialure to talk to GCP OR a mismatch on the configuration OR some other failure.  Check logs to see if there are errors from clouddriver");
        }
        if (serviceToUpdate.getBackends() == null) {
          serviceToUpdate.setBackends(new ArrayList<>());
        }

        // Add the new backend (instance group) to the existing regional backend service
        // configuration.
        // Regional backend services handle internal load balancer traffic within the specified
        // region.
        BackendService finalServiceToUpdate = serviceToUpdate;
        backendService.getBackends().forEach(it -> finalServiceToUpdate.getBackends().add(it));

        // Deduplicate backends by group URL to ensure each instance group is only added once.
        Set<String> seenGroup = new HashSet<>();
        List<Backend> uniqueBackends =
            serviceToUpdate.getBackends().stream()
                .filter(backend -> seenGroup.add(backend.getGroup()))
                .collect(Collectors.toList());
        serviceToUpdate.setBackends(uniqueBackends);

        // Execute the regional backend service update and return the Operation for async polling.
        // The Operation allows the caller to wait for the update to complete before proceeding.
        try {
          return timeExecute(
              compute
                  .regionBackendServices()
                  .update(project, region, backendServiceName, serviceToUpdate),
              "compute.regionBackendServices.update",
              TAG_SCOPE,
              SCOPE_REGIONAL,
              TAG_REGION,
              region);
        } catch (IOException e) {
          log.error(
              "Failed to update regional backend service {}: {}",
              backendServiceName,
              e.getMessage());
          throw new UncheckedIOException(e);
        }
      }
    };
  }

  @Override
  public boolean handles(DeployDescription description) {
    return description instanceof BasicGoogleDeployDescription;
  }

  @Override
  public MeterRegistry getRegistry() {
    return registry;
  }

  @Data
  public static class LoadBalancerInfo {
    List<String> targetPools = new ArrayList<>();
    List<GoogleLoadBalancerView> internalLoadBalancers = new ArrayList<>();
    List<GoogleLoadBalancerView> internalHttpLoadBalancers = new ArrayList<>();
    List<GoogleLoadBalancerView> externalHttpLoadBalancers = new ArrayList<>();
    List<GoogleLoadBalancerView> regionalExternalNetworkLoadBalancers = new ArrayList<>();
    List<GoogleLoadBalancerView> sslLoadBalancers = new ArrayList<>();
    List<GoogleLoadBalancerView> tcpLoadBalancers = new ArrayList<>();
  }

  static class GoogleInstanceTemplate implements GoogleLabeledResource {
    Map<String, String> labels;

    @Override
    public Map<String, String> getLabels() {
      return labels;
    }
  }

  @PostConstruct
  void logEnableAsyncOperationWaitWarning() {
    if (googleDeployDefaults.getEnableAsyncOperationWait()) {
      log.warn(
          "[enableAsyncOperationWait]: If you see unjustified long waits or other issues caused by this flag, "
              + "please drop a note in Spinnaker Slack or open a GitHub Issue with the related details.");
    }
  }
}
