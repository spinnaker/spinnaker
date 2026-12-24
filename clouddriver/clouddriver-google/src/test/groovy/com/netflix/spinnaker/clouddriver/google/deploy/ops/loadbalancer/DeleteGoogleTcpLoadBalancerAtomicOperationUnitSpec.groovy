/*
 * Copyright 2016 Google, Inc.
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

package com.netflix.spinnaker.clouddriver.google.deploy.ops.loadbalancer

import com.google.api.services.compute.Compute
import com.google.api.services.compute.model.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import com.netflix.spinnaker.clouddriver.data.task.Task
import com.netflix.spinnaker.clouddriver.data.task.TaskRepository
import com.netflix.spinnaker.clouddriver.google.GoogleApiTestUtils
import com.netflix.spinnaker.clouddriver.google.config.GoogleConfigurationProperties
import com.netflix.spinnaker.clouddriver.google.deploy.GoogleOperationPoller
import com.netflix.spinnaker.clouddriver.google.deploy.SafeRetry
import com.netflix.spinnaker.clouddriver.google.deploy.description.DeleteGoogleLoadBalancerDescription
import com.netflix.spinnaker.clouddriver.google.deploy.exception.GoogleOperationTimedOutException
import com.netflix.spinnaker.clouddriver.google.deploy.exception.GoogleResourceNotFoundException
import com.netflix.spinnaker.clouddriver.google.security.GoogleNamedAccountCredentials
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Subject

class DeleteGoogleTcpLoadBalancerAtomicOperationUnitSpec extends Specification {
  private static final BASE_PHASE = "test-phase"
  private static final ACCOUNT_NAME = "auto"
  private static final PROJECT_NAME = "my_project"
  private static final TCP_LOAD_BALANCER_NAME = "default"
  private static final TARGET_TCP_PROXY_URL = "projects/$PROJECT_NAME/global/targetTcpProxies/target-tcp-proxy"
  private static final TARGET_TCP_PROXY_NAME = "target-tcp-proxy"
  private static final BACKEND_SERVICE_URL = "project/backend-service"
  private static final BACKEND_SERVICE_NAME = "backend-service"
  private static final HEALTH_CHECK_URL = "project/health-check"
  private static final HEALTH_CHECK_NAME = "health-check"
  private static final FORWARDING_RULE_DELETE_OP_NAME = "delete-forwarding-rule"
  private static final TARGET_TCP_PROXY_DELETE_OP_NAME = "delete-target-tcp-proxy"
  private static final BACKEND_SERVICE_DELETE_OP_NAME = "delete-backend-service"
  private static final HEALTH_CHECK_DELETE_OP_NAME = "delete-health-check"
  private static final PENDING = "PENDING"
  private static final DONE = "DONE"

  @Shared
  def threadSleeperMock = Mock(GoogleOperationPoller.ThreadSleeper)
  @Shared
  def registry = new SimpleMeterRegistry()
  @Shared
  SafeRetry safeRetry

  def setupSpec() {
    TaskRepository.threadLocalTask.set(Mock(Task))
    safeRetry = SafeRetry.withoutDelay()
  }

  void "should delete tcp load balancer"() {
    setup:
      def computeMock = Mock(Compute)

      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def globalForwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def globalForwardingRulesDelete = Mock(Compute.GlobalForwardingRules.Delete)
      def forwardingRule = new ForwardingRule(target: TARGET_TCP_PROXY_URL, name: TCP_LOAD_BALANCER_NAME)

      def targetTcpProxies = Mock(Compute.TargetTcpProxies)
      def targetTcpProxiesGet = Mock(Compute.TargetTcpProxies.Get)
      def targetTcpProxiesDel = Mock(Compute.TargetTcpProxies.Delete)
      def targetTcpProxy = new TargetTcpProxy(service: BACKEND_SERVICE_URL)

      def backendServices = Mock(Compute.BackendServices)
      def backendServicesGet = Mock(Compute.BackendServices.Get)
      def backendServicesDelete = Mock(Compute.BackendServices.Delete)
      def backendService = new BackendService(healthChecks: [HEALTH_CHECK_URL])

      def healthChecks = Mock(Compute.HealthChecks)
      def healthChecksGet = Mock(Compute.HealthChecks.Get)
      def healthChecksDelete = Mock(Compute.HealthChecks.Delete)
      def healthCheck = new HealthCheck(name: HEALTH_CHECK_NAME)

      def globalForwardingRulesDeleteOp = new Operation(
        name: FORWARDING_RULE_DELETE_OP_NAME,
        status: DONE)
      def targetTcpProxiesDeleteOp = new Operation(
        name: TARGET_TCP_PROXY_DELETE_OP_NAME,
        status: DONE)
      def backendServicesDeleteOp = new Operation(
        name: BACKEND_SERVICE_DELETE_OP_NAME,
        status: DONE)
      def healthChecksDeleteOp = new Operation(
        name: HEALTH_CHECK_DELETE_OP_NAME,
        status: DONE)

      def globalOperations = Mock(Compute.GlobalOperations)
      def forwardingRuleOperationGet = Mock(Compute.GlobalOperations.Get)
      def targetTcpProxiesOperationGet = Mock(Compute.GlobalOperations.Get)
      def backendServicesOperationGet = Mock(Compute.GlobalOperations.Get)
      def healthChecksOperationGet = Mock(Compute.GlobalOperations.Get)

      def credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME).compute(computeMock).build()
      def description = new DeleteGoogleLoadBalancerDescription(
        loadBalancerName: TCP_LOAD_BALANCER_NAME,
        accountName: ACCOUNT_NAME,
        credentials: credentials)
      @Subject def operation = new DeleteGoogleTcpLoadBalancerAtomicOperation(description)
      operation.googleOperationPoller =
        new GoogleOperationPoller(
          googleConfigurationProperties: new GoogleConfigurationProperties(),
          threadSleeper: threadSleeperMock,
          registry: registry,
          safeRetry: safeRetry
        )
      operation.registry = registry
      operation.safeRetry = safeRetry

    when:
      operation.operate([])

    then:
      3 * computeMock.globalForwardingRules() >> globalForwardingRules
      1 * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      1 * globalForwardingRulesList.execute() >> [items: [forwardingRule]]
      1 * globalForwardingRules.get(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesGet
      1 * globalForwardingRulesGet.execute() >> forwardingRule

      3 * computeMock.targetTcpProxies() >> targetTcpProxies
      2 * targetTcpProxies.get(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesGet
      2 * targetTcpProxiesGet.execute() >> targetTcpProxy

      2 * computeMock.backendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService

      2 * computeMock.healthChecks() >> healthChecks
      1 * healthChecks.get(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksGet
      1 * healthChecksGet.execute() >> healthCheck

      1 * globalForwardingRules.delete(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesDelete
      1 * globalForwardingRulesDelete.execute() >> globalForwardingRulesDeleteOp

      1 * targetTcpProxies.delete(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesDel
      1 * targetTcpProxiesDel.execute() >> targetTcpProxiesDeleteOp

      1 * backendServices.delete(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesDelete
      1 * backendServicesDelete.execute() >> backendServicesDeleteOp

      1 * healthChecks.delete(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksDelete
      1 * healthChecksDelete.execute() >> healthChecksDeleteOp

      4 * computeMock.globalOperations() >> globalOperations

      1 * globalOperations.get(PROJECT_NAME, FORWARDING_RULE_DELETE_OP_NAME) >> forwardingRuleOperationGet
      1 * forwardingRuleOperationGet.execute() >> globalForwardingRulesDeleteOp

      1 * globalOperations.get(PROJECT_NAME, TARGET_TCP_PROXY_DELETE_OP_NAME) >> targetTcpProxiesOperationGet
      1 * targetTcpProxiesOperationGet.execute() >> targetTcpProxiesDeleteOp

      1 * globalOperations.get(PROJECT_NAME, BACKEND_SERVICE_DELETE_OP_NAME) >> backendServicesOperationGet
      1 * backendServicesOperationGet.execute() >> backendServicesDeleteOp

      1 * globalOperations.get(PROJECT_NAME, HEALTH_CHECK_DELETE_OP_NAME) >> healthChecksOperationGet
      1 * healthChecksOperationGet.execute() >> healthChecksDeleteOp
  }

  void "should finish deleting tcp load balancer when its target proxy is already gone"() {
    setup:
      def computeMock = Mock(Compute)
      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def globalForwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def globalForwardingRulesDelete = Mock(Compute.GlobalForwardingRules.Delete)
      def forwardingRule = new ForwardingRule(target: TARGET_TCP_PROXY_URL, name: TCP_LOAD_BALANCER_NAME)
      def targetTcpProxies = Mock(Compute.TargetTcpProxies)
      def targetTcpProxiesGet = Mock(Compute.TargetTcpProxies.Get)
      def targetTcpProxiesDel = Mock(Compute.TargetTcpProxies.Delete)
      def backendServices = Mock(Compute.BackendServices)
      def backendServicesGet = Mock(Compute.BackendServices.Get)
      def backendServicesDelete = Mock(Compute.BackendServices.Delete)
      def healthChecks = Mock(Compute.HealthChecks)
      def healthChecksGet = Mock(Compute.HealthChecks.Get)
      def healthChecksDelete = Mock(Compute.HealthChecks.Delete)
      def poller = Mock(GoogleOperationPoller)

      def credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME).compute(computeMock).build()
      def description = new DeleteGoogleLoadBalancerDescription(
        loadBalancerName: TCP_LOAD_BALANCER_NAME,
        accountName: ACCOUNT_NAME,
        credentials: credentials)
      @Subject def operation = new DeleteGoogleTcpLoadBalancerAtomicOperation(description)
      operation.googleOperationPoller = poller
      operation.registry = registry
      operation.safeRetry = safeRetry

    when:
      operation.operate([])

    then:
      _ * computeMock.globalForwardingRules() >> globalForwardingRules
      1 * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      1 * globalForwardingRulesList.execute() >> [items: [forwardingRule]]
      1 * globalForwardingRules.get(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesGet
      1 * globalForwardingRulesGet.execute() >> forwardingRule
      1 * globalForwardingRules.delete(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesDelete
      1 * globalForwardingRulesDelete.execute() >> new Operation(name: FORWARDING_RULE_DELETE_OP_NAME, status: DONE)

      _ * computeMock.targetTcpProxies() >> targetTcpProxies
      _ * targetTcpProxies.get(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesGet
      _ * targetTcpProxiesGet.execute() >> new TargetTcpProxy(service: BACKEND_SERVICE_URL)
      1 * targetTcpProxies.delete(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesDel
      1 * targetTcpProxiesDel.execute() >> { throw GoogleApiTestUtils.makeGoogleJsonResponseException(404) }

      _ * computeMock.backendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesGet
      1 * backendServicesGet.execute() >> new BackendService(healthChecks: [HEALTH_CHECK_URL])
      1 * backendServices.delete(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesDelete
      1 * backendServicesDelete.execute() >> new Operation(name: BACKEND_SERVICE_DELETE_OP_NAME, status: DONE)
      _ * computeMock.healthChecks() >> healthChecks
      1 * healthChecks.get(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksGet
      1 * healthChecksGet.execute() >> new HealthCheck(name: HEALTH_CHECK_NAME)
      1 * healthChecks.delete(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksDelete
      1 * healthChecksDelete.execute() >> new Operation(name: HEALTH_CHECK_DELETE_OP_NAME, status: DONE)

      1 * poller.waitForGlobalOperation(computeMock, PROJECT_NAME, FORWARDING_RULE_DELETE_OP_NAME, *_)
      1 * poller.waitForGlobalOperation(computeMock, PROJECT_NAME, BACKEND_SERVICE_DELETE_OP_NAME, *_)
      1 * poller.waitForGlobalOperation(computeMock, PROJECT_NAME, HEALTH_CHECK_DELETE_OP_NAME, *_)
      0 * poller.waitForGlobalOperation(*_)
  }

  void "should finish deleting tcp load balancer when another load balancer still uses its health check"() {
    setup:
      def computeMock = Mock(Compute)
      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def globalForwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def globalForwardingRulesDelete = Mock(Compute.GlobalForwardingRules.Delete)
      def forwardingRule = new ForwardingRule(target: TARGET_TCP_PROXY_URL, name: TCP_LOAD_BALANCER_NAME)
      def targetTcpProxies = Mock(Compute.TargetTcpProxies)
      def targetTcpProxiesGet = Mock(Compute.TargetTcpProxies.Get)
      def targetTcpProxiesDel = Mock(Compute.TargetTcpProxies.Delete)
      def backendServices = Mock(Compute.BackendServices)
      def backendServicesGet = Mock(Compute.BackendServices.Get)
      def backendServicesDelete = Mock(Compute.BackendServices.Delete)
      def healthChecks = Mock(Compute.HealthChecks)
      def healthChecksGet = Mock(Compute.HealthChecks.Get)
      def healthChecksDelete = Mock(Compute.HealthChecks.Delete)
      def poller = Mock(GoogleOperationPoller)
      def inUse = GoogleApiTestUtils.makeGoogleJsonResponseException(400, "resourceInUseByAnotherResource")

      def credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME).compute(computeMock).build()
      def description = new DeleteGoogleLoadBalancerDescription(
        loadBalancerName: TCP_LOAD_BALANCER_NAME,
        accountName: ACCOUNT_NAME,
        credentials: credentials)
      @Subject def operation = new DeleteGoogleTcpLoadBalancerAtomicOperation(description)
      operation.googleOperationPoller = poller
      operation.registry = registry
      operation.safeRetry = safeRetry

    when:
      operation.operate([])

    then:
      _ * computeMock.globalForwardingRules() >> globalForwardingRules
      1 * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      1 * globalForwardingRulesList.execute() >> [items: [forwardingRule]]
      1 * globalForwardingRules.get(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesGet
      1 * globalForwardingRulesGet.execute() >> forwardingRule
      1 * globalForwardingRules.delete(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesDelete
      1 * globalForwardingRulesDelete.execute() >> new Operation(name: FORWARDING_RULE_DELETE_OP_NAME, status: DONE)

      _ * computeMock.targetTcpProxies() >> targetTcpProxies
      _ * targetTcpProxies.get(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesGet
      _ * targetTcpProxiesGet.execute() >> new TargetTcpProxy(service: BACKEND_SERVICE_URL)
      1 * targetTcpProxies.delete(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesDel
      1 * targetTcpProxiesDel.execute() >> new Operation(name: TARGET_TCP_PROXY_DELETE_OP_NAME, status: DONE)

      _ * computeMock.backendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesGet
      1 * backendServicesGet.execute() >> new BackendService(healthChecks: [HEALTH_CHECK_URL])
      1 * backendServices.delete(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesDelete
      1 * backendServicesDelete.execute() >> new Operation(name: BACKEND_SERVICE_DELETE_OP_NAME, status: DONE)
      _ * computeMock.healthChecks() >> healthChecks
      1 * healthChecks.get(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksGet
      1 * healthChecksGet.execute() >> new HealthCheck(name: HEALTH_CHECK_NAME)
      _ * healthChecks.delete(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksDelete
      (1.._) * healthChecksDelete.execute() >> { throw inUse }

      1 * poller.waitForGlobalOperation(computeMock, PROJECT_NAME, FORWARDING_RULE_DELETE_OP_NAME, *_)
      1 * poller.waitForGlobalOperation(computeMock, PROJECT_NAME, TARGET_TCP_PROXY_DELETE_OP_NAME, *_)
      1 * poller.waitForGlobalOperation(computeMock, PROJECT_NAME, BACKEND_SERVICE_DELETE_OP_NAME, *_)
      0 * poller.waitForGlobalOperation(*_)
  }

  void "should #outcome when the backend service delete returns no operation because it is #state"() {
    setup:
      def computeMock = Mock(Compute)
      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def globalForwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def globalForwardingRulesDelete = Mock(Compute.GlobalForwardingRules.Delete)
      def forwardingRule = new ForwardingRule(target: TARGET_TCP_PROXY_URL, name: TCP_LOAD_BALANCER_NAME)
      def targetTcpProxies = Mock(Compute.TargetTcpProxies)
      def targetTcpProxiesGet = Mock(Compute.TargetTcpProxies.Get)
      def targetTcpProxiesDel = Mock(Compute.TargetTcpProxies.Delete)
      def backendServices = Mock(Compute.BackendServices)
      def backendServicesGet = Mock(Compute.BackendServices.Get)
      def backendServicesDelete = Mock(Compute.BackendServices.Delete)
      def healthChecks = Mock(Compute.HealthChecks)
      def healthChecksGet = Mock(Compute.HealthChecks.Get)
      def healthChecksDelete = Mock(Compute.HealthChecks.Delete)
      def poller = Mock(GoogleOperationPoller)
      def backendService = new BackendService(healthChecks: [HEALTH_CHECK_URL])

      def credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME).compute(computeMock).build()
      def description = new DeleteGoogleLoadBalancerDescription(
        loadBalancerName: TCP_LOAD_BALANCER_NAME,
        accountName: ACCOUNT_NAME,
        credentials: credentials)
      @Subject def operation = new DeleteGoogleTcpLoadBalancerAtomicOperation(description)
      operation.googleOperationPoller = poller
      operation.registry = registry
      operation.safeRetry = safeRetry

    when:
      def error = null
      try {
        operation.operate([])
      } catch (IllegalStateException e) {
        error = e
      }

    then:
      _ * computeMock.globalForwardingRules() >> globalForwardingRules
      1 * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      1 * globalForwardingRulesList.execute() >> [items: [forwardingRule]]
      1 * globalForwardingRules.get(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesGet
      1 * globalForwardingRulesGet.execute() >> forwardingRule
      1 * globalForwardingRules.delete(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesDelete
      1 * globalForwardingRulesDelete.execute() >> new Operation(name: FORWARDING_RULE_DELETE_OP_NAME, status: DONE)

      _ * computeMock.targetTcpProxies() >> targetTcpProxies
      _ * targetTcpProxies.get(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesGet
      _ * targetTcpProxiesGet.execute() >> new TargetTcpProxy(service: BACKEND_SERVICE_URL)
      1 * targetTcpProxies.delete(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesDel
      1 * targetTcpProxiesDel.execute() >> new Operation(name: TARGET_TCP_PROXY_DELETE_OP_NAME, status: DONE)

      _ * computeMock.backendServices() >> backendServices
      2 * backendServices.get(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesGet
      2 * backendServicesGet.execute() >>> [backendService] >> {
        if (stillExists) {
          return backendService
        }
        throw GoogleApiTestUtils.makeGoogleJsonResponseException(404)
      }
      _ * backendServices.delete(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesDelete
      (1.._) * backendServicesDelete.execute() >> {
        throw GoogleApiTestUtils.makeGoogleJsonResponseException(deleteStatus, deleteReason)
      }
      _ * computeMock.healthChecks() >> healthChecks
      1 * healthChecks.get(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksGet
      1 * healthChecksGet.execute() >> new HealthCheck(name: HEALTH_CHECK_NAME)
      (stillExists ? 0 : 1) * healthChecks.delete(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksDelete
      (stillExists ? 0 : 1) * healthChecksDelete.execute() >> new Operation(name: HEALTH_CHECK_DELETE_OP_NAME, status: DONE)

      (stillExists ? 2 : 3) * poller.waitForGlobalOperation(*_)
      stillExists ? error.message.contains("Backend service $BACKEND_SERVICE_NAME is still used by another resource") : error == null

    where:
      state          | deleteStatus | deleteReason                     | stillExists || outcome
      "still in use" | 400          | "resourceInUseByAnotherResource" | true        || "fail with a clear error"
      "already gone" | 404          | null                             | false       || "keep deleting"
  }

  void "should delete tcp load balancer when another rule's target proxy disappears during the lookup"() {
    setup:
      def computeMock = Mock(Compute)
      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def globalForwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def globalForwardingRulesDelete = Mock(Compute.GlobalForwardingRules.Delete)
      def forwardingRule = new ForwardingRule(target: TARGET_TCP_PROXY_URL, name: TCP_LOAD_BALANCER_NAME)
      def otherRule = new ForwardingRule(
        target: "projects/$PROJECT_NAME/global/targetTcpProxies/other-proxy", name: "other-load-balancer")
      def targetTcpProxies = Mock(Compute.TargetTcpProxies)
      def targetTcpProxiesGet = Mock(Compute.TargetTcpProxies.Get)
      def otherProxyGet = Mock(Compute.TargetTcpProxies.Get)
      def targetTcpProxiesDel = Mock(Compute.TargetTcpProxies.Delete)
      def backendServices = Mock(Compute.BackendServices)
      def backendServicesGet = Mock(Compute.BackendServices.Get)
      def backendServicesDelete = Mock(Compute.BackendServices.Delete)
      def healthChecks = Mock(Compute.HealthChecks)
      def healthChecksGet = Mock(Compute.HealthChecks.Get)
      def healthChecksDelete = Mock(Compute.HealthChecks.Delete)
      def poller = Mock(GoogleOperationPoller)

      def credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME).compute(computeMock).build()
      def description = new DeleteGoogleLoadBalancerDescription(
        loadBalancerName: TCP_LOAD_BALANCER_NAME,
        accountName: ACCOUNT_NAME,
        credentials: credentials)
      @Subject def operation = new DeleteGoogleTcpLoadBalancerAtomicOperation(description)
      operation.googleOperationPoller = poller
      operation.registry = registry
      operation.safeRetry = safeRetry

    when:
      operation.operate([])

    then:
      _ * computeMock.globalForwardingRules() >> globalForwardingRules
      1 * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      1 * globalForwardingRulesList.execute() >> [items: [forwardingRule, otherRule]]
      1 * globalForwardingRules.get(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesGet
      1 * globalForwardingRulesGet.execute() >> forwardingRule
      1 * globalForwardingRules.delete(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesDelete
      1 * globalForwardingRulesDelete.execute() >> new Operation(name: FORWARDING_RULE_DELETE_OP_NAME, status: DONE)
      0 * globalForwardingRules.delete(PROJECT_NAME, "other-load-balancer")

      _ * computeMock.targetTcpProxies() >> targetTcpProxies
      _ * targetTcpProxies.get(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesGet
      _ * targetTcpProxiesGet.execute() >> new TargetTcpProxy(service: BACKEND_SERVICE_URL)
      1 * targetTcpProxies.get(PROJECT_NAME, "other-proxy") >> otherProxyGet
      1 * otherProxyGet.execute() >> { throw GoogleApiTestUtils.makeGoogleJsonResponseException(404) }
      1 * targetTcpProxies.delete(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesDel
      1 * targetTcpProxiesDel.execute() >> new Operation(name: TARGET_TCP_PROXY_DELETE_OP_NAME, status: DONE)

      _ * computeMock.backendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesGet
      1 * backendServicesGet.execute() >> new BackendService(healthChecks: [HEALTH_CHECK_URL])
      1 * backendServices.delete(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesDelete
      1 * backendServicesDelete.execute() >> new Operation(name: BACKEND_SERVICE_DELETE_OP_NAME, status: DONE)
      _ * computeMock.healthChecks() >> healthChecks
      1 * healthChecks.get(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksGet
      1 * healthChecksGet.execute() >> new HealthCheck(name: HEALTH_CHECK_NAME)
      1 * healthChecks.delete(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksDelete
      1 * healthChecksDelete.execute() >> new Operation(name: HEALTH_CHECK_DELETE_OP_NAME, status: DONE)
      4 * poller.waitForGlobalOperation(*_)
  }

  void "should delete tcp load balancer's target proxy when its rule disappears after the lookup"() {
    setup:
      def computeMock = Mock(Compute)
      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def globalForwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def forwardingRule = new ForwardingRule(target: TARGET_TCP_PROXY_URL, name: TCP_LOAD_BALANCER_NAME)
      def targetTcpProxies = Mock(Compute.TargetTcpProxies)
      def targetTcpProxiesGet = Mock(Compute.TargetTcpProxies.Get)
      def targetTcpProxiesDel = Mock(Compute.TargetTcpProxies.Delete)
      def backendServices = Mock(Compute.BackendServices)
      def backendServicesGet = Mock(Compute.BackendServices.Get)
      def backendServicesDelete = Mock(Compute.BackendServices.Delete)
      def healthChecks = Mock(Compute.HealthChecks)
      def healthChecksGet = Mock(Compute.HealthChecks.Get)
      def healthChecksDelete = Mock(Compute.HealthChecks.Delete)
      def poller = Mock(GoogleOperationPoller)

      def credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME).compute(computeMock).build()
      def description = new DeleteGoogleLoadBalancerDescription(
        loadBalancerName: TCP_LOAD_BALANCER_NAME,
        accountName: ACCOUNT_NAME,
        credentials: credentials)
      @Subject def operation = new DeleteGoogleTcpLoadBalancerAtomicOperation(description)
      operation.googleOperationPoller = poller
      operation.registry = registry
      operation.safeRetry = safeRetry

    when:
      operation.operate([])

    then:
      _ * computeMock.globalForwardingRules() >> globalForwardingRules
      1 * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      1 * globalForwardingRulesList.execute() >> [items: [forwardingRule]]
      1 * globalForwardingRules.get(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesGet
      1 * globalForwardingRulesGet.execute() >> { throw GoogleApiTestUtils.makeGoogleJsonResponseException(404) }
      0 * globalForwardingRules.delete(*_)

      _ * computeMock.targetTcpProxies() >> targetTcpProxies
      _ * targetTcpProxies.get(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesGet
      _ * targetTcpProxiesGet.execute() >> new TargetTcpProxy(service: BACKEND_SERVICE_URL)
      1 * targetTcpProxies.delete(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesDel
      1 * targetTcpProxiesDel.execute() >> new Operation(name: TARGET_TCP_PROXY_DELETE_OP_NAME, status: DONE)

      _ * computeMock.backendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesGet
      1 * backendServicesGet.execute() >> new BackendService(healthChecks: [HEALTH_CHECK_URL])
      1 * backendServices.delete(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesDelete
      1 * backendServicesDelete.execute() >> new Operation(name: BACKEND_SERVICE_DELETE_OP_NAME, status: DONE)
      _ * computeMock.healthChecks() >> healthChecks
      1 * healthChecks.get(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksGet
      1 * healthChecksGet.execute() >> new HealthCheck(name: HEALTH_CHECK_NAME)
      1 * healthChecks.delete(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksDelete
      1 * healthChecksDelete.execute() >> new Operation(name: HEALTH_CHECK_DELETE_OP_NAME, status: DONE)

      1 * poller.waitForGlobalOperation(computeMock, PROJECT_NAME, TARGET_TCP_PROXY_DELETE_OP_NAME, *_)
      1 * poller.waitForGlobalOperation(computeMock, PROJECT_NAME, BACKEND_SERVICE_DELETE_OP_NAME, *_)
      1 * poller.waitForGlobalOperation(computeMock, PROJECT_NAME, HEALTH_CHECK_DELETE_OP_NAME, *_)
      0 * poller.waitForGlobalOperation(*_)
  }

  void "should fail to delete tcp load balancer that doesn't exist"() {
    setup:
      def computeMock = Mock(Compute)

      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)

      def credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME).compute(computeMock).build()
      def description = new DeleteGoogleLoadBalancerDescription(
        loadBalancerName: TCP_LOAD_BALANCER_NAME,
        accountName: ACCOUNT_NAME,
        credentials: credentials)
      @Subject def operation = new DeleteGoogleTcpLoadBalancerAtomicOperation(description)
      operation.googleOperationPoller =
        new GoogleOperationPoller(
          googleConfigurationProperties: new GoogleConfigurationProperties(),
          threadSleeper: threadSleeperMock,
          safeRetry: safeRetry
        )
      operation.registry = registry
      operation.safeRetry = safeRetry

    when:
      operation.operate([])

    then:
      1 * computeMock.globalForwardingRules() >> globalForwardingRules
      1 * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      1 * globalForwardingRulesList.execute() >> [items: []]
      thrown GoogleResourceNotFoundException
  }

  void "should fail to delete a tcp load balancer if we fail to delete a resource"() {
    setup:
      def computeMock = Mock(Compute)

      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def globalForwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def globalForwardingRulesDelete = Mock(Compute.GlobalForwardingRules.Delete)
      def forwardingRule = new ForwardingRule(target: TARGET_TCP_PROXY_URL, name: TCP_LOAD_BALANCER_NAME)

      def targetTcpProxies = Mock(Compute.TargetTcpProxies)
      def targetTcpProxiesGet = Mock(Compute.TargetTcpProxies.Get)
      def targetTcpProxiesDel = Mock(Compute.TargetTcpProxies.Delete)
      def targetTcpProxy = new TargetTcpProxy(service: BACKEND_SERVICE_URL)

      def backendServices = Mock(Compute.BackendServices)
      def backendServicesGet = Mock(Compute.BackendServices.Get)
      def backendService = new BackendService(healthChecks: [HEALTH_CHECK_URL])

      def healthChecks = Mock(Compute.HealthChecks)
      def healthChecksGet = Mock(Compute.HealthChecks.Get)
      def healthCheck = new HealthCheck(name: HEALTH_CHECK_NAME)

      def globalForwardingRulesDeleteOp = new Operation(
        name: FORWARDING_RULE_DELETE_OP_NAME,
        status: DONE)
      def targetTcpProxiesDeleteOp = new Operation(
        name: TARGET_TCP_PROXY_DELETE_OP_NAME,
        status: PENDING)

      def globalOperations = Mock(Compute.GlobalOperations)
      def forwardingRuleOperationGet = Mock(Compute.GlobalOperations.Get)
      def targetTcpProxiesOperationGet = Mock(Compute.GlobalOperations.Get)

      def credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME).compute(computeMock).build()
      def description = new DeleteGoogleLoadBalancerDescription(
        deleteOperationTimeoutSeconds: 0,
        loadBalancerName: TCP_LOAD_BALANCER_NAME,
        accountName: ACCOUNT_NAME,
        credentials: credentials)
      @Subject def operation = new DeleteGoogleTcpLoadBalancerAtomicOperation(description)
      operation.googleOperationPoller =
        new GoogleOperationPoller(
          googleConfigurationProperties: new GoogleConfigurationProperties(),
          threadSleeper: threadSleeperMock,
          registry: registry,
          safeRetry: safeRetry
        )
      operation.registry = registry
      operation.safeRetry = safeRetry

    when:
      operation.operate([])

    then:
      3 * computeMock.globalForwardingRules() >> globalForwardingRules
      1 * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      1 * globalForwardingRulesList.execute() >> [items: [forwardingRule]]
      1 * globalForwardingRules.get(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesGet
      1 * globalForwardingRulesGet.execute() >> forwardingRule

      3 * computeMock.targetTcpProxies() >> targetTcpProxies
      2 * targetTcpProxies.get(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesGet
      2 * targetTcpProxiesGet.execute() >> targetTcpProxy

      1 * computeMock.backendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService

      1 * computeMock.healthChecks() >> healthChecks
      1 * healthChecks.get(PROJECT_NAME, HEALTH_CHECK_NAME) >> healthChecksGet
      1 * healthChecksGet.execute() >> healthCheck

      1 * globalForwardingRules.delete(PROJECT_NAME, TCP_LOAD_BALANCER_NAME) >> globalForwardingRulesDelete
      1 * globalForwardingRulesDelete.execute() >> globalForwardingRulesDeleteOp

      1 * targetTcpProxies.delete(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesDel
      1 * targetTcpProxiesDel.execute() >> targetTcpProxiesDeleteOp

      2 * computeMock.globalOperations() >> globalOperations

      1 * globalOperations.get(PROJECT_NAME, FORWARDING_RULE_DELETE_OP_NAME) >> forwardingRuleOperationGet
      1 * forwardingRuleOperationGet.execute() >> globalForwardingRulesDeleteOp

      1 * globalOperations.get(PROJECT_NAME, TARGET_TCP_PROXY_DELETE_OP_NAME) >> targetTcpProxiesOperationGet
      1 * targetTcpProxiesOperationGet.execute() >> targetTcpProxiesDeleteOp
      thrown GoogleOperationTimedOutException
  }

  void "should fail if server group still attached"() {
    setup:
      def computeMock = Mock(Compute)

      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def forwardingRule = new ForwardingRule(target: TARGET_TCP_PROXY_URL, name: TCP_LOAD_BALANCER_NAME)

      def targetTcpProxies = Mock(Compute.TargetTcpProxies)
      def targetTcpProxiesGet = Mock(Compute.TargetTcpProxies.Get)
      def targetTcpProxy = new TargetTcpProxy(service: BACKEND_SERVICE_URL)

      def backendServices = Mock(Compute.BackendServices)
      def backendServicesGet = Mock(Compute.BackendServices.Get)
      def backendService = new BackendService(healthChecks: [HEALTH_CHECK_URL], backends: [new Backend()])

      def credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME).compute(computeMock).build()
      def description = new DeleteGoogleLoadBalancerDescription(
        loadBalancerName: TCP_LOAD_BALANCER_NAME,
        accountName: ACCOUNT_NAME,
        credentials: credentials)
      @Subject def operation = new DeleteGoogleTcpLoadBalancerAtomicOperation(description)
      operation.googleOperationPoller =
        new GoogleOperationPoller(
          googleConfigurationProperties: new GoogleConfigurationProperties(),
          threadSleeper: threadSleeperMock,
          safeRetry: safeRetry
        )
      operation.registry = registry
      operation.safeRetry = safeRetry

    when:
      operation.operate([])

    then:
      1 * computeMock.globalForwardingRules() >> globalForwardingRules
      1 * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      1 * globalForwardingRulesList.execute() >> [items: [forwardingRule]]

      2 * computeMock.targetTcpProxies() >> targetTcpProxies
      2 * targetTcpProxies.get(PROJECT_NAME, TARGET_TCP_PROXY_NAME) >> targetTcpProxiesGet
      2 * targetTcpProxiesGet.execute() >> targetTcpProxy

      1 * computeMock.backendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, BACKEND_SERVICE_NAME) >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService
      thrown IllegalStateException
  }
}
