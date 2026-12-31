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

package com.netflix.spinnaker.clouddriver.ecs.services

import software.amazon.awssdk.services.ec2.model.Instance
import software.amazon.awssdk.services.ec2.model.Placement
import software.amazon.awssdk.services.ecs.model.Container
import software.amazon.awssdk.services.ecs.model.ContainerDefinition
import software.amazon.awssdk.services.ecs.model.HealthCheck
import software.amazon.awssdk.services.ecs.model.LoadBalancer
import software.amazon.awssdk.services.ecs.model.NetworkBinding
import software.amazon.awssdk.services.ecs.model.TaskDefinition
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealth
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthDescription
import com.netflix.spinnaker.clouddriver.ecs.cache.client.*
import com.netflix.spinnaker.clouddriver.ecs.cache.model.ContainerInstance
import com.netflix.spinnaker.clouddriver.ecs.cache.model.EcsTargetHealth
import com.netflix.spinnaker.clouddriver.ecs.cache.model.Service
import com.netflix.spinnaker.clouddriver.ecs.cache.model.Task
import com.netflix.spinnaker.clouddriver.ecs.cache.model.TaskHealth
import com.netflix.spinnaker.clouddriver.ecs.security.ECSCredentialsConfig
import org.assertj.core.util.Lists
import spock.lang.Specification
import spock.lang.Subject

class ContainerInformationServiceSpec extends Specification {
  def ecsCredentialsConfig = Mock(ECSCredentialsConfig)
  def taskCacheClient = Mock(TaskCacheClient)
  def serviceCacheClient = Mock(ServiceCacheClient)
  def taskHealthCacheClient = Mock(TaskHealthCacheClient)
  def taskDefinitionCacheClient = Mock(TaskDefinitionCacheClient)
  def ecsInstanceCacheClient = Mock(EcsInstanceCacheClient)
  def containerInstanceCacheClient = Mock(ContainerInstanceCacheClient)
  def targetHealthCacheClient = Mock(TargetHealthCacheClient)

  @Subject
  def service = new ContainerInformationService(ecsCredentialsConfig,
    taskCacheClient,
    serviceCacheClient,
    taskHealthCacheClient,
    taskDefinitionCacheClient,
    ecsInstanceCacheClient,
    containerInstanceCacheClient,
    targetHealthCacheClient)

  def 'should return a proper health status'() {
    given:
    def taskId = 'task-id'
    def serviceName = 'test-service-name'
    def state = 'Up'
    def type = 'loadbalancer'

    def cachedService = new Service(
      serviceName: serviceName,
      loadBalancers: [LoadBalancer.builder().build()]
    )

    def cachedTaskHealth = new TaskHealth(
      taskId: taskId,
      state: state,
      type: type
    )

    serviceCacheClient.get(_) >> cachedService
    taskHealthCacheClient.get(_) >> cachedTaskHealth
    taskCacheClient.get(_) >> new Task(lastStatus: 'RUNNING')
    taskDefinitionCacheClient.get(_) >> TaskDefinition.builder().build()

    def expectedHealthStatus = [
      [
        instanceId: taskId,
        state     : state,
        type      : type
      ],
      [
        instanceId: taskId,
        state     : 'Up',
        type      :'ecs',
        healthClass: 'platform'
      ]
    ]

    when:
    def retrievedHealthStatus = service.getHealthStatus(taskId, serviceName, 'test-account', 'us-west-1')

    then:
    retrievedHealthStatus == expectedHealthStatus
  }

  def 'should return a unknown health status when the service cache is null'() {
    given:
    def taskId = 'task-id'
    def serviceName = 'test-service-name'
    def state = 'Up'
    def type = 'loadBalancer'

    def cachedTaskHealth = new TaskHealth(
      taskId: taskId,
      state: state,
      type: type
    )

    serviceCacheClient.get(_) >> null
    taskHealthCacheClient.get(_) >> cachedTaskHealth
    taskDefinitionCacheClient.get(_) >> TaskDefinition.builder().build()

    def expectedHealthStatus = [
      [
        instanceId: taskId,
        state     : 'Unknown',
        type      : type
      ]
    ]

    when:
    def retrievedHealthStatus = service.getHealthStatus(taskId, serviceName, 'test-account', 'us-west-1')

    then:
    retrievedHealthStatus == expectedHealthStatus
  }

