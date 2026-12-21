/*
 * Copyright 2015 Netflix, Inc.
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

import software.amazon.awssdk.services.ec2.model.IpPermission
import software.amazon.awssdk.services.ec2.model.IpRange
import software.amazon.awssdk.services.ec2.model.Ipv6Range
import software.amazon.awssdk.services.ec2.model.SecurityGroup
import software.amazon.awssdk.services.ec2.model.Tag
import software.amazon.awssdk.services.ec2.model.UserIdGroupPair
import com.fasterxml.jackson.databind.ObjectMapper
import com.netflix.spinnaker.clouddriver.aws.jackson.AwsObjectMapperFactory
import com.netflix.spinnaker.cats.cache.CacheData
import com.netflix.spinnaker.cats.cache.DefaultCacheData
import com.netflix.spinnaker.cats.cache.WriteableCache
import com.netflix.spinnaker.cats.mem.InMemoryCache
import com.netflix.spinnaker.clouddriver.aws.cache.Keys
import com.netflix.spinnaker.clouddriver.aws.jackson.AwsSdkV2Module
import com.netflix.spinnaker.clouddriver.aws.model.AmazonSecurityGroup
import com.netflix.spinnaker.clouddriver.aws.provider.AwsInfrastructureProvider
import com.netflix.spinnaker.clouddriver.aws.security.NetflixAmazonCredentials
import com.netflix.spinnaker.clouddriver.model.securitygroups.IpRangeRule
import com.netflix.spinnaker.clouddriver.model.securitygroups.Rule
import com.netflix.spinnaker.clouddriver.model.securitygroups.SecurityGroupRule
import com.netflix.spinnaker.credentials.CredentialsRepository
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Subject

class AmazonSecurityGroupProviderSpec extends Specification {

  @Subject
  AmazonSecurityGroupProvider provider

  WriteableCache cache = new InMemoryCache()
  ObjectMapper mapper = AwsObjectMapperFactory.createConfigured().registerModule(new AwsSdkV2Module())

  def credential1 = Stub(NetflixAmazonCredentials) {
    getName() >> "accountName1"
    getAccountId() >> "accountId1"
  }

  def credential2 = Stub(NetflixAmazonCredentials) {
    getName() >> "accountName2"
    getAccountId() >> "accountId2"
  }

  def credentialsRepository = Stub(CredentialsRepository) {
    getAll() >> [credential1, credential2]
  }


  def setup() {
    provider = new AmazonSecurityGroupProvider(credentialsRepository, cache, mapper)
    cache.mergeAll(Keys.Namespace.SECURITY_GROUPS.ns, getAllGroups())
  }

  void "getAll lists all"() {
    when:
    def result = provider.getAll(false)

    then:
    result.size() == 8
  }

  void "getAllByRegion lists only those in supplied region"() {
    when:
    def result = provider.getAllByRegion(false, region)

    then:
    result.size() == 4
    result.each {
      assert it.region == region
    }

    where:
    region = 'us-west-1'
  }

  void "getAllByAccount lists only those in supplied account"() {
    when:
    def result = provider.getAllByAccount(false, account)

    then:
    result.size() == 4
    result.each {
      assert it.accountName == account
    }

    where:
    account = 'prod'
  }

  void "getAllByAccountAndRegion lists only those in supplied account and region"() {
    when:
    def result = provider.getAllByAccountAndRegion(false, account, region)

    then:
    result.size() == 2
    result.each {
      assert it.accountName == account
      assert it.region == region
    }

    where:
    account = 'prod'
    region = 'us-west-1'
  }

  void "getAllByAccountAndName lists only those in supplied account with supplied name"() {
    when:
    def result = provider.getAllByAccountAndName(false, account, name)

    then:
    result.size() == 2
    result.each {
      assert it.accountName == account
      assert it.name == name
    }

    where:
    account = 'prod'
    name = 'a'
  }

  void "get returns match based on account, region, and name"() {

    when:
    def result = provider.get(account, region, name, null)

    then:
    result != null
    result.accountName == account
    result.region == region
    result.name == name

    where:
    account = 'prod'
    region = 'us-east-1'
    name = 'a'

  }

  void "getById returns match based on account, region, and id"() {

    when:
    def result = provider.getById(account, region, id, null)

    then:
    result != null
    result.accountName == account
    result.region == region
    result.id == id

    where:
    account = 'prod'
    region = 'us-east-1'
    id = 'sg-a'
  }

  void "should add both ipRangeRules and securityGroup rules"() {
    given:
    String groupId = 'sg-a'
    String groupName = 'name-a'
    String vpcId = null
    SecurityGroup mixedRangedGroupA = SecurityGroup.builder()
      .groupId(groupId)
      .groupName(groupName)
      .vpcId(vpcId)
      .description('a')
      .ipPermissions(
        IpPermission.builder()
          .ipProtocol('tcp')
          .fromPort(7001)
          .toPort(8080)
          .ipRanges(IpRange.builder().cidrIp('0.0.0.0/32').build(), IpRange.builder().cidrIp('0.0.0.1/31').build())
          .ipv6Ranges(Ipv6Range.builder().cidrIpv6('::/0').build())
          .userIdGroupPairs(
            UserIdGroupPair.builder().groupId('sg-b').groupName('name-b').userId('test').build()
          )
          .build()
      )
      .build()

    String account = 'test'
    String region = 'us-east-1'
    def key = Keys.getSecurityGroupKey(groupName, groupId, region, account, vpcId)
    Map<String, Object> attributes = mapper.convertValue(mixedRangedGroupA, AwsInfrastructureProvider.ATTRIBUTES)
    def cacheData = new DefaultCacheData(key, attributes, [:])
    cache.merge(Keys.Namespace.SECURITY_GROUPS.ns, cacheData)

    when:
    def cachedValue = provider.get(account, region, groupName, vpcId)
    def securityGroupRules = cachedValue.inboundRules.findAll { it.class.isAssignableFrom(SecurityGroupRule)}
    def ipRangeRules = cachedValue.inboundRules.findAll { it.class.isAssignableFrom(IpRangeRule)}

    then:
    cachedValue.inboundRules.size() == 4
    securityGroupRules.size() == 1
    ipRangeRules.size() == 3
    securityGroupRules[0].protocol == 'tcp'
    ipRangeRules.protocol == ['tcp', 'tcp', 'tcp']
    ipRangeRules.range.ip == ['0.0.0.0', '0.0.0.1', '::']
    ipRangeRules.range.cidr == ['/32', '/31', '/0']

  }

  void "should read a security group cached with ipRanges as CIDR strings by an SDK v1 clouddriver"() {
    given:
    String account = 'test'
    String region = 'us-east-1'
    def key = Keys.getSecurityGroupKey('name-a', 'sg-a', region, account, null)
    Map<String, Object> attributes = [
      groupId      : 'sg-a',
      groupName    : 'name-a',
      description  : 'a',
      ipPermissions: [
        [
          ipProtocol: 'tcp',
          fromPort  : 443,
          toPort    : 443,
          ipRanges  : ['10.0.0.0/8', '0.0.0.0/0'],
          ipv4Ranges: [[cidrIp: '10.0.0.0/8', description: 'corp'], [cidrIp: '0.0.0.0/0']]
        ]
      ]
    ]
    cache.merge(Keys.Namespace.SECURITY_GROUPS.ns, new DefaultCacheData(key, attributes, [:]))

    when:
    def cachedValue = provider.get(account, region, 'name-a', null)

    then:
    cachedValue.inboundRules.size() == 2
    cachedValue.inboundRules.range.ip.sort() == ['0.0.0.0', '10.0.0.0']
    cachedValue.inboundRules.range.cidr.sort() == ['/0', '/8']
  }

  void "should add security group ingress with different protocols"() {
    given:
    SecurityGroup securityGroupA = SecurityGroup.builder().ownerId("accountId1").groupId('sg-a').groupName('name-a').description('a').build()
    SecurityGroup securityGroupB = SecurityGroup.builder().ownerId("accountId1").groupId('sg-b').groupName('name-b').description('b')
      .ipPermissions(
        IpPermission.builder().ipProtocol("TCP").fromPort(7001).toPort(7001).userIdGroupPairs(
          UserIdGroupPair.builder().userId("accountId1").groupId(securityGroupA.groupId()).groupName(securityGroupA.groupName()).build()
        ).build(),
        IpPermission.builder().ipProtocol("UDP").fromPort(7001).toPort(7001).userIdGroupPairs(
          UserIdGroupPair.builder().userId("accountId1").groupId(securityGroupA.groupId()).groupName(securityGroupA.groupName()).build()
        ).build()
      )
      .build()
    String account = 'test'
    String region = 'us-east-1'
    def key = Keys.getSecurityGroupKey('name-b', 'sg-b', region, account, null)
    Map<String, Object> attributes = mapper.convertValue(securityGroupB, AwsInfrastructureProvider.ATTRIBUTES)
    def cacheData = new DefaultCacheData(key, attributes, [:])
    cache.merge(Keys.Namespace.SECURITY_GROUPS.ns, cacheData)

    when:
    def sg = provider.get(account, region, 'name-b', null)

    then:
    sg == new AmazonSecurityGroup(id: "sg-b", name: "name-b", description: "b",
      accountName: account, region: region, inboundRules: [
      new SecurityGroupRule(protocol: "TCP",
        securityGroup: new AmazonSecurityGroup(
          id: 'sg-a',
          name: 'name-a',
          accountName: "accountName1",
          accountId: "accountId1",
          region: region
        ),
        portRanges: [
          new Rule.PortRange(startPort: 7001, endPort: 7001)
        ] as SortedSet
      ),
      new SecurityGroupRule(protocol: "UDP",
        securityGroup: new AmazonSecurityGroup(
          id: 'sg-a',
          name: 'name-a',
          accountName: "accountName1",
          accountId: "accountId1",
          region: region
        ),
        portRanges: [
          new Rule.PortRange(startPort: 7001, endPort: 7001)
        ] as SortedSet
      )
    ],
      tags: [])
    0 * _
  }

  void "should return tags as AWS SDK Tag objects that can be serialized"() {
    given:
    String account = 'test'
    String region = 'us-east-1'
    SecurityGroup group = SecurityGroup.builder()
      .groupId('sg-tagged')
      .groupName('name-tagged')
      .description('tagged')
      .tags(Tag.builder().key('Name').value('tagged').build(), Tag.builder().key('team').value('ecs').build())
      .build()
    def key = Keys.getSecurityGroupKey('name-tagged', 'sg-tagged', region, account, null)
    Map<String, Object> attributes = mapper.convertValue(group, AwsInfrastructureProvider.ATTRIBUTES)
    cache.merge(Keys.Namespace.SECURITY_GROUPS.ns, new DefaultCacheData(key, attributes, [:]))

    when:
    def sg = provider.get(account, region, 'name-tagged', null)
    def json = mapper.writeValueAsString(sg)

    then:
    sg.tags*.class.unique() == [Tag]
    sg.tags == group.tags()
    mapper.readTree(json).get('tags')*.get('key')*.asText() == ['Name', 'team']
  }

  void "should group ipRangeRules by addressable range"() {
    given:
    String account = 'test'
    String region = 'us-east-1'
    SecurityGroup group = SecurityGroup.builder()
      .groupId('sg-a')
      .groupName('name-a')
      .description('a')
      .ipPermissions(
        IpPermission.builder()
          .ipProtocol('tcp')
          .fromPort(7001)
          .toPort(8080)
          .ipRanges(IpRange.builder().cidrIp('0.0.0.0/32').build())
          .build(),
        IpPermission.builder()
          .ipProtocol('tcp')
          .fromPort(7000)
          .toPort(8000)
          .ipRanges(IpRange.builder().cidrIp('0.0.0.0/32').build(), IpRange.builder().cidrIp('0.0.0.1/31').build())
          .build()
      )
      .build()
    def key = Keys.getSecurityGroupKey('name-a', 'sg-a', region, account, null)
    Map<String, Object> attributes = mapper.convertValue(group, AwsInfrastructureProvider.ATTRIBUTES)
    def cacheData = new DefaultCacheData(key, attributes, [:])
    cache.merge(Keys.Namespace.SECURITY_GROUPS.ns, cacheData)

    when:
    def cachedValue = provider.get(account, region, 'name-a', null)

    then:
    cachedValue.inboundRules.size() == 2
    cachedValue.inboundRules.protocol == ['tcp', 'tcp']
    cachedValue.inboundRules.range.ip == ['0.0.0.0', '0.0.0.1']
    cachedValue.inboundRules.range.cidr == ['/32', '/31']
    cachedValue.inboundRules[0].portRanges.startPort == [7000, 7001]
    cachedValue.inboundRules[0].portRanges.endPort == [8000, 8080]
    cachedValue.inboundRules[1].portRanges.startPort == [7000]
    cachedValue.inboundRules[1].portRanges.endPort == [8000]
  }

  void "should include range rules with the same ip range but different protocols"() {
    given:
    String account = 'test'
    String region = 'us-east-1'
    SecurityGroup group = SecurityGroup.builder()
      .groupId('sg-a')
      .groupName('name-a')
      .description('a')
      .ipPermissions(
        IpPermission.builder()
          .ipProtocol('udp')
          .fromPort(7001)
          .toPort(8080)
          .ipRanges(IpRange.builder().cidrIp('0.0.0.0/32').build())
          .build(),
        IpPermission.builder()
          .ipProtocol('tcp')
          .fromPort(7001)
          .toPort(8080)
          .ipRanges(IpRange.builder().cidrIp('0.0.0.0/32').build(), IpRange.builder().cidrIp('0.0.0.1/31').build())
          .build()
      )
      .build()
    def key = Keys.getSecurityGroupKey('name-a', 'sg-a', region, account, null)
    Map<String, Object> attributes = mapper.convertValue(group, AwsInfrastructureProvider.ATTRIBUTES)
    def cacheData = new DefaultCacheData(key, attributes, [:])
    cache.merge(Keys.Namespace.SECURITY_GROUPS.ns, cacheData)

    when:
    def cachedValue = provider.get(account, region, 'name-a', null)

    then:
    cachedValue.inboundRules.size() == 3
    cachedValue.inboundRules.protocol == ['tcp', 'udp', 'tcp']
    cachedValue.inboundRules.range.ip == ['0.0.0.0', '0.0.0.0', '0.0.0.1']
    cachedValue.inboundRules.range.cidr == ['/32', '/32', '/31']
    cachedValue.inboundRules.portRanges.startPort.flatten() == [7001, 7001, 7001]
    cachedValue.inboundRules.portRanges.endPort.flatten() == [8080, 8080, 8080]
  }

  void "should fetch and include groupName if not present in ingress rule"() {
    given:
    String vpcId = 'vpc-1234'
    String account = 'accountName1'
    String region = 'us-east-1'
    SecurityGroup securityGroupB = SecurityGroup.builder().ownerId(account).groupId('sg-b').groupName('name-b').description('b').vpcId(vpcId).build()
    SecurityGroup securityGroupA = SecurityGroup.builder().ownerId(account).groupId('sg-a').groupName('name-a').description('a').vpcId(vpcId)
      .ipPermissions(
        IpPermission.builder().ipProtocol("TCP").fromPort(7001).toPort(7001).userIdGroupPairs(
          UserIdGroupPair.builder().userId("accountId1").groupId(securityGroupB.groupId()).build()
        ).build()
      )
      .build()
    def keyA = Keys.getSecurityGroupKey('name-a', 'sg-a', region, account, vpcId)
    def keyB = Keys.getSecurityGroupKey('name-b', 'sg-b', region, account, vpcId)
    Map<String, Object> attributesA = mapper.convertValue(securityGroupA, AwsInfrastructureProvider.ATTRIBUTES)
    Map<String, Object> attributesB = mapper.convertValue(securityGroupB, AwsInfrastructureProvider.ATTRIBUTES)
    def cacheDataA = new DefaultCacheData(keyA, attributesA, [:])
    def cacheDataB = new DefaultCacheData(keyB, attributesB, [:])
    cache.mergeAll(Keys.Namespace.SECURITY_GROUPS.ns, [cacheDataA, cacheDataB])

    when:
    def sg = provider.get(account, region, 'name-a', vpcId)

    then:
    sg.inboundRules.size() == 1
    sg.inboundRules[0].securityGroup.name == 'name-b'
    0 * _
  }

  void "should fetch vpcId from cache if group is in a different account"() {
    given:
    String vpcId1 = 'vpc-1234'
    String vpcId2 = 'vpc-2345'
    String account1 = 'accountName1'
    String account2 = 'accountName2'
    String region = 'us-east-1'
    SecurityGroup securityGroupB = SecurityGroup.builder().ownerId(account2).groupId('sg-b').groupName('name-b').description('b').vpcId(vpcId2).build()
    SecurityGroup securityGroupA = SecurityGroup.builder().ownerId(account1).groupId('sg-a').groupName('name-a').description('a').vpcId(vpcId1)
      .ipPermissions(
        IpPermission.builder().ipProtocol("TCP").fromPort(7001).toPort(7001).userIdGroupPairs(
          UserIdGroupPair.builder().userId("accountId2").groupId(securityGroupB.groupId()).build()
        ).build()
      )
      .build()
    def keyA = Keys.getSecurityGroupKey('name-a', 'sg-a', region, account1, vpcId1)
    def keyB = Keys.getSecurityGroupKey('name-b', 'sg-b', region, account2, vpcId2)
    Map<String, Object> attributesA = mapper.convertValue(securityGroupA, AwsInfrastructureProvider.ATTRIBUTES)
    Map<String, Object> attributesB = mapper.convertValue(securityGroupB, AwsInfrastructureProvider.ATTRIBUTES)
    def cacheDataA = new DefaultCacheData(keyA, attributesA, [:])
    def cacheDataB = new DefaultCacheData(keyB, attributesB, [:])
    cache.mergeAll(Keys.Namespace.SECURITY_GROUPS.ns, [cacheDataA, cacheDataB])

    when:
    def sg = provider.get(account1, region, 'name-a', vpcId1)

    then:
    sg.inboundRules.size() == 1
    sg.inboundRules[0].securityGroup.name == 'name-b'
    sg.inboundRules[0].securityGroup.vpcId == vpcId2
    0 * _
  }

  @Shared
  Map<String, Map<String, List<SecurityGroup>>> securityGroupMap = [
    prod: [
      'us-east-1': [
        SecurityGroup.builder().groupId('sg-a').groupName('a').build(),
        SecurityGroup.builder().groupId('sg-b').groupName('b').build(),
      ],
      'us-west-1': [
        SecurityGroup.builder().groupId('sg-a').groupName('a').build(),
        SecurityGroup.builder().groupId('sg-b').groupName('b').build(),
      ]
    ],
    test: [
      'us-east-1': [
        SecurityGroup.builder().groupId('sg-a').groupName('a').build(),
        SecurityGroup.builder().groupId('sg-b').groupName('b').build(),
      ],
      'us-west-1': [
        SecurityGroup.builder().groupId('sg-a').groupName('a').build(),
        SecurityGroup.builder().groupId('sg-b').groupName('b').build(),
      ]
    ]
  ]

  private List<CacheData> getAllGroups() {
    securityGroupMap.collect { String account, Map<String, List<SecurityGroup>> regions ->
      regions.collect { String region, List<SecurityGroup> groups ->
        groups.collect { SecurityGroup group ->
          Map<String, Object> attributes = mapper.convertValue(group, AwsInfrastructureProvider.ATTRIBUTES)
          new DefaultCacheData(Keys.getSecurityGroupKey(group.groupName(), group.groupId(), region, account, group.vpcId()), attributes, [:])
        }
      }.flatten()
    }.flatten()
  }
}
