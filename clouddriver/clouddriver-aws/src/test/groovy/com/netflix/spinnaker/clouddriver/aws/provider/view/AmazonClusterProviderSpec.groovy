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

package com.netflix.spinnaker.clouddriver.aws.provider.view

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.netflix.spinnaker.cats.cache.Cache
import com.netflix.spinnaker.cats.cache.CacheFilter
import com.netflix.spinnaker.cats.cache.DefaultCacheData
import com.netflix.spinnaker.cats.cache.RelationshipCacheFilter
import com.netflix.spinnaker.clouddriver.aws.AmazonCloudProvider
import com.netflix.spinnaker.clouddriver.aws.data.Keys
import com.netflix.spinnaker.clouddriver.aws.model.AmazonServerGroup
import com.netflix.spinnaker.clouddriver.aws.provider.AwsProvider
import org.junit.jupiter.api.BeforeEach
import spock.lang.Specification
import spock.lang.Subject
import spock.lang.Unroll

import static com.netflix.spinnaker.clouddriver.core.provider.agent.Namespace.APPLICATIONS
import static com.netflix.spinnaker.clouddriver.core.provider.agent.Namespace.CLUSTERS
import static com.netflix.spinnaker.clouddriver.core.provider.agent.Namespace.IMAGES
import static com.netflix.spinnaker.clouddriver.core.provider.agent.Namespace.INSTANCES
import static com.netflix.spinnaker.clouddriver.core.provider.agent.Namespace.LAUNCH_CONFIGS
import static com.netflix.spinnaker.clouddriver.core.provider.agent.Namespace.LAUNCH_TEMPLATES
import static com.netflix.spinnaker.clouddriver.core.provider.agent.Namespace.SERVER_GROUPS

class AmazonClusterProviderSpec extends Specification {
  def cacheView = Mock(Cache)
  def objectMapper = new ObjectMapper()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

  def amazonCloudProvider = Mock(AmazonCloudProvider)
  def awsProvider = Mock(AwsProvider)

  @Subject
  def provider = new AmazonClusterProvider(amazonCloudProvider, cacheView, awsProvider)

  def app = "app"
  def account = "test"
  def region = "us-east-1"
  def clusterName = "app-main"
  String clusterId = Keys.getClusterKey(clusterName, app, account)
  def clusterAttributes = [name: clusterName, application: app]

  def serverGroupName = "app-main-v000"
  String serverGroupId = Keys.getServerGroupKey(clusterName, serverGroupName, account, region)
  def serverGroup = [
    name: serverGroupName,
    instances: [],
    asg: [:]
  ]

  def launchTemplateName = "$serverGroupName-123"
  def launchConfigName = "$serverGroupName-123"

  @BeforeEach
  def setup() {
    serverGroup.asg.clear()
  }

  def "should get cluster details with build info"() {
    given:
    def imageId = "ami-1"
    def imageKey = Keys.getImageKey(imageId, account, region)
    def imageAttributes = [
      imageId: imageId,
      tags: [appversion: "app-0.487.0-h514.f4be391/job/1"]
    ]

    serverGroup.asg = [ launchConfigurationName: launchConfigName]
    def launchConfiguration = new DefaultCacheData(
      Keys.getLaunchConfigKey(launchConfigName, account, region),
      [imageId: imageId],
      [images: [imageKey]]
    )

    and:
    cacheView.supportsGetAllByApplication() >> false
    cacheView.get(APPLICATIONS.ns, Keys.getApplicationKey(app)) >> new DefaultCacheData(
      Keys.getApplicationKey(app), [name: app], [serverGroups: [serverGroupId], clusters: [clusterId]]
    )
    cacheView.getAll(LAUNCH_CONFIGS.ns, _ as Set, _ as CacheFilter) >> [launchConfiguration]
    cacheView.filterIdentifiers(CLUSTERS.ns, _) >> [clusterId]
    cacheView.getAll(CLUSTERS.ns, _ as Collection<String>) >> [new DefaultCacheData(clusterId, clusterAttributes, [serverGroups: [serverGroupId]])]
    cacheView.getAll(SERVER_GROUPS.ns, [ serverGroupId ], _ as CacheFilter) >> [
      new DefaultCacheData(serverGroupId, serverGroup, [launchConfigs: [launchConfiguration.id]])
    ]
    cacheView.getAll(IMAGES.ns, _ as Set, _ as CacheFilter) >> [
      new DefaultCacheData(imageKey, imageAttributes, [:])
    ]

    when:
    def result = provider.getClusterDetails(app)

    then:
    def clusters = result.values()
    def allServerGroups = clusters*.serverGroups.flatten() as Set<AmazonServerGroup>

    clusters.size() == 1
    allServerGroups.size() == 1
    allServerGroups[0].launchConfig != null
    allServerGroups[0].buildInfo != null
    allServerGroups[0].image != null
    allServerGroups[0].launchTemplate == null
    allServerGroups[0].mixedInstancesPolicy == null
  }

