/*
 * Copyright 2017 Lookout, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"):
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

package com.netflix.spinnaker.clouddriver.ecs.cache

import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.netflix.spinnaker.cats.cache.Cache
import com.netflix.spinnaker.cats.cache.DefaultCacheData
import com.netflix.spinnaker.clouddriver.aws.data.Keys
import com.netflix.spinnaker.clouddriver.ecs.EcsCloudProvider
import com.netflix.spinnaker.clouddriver.ecs.cache.client.EcsLoadbalancerCacheClient
import com.netflix.spinnaker.clouddriver.ecs.cache.model.EcsLoadBalancerCache
import com.netflix.spinnaker.clouddriver.ecs.provider.view.EcsAccountMapper
import spock.lang.Specification
import spock.lang.Unroll
import spock.lang.Subject

class EcsLoadbalancerCacheClientSpec extends Specification {
  def cacheView = Mock(Cache)
  def objectMapper = new ObjectMapper()
                          .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
  def accountMapper = Mock(EcsAccountMapper)

  @Subject
  def client = new EcsLoadbalancerCacheClient(cacheView, objectMapper, accountMapper)

  @Unroll
  def 'should convert cache data into object with the DNS name keyed as #dnsNameKey'() {
    given:
    def loadBalancerName = 'test-name'
    def ecsAccount = 'ecsAccount'
    def awsAccount = 'awsAccount'
    def region = 'us-west-1'
    def vpcId = 'vpc-id'
    def loadBalancerType = 'classic'
    def targetGroupName = 'test-target-group'

    accountMapper.fromEcsAccountNameToAwsAccountName(ecsAccount) >> awsAccount
    accountMapper.fromAwsAccountNameToEcsAccountName(awsAccount) >> ecsAccount

    def loadbalancerKey = Keys.getLoadBalancerKey(loadBalancerName, awsAccount, region, vpcId, loadBalancerType)
    def targetGroupKey = Keys.getTargetGroupKey(targetGroupName, awsAccount, region, TargetTypeEnum.INSTANCE.toString(), vpcId)

    def givenEcsLoadbalancer = new EcsLoadBalancerCache(
      account: ecsAccount,
      region: region,
      loadBalancerArn: 'arn',
      loadBalancerType: loadBalancerType,
      cloudProvider: EcsCloudProvider.ID,
      listeners: [[port: 80, defaultActions: [[type: "authenticate-oidc", authenticateOidcConfig: [clientId: 'public-id']],
                                             [type: "forward", targetGroupName: "default"]],
                   rules: [[priority: "10", conditions: [[field: "path-pattern", values: ["/api/*"]]],
                            actions: [[type: "forward", targetGroupName: "api"]]]]]],
      scheme: 'scheme',
      availabilityZones: [],
      ipAddressType: 'ipv4',
      loadBalancerName: loadBalancerName,
      canonicalHostedZoneId: 'zone-id',
      vpcId: vpcId,
      dnsname: 'dns-name',
      createdTime: System.currentTimeMillis(),
      subnets: [],
      securityGroups: [],
      targetGroups: [targetGroupName],
      serverGroups: []
    )

    def attributes = objectMapper.convertValue(givenEcsLoadbalancer, Map)
    attributes[dnsNameKey] = attributes.remove('dnsname')
    attributes.listeners[0].rules[0].actions[0].authenticateOidcConfig = [clientSecret: 'secret']
    attributes.listeners[0].defaultActions[0].authenticateOidcConfig.clientSecret = 'default-secret'
    def relations = [targetGroups: [targetGroupKey]]

    when:
    def retrievedLoadbalancers = client.findAll()

    then:
    cacheView.filterIdentifiers(_, _) >> Collections.singleton(loadbalancerKey)
    cacheView.getAll(_, _, _) >> Collections.singleton(new DefaultCacheData(loadbalancerKey, attributes, relations))
    retrievedLoadbalancers.size() == 1
    retrievedLoadbalancers.get(0) == givenEcsLoadbalancer

    where:
    dnsNameKey << [
      'dnsName', // what the AWS load balancer caching agent writes
      'dnsname', // legacy: cached before the AWS SDK v2 move
    ]
  }
}