  def 'should return a unknown health status when the task cache is null'() {
    given:
    def taskId = 'task-id'
    def serviceName = 'test-service-name'
    def type = 'loadBalancer'

    def cachedService = new Service(
      serviceName: serviceName,
      loadBalancers: [LoadBalancer.builder().build()]
    )

    serviceCacheClient.get(_) >> cachedService
    taskHealthCacheClient.get(_) >> null

    def expectedHealthStatus = [
      [
        instanceId: taskId,
        state     : 'Unknown',
        type      : type
      ]
    ]

    when:
    def retrievedHealthStatus = service.getHealthStatus(taskId, serviceName, 'test-account', 'us-west-1')

    then:
    retrievedHealthStatus == expectedHealthStatus
  }

  def 'stopping task reports draining platform health even with unknown health check'() {
    given:
    def task = new Task(lastStatus: 'RUNNING', desiredStatus: 'STOPPED', healthStatus: 'UNKNOWN')

    when:
    def health = service.getHealthStatus('task-id', task, null, true, 'test-account', 'us-west-1')

    then:
    health.find { it.type == 'ecs' }.state == 'Draining'
  }

  def 'should return correct health status based on last task status with no health checks defined'() {
    setup:
    def taskId = 'task-id'
    def serviceName = 'test-service-name'
    def cachedService = new Service(
      serviceName: serviceName,
      loadBalancers: [LoadBalancer.builder().build()]
    )

    serviceCacheClient.get(_) >> cachedService
    taskCacheClient.get(_) >> new Task(lastStatus: lastStatus, healthStatus: healthStatus)
    taskDefinitionCacheClient.get(_) >> TaskDefinition.builder().build()
    def expectedHealthStatus = [
      [
        instanceId: taskId,
        state     : 'Unknown',
        type      : 'loadBalancer'
      ],
      [
        instanceId: taskId,
        state     : resultStatus,
        type      : 'ecs',
        healthClass: 'platform'
      ]
    ]
    def retrievedHealthStatus = service.getHealthStatus(taskId, serviceName, 'test-account', 'us-west-1')

    expect:
    retrievedHealthStatus == expectedHealthStatus

    where:
    healthStatus  | resultStatus  | lastStatus
    'UNKNOWN'     | 'Starting'    | 'PROVISIONING'
    'UNKNOWN'     | 'Starting'    | 'PENDING'
    'UNKNOWN'     | 'Starting'    | 'ACTIVATING'
    'UNKNOWN'     | 'Up'          | 'RUNNING'
    'UNHEALTHY'   | 'Down'        | 'PROVISIONING'
    'UNHEALTHY'   | 'Down'        | 'PENDING'
    'UNHEALTHY'   | 'Down'        | 'ACTIVATING'
    'UNHEALTHY'   | 'Down'        | 'RUNNING'
  }