  def "should get cluster details by app with build info"() {
    given:
    def imageId = "ami-1"
    def imageKey = Keys.getImageKey(imageId, account, region)
    def imageAttributes = [
      imageId: imageId,
      tags: [appversion: "app-0.487.0-h514.f4be391/job/514"]
    ]

    serverGroup.asg = [ launchConfigurationName: launchConfigName]
    def launchConfiguration = new DefaultCacheData(
      Keys.getLaunchConfigKey(launchConfigName, account, region),
      [imageId: imageId],
      [images: [imageKey]]
    )

    def cluster = new DefaultCacheData(clusterId, clusterAttributes, [serverGroups: [serverGroupId]])
    def serverGroup = new DefaultCacheData(serverGroupId, serverGroup, [launchConfigs: [launchConfiguration.id]])
    def image = new DefaultCacheData(imageKey, imageAttributes, [:])

    and:
    cacheView.getAllByApplication(_, _, _) >> [
      serverGroups: [serverGroup],
      clusters: [cluster],
      launchConfigs: [launchConfiguration],
      images: [image]
    ]

    cacheView.getAll(LAUNCH_CONFIGS.ns, _ as Set, _ as CacheFilter) >> [launchConfiguration]
    cacheView.filterIdentifiers(CLUSTERS.ns, _) >> [cluster.id]
    cacheView.getAll(CLUSTERS.ns, _ as Collection<String>) >> [cluster]
    cacheView.getAll(SERVER_GROUPS.ns, [ serverGroupId ], _ as CacheFilter) >> [serverGroup]

    cacheView.getAll(IMAGES.ns, _ as Set, _ as CacheFilter) >> [image]

    when:
    def result = provider.getClusterDetails(app)

    then:
    def clusters = result.values()
    def allServerGroups = clusters*.serverGroups.flatten() as Set<AmazonServerGroup>

    clusters.size() == 1
    allServerGroups.size() == 1
    allServerGroups[0].launchConfig != null
    allServerGroups[0].buildInfo != null
    allServerGroups[0].image != null
    allServerGroups[0].launchTemplate == null
    allServerGroups[0].mixedInstancesPolicy == null
  }

  def "should resolve server group launch config"() {
    given:
    serverGroup.asg = [ launchConfigurationName: launchConfigName]
    def launchConfiguration = new DefaultCacheData(
      Keys.getLaunchConfigKey(launchConfigName, account, "us-east-1"), [ imageId: "ami-1"], [:])

    and:
    cacheView.getAll(LAUNCH_CONFIGS.ns, _ as Set, _ as CacheFilter) >> [launchConfiguration]
    cacheView.get(CLUSTERS.ns, clusterId) >> new DefaultCacheData(clusterId, clusterAttributes, [serverGroups: [serverGroupId]])
    cacheView.getAll(SERVER_GROUPS.ns, [ serverGroupId ], _ as CacheFilter) >> [
      new DefaultCacheData(serverGroupId, serverGroup, [launchConfigs: [launchConfiguration.id]])
    ]

    when:
    def result = provider.getCluster(app, account, clusterName)

    then:
    with(result) {
      def sg = serverGroups.first()
      type == "aws"
      name == clusterName
      accountName == account
      result.serverGroups.size() == 1
      sg.launchConfig == launchConfiguration.attributes
      sg.launchTemplate == null
      sg.mixedInstancesPolicy == null
    }
  }

