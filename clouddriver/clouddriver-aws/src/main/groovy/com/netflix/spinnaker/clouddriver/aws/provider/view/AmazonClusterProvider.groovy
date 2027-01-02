/*
 * Copyright 2014 Netflix, Inc.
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

package com.netflix.spinnaker.clouddriver.aws.provider.view

import software.amazon.awssdk.services.autoscaling.model.LifecycleState
import com.netflix.frigga.ami.AppVersion
import com.netflix.spinnaker.cats.cache.Cache
import com.netflix.spinnaker.cats.cache.CacheData
import com.netflix.spinnaker.cats.cache.CacheFilter
import com.netflix.spinnaker.cats.cache.RelationshipCacheFilter
import com.netflix.spinnaker.clouddriver.aws.AmazonCloudProvider
import com.netflix.spinnaker.clouddriver.aws.data.Keys
import com.netflix.spinnaker.clouddriver.aws.model.*
import com.netflix.spinnaker.clouddriver.aws.provider.AwsProvider
import com.netflix.spinnaker.clouddriver.core.provider.agent.ExternalHealthProvider
import com.netflix.spinnaker.clouddriver.model.ClusterProvider
import com.netflix.spinnaker.clouddriver.model.ServerGroupProvider
import groovy.util.logging.Slf4j
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

import static com.netflix.spinnaker.clouddriver.core.provider.agent.Namespace.*

@Slf4j
@Component
class AmazonClusterProvider implements ClusterProvider<AmazonCluster>, ServerGroupProvider {

  private final AmazonCloudProvider amazonCloudProvider
  private final Cache cacheView
  private final AwsProvider awsProvider

  @Autowired(required = false)
  List<ExternalHealthProvider> externalHealthProviders

  @Value('${default.build.host:http://builds.netflix.com/}')
  String defaultBuildHost

  @Value('${sql.cache.enabled:false}')
  Boolean sqlEnabled

  @Autowired
  AmazonClusterProvider(AmazonCloudProvider amazonCloudProvider, Cache cacheView, AwsProvider awsProvider) {
    this.amazonCloudProvider = amazonCloudProvider
    this.cacheView = cacheView
    this.awsProvider = awsProvider
  }

  @Override
  Map<String, Set<AmazonCluster>> getClusters() {
    Collection<CacheData> clusterData = cacheView.getAll(CLUSTERS.ns)
    Collection<AmazonCluster> clusters = translateClusters(clusterData, false)
    mapResponse(clusters)
  }

  @Override
  Map<String, Set<AmazonCluster>> getClusterSummaries(String applicationName) {
    getClusters0(applicationName, false)
  }

  @Override
  Map<String, Set<AmazonCluster>> getClusterDetails(String applicationName) {
    getClusters0(applicationName, true)
  }

  @Override
  AmazonServerGroup getServerGroup(String account, String region, String name, boolean includeDetails) {
    String serverGroupKey = Keys.getServerGroupKey(name, account, region)
    CacheData serverGroupData = cacheView.get(SERVER_GROUPS.ns, serverGroupKey)
    if (serverGroupData == null) {
      return null
    }

    def asg = serverGroupData.attributes["asg"]
    def serverGroup = new AmazonServerGroup(serverGroupData.attributes)

    CacheData launchTemplate = null
    CacheData launchConfig = null
    Map<String, Object> ltSpec = serverGroup.getLaunchTemplateSpecification()
    if (ltSpec) {
      String launchTemplateName = ltSpec.get('launchTemplateName')
      launchTemplate = cacheView.get(LAUNCH_TEMPLATES.ns, Keys.getLaunchTemplateKey(launchTemplateName, account, region))
    } else {
      String launchConfigKey = Keys.getLaunchConfigKey(serverGroupData.attributes['launchConfigName'] as String, account, region)
      launchConfig = cacheView.get(LAUNCH_CONFIGS.ns, launchConfigKey)
    }

    String imageKey = applyLaunchSettings(serverGroup, launchTemplate, launchConfig, account, region)
    applyImage(serverGroup, imageKey ? cacheView.get(IMAGES.ns, imageKey, RelationshipCacheFilter.none()) : null)

    serverGroup.accountName = account

    if (includeDetails) {
      Set<String> asgInstances = getAsgInstanceKeys(asg, account, region)
      Closure<Boolean> instanceFilter = { rel ->
        return (asgInstances == null || asgInstances.contains(rel))
      }
      serverGroup.instances = translateInstances(resolveRelationshipData(serverGroupData, INSTANCES.ns, instanceFilter, RelationshipCacheFilter.none())).values()
    } else {
      serverGroup.instances = []
    }

    serverGroup
  }

  @Override
  AmazonServerGroup getServerGroup(String account, String region, String name) {
    return getServerGroup(account, region, name, true)
  }

  @Override
  String getCloudProviderId() {
    return amazonCloudProvider.id
  }

  @Override
  boolean supportsMinimalClusters() {
    return true
  }

  private static Map<String, Set<AmazonCluster>> mapResponse(Collection<AmazonCluster> clusters) {
    clusters.groupBy { it.accountName }.collectEntries { k, v -> [k, new HashSet(v)] }
  }

  private static Set<String> getAsgInstanceKeys(Map asg, String account, String region) {
    asg?.instances?.inject(new HashSet<String>()) { Set instances, Map instance ->
      instances.add(Keys.getInstanceKey(instance.instanceId, account, region))
      return instances
    } ?: []
  }

  private static Map<String, AmazonLoadBalancer> translateLoadBalancers(Collection<CacheData> loadBalancerData) {
    loadBalancerData.collectEntries { loadBalancerEntry ->
      Map<String, String> lbKey = Keys.parse(loadBalancerEntry.id)
      [(loadBalancerEntry.id): new AmazonLoadBalancer(name: lbKey.loadBalancer, account: lbKey.account, region: lbKey.region)]
    }
  }

  private static Map<String, AmazonTargetGroup> translateTargetGroups(Collection<CacheData> targetGroupData) {
    targetGroupData.collectEntries { targetGroupEntry ->
      Map<String, String> tgKey = Keys.parse(targetGroupEntry.id)
      [(targetGroupEntry.id): new AmazonTargetGroup(name: tgKey.loadBalancer, account: tgKey.account, region: tgKey.region)]
    }
  }

  private Collection<AmazonCluster> allClustersByApplication(String application) {
    // TODO: only supports the equiv of includeDetails=true, consider adding support for the inverse

    List<String> toFetch = [CLUSTERS.ns, SERVER_GROUPS.ns, LAUNCH_CONFIGS.ns, INSTANCES.ns, LAUNCH_TEMPLATES.ns]
    Map<String, CacheFilter> filters = [:]
    filters[SERVER_GROUPS.ns] = RelationshipCacheFilter.include(INSTANCES.ns, LAUNCH_CONFIGS.ns, LAUNCH_TEMPLATES.ns)
    filters[LAUNCH_CONFIGS.ns] = RelationshipCacheFilter.include(IMAGES.ns)
    filters[LAUNCH_TEMPLATES.ns] = RelationshipCacheFilter.none()
    filters[INSTANCES.ns] = RelationshipCacheFilter.include(SERVER_GROUPS.ns)

    def cacheResults = cacheView.getAllByApplication(toFetch, application, filters)

    // lbs and images can span applications and can't currently be indexed by app
    Collection<CacheData> allLoadBalancers = resolveRelationshipDataForCollection(
      cacheResults[CLUSTERS.ns],
      LOAD_BALANCERS.ns,
      RelationshipCacheFilter.none()
    )
    Collection<CacheData> allTargetGroups = resolveRelationshipDataForCollection(
      cacheResults[CLUSTERS.ns],
      TARGET_GROUPS.ns,
      RelationshipCacheFilter.none()
    )

    Map<String, AmazonLoadBalancer> loadBalancers = translateLoadBalancers(allLoadBalancers)
    Map<String, AmazonTargetGroup> targetGroups = translateTargetGroups(allTargetGroups)
    Map<String, AmazonServerGroup> serverGroups = translateServerGroups(
      cacheResults[SERVER_GROUPS.ns],
      cacheResults[INSTANCES.ns],
      cacheResults[LAUNCH_CONFIGS.ns],
      cacheResults[LAUNCH_TEMPLATES.ns]
    )

    Collection<AmazonCluster> clusters = cacheResults[CLUSTERS.ns].collect { clusterData ->
      Map<String, String> clusterKey = Keys.parse(clusterData.id)

      AmazonCluster cluster = new AmazonCluster()
      cluster.accountName = clusterKey.account
      cluster.name = clusterKey.cluster

      cluster.serverGroups = clusterData.relationships[SERVER_GROUPS.ns]?.findResults { serverGroups.get(it) }
      cluster.loadBalancers = clusterData.relationships[LOAD_BALANCERS.ns]?.findResults { loadBalancers.get(it) }
      cluster.targetGroups = clusterData.relationships[TARGET_GROUPS.ns]?.findResults { targetGroups.get(it) }

      cluster
    }

    return clusters
  }

  private Collection<AmazonCluster> translateClusters(Collection<CacheData> clusterData, boolean includeDetails) {

    Map<String, AmazonLoadBalancer> loadBalancers
    Map<String, AmazonTargetGroup> targetGroups
    Map<String, AmazonServerGroup> serverGroups

    if (includeDetails) {
      Collection<CacheData> allLoadBalancers = resolveRelationshipDataForCollection(clusterData, LOAD_BALANCERS.ns)
      Collection<CacheData> allTargetGroups = resolveRelationshipDataForCollection(clusterData, TARGET_GROUPS.ns)
      Collection<CacheData> allServerGroups = resolveRelationshipDataForCollection(
        clusterData, SERVER_GROUPS.ns, RelationshipCacheFilter.include(INSTANCES.ns, LAUNCH_CONFIGS.ns, LAUNCH_TEMPLATES.ns))

      loadBalancers = translateLoadBalancers(allLoadBalancers)
      targetGroups = translateTargetGroups(allTargetGroups)
      serverGroups = translateServerGroups(allServerGroups, false)
      // instance relationships were expanded so no need to consider partial instances
    } else {
      Collection<CacheData> allServerGroups = resolveRelationshipDataForCollection(clusterData, SERVER_GROUPS.ns, RelationshipCacheFilter.none())
      serverGroups = translateServerGroups(allServerGroups, true)
    }

    Collection<AmazonCluster> clusters = clusterData.collect { CacheData clusterDataEntry ->
      Map<String, String> clusterKey = Keys.parse(clusterDataEntry.id)

      AmazonCluster cluster = new AmazonCluster()
      cluster.accountName = clusterKey.account
      cluster.name = clusterKey.cluster
      cluster.serverGroups = clusterDataEntry.relationships[SERVER_GROUPS.ns]?.findResults { serverGroups.get(it) }

      if (includeDetails) {
        cluster.loadBalancers = clusterDataEntry.relationships[LOAD_BALANCERS.ns]?.findResults { loadBalancers.get(it) }
        cluster.targetGroups = clusterDataEntry.relationships[TARGET_GROUPS.ns]?.findResults { targetGroups.get(it) }
      } else {
        cluster.loadBalancers = clusterDataEntry.relationships[LOAD_BALANCERS.ns]?.collect { loadBalancerKey ->
          Map parts = Keys.parse(loadBalancerKey)
          new AmazonLoadBalancer(name: parts.loadBalancer, account: parts.account, region: parts.region)
        }
        cluster.targetGroups = clusterDataEntry.relationships[TARGET_GROUPS.ns]?.collect { targetGroupKey ->
          Map parts = Keys.parse(targetGroupKey)
          new AmazonTargetGroup(name: parts.loadBalancer, account: parts.account, region: parts.region)
        }
      }
      cluster
    }

    clusters
  }

  private Map<String, Set<AmazonCluster>> getClusters0(String applicationName, boolean includeDetails) {
    Collection<AmazonCluster> clusters

    if (includeDetails && cacheView.supportsGetAllByApplication()) {
      clusters = allClustersByApplication(applicationName)
    } else {
      Collection<String> clusterKeys = cacheView.filterIdentifiers(CLUSTERS.ns, Keys.getClusterKey("*", applicationName, "*"))
      Collection<CacheData> clusterData = cacheView.getAll(CLUSTERS.ns, clusterKeys)
      clusters = translateClusters(clusterData, includeDetails)
    }
    if (!clusters) {
      return null
    }

    mapResponse(clusters)
  }

  private Map<String, AmazonServerGroup> translateServerGroups(
    Collection<CacheData> serverGroupData,
    Collection<CacheData> instanceData,
    Collection<CacheData> launchConfigData,
    Collection<CacheData> launchTemplateData
  ) {
    Map<String, AmazonInstance> instances = translateInstances(instanceData)

    Map<String, AmazonServerGroup> serverGroups = serverGroupData?.collectEntries { sg ->
      Map<String, String> parsed = Keys.parse(sg.id)
      AmazonServerGroup serverGroup = new AmazonServerGroup(sg.attributes)
      Set<String> asgInstanceSet = getAsgInstanceKeys(serverGroup.asg, parsed.account, parsed.region)

      serverGroup.instances = asgInstanceSet
        .findAll { instances.containsKey(it) }
        .collect { instances.get(it) }

      [(sg.id): serverGroup]
    }

    // launch configs and launch templates are indexed by the application parsed from their own name, so the ones
    // not named after this application are fetched on demand
    populateLaunchSettingsAndImages(serverGroups, serverGroupData, (launchConfigData ?: []) + (launchTemplateData ?: []))

    serverGroups
  }

  private Map<String, AmazonServerGroup> translateServerGroups(Collection<CacheData> serverGroupData,
                                                               boolean includePartialInstances) {
    Collection<CacheData> allInstances = resolveRelationshipDataForCollection(serverGroupData, INSTANCES.ns, RelationshipCacheFilter.none())

    Map<String, AmazonInstance> instances = translateInstances(allInstances)

    Map<String, AmazonServerGroup> serverGroups = serverGroupData.collectEntries { serverGroupEntry ->
      Map<String, String> serverGroupKey = Keys.parse(serverGroupEntry.id)

      AmazonServerGroup serverGroup = new AmazonServerGroup(serverGroupEntry.attributes)
      def asg = serverGroupEntry.attributes.asg

      Set<String> asgInstanceSet = getAsgInstanceKeys(asg, serverGroupKey.account, serverGroupKey.region)
      serverGroup.instances = serverGroupEntry.relationships[INSTANCES.ns]?.findResults {
        if (asgInstanceSet != null && !asgInstanceSet.contains(it)) {
          return null
        }
        instances.get(it)
      } ?: []

      if (includePartialInstances) {
        if (!serverGroup.instances && serverGroupEntry.attributes.instances) {
          // has no direct instance relationships but we can partially populate instances based on attributes.instances
          def validStates = [
            LifecycleState.IN_SERVICE.toString()
          ]

          serverGroup.instances = (serverGroupEntry.attributes.instances as List<Map>).findAll {
            validStates.contains(it.lifecycleState)
          }.collect {
            new AmazonInstance(((Map) it) + [name: it.instanceId])
          }
        }
      }

      [(serverGroupEntry.id): serverGroup]
    }

    populateLaunchSettingsAndImages(serverGroups, serverGroupData, [])

    serverGroups
  }

  private Map<String, AmazonInstance> translateInstances(Collection<CacheData> instanceData) {
    Map<String, AmazonInstance> instances = instanceData?.collectEntries { instanceEntry ->
      AmazonInstance instance = new AmazonInstance(instanceEntry.attributes)
      instance.name = instanceEntry.attributes.instanceId.toString()
      [(instanceEntry.id): instance]
    } ?: [:]
    addHealthToInstances(instanceData, instances)

    instances
  }

  private void addHealthToInstances(Collection<CacheData> instanceData, Map<String, AmazonInstance> instances) {
    Map<String, String> healthKeysToInstance = [:]
    instanceData.each { instanceEntry ->
      Map<String, String> instanceKey = Keys.parse(instanceEntry.id)
      awsProvider.healthAgents.each {
        def key = Keys.getInstanceHealthKey(instanceKey.instanceId, instanceKey.account, instanceKey.region, it.healthId)
        healthKeysToInstance.put(key, instanceEntry.id)
      }
      externalHealthProviders.each { externalHealthProvider ->
        externalHealthProvider.agents.each { externalHealthAgent ->
          def key = Keys.getInstanceHealthKey(instanceKey.instanceId, instanceKey.account, instanceKey.region, externalHealthAgent.healthId)
          healthKeysToInstance.put(key, instanceEntry.id)
        }
      }
    }

    Collection<CacheData> healths = cacheView.getAll(HEALTH.ns, healthKeysToInstance.keySet(), RelationshipCacheFilter.none())
    healths.each { healthEntry ->
      def instanceId = healthKeysToInstance.get(healthEntry.id)
      instances[instanceId].health << healthEntry.attributes
    }

    instances.values().each { instance ->
      instance.isHealthy = instance.health.any { it.state == 'Up' } && instance.health.every {
        it.state == 'Up' || it.state == 'Unknown'
      }
    }
  }

  private Collection<CacheData> resolveRelationshipDataForCollection(Collection<CacheData> sources, String relationship, CacheFilter cacheFilter = null) {
    Collection<String> relationships = sources?.findResults { it.relationships[relationship] ?: [] }?.flatten() ?: []
    relationships ? cacheView.getAll(relationship, relationships, cacheFilter) : []
  }

  private Collection<CacheData> resolveRelationshipData(CacheData source, String relationship, Closure<Boolean> relFilter, CacheFilter cacheFilter = null) {
    Collection<String> filteredRelationships = source.relationships[relationship]?.findAll(relFilter)
    filteredRelationships ? cacheView.getAll(relationship, filteredRelationships, cacheFilter) : []
  }

  private Map getBuildInfoFromImage(CacheData image) {

    Map buildInfo = null
    String appVersionTag = image.attributes.tags?.find { it.key == "appversion" }?.value
    if (appVersionTag) {
      def appVersion = AppVersion.parseName(appVersionTag)
      if (appVersion) {
        buildInfo = [package_name: appVersion.packageName, version: appVersion.version, commit: appVersion.commit] as Map<Object, Object>
        if (appVersion.buildJobName) {
          buildInfo.jenkins = [name: appVersion.buildJobName, number: appVersion.buildNumber]
        }
        def buildHost = image.attributes.tags.find { it.key == "build_host" }?.value ?: defaultBuildHost
        if (buildHost && buildInfo.containsKey("jenkins")) {
          ((Map) buildInfo.jenkins).host = buildHost
        }
        def buildInfoUrl = image.attributes.tags?.find { it.key == "build_info_url" }?.value ?: null
        if (buildInfoUrl) {
          buildInfo.buildInfoUrl = buildInfoUrl
        }
      }
    }

    buildInfo
  }

  @Override
  Set<AmazonCluster> getClusters(String applicationName, String account) {
    Collection<String> clusterKeys = cacheView.filterIdentifiers(CLUSTERS.ns, Keys.getClusterKey("*", applicationName, account))
    Collection<CacheData> clusters = cacheView.getAll(CLUSTERS.ns, clusterKeys)
    translateClusters(clusters, true) as Set<AmazonCluster>
  }

  @Override
  AmazonCluster getCluster(String application, String account, String name, boolean includeDetails) {
    CacheData cluster = cacheView.get(CLUSTERS.ns, Keys.getClusterKey(name, application, account))
    if (cluster == null) {
      null
    } else {
      translateClusters([cluster], includeDetails)[0]
    }
  }

  @Override
  AmazonCluster getCluster(String application, String account, String name) {
    return getCluster(application, account, name, true)
  }

  @Override
  Collection<String> getServerGroupIdentifiers(String account, String region) {
    account = Optional.ofNullable(account).orElse("*")
    region = Optional.ofNullable(region).orElse("*")

    return cacheView.filterIdentifiers(SERVER_GROUPS.ns, Keys.getServerGroupKey("*", "*", account, region))
  }

  @Override
  String buildServerGroupIdentifier(String account, String region, String serverGroupName) {
    return Keys.getServerGroupKey(serverGroupName, account, region)
  }

  /**
   * Gets a launch template by version.
   *
   * An ASG launch template specification without a version uses the template's default version,
   * so a missing or blank version resolves to $Default.
   */
  private static Map<String, Object> getLaunchTemplateForVersion(CacheData launchTemplate, String version) {
    if (!launchTemplate) {
      return null
    }

    Map<String, Object> launchTemplateAttrs = launchTemplate.attributes
    def versions = launchTemplateAttrs["versions"] as List<Map>
    String resolvedVersion = version?.trim() ?: '$Default'

    // Handle special version placeholders: $Latest and $Default
    if (resolvedVersion == '$Latest') {
      return launchTemplateAttrs["latestVersion"] as Map
    } else if (resolvedVersion == '$Default') {
      return versions?.find {
        it["defaultVersion"] as Boolean
      }
    } else if (resolvedVersion.isInteger()) {
      return versions?.find {
        it["versionNumber"] == resolvedVersion.toInteger()
      }
    }

    log.warn("Unable to resolve version '{}' of launch template {}", version, launchTemplate.id)
    return null
  }

  /**
   * Sets the launch config, launch template or mixed instances policy, image and build info of server groups.
   *
   * Everything is resolved from each server group's own launch config or launch template relationship, so server
   * groups sharing a launch config or launch template are all populated, and the image is the one of the launch
   * template version the server group actually uses.
   *
   * @param knownLaunchData launch configs and launch templates that were already fetched, the others are fetched here
   */
  private void populateLaunchSettingsAndImages(Map<String, AmazonServerGroup> serverGroups,
                                               Collection<CacheData> serverGroupData,
                                               Collection<CacheData> knownLaunchData) {
    Map<String, CacheData> launchData = [:]
    knownLaunchData?.each { if (it) { launchData[it.id] = it } }

    // the relationships can hold a null entry (ClusterCachingAgent adds both, one of them is unset)
    Map<String, String> launchTemplateKeys = [:]
    Map<String, String> launchConfigKeys = [:]
    serverGroupData?.each { sg ->
      String launchTemplateKey = sg.relationships[LAUNCH_TEMPLATES.ns]?.find { it }
      String launchConfigKey = sg.relationships[LAUNCH_CONFIGS.ns]?.find { it }
      if (launchTemplateKey) {
        launchTemplateKeys[sg.id] = launchTemplateKey
      }
      if (launchConfigKey) {
        launchConfigKeys[sg.id] = launchConfigKey
      }
    }
    // only the relationships read by applyLaunchSettings, launch templates and launch configs also relate to every
    // server group using them
    fetchMissing(LAUNCH_TEMPLATES.ns, launchTemplateKeys.values(), launchData, RelationshipCacheFilter.none())
    fetchMissing(LAUNCH_CONFIGS.ns, launchConfigKeys.values(), launchData, RelationshipCacheFilter.include(IMAGES.ns))

    Map<String, Set<String>> serverGroupIdsByImageKey = [:]
    serverGroupData?.each { sg ->
      AmazonServerGroup serverGroup = serverGroups[sg.id]
      if (serverGroup == null) {
        return
      }
      Map<String, String> parsed = Keys.parse(sg.id)
      String imageKey = applyLaunchSettings(
        serverGroup, launchData[launchTemplateKeys[sg.id]], launchData[launchConfigKeys[sg.id]], parsed.account, parsed.region
      )
      if (imageKey) {
        serverGroupIdsByImageKey.computeIfAbsent(imageKey, { new LinkedHashSet<String>() }).add(sg.id)
      }
    }

    // images relate to every instance and server group running them, none of which is needed here
    if (serverGroupIdsByImageKey) {
      cacheView.getAll(IMAGES.ns, serverGroupIdsByImageKey.keySet(), RelationshipCacheFilter.none())?.each { image ->
        serverGroupIdsByImageKey[image.id]?.each { applyImage(serverGroups[it], image) }
      }
    }
  }

  private void fetchMissing(String type, Collection<String> keys, Map<String, CacheData> launchData, CacheFilter cacheFilter) {
    Set<String> missing = keys.findAll { !launchData.containsKey(it) } as Set<String>
    if (missing) {
      cacheView.getAll(type, missing, cacheFilter)?.each { if (it) { launchData[it.id] = it } }
    }
  }

  /**
   * Sets the launch template or mixed instances policy, or the launch config, of a server group.
   *
   * @return the key of the image the server group launches instances with, or null if it can't be determined
   */
  private static String applyLaunchSettings(AmazonServerGroup serverGroup,
                                            CacheData launchTemplate,
                                            CacheData launchConfig,
                                            String account,
                                            String region) {
    if (serverGroup.getLaunchTemplateSpecification()) {
      populateServerGroupWithLtOrMip(serverGroup, launchTemplate)

      // the other cached version of the launch template ($Default or $Latest) may use another image, so only the
      // version resolved for this server group is used
      Map resolvedVersion = serverGroup.launchTemplate ?: serverGroup.mixedInstancesPolicy?.launchTemplates?.find { it }
      String imageId = (resolvedVersion?.get("launchTemplateData") as Map)?.get("imageId")
      return imageId ? Keys.getImageKey(imageId, account, region) : null
    }

    if (launchConfig) {
      serverGroup.launchConfig = launchConfig.attributes
      String imageId = launchConfig.attributes?.get("imageId")
      return imageId ? Keys.getImageKey(imageId, account, region) : launchConfig.relationships?.get(IMAGES.ns)?.find { it }
    }

    return null
  }

  private void applyImage(AmazonServerGroup serverGroup, CacheData image) {
    serverGroup.image = image?.attributes
    serverGroup.buildInfo = image ? getBuildInfoFromImage(image) : null
  }

  /**
   * Populate server group launch template or mixed instances policy to surface launch settings with launch template.
   */
  private static void populateServerGroupWithLtOrMip(AmazonServerGroup serverGroup, CacheData launchData) {

    // get launch template for version specified
    def ltSpec = serverGroup.getLaunchTemplateSpecification()
    log.debug("Attempting to populate server group $serverGroup.name with launch template $ltSpec.")
    Map ec2Lt = getLaunchTemplateForVersion(launchData, ltSpec["version"] as String)

    if (!ec2Lt) {
      log.debug("Unable to resolve launch template $ltSpec of server group $serverGroup.name from the cache.")
      return
    }

    if (serverGroup.asg?.launchTemplate) {
      serverGroup.launchTemplate = ec2Lt
    } else if (serverGroup.asg?.mixedInstancesPolicy) {
      def mip = serverGroup.asg.mixedInstancesPolicy

      // single instance type case
      if (!mip["launchTemplate"]["overrides"]) {
        serverGroup.mixedInstancesPolicy = new AmazonServerGroup.MixedInstancesPolicySettings().tap {
          allowedInstanceTypes = [ec2Lt["launchTemplateData"]["instanceType"]]
          instancesDistribution = serverGroup.asg.mixedInstancesPolicy["instancesDistribution"]
          launchTemplates = [ec2Lt]
        }
      } else {
        // multiple instance types case
        def overrides = new ArrayList<>(mip["launchTemplate"]["overrides"])
        def types = []
        overrides.each {
          types.add(it["instanceType"])
        }

        // launchTemplate#instanceType is ignored when it is overridden. So, remove it to prevent accidental misuse / ambiguity.
        // The cached version is shared with other server groups using the launch template, so work on a copy.
        Map ec2LtMinusType = new LinkedHashMap(ec2Lt)
        ec2LtMinusType.put("launchTemplateData", (ec2Lt["launchTemplateData"] as Map)?.findAll { it.key != "instanceType" })

        serverGroup.mixedInstancesPolicy = new AmazonServerGroup.MixedInstancesPolicySettings().tap {
          allowedInstanceTypes = types.sort()
          instancesDistribution = serverGroup.asg.mixedInstancesPolicy["instancesDistribution"]
          launchTemplates = [ ec2LtMinusType ]
          launchTemplateOverridesForInstanceType = overrides
        }
      }
    }
  }
}