  def 'should return correct health status based on health status with health check defined'() {
    setup:
    def taskId = 'task-id'
    def serviceName = 'test-service-name'
    def cachedService = new Service(
      serviceName: serviceName,
      loadBalancers: [LoadBalancer.builder().build()]
    )

    serviceCacheClient.get(_) >> cachedService
    taskCacheClient.get(_) >> new Task(lastStatus: lastStatus, healthStatus: healthStatus)
    taskDefinitionCacheClient.get(_) >> TaskDefinition.builder().containerDefinitions(
      ContainerDefinition.builder().healthCheck(HealthCheck.builder().command(Lists.newArrayList("myCommand")).build()).build()
    ).build()
    def expectedHealthStatus = [
      [
        instanceId: taskId,
        state     : 'Unknown',
        type      : 'loadBalancer'
      ],
      [
        instanceId: taskId,
        state     : resultStatus,
        type      : 'ecs',
        healthClass: 'platform'
      ]
    ]
    def retrievedHealthStatus = service.getHealthStatus(taskId, serviceName, 'test-account', 'us-west-1')

    expect:
    retrievedHealthStatus == expectedHealthStatus

    where:
    healthStatus  | resultStatus  | lastStatus
    'UNKNOWN'     | 'Starting'    | 'PROVISIONING'
    'UNKNOWN'     | 'Starting'    | 'PENDING'
    'UNKNOWN'     | 'Starting'    | 'ACTIVATING'
    'UNKNOWN'     | 'Starting'    | 'RUNNING'
    'UNHEALTHY'   | 'Down'        | 'PROVISIONING'
    'UNHEALTHY'   | 'Down'        | 'PENDING'
    'UNHEALTHY'   | 'Down'        | 'ACTIVATING'
    'UNHEALTHY'   | 'Down'        | 'RUNNING'
    'HEALTHY'     | 'Starting'    | 'PROVISIONING'
    'HEALTHY'     | 'Starting'    | 'PENDING'
    'HEALTHY'     | 'Starting'    | 'ACTIVATING'
    'HEALTHY'     | 'Up'          | 'RUNNING'
  }

  def 'should return Up health check status if task is running but healthcheck in container definition is null and targetHealthchecks related container is null'() {
    given:
    def taskId = 'task-id'
    def serviceName = 'test-service-name'
    def type = 'loadBalancer'

    def cachedService = new Service(
      serviceName: serviceName,
      loadBalancers: [LoadBalancer.builder().build()]
    )

    serviceCacheClient.get(_) >> cachedService
    taskCacheClient.get(_) >> new Task(lastStatus: lastStatus, healthStatus: healthStatus)
    taskDefinitionCacheClient.get(_) >> TaskDefinition.builder().containerDefinitions(ContainerDefinition.builder().build()).build()
    targetHealthCacheClient.get(_) >> null

    def expectedHealthStatus = [
      [
        instanceId: taskId,
        state     : 'Unknown',
        type      : type
      ],
      [
        instanceId: taskId,
        state     : resultStatus,
        type      : 'ecs',
        healthClass: 'platform'
      ]
    ]
    def retrievedHealthStatus = service.getHealthStatus(taskId, serviceName, 'test-account', 'us-west-1')

    expect:
    retrievedHealthStatus == expectedHealthStatus

    where:
    healthStatus  | resultStatus  | lastStatus
    'UNKNOWN'     | 'Starting'    | 'PROVISIONING'
    'UNKNOWN'     | 'Starting'    | 'PENDING'
    'UNKNOWN'     | 'Starting'    | 'ACTIVATING'
    'UNKNOWN'     | 'Up'          | 'RUNNING'
  }

  def 'should return health status based on target group if task is running but healthcheck in container definition is null and container has a targetHealthcheck defined'() {
    given:
    def taskId = 'task-id'
    def serviceName = 'test-service-name'
    def type = 'loadBalancer'

    def cachedService = new Service(
      serviceName: serviceName,
      loadBalancers: [LoadBalancer.builder().build()]
    )

    serviceCacheClient.get(_) >> cachedService
    taskCacheClient.get(_) >> new Task(lastStatus: lastStatus, healthStatus: healthStatus)
    taskDefinitionCacheClient.get(_) >> TaskDefinition.builder().containerDefinitions(ContainerDefinition.builder().build()).build()
    targetHealthCacheClient.get(_) >> new EcsTargetHealth(targetHealthDescriptions: List.of(
      TargetHealthDescription.builder().targetHealth(TargetHealth.builder().state(targetHealthStatus).build()).build()
    ))

    def expectedHealthStatus = [
      [
        instanceId: taskId,
        state     : 'Unknown',
        type      : type
      ],
      [
        instanceId: taskId,
        state     : resultStatus,
        type      : 'ecs',
        healthClass: 'platform'
      ]
    ]
    def retrievedHealthStatus = service.getHealthStatus(taskId, serviceName, 'test-account', 'us-west-1')

    expect:
    retrievedHealthStatus == expectedHealthStatus

    where:
    healthStatus  | resultStatus  | lastStatus  | targetHealthStatus
    'UNKNOWN'     | 'Starting'    | 'RUNNING'   | 'initial'
    'UNKNOWN'     | 'Up'          | 'RUNNING'   | 'healthy'
    'UNKNOWN'     | 'Down'        | 'RUNNING'   | 'unhealthy'
    'UNKNOWN'     | 'Down'        | 'RUNNING'   | 'unused'
    'UNKNOWN'     | 'Down'        | 'RUNNING'   | 'draining'
    'UNKNOWN'     | 'Down'        | 'RUNNING'   | 'unavailable'

  }