  @Unroll
  def "should resolve server group launch template"() {
    given:
    serverGroup.asg = [
      launchTemplate: [
        launchTemplateName: launchTemplateName,
        version: asgLaunchTemplateVersion
      ]
    ]

    def defaultVersion = [
      launchTemplateName: launchTemplateName,
      versionNumber: 0,
      defaultVersion: true,
      launchTemplateData: [
        imageId: "ami-345"
      ]
    ]

    def latestVersion = [
      launchTemplateName: launchTemplateName,
      versionNumber: 1,
      defaultVersion: false,
      launchTemplateData: [
        imageId: "ami-123"
      ]
    ]

    def launchTemplate = new DefaultCacheData(
      Keys.getLaunchTemplateKey(launchTemplateName, account, "us-east-1"),
      [
        launchTemplateName: launchTemplateName,
        latestVersion: latestVersion,
        versions: [
          defaultVersion,
          latestVersion
        ]
      ], [:])

    and:
    cacheView.getAll(LAUNCH_TEMPLATES.ns, _ as Set, _ as CacheFilter) >> [launchTemplate]
    cacheView.get(CLUSTERS.ns, clusterId) >> new DefaultCacheData(clusterId, clusterAttributes, [serverGroups: [serverGroupId]])
    cacheView.getAll(SERVER_GROUPS.ns, [ serverGroupId ], _ as CacheFilter) >> [
      new DefaultCacheData(serverGroupId, serverGroup, [launchTemplates: [launchTemplate.id]])
    ]

    when:
    def result = provider.getCluster(app, account, clusterName)

    then:
    result.serverGroups.size() == 1
    result.serverGroups[0].launchConfig == null
    result.serverGroups[0].mixedInstancesPolicy == null
    result.serverGroups[0].launchTemplate?.versionNumber == resolvedVersion

    where:
    asgLaunchTemplateVersion | resolvedVersion
    '1'                      | 1
    '0'                      | 0
    '$Default'               | 0
    '$Latest'                | 1
    null                     | 0    // AWS uses $Default when the version is omitted
    ''                       | 0
    '  '                     | 0
    '7'                      | null // only $Default and $Latest are cached
    'invalid'                | null
  }

  @Unroll
  def "should resolve mixed instances policy launch template for version '#asgLaunchTemplateVersion'"() {
    given:
    serverGroup.asg = [
      mixedInstancesPolicy: [
        launchTemplate: [
          launchTemplateSpecification: [
            launchTemplateName: launchTemplateName,
            version: asgLaunchTemplateVersion
          ]
        ]
      ]
    ]

    def defaultVersion = [
      launchTemplateName: launchTemplateName,
      versionNumber: 0,
      defaultVersion: true,
      launchTemplateData: [imageId: "ami-345", instanceType: "some.type.small"]
    ]

    def latestVersion = [
      launchTemplateName: launchTemplateName,
      versionNumber: 1,
      defaultVersion: false,
      launchTemplateData: [imageId: "ami-123", instanceType: "some.type.large"]
    ]

    def launchTemplate = new DefaultCacheData(
      Keys.getLaunchTemplateKey(launchTemplateName, account, region),
      [
        launchTemplateName: launchTemplateName,
        latestVersion: latestVersion,
        versions: [defaultVersion, latestVersion]
      ], [:])

    and:
    cacheView.getAll(LAUNCH_TEMPLATES.ns, _ as Set, _ as CacheFilter) >> [launchTemplate]
    cacheView.get(CLUSTERS.ns, clusterId) >> new DefaultCacheData(clusterId, clusterAttributes, [serverGroups: [serverGroupId]])
    cacheView.getAll(SERVER_GROUPS.ns, [ serverGroupId ], _ as CacheFilter) >> [
      new DefaultCacheData(serverGroupId, serverGroup, [launchTemplates: [launchTemplate.id]])
    ]

    when:
    def result = provider.getCluster(app, account, clusterName)

    then:
    result.serverGroups.size() == 1
    result.serverGroups[0].launchTemplate == null
    result.serverGroups[0].mixedInstancesPolicy.launchTemplates*.versionNumber == [resolvedVersion]
    result.serverGroups[0].mixedInstancesPolicy.allowedInstanceTypes == [instanceType]

    where:
    asgLaunchTemplateVersion | resolvedVersion | instanceType
    '1'                      | 1               | "some.type.large"
    '$Default'               | 0               | "some.type.small"
    '$Latest'                | 1               | "some.type.large"
    null                     | 0               | "some.type.small"
    ''                       | 0               | "some.type.small"
  }