  def 'should return health status based on target group if task is running but healthcheck in container definition is null and container has multiple targetHealthcheck related'() {
    given:
    def taskId = 'task-id'
    def serviceName = 'test-service-name'
    def type = 'loadBalancer'

    def cachedService = new Service(
      serviceName: serviceName,
      loadBalancers: [LoadBalancer.builder().build()]
    )

    serviceCacheClient.get(_) >> cachedService
    taskCacheClient.get(_) >> new Task(lastStatus: lastStatus, healthStatus: healthStatus)
    taskDefinitionCacheClient.get(_) >> TaskDefinition.builder().containerDefinitions(ContainerDefinition.builder().build()).build()
    targetHealthCacheClient.get(_) >> new EcsTargetHealth(targetHealthDescriptions: List.of(
      TargetHealthDescription.builder().targetHealth(TargetHealth.builder().state(targetHealthStatus1).build()).build(),
      TargetHealthDescription.builder().targetHealth(TargetHealth.builder().state(targetHealthStatus2).build()).build()
    ))

    def expectedHealthStatus = [
      [
        instanceId: taskId,
        state     : 'Unknown',
        type      : type
      ],
      [
        instanceId: taskId,
        state     : resultStatus,
        type      : 'ecs',
        healthClass: 'platform'
      ]
    ]
    def retrievedHealthStatus = service.getHealthStatus(taskId, serviceName, 'test-account', 'us-west-1')

    expect:
    retrievedHealthStatus == expectedHealthStatus

    where:
    healthStatus  | resultStatus  | lastStatus  | targetHealthStatus1 | targetHealthStatus2
    'UNKNOWN'     | 'Starting'    | 'RUNNING'   | 'initial'           | 'draining'
    'UNKNOWN'     | 'Starting'    | 'RUNNING'   | 'draining'          | 'initial'
    'UNKNOWN'     | 'Up'          | 'RUNNING'   | 'healthy'           | 'draining'
    'UNKNOWN'     | 'Up'          | 'RUNNING'   | 'draining'          | 'healthy'
    'UNKNOWN'     | 'Up'          | 'RUNNING'   | 'unhealthy'         | 'healthy'

  }

  def 'should return a proper private address for a task'() {
    given:
    def account = 'test-account'
    def region = 'us-west-1'
    def containerInstanceArn = 'container-instance-arn'
    def ip = '127.0.0.1'
    def port = 1337

    def ecsAccount = new ECSCredentialsConfig.Account(
      name: account,
      awsAccount: 'aws-' + account
    )

    def task = new Task(
      containerInstanceArn: containerInstanceArn,
      containers: [
        Container.builder().networkBindings(NetworkBinding.builder().hostPort(port).build()).build()
      ]
    )

    def containerInstance = new ContainerInstance(
      ec2InstanceId: 'i-deadbeef'
    )

    def instance = Instance.builder()
      .privateIpAddress(ip)
      .build()

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsInstanceCacheClient.find(_, _, _) >> [instance]
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]

    when:
    def retrievedIp = service.getTaskPrivateAddress(account, region, task)