  def "should get server group with expected properties for asg with launch configuration"() {
    given:
    def lcKey = Keys.getLaunchConfigKey(launchConfigName, account, region)
    def lcCacheAttr = [imageId: "ami-1"]
    def lcCache = new DefaultCacheData(lcKey, lcCacheAttr, [serverGroups: [serverGroupId]])

    and:
    def imageKey = Keys.getImageKey("ami-1", account, region)
    def imageCacheAttr = [imageId: "ami-1", tags: [appversion: "app-0.487.0-h514.f4be391/job/1"]]
    def imageCache = new DefaultCacheData(imageKey, imageCacheAttr, [:])

    and:
    serverGroup.asg = [ launchConfigName: launchConfigName]
    serverGroup["launchConfigName"] = launchConfigName
    def sgCache = new DefaultCacheData(serverGroupId, serverGroup, [launchConfigs: [lcCache.id]])

    and:
    cacheView.get(SERVER_GROUPS.ns, serverGroupId) >> sgCache
    cacheView.get(LAUNCH_CONFIGS.ns, lcKey) >> lcCache
    cacheView.get(IMAGES.ns, imageKey, _ as CacheFilter) >> imageCache

    when:
    def actualServerGroup = provider.getServerGroup(account, region, serverGroupName, false)

    then:
    actualServerGroup.image["imageId"] == imageCacheAttr["imageId"]
    actualServerGroup.launchConfig == lcCacheAttr
    actualServerGroup.launchTemplate == null
    actualServerGroup.mixedInstancesPolicy == null
  }

  def "should get server group with expected properties for asg with launch template"() {
    given:
    def latestVersion = [
      launchTemplateName: launchTemplateName,
      versionNumber: 1,
      defaultVersion: false,
      launchTemplateData: [
        imageId: "ami-1"
      ]
    ]
    def ltKey = Keys.getLaunchTemplateKey(launchTemplateName, account, region)
    def ltCacheAttr = [ launchTemplateName: launchTemplateName,
      latestVersion: latestVersion,
      versions: [latestVersion]]
    def ltCache = new DefaultCacheData(ltKey, ltCacheAttr, [serverGroups: [serverGroupId]])

    and:
    def imageKey = Keys.getImageKey("ami-1", account, region)
    def imageCacheAttr = [imageId: "ami-1", tags: [appversion: "app-0.487.0-h514.f4be391/job/1"]]
    def imageCache = new DefaultCacheData(imageKey, imageCacheAttr, [:])

    and:
    serverGroup.asg = [
      launchTemplate: [
        launchTemplateName: launchTemplateName,
        version: '1'
      ]
    ]
    def sgCache = new DefaultCacheData(serverGroupId, serverGroup, [launchTemplates: [ltCache.id]])

    and:
    cacheView.get(SERVER_GROUPS.ns, serverGroupId) >> sgCache
    cacheView.get(LAUNCH_TEMPLATES.ns, ltKey) >> ltCache
    cacheView.get(IMAGES.ns, imageKey, _ as CacheFilter) >> imageCache

    when:
    def actualServerGroup = provider.getServerGroup(account, region, serverGroupName, false)

    then:
    actualServerGroup.image["imageId"] == imageCacheAttr["imageId"]
    actualServerGroup.launchTemplate == latestVersion
    actualServerGroup.launchConfig == null
    actualServerGroup.mixedInstancesPolicy == null
  }

  def "should get server group with expected properties for asg with mixed instances policy"() {
    given:
    def latestVersion = [
      launchTemplateName: launchTemplateName,
      versionNumber: 1,
      defaultVersion: false,
      launchTemplateData: [
        imageId: "ami-1",
        instanceType: "some.type.small"
      ]
    ]
    def ltKey = Keys.getLaunchTemplateKey(launchTemplateName, account, region)
    def ltCacheAttr = [ launchTemplateName: launchTemplateName,
                        latestVersion: latestVersion,
                        versions: [latestVersion]]
    def ltCache = new DefaultCacheData(ltKey, ltCacheAttr, [serverGroups: [serverGroupId]])

    and:
    def imageKey = Keys.getImageKey("ami-1", account, region)
    def imageCacheAttr = [imageId: "ami-1", tags: [appversion: "app-0.487.0-h514.f4be391/job/1"]]
    def imageCache = new DefaultCacheData(imageKey, imageCacheAttr, [:])

    and:
    serverGroup.asg = [
      mixedInstancesPolicy: [
        instancesDistribution: [
          onDemandAllocationStrategy: "prioritized",
          onDemandBaseCapacity: 1,
          onDemandPercentageAboveBaseCapacity: 50,
          spotAllocationStrategy: "lowest-price",
          spotInstancePools: 4,
          spotMaxPrice: "1"
        ],
        launchTemplate: [
          launchTemplateSpecification: [
            launchTemplateName: launchTemplateName,
            version: "\$Latest"
          ],
          overrides: overrides
        ]
      ]
    ]
    def sgCache = new DefaultCacheData(serverGroupId, serverGroup, [launchTemplates: [ltCache.id]])

    and:
    cacheView.get(SERVER_GROUPS.ns, serverGroupId) >> sgCache
    cacheView.get(LAUNCH_TEMPLATES.ns, ltKey) >> ltCache
    cacheView.get(IMAGES.ns, imageKey, _ as CacheFilter) >> imageCache

    when:
    def actualServerGroup = provider.getServerGroup(account, region, serverGroupName, false)

    then:
    actualServerGroup.image["imageId"] == imageCacheAttr["imageId"]
    actualServerGroup.launchConfig == null
    actualServerGroup.launchTemplate == null
    actualServerGroup.mixedInstancesPolicy.allowedInstanceTypes == expectedAllowedInstanceTypes
    actualServerGroup.mixedInstancesPolicy.instancesDistribution == serverGroup.asg["mixedInstancesPolicy"]["instancesDistribution"]
    actualServerGroup.mixedInstancesPolicy.launchTemplates*.versionNumber == [1]
    actualServerGroup.mixedInstancesPolicy.launchTemplates*.launchTemplateData*.instanceType == [expectedInstanceTypeInLtData]
    actualServerGroup.mixedInstancesPolicy.launchTemplateOverridesForInstanceType == overrides

    // the cached launch template version is left untouched
    latestVersion.launchTemplateData.instanceType == "some.type.small"

    where:
                        overrides                             || expectedInstanceTypeInLtData | expectedAllowedInstanceTypes
                                            null              ||     "some.type.small"        | ["some.type.small"]
    [[instanceType: "some.type.large", weightedCapacity: 2],
     [instanceType: "some.type.xlarge", weightedCapacity: 4]] ||           null               | ["some.type.large", "some.type.xlarge"]
  }