    then:
    retrievedIp == ip + ':' + port
  }

  def 'should return a null when port is out of range'() {
    given:
    def task = new Task(
      containers: [
        Container.builder().networkBindings(NetworkBinding.builder().hostPort(999999999).build()).build()
      ]
    )

    when:
    def retrievedIp = service.getTaskPrivateAddress('test-account', 'us-west-1', task)

    then:
    retrievedIp == null
  }

  def 'should return a null when container instance IP address is not yet cached'() {
    given:
    def account = 'test-account'
    def region = 'us-west-1'
    def containerInstanceArn = 'container-instance-arn'
    def port = 1337

    def ecsAccount = new ECSCredentialsConfig.Account(
      name: account,
      awsAccount: 'aws-' + account
    )

    def task = new Task(
      containerInstanceArn: containerInstanceArn,
      containers: [
        Container.builder().networkBindings(NetworkBinding.builder().hostPort(port).build()).build()
      ]
    )

    def containerInstance = new ContainerInstance(
      ec2InstanceId: 'i-deadbeef'
    )

    def instance = Instance.builder().build()

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsInstanceCacheClient.find(_, _, _) >> [instance]
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]

    when:
    def retrievedIp = service.getTaskPrivateAddress(account, region, task)

    then:
    retrievedIp == null
  }

  def 'should return a unknown when there is no container instance for the task'() {
    given:
    def task = new Task(
      containerInstanceArn: 'container-instance-arn',
      containers: [
        Container.builder().networkBindings(NetworkBinding.builder().hostPort(1337).build()).build()
      ]
    )

    containerInstanceCacheClient.get(_) >> null

    when:
    def retrievedIp = service.getTaskPrivateAddress('test-account', 'us-west-1', task)

    then:
    retrievedIp == null
  }

  def 'should return a unknown when there is no ec2 instance for the container'() {
    given:
    def task = new Task(
      containerInstanceArn: 'container-instance-arn',
      containers: [
        Container.builder().networkBindings(NetworkBinding.builder().hostPort(1337).build()).build()
      ]
    )

    def ecsAccount = new ECSCredentialsConfig.Account(
      name: 'test-account',
      awsAccount: 'aws-test-account'
    )

    def containerInstance = new ContainerInstance(
      ec2InstanceId: 'i-deadbeef'
    )

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsInstanceCacheClient.find(_, _, _) >> []
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]

    when:
    def retrievedIp = service.getTaskPrivateAddress('test-account', 'us-west-1', task)

    then:
    retrievedIp == null
  }

  def 'should return null when task has multiple network bindings'() {
    given:
    def account = 'test-account'
    def region = 'us-west-1'

    def ecsAccount = new ECSCredentialsConfig.Account(
      name: account,
      awsAccount: 'aws-' + account
    )

    def task = new Task(
      containerInstanceArn: 'container-instance-arn',
      containers: [
        Container.builder().networkBindings(NetworkBinding.builder().hostPort(1234).build()).build(),
        Container.builder().networkBindings(NetworkBinding.builder().hostPort(5678).build()).build()
      ]
    )

    def containerInstance = new ContainerInstance(
      ec2InstanceId: 'i-deadbeef'
    )

    def instance = Instance.builder()
      .privateIpAddress('127.0.0.1')
      .build()

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsInstanceCacheClient.find(_, _, _) >> [instance]
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]

    when:
    def retrievedIp = service.getTaskPrivateAddress(account, region, task)

    then:
    retrievedIp == null
  }

  def 'should return a proper address when task has multiple containers but only one network binding'() {
    given:
    def account = 'test-account'
    def region = 'us-west-1'
    def containerInstanceArn = 'container-instance-arn'
    def ip = '127.0.0.1'
    def port = 1337

    def ecsAccount = new ECSCredentialsConfig.Account(
      name: account,
      awsAccount: 'aws-' + account
    )

    def task = new Task(
      containerInstanceArn: containerInstanceArn,
      containers: [
        Container.builder().networkBindings(NetworkBinding.builder().hostPort(port).build()).build(),
        Container.builder().build()
      ]
    )

    def containerInstance = new ContainerInstance(
      ec2InstanceId: 'i-deadbeef'
    )

    def instance = Instance.builder()
      .privateIpAddress(ip)
      .build()

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsInstanceCacheClient.find(_, _, _) >> [instance]
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]

    when:
    def retrievedIp = service.getTaskPrivateAddress(account, region, task)

    then:
    retrievedIp == ip + ':' + port
  }

  def 'should throw an exception when container has multiple ec2 instances'() {
    given:
    def task = new Task(
      containerInstanceArn: 'container-instance-arn',
      containers: [
        Container.builder().networkBindings(NetworkBinding.builder().hostPort(1337).build()).build()
      ]
    )

    def ecsAccount = new ECSCredentialsConfig.Account(
      name: 'test-account',
      awsAccount: 'aws-test-account'
    )

    def containerInstance = new ContainerInstance(
      ec2InstanceId: 'i-deadbeef'
    )

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsInstanceCacheClient.find(_, _, _) >> [
      Instance.builder().instanceId("id-1").build(),
      Instance.builder().instanceId("id-2").build()
    ]
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]

    when:
    service.getTaskPrivateAddress('test-account', 'us-west-1', task)

    then:
    IllegalArgumentException exception = thrown()
    exception.message == 'There cannot be more than 1 EC2 container instance for a given region and instance ID.'
  }

  def 'should return the zone of the container instance for a task'() {
    given:
    def task = new Task(containerInstanceArn: 'container-instance-arn')
    def containerInstance = new ContainerInstance(ec2InstanceId: 'i-deadbeef')
    def ecsAccount = new ECSCredentialsConfig.Account(
      name: 'ecs-account',
      awsAccount: 'aws-test-account'
    )
    def givenInstance = Instance.builder()
      .instanceId('i-deadbeef')
      .privateIpAddress('0.0.0.0')
      .publicIpAddress('127.0.0.1')
      .placement(Placement.builder().availabilityZone('us-west-1a').build())
      .build()

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]
    ecsInstanceCacheClient.find(_, _, _) >> [givenInstance]

    when:
    def retrievedZone = service.getTaskZone('ecs-account', 'us-west-1', task)

    then:
    retrievedZone == 'us-west-1a'
  }

  def 'should return null when there is no container instance for the task'() {
    given:
    def task = new Task(
      containerInstanceArn: 'container-instance-arn'
    )

    containerInstanceCacheClient.get(_) >> null

    when:
    def retrievedZone = service.getTaskZone('test-account', 'us-west-1', task)

    then:
    retrievedZone == null
  }

  def 'should return null when container instance zone is not yet cached'() {
    given:
    def task = new Task(containerInstanceArn: 'container-instance-arn')
    def containerInstance = new ContainerInstance(ec2InstanceId: 'i-deadbeef')
    def ecsAccount = new ECSCredentialsConfig.Account(
      name: 'ecs-account',
      awsAccount: 'aws-test-account'
    )
    def givenInstance = Instance.builder()
      .instanceId('i-deadbeef')
      .privateIpAddress('0.0.0.0')
      .publicIpAddress('127.0.0.1')
      .build()

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]
    ecsInstanceCacheClient.find(_, _, _) >> [givenInstance]

    when:
    def retrievedZone = service.getTaskZone('ecs-account', 'us-west-1', task)

    then:
    retrievedZone == null
  }

  def 'should return a cluster name'() {
    given:
    def originalClusterName = 'test-cluster'
    def serviceName = 'test-service'
    def cachedService = new Service(
      serviceName: serviceName,
      clusterName: originalClusterName
    )

    serviceCacheClient.get(_) >> cachedService

    when:
    String returnedClusterName = service.getClusterName(serviceName, 'test-account', 'us-west-1')

    then:
    returnedClusterName == originalClusterName
  }

  def 'should return a cluster arn'() {
    given:
    def originalClusterArn = 'test-arn'
    def task = new Task(
      clusterArn: originalClusterArn
    )

    taskCacheClient.get(_) >> task

    when:
    String returnedClusterArn = service.getClusterArn('test-account', 'us-west-1', 'task-id')

    then:
    returnedClusterArn == originalClusterArn
  }

  def 'should return an ec2 instance'() {
    given:
    def task = new Task(containerInstanceArn: 'container-instance-arn')
    def containerInstance = new ContainerInstance(ec2InstanceId: 'i-deadbeef')
    def ecsAccount = new ECSCredentialsConfig.Account(
      name: 'ecs-account',
      awsAccount: 'aws-test-account'
    )
    def givenInstance = Instance.builder()
      .instanceId('i-deadbeef')
      .privateIpAddress('0.0.0.0')
      .publicIpAddress('127.0.0.1')
      .build()

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]
    ecsInstanceCacheClient.find(_, _, _) >> [givenInstance]


    when:
    def retrievedInstance = service.getEc2Instance('ecs-account', 'us-west-1', task)

    then:
    retrievedInstance == givenInstance
  }

  def 'should return an null when getting ec2 instance without a container instance'() {
    given:
    def task = new Task(containerInstanceArn: 'container-instance-arn')
    containerInstanceCacheClient.get(_) >> null


    when:
    def retrievedInstance = service.getEc2Instance('ecs-account', 'us-west-1', task)

    then:
    retrievedInstance == null
  }

  def 'should return an when no ec2 instances are cached'() {
    given:
    def task = new Task(containerInstanceArn: 'container-instance-arn')
    def containerInstance = new ContainerInstance(ec2InstanceId: 'i-deadbeef')
    def ecsAccount = new ECSCredentialsConfig.Account(
      name: 'ecs-account',
      awsAccount: 'aws-test-account'
    )

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]
    ecsInstanceCacheClient.find(_, _, _) >> []


    when:
    def retrievedInstance = service.getEc2Instance('ecs-account', 'us-west-1', task)

    then:
    retrievedInstance == null
  }

  def 'should throw an exception when multiple ec2 instances are found for one id'() {
    given:
    def task = new Task(containerInstanceArn: 'container-instance-arn')
    def containerInstance = new ContainerInstance(ec2InstanceId: 'i-deadbeef')
    def ecsAccount = new ECSCredentialsConfig.Account(
      name: 'ecs-account',
      awsAccount: 'aws-test-account'
    )
    def givenInstances = []
    0.upto(4, {
      givenInstances << Instance.builder()
        .instanceId("i-deadbee${it}")
        .privateIpAddress('0.0.0.0')
        .publicIpAddress('127.0.0.1')
        .build()
    })

    containerInstanceCacheClient.get(_) >> containerInstance
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]
    ecsInstanceCacheClient.find(_, _, _) >> givenInstances


    when:
    service.getEc2Instance('ecs-account', 'us-west-1', task)

    then:
    IllegalArgumentException exception = thrown()
    exception.message == 'There cannot be more than 1 EC2 container instance for a given region and instance ID.'
  }

  def 'should return an aws account name'(){
    given:
    def ecsAccount = new ECSCredentialsConfig.Account(
      name: 'ecs-account',
      awsAccount: 'aws-test-account'
    )
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]

    when:
    def retrievedAccountName = service.getAwsAccountName(ecsAccount.getName())

    then:
    retrievedAccountName == ecsAccount.getAwsAccount()
  }


  def 'should return an null when no aws account is found associated to the ecs account'(){
    given:
    def ecsAccount = new ECSCredentialsConfig.Account(
      name: 'ecs-account',
      awsAccount: 'aws-test-account'
    )
    ecsCredentialsConfig.getAccounts() >> [ecsAccount]

    when:
    def retrievedAccountName = service.getAwsAccountName('wrong-account')

    then:
    retrievedAccountName == null
  }
}