  @Unroll
  def "should get server group image from the launch template version '#version' it uses"() {
    given:
    def ltKey = Keys.getLaunchTemplateKey(launchTemplateName, account, region)
    def latestVersion = ltVersion(launchTemplateName, 2, false, "ami-latest")
    def ltCache = new DefaultCacheData(ltKey, [
      launchTemplateName: launchTemplateName,
      latestVersion: latestVersion,
      versions: [ltVersion(launchTemplateName, 1, true, "ami-default"), latestVersion]
    ], [images: [imageKey("ami-latest"), imageKey("ami-default")], serverGroups: [serverGroupId]])
    def images = [image("ami-default", "app-0.1.0-h1.aaaaaaa/job/1"), image("ami-latest", "app-0.2.0-h2.bbbbbbb/job/2")]

    and:
    serverGroup.asg = [launchTemplate: [launchTemplateName: launchTemplateName, version: version]]

    and:
    cacheView.get(SERVER_GROUPS.ns, serverGroupId) >> new DefaultCacheData(serverGroupId, serverGroup, [launchTemplates: [ltKey]])
    cacheView.get(LAUNCH_TEMPLATES.ns, ltKey) >> ltCache
    cacheView.get(IMAGES.ns, _ as String, _ as CacheFilter) >> { String type, String id, CacheFilter filter -> images.find { it.id == id } }

    when:
    def actualServerGroup = provider.getServerGroup(account, region, serverGroupName, false)

    then:
    actualServerGroup.launchTemplate?.versionNumber == expectedVersion
    actualServerGroup.image?.imageId == expectedImageId
    actualServerGroup.buildInfo?.version == expectedBuildVersion

    where:
    version    || expectedVersion | expectedImageId | expectedBuildVersion
    null       || 1               | "ami-default"   | "0.1.0"
    '$Default' || 1               | "ami-default"   | "0.1.0"
    '$Latest'  || 2               | "ami-latest"    | "0.2.0"
    '2'        || 2               | "ami-latest"    | "0.2.0"
    '7'        || null            | null            | null // not cached, the image is unknown
  }

  @Unroll
  def "should resolve launch settings and image of every server group in cluster details (sql cache: #sqlCache)"() {
    given:
    def appLtName = "app-main"      // indexed under the application
    def sharedLtName = "shared"     // indexed under another application
    def lcName = "app-main-20260101"
    def appLtKey = Keys.getLaunchTemplateKey(appLtName, account, region)
    def sharedLtKey = Keys.getLaunchTemplateKey(sharedLtName, account, region)
    def lcKey = Keys.getLaunchConfigKey(lcName, account, region)

    def appLtLatest = ltVersion(appLtName, 2, false, "ami-latest")
    def appLt = new DefaultCacheData(appLtKey, [
      launchTemplateName: appLtName,
      latestVersion: appLtLatest,
      versions: [ltVersion(appLtName, 1, true, "ami-default"), appLtLatest]
    ], [images: [imageKey("ami-latest"), imageKey("ami-default")]])
    def sharedLtLatest = ltVersion(sharedLtName, 1, true, "ami-shared")
    def sharedLt = new DefaultCacheData(sharedLtKey, [
      launchTemplateName: sharedLtName,
      latestVersion: sharedLtLatest,
      versions: [sharedLtLatest]
    ], [images: [imageKey("ami-shared")]])
    def lc = new DefaultCacheData(lcKey, [launchConfigurationName: lcName, imageId: "ami-lc"], [images: [imageKey("ami-lc")]])

    def images = [
      image("ami-default", "app-0.1.0-h1.aaaaaaa/job/1"),
      image("ami-latest", "app-0.2.0-h2.bbbbbbb/job/2"),
      image("ami-shared", "app-0.3.0-h3.ccccccc/job/3"),
      image("ami-lc", "app-0.4.0-h4.ddddddd/job/4")
    ]

    def overrides = [[instanceType: "some.type.large"], [instanceType: "some.type.xlarge"]]
    def serverGroups = [
      serverGroupData("app-main-v000", [launchTemplate: [launchTemplateName: appLtName, version: null]], appLtKey, null),
      serverGroupData("app-main-v001", [launchTemplate: [launchTemplateName: appLtName, version: '2']], appLtKey, null),
      serverGroupData("app-main-v002", [mixedInstancesPolicy: [launchTemplate: [
        launchTemplateSpecification: [launchTemplateName: appLtName, version: '$Latest'],
        overrides: overrides
      ]]], appLtKey, null),
      serverGroupData("app-main-v003", [launchTemplate: [launchTemplateName: sharedLtName, version: '$Default']], sharedLtKey, null),
      serverGroupData("app-main-v004", [launchConfigurationName: lcName], null, lcKey),
      serverGroupData("app-main-v005", [launchConfigurationName: lcName], null, lcKey),
      serverGroupData("app-main-v006", [launchTemplate: [launchTemplateName: appLtName, version: '7']], appLtKey, null)
    ]
    def cluster = new DefaultCacheData(clusterId, clusterAttributes, [serverGroups: serverGroups*.id])

    // ClusterCachingAgent also links launch templates and launch configs back to their server groups
    [appLt, sharedLt, lc].each { launchData ->
      launchData.relationships.serverGroups = serverGroups.findAll { launchData.id in it.relationships.values().flatten() }*.id
    }

    and:
    def fetchedLaunchTemplates = [] as Set
    def fetchedImages = [] as Set
    Map<String, Set<List<String>>> fetchedRelationships = [:].withDefault { [] as Set }
    Map<String, CacheFilter> byApplicationFilters = null
    cacheView.supportsGetAllByApplication() >> sqlCache
    cacheView.getAllByApplication(_, app, _) >> { Collection<String> types, String application, Map<String, CacheFilter> filters ->
      byApplicationFilters = filters
      [
        clusters: [cluster],
        serverGroups: serverGroups,
        launchTemplates: [appLt],
        launchConfigs: [lc],
        instances: []
      ]
    }
    cacheView.filterIdentifiers(CLUSTERS.ns, _) >> [clusterId]
    cacheView.getAll(CLUSTERS.ns, _ as Collection<String>) >> [cluster]
    cacheView.getAll(SERVER_GROUPS.ns, _ as Collection<String>, _ as CacheFilter) >> serverGroups
    cacheView.getAll(LAUNCH_TEMPLATES.ns, _ as Set, _ as CacheFilter) >> { String type, Set<String> ids, RelationshipCacheFilter filter ->
      fetchedRelationships[type] << filter.allowableRelationshipPrefixes
      fetchedLaunchTemplates.addAll(ids)
      [appLt, sharedLt].findAll { it.id in ids }
    }
    cacheView.getAll(LAUNCH_CONFIGS.ns, _ as Set, _ as CacheFilter) >> { String type, Set<String> ids, RelationshipCacheFilter filter ->
      fetchedRelationships[type] << filter.allowableRelationshipPrefixes
      [lc].findAll { it.id in ids }
    }
    cacheView.getAll(IMAGES.ns, _ as Set, _ as CacheFilter) >> { String type, Set<String> ids, RelationshipCacheFilter filter ->
      fetchedRelationships[type] << filter.allowableRelationshipPrefixes
      fetchedImages.addAll(ids)
      images.findAll { it.id in ids }
    }

    when:
    def result = provider.getClusterDetails(app)
    Map<String, AmazonServerGroup> byName = (result.values().flatten()*.serverGroups.flatten() as List<AmazonServerGroup>)
      .collectEntries { [(it.name): it] }

    then:
    byName.size() == 7

    // launch template default and latest versions use different images
    with(byName["app-main-v000"]) {
      launchTemplate.versionNumber == 1
      image.imageId == "ami-default"
      buildInfo.version == "0.1.0"
    }
    with(byName["app-main-v001"]) {
      launchTemplate.versionNumber == 2
      launchTemplate.launchTemplateData.instanceType == "some.type.small"
      image.imageId == "ami-latest"
      buildInfo.version == "0.2.0"
    }
    with(byName["app-main-v002"]) {
      launchTemplate == null
      mixedInstancesPolicy.launchTemplates*.versionNumber == [2]
      !mixedInstancesPolicy.launchTemplates[0].launchTemplateData.containsKey("instanceType")
      mixedInstancesPolicy.allowedInstanceTypes == ["some.type.large", "some.type.xlarge"]
      image.imageId == "ami-latest"
    }

    // launch template not indexed under the application
    with(byName["app-main-v003"]) {
      launchTemplate.versionNumber == 1
      image.imageId == "ami-shared"
      buildInfo.version == "0.3.0"
    }

    // launch config shared by server groups
    with(byName["app-main-v004"]) {
      launchConfig == lc.attributes
      image.imageId == "ami-lc"
      buildInfo.version == "0.4.0"
    }
    with(byName["app-main-v005"]) {
      launchConfig == lc.attributes
      image.imageId == "ami-lc"
      buildInfo.version == "0.4.0"
    }

    // launch template version not cached
    with(byName["app-main-v006"]) {
      launchTemplate == null
      image == null
      buildInfo == null
    }

    // the cached launch template version is left untouched
    appLtLatest.launchTemplateData.instanceType == "some.type.small"

    fetchedLaunchTemplates == expectedFetchedLaunchTemplates as Set
    fetchedImages == ["ami-default", "ami-latest", "ami-shared", "ami-lc"].collect { imageKey(it) } as Set

    // only the relationships that are read are fetched, images relate to every instance running them
    fetchedRelationships[IMAGES.ns] == [[]] as Set
    fetchedRelationships[LAUNCH_TEMPLATES.ns] == [[]] as Set
    fetchedRelationships[LAUNCH_CONFIGS.ns] == (sqlCache ? [] : [[IMAGES.ns]]) as Set
    !sqlCache || byApplicationFilters[SERVER_GROUPS.ns].allowableRelationshipPrefixes.containsAll(
      [INSTANCES.ns, LAUNCH_CONFIGS.ns, LAUNCH_TEMPLATES.ns]
    )

    where:
    sqlCache || expectedFetchedLaunchTemplates
    false    || [Keys.getLaunchTemplateKey("app-main", "test", "us-east-1"), Keys.getLaunchTemplateKey("shared", "test", "us-east-1")]
    true     || [Keys.getLaunchTemplateKey("shared", "test", "us-east-1")]
  }

  def "should not resolve launch settings or images for cluster summaries"() {
    given:
    serverGroup.asg = [launchTemplate: [launchTemplateName: launchTemplateName, version: '1']]
    def cluster = new DefaultCacheData(clusterId, clusterAttributes, [serverGroups: [serverGroupId]])

    and:
    cacheView.filterIdentifiers(CLUSTERS.ns, _) >> [clusterId]
    cacheView.getAll(CLUSTERS.ns, _ as Collection<String>) >> [cluster]
    // server group relationships are not requested for summaries
    cacheView.getAll(SERVER_GROUPS.ns, [serverGroupId], _ as CacheFilter) >> [new DefaultCacheData(serverGroupId, serverGroup, [:])]

    when:
    def result = provider.getClusterSummaries(app)

    then:
    result.values().flatten()*.serverGroups.flatten()*.name == [serverGroupName]
    0 * cacheView.getAll(LAUNCH_TEMPLATES.ns, *_)
    0 * cacheView.getAll(LAUNCH_CONFIGS.ns, *_)
    0 * cacheView.getAll(IMAGES.ns, *_)
  }

  private DefaultCacheData serverGroupData(String name, Map asg, String launchTemplateKey, String launchConfigKey) {
    // ClusterCachingAgent adds both relationships, one of them being null
    new DefaultCacheData(
      Keys.getServerGroupKey(clusterName, name, account, region),
      [name: name, instances: [], asg: asg],
      [instances: [], launchTemplates: [launchTemplateKey], launchConfigs: [launchConfigKey]]
    )
  }

  private static Map<String, Object> ltVersion(String launchTemplateName, int versionNumber, boolean defaultVersion, String imageId) {
    [
      launchTemplateName: launchTemplateName,
      versionNumber: versionNumber,
      defaultVersion: defaultVersion,
      launchTemplateData: [imageId: imageId, instanceType: "some.type.small"]
    ]
  }

  private DefaultCacheData image(String imageId, String appVersion) {
    new DefaultCacheData(imageKey(imageId), [imageId: imageId, tags: [[key: "appversion", value: appVersion]]], [:])
  }

  private String imageKey(String imageId) {
    Keys.getImageKey(imageId, account, region)
  }
}
