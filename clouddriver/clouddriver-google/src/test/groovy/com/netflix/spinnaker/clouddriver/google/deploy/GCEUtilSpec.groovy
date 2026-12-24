  /*
 * Copyright 2014 Google, Inc.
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

package com.netflix.spinnaker.clouddriver.google.deploy

  import com.fasterxml.jackson.databind.ObjectMapper
  import com.google.api.client.googleapis.auth.oauth2.GoogleCredential
  import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport
  import com.google.api.client.googleapis.json.GoogleJsonError
  import com.google.api.client.googleapis.json.GoogleJsonResponseException
  import com.google.api.client.http.HttpHeaders
  import com.google.api.client.http.HttpResponseException
  import com.google.api.client.http.HttpRequest
  import com.google.api.client.http.HttpRequestFactory
  import com.google.api.client.http.HttpResponse
  import com.google.api.client.json.gson.GsonFactory
  import com.google.api.services.compute.Compute
  import com.google.api.services.compute.model.*
  import io.micrometer.core.instrument.simple.SimpleMeterRegistry
  import io.micrometer.core.instrument.MeterRegistry
  import com.netflix.spinnaker.clouddriver.data.task.Task
  import com.netflix.spinnaker.clouddriver.data.task.TaskRepository
  import com.netflix.spinnaker.clouddriver.google.GoogleApiTestUtils
  import com.netflix.spinnaker.clouddriver.google.GoogleExecutorTraits
  import com.netflix.spinnaker.clouddriver.google.batch.GoogleBatchRequest
  import com.netflix.spinnaker.clouddriver.google.deploy.description.BasicGoogleDeployDescription
  import com.netflix.spinnaker.clouddriver.google.deploy.exception.GoogleOperationException
  import com.netflix.spinnaker.clouddriver.google.deploy.exception.GoogleResourceNotFoundException
  import com.netflix.spinnaker.clouddriver.google.model.GoogleAutoscalingPolicy
  import com.netflix.spinnaker.clouddriver.google.model.GoogleHealthCheck
  import com.netflix.spinnaker.clouddriver.google.model.GoogleServerGroup
  import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleBackendService
  import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleExternalHttpLoadBalancer
  import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleHttpLoadBalancer
  import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleRegionalExternalNetworkLoadBalancer
  import com.netflix.spinnaker.clouddriver.google.model.loadbalancing.GoogleNetworkLoadBalancer
  import com.netflix.spinnaker.clouddriver.google.provider.view.GoogleLoadBalancerProvider
  import com.netflix.spinnaker.clouddriver.google.security.FakeGoogleCredentials
  import com.netflix.spinnaker.clouddriver.google.security.GoogleNamedAccountCredentials
  import com.netflix.spinnaker.kork.artifacts.model.Artifact
  import spock.lang.Shared
  import spock.lang.Specification
  import spock.lang.Unroll

  class GCEUtilSpec extends Specification {
  class TestExecutor implements GoogleExecutorTraits {
    def MeterRegistry registry = new SimpleMeterRegistry()
  }

  private static final PROJECT_NAME = "my-project"
  private static final ACCOUNT_NAME = "test-account"
  private static final REGION = "us-central1"
  private static final ZONE = "us-central1-f"
  private static final IMAGE_NAME = "some-image-name"
  private static final PHASE = "SOME-PHASE"
  private static final INSTANCE_LOCAL_NAME_1 = "some-instance-name-1"
  private static final INSTANCE_LOCAL_NAME_2 = "some-instance-name-2"
  private static final INSTANCE_URL_1 = "https://compute.googleapis.com/compute/v1/projects/$PROJECT_NAME/zones/us-central1-b/instances/$INSTANCE_LOCAL_NAME_1"
  private static final INSTANCE_URL_2 = "https://compute.googleapis.com/compute/v1/projects/$PROJECT_NAME/zones/us-central1-b/instances/$INSTANCE_LOCAL_NAME_2"
  private static final IMAGE_PROJECT_NAME = "some-image-project"
  private static final GOOGLE_APPLICATION_NAME = "test"
  private static final BASE_IMAGE_PROJECTS = ["centos-cloud", "ubuntu-os-cloud"]

  def executor = new TestExecutor()

  @Shared
  def taskMock

  @Shared
  def safeRetry

  def setupSpec() {
    this.taskMock = Mock(Task)
    TaskRepository.threadLocalTask.set(taskMock)

    this.safeRetry = Stub(SafeRetry)
    safeRetry.doRetry(*_) >> { args ->
      def operation = args[0] as Closure
      return operation()
    }
  }

  void "buildRegionalCertificateUrl builds regional Compute SSL certificate URL for bare names"() {
    expect:
      GCEUtil.buildRegionalCertificateUrl(PROJECT_NAME, REGION, "my-cert") ==
        "https://compute.googleapis.com/compute/v1/projects/${PROJECT_NAME}/regions/${REGION}/sslCertificates/my-cert"
  }

  void "buildRegionalCertificateUrl preserves full regional Certificate Manager certificate URL"() {
    given:
      def certificateUrl = "//certificatemanager.googleapis.com/projects/${PROJECT_NAME}/locations/${REGION}/certificates/my-cert"

    expect:
      GCEUtil.buildRegionalCertificateUrl(PROJECT_NAME, REGION, certificateUrl) == certificateUrl
      GCEUtil.buildRegionalCertificateUrl(
        PROJECT_NAME,
        REGION,
        "https://certificatemanager.googleapis.com/projects/${PROJECT_NAME}/locations/${REGION}/certificates/my-cert") == certificateUrl
  }

  void "query source images should succeed"() {
    setup:
      def executorMock = Mock(GoogleExecutorTraits)

      def httpTransport = GoogleNetHttpTransport.newTrustedTransport()
      def jsonFactory = GsonFactory.defaultInstance
      def httpRequestInitializer =
        new GoogleCredential.Builder().setTransport(httpTransport).setJsonFactory(jsonFactory).build()
      def compute = new Compute.Builder(
        httpTransport, jsonFactory, httpRequestInitializer).setApplicationName(GOOGLE_APPLICATION_NAME).build()
      GoogleNamedAccountCredentials credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME)
        .compute(compute)
        .credentials(new FakeGoogleCredentials(PROJECT_NAME))
        .build();
    def soughtImage = new Image(name: IMAGE_NAME)
      def imageList = new ImageList(
        selfLink: "https://compute.googleapis.com/compute/alpha/projects/$PROJECT_NAME/global/images",
        items: [soughtImage]
      )

    when:
      def sourceImage = GCEUtil.queryImage(IMAGE_NAME, credentials, taskMock, PHASE, GOOGLE_APPLICATION_NAME, BASE_IMAGE_PROJECTS, executorMock)

    then:
      1 * executorMock.timeExecuteBatch(_, "findImage", _) >> {
        GoogleBatchRequest batchRequest = it[0]
        assert batchRequest.queuedRequests.every { it.request != null }
        // 1 request for each of the 3 projects (PROJECT_NAME + BASE_IMAGE_PROJECTS)
        assert batchRequest.queuedRequests.size() == 3
        batchRequest.queuedRequests.each {
          it.callback.onSuccess(imageList, null)
        }
      }
      sourceImage == soughtImage
  }

  void "query source images should query configured imageProjects and succeed"() {
    setup:
      def executorMock = Mock(GoogleExecutorTraits)

      def httpTransport = GoogleNetHttpTransport.newTrustedTransport()
      def jsonFactory = GsonFactory.defaultInstance
      def httpRequestInitializer =
        new GoogleCredential.Builder().setTransport(httpTransport).setJsonFactory(jsonFactory).build()
      def compute = new Compute.Builder(
        httpTransport, jsonFactory, httpRequestInitializer).setApplicationName(GOOGLE_APPLICATION_NAME).build()
      def credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME).compute(compute).imageProjects([IMAGE_PROJECT_NAME]).build()
      def soughtImage = new Image(name: IMAGE_NAME)
      def imageList = new ImageList(
        selfLink: "https://compute.googleapis.com/compute/alpha/projects/$PROJECT_NAME/global/images",
        items: [soughtImage]
      )

    when:
      def sourceImage = GCEUtil.queryImage(IMAGE_NAME, credentials, taskMock, PHASE, GOOGLE_APPLICATION_NAME, BASE_IMAGE_PROJECTS, executorMock)

    then:
      1 * executorMock.timeExecuteBatch(_, "findImage", _) >> {
        GoogleBatchRequest batchRequest = it[0]
        assert batchRequest.queuedRequests.every { it.request != null }
        // 1 request for each of the 4 projects (PROJECT_NAME + IMAGE_PROJECT_NAME + BASE_IMAGE_PROJECTS)
        assert batchRequest.queuedRequests.size() == 4
        batchRequest.queuedRequests.each {
          it.callback.onSuccess(imageList, null)
        }
      }
      sourceImage == soughtImage
  }

  void "query source images should fail"() {
    setup:
      def executorMock = Mock(GoogleExecutorTraits)

      def httpTransport = GoogleNetHttpTransport.newTrustedTransport()
      def jsonFactory = GsonFactory.defaultInstance
      def httpRequestInitializer =
        new GoogleCredential.Builder().setTransport(httpTransport).setJsonFactory(jsonFactory).build()
      def compute = new Compute.Builder(
        httpTransport, jsonFactory, httpRequestInitializer).setApplicationName(GOOGLE_APPLICATION_NAME).build()
      GoogleNamedAccountCredentials credentials = new GoogleNamedAccountCredentials.Builder().project(PROJECT_NAME)
        .compute(compute)
        .credentials(new FakeGoogleCredentials(PROJECT_NAME))
        .build();
      def emptyImageList = new ImageList()

    when:
      GCEUtil.queryImage(IMAGE_NAME, credentials, taskMock, PHASE, GOOGLE_APPLICATION_NAME, BASE_IMAGE_PROJECTS, executorMock)

    then:
      1 * executorMock.timeExecuteBatch(_, "findImage", _) >> {
        GoogleBatchRequest batchRequest = it[0]
        assert batchRequest.queuedRequests.every { it.request != null }
        // 1 request for each of the 3 projects (PROJECT_NAME + IMAGE_PROJECT_NAME + BASE_IMAGE_PROJECTS)
        assert batchRequest.queuedRequests.size() == 3
        batchRequest.queuedRequests.each {
          it.callback.onSuccess(emptyImageList, null)
        }
      }
      thrown GoogleResourceNotFoundException
  }

  void "getImageFromArtifact"() {
    setup:
    def returnImage
    def executorMock = Mock(GoogleExecutorTraits)

    def compute = GroovyMock(Compute)
    compute.getRequestFactory() >> {
      def requestFactory = GroovyMock(HttpRequestFactory)
      requestFactory.buildGetRequest(_) >> {
        def httpRequest = GroovyMock(HttpRequest)
        httpRequest.setParser(_) >> {
          return httpRequest
        }
        httpRequest.execute() >> {
          def response = GroovyMock(HttpResponse)
          response.parseAs(_) >> {
            return returnImage
          }
          response.asType(HttpResponse) >> {
            return response
          }
          return response
        }
        return httpRequest
      }
      return requestFactory
    }

    def soughtImage = new Image(name: IMAGE_NAME)
    def artifact = Artifact.builder()
      .name(IMAGE_NAME)
      .reference("https://compute.googleapis.com/compute/v1/projects/$PROJECT_NAME/global/images/$IMAGE_NAME")
      .type("gce/image")
      .build()

    when:
    returnImage = soughtImage
    def sourceImage = GCEUtil.getImageFromArtifact(artifact, compute, taskMock, PHASE, safeRetry, executorMock)

    then:
    sourceImage == soughtImage

    when:
    artifact = Artifact.builder().type("github/file").build()
    returnImage = soughtImage
    GCEUtil.getImageFromArtifact(artifact, compute, taskMock, PHASE, safeRetry, executorMock)

    then:
    thrown GoogleOperationException
  }

  void "getBootImage"() {
    setup:
    def credentials = GroovyMock(GoogleNamedAccountCredentials)
    def compute = GroovyMock(Compute)
    credentials.compute >> compute
    credentials.project >> PROJECT_NAME
    def executor = GroovyMock(GoogleExecutorTraits)
    def artifact = Artifact.builder().build()
    GroovySpy(GCEUtil, global: true)

    when:
    def description = new BasicGoogleDeployDescription(credentials: credentials, image: IMAGE_NAME)
    GCEUtil.getBootImage(description,
                         taskMock,
                         PHASE,
                         GOOGLE_APPLICATION_NAME,
                         [IMAGE_PROJECT_NAME],
                         safeRetry,
                         executor)

    then:
    1 * GCEUtil.queryImage(IMAGE_NAME,
                           credentials,
                           taskMock,
                           PHASE,
                           GOOGLE_APPLICATION_NAME,
                           [IMAGE_PROJECT_NAME],
                           executor) >> { return new Image() }
    0 * GCEUtil.getImageFromArtifact(*_)

    when:
    description = new BasicGoogleDeployDescription(credentials: credentials,
                                                   image: IMAGE_NAME,
                                                   imageArtifact: artifact,
                                                   imageSource: "ARTIFACT")
    GCEUtil.getBootImage(description,
                         taskMock,
                         PHASE,
                         GOOGLE_APPLICATION_NAME,
                         [IMAGE_PROJECT_NAME],
                         safeRetry,
                         executor)

    then:
    0 * GCEUtil.queryImage(*_)
    1 * GCEUtil.getImageFromArtifact(artifact, compute, taskMock, PHASE, safeRetry, executor) >> { return new Image() }
  }

  void "instance metadata with zero key-value pairs roundtrips properly"() {
    setup:
      def instanceMetadata = [:]

    when:
      def computeMetadata = GCEUtil.buildMetadataFromMap(instanceMetadata)
      def roundtrippedMetadata = GCEUtil.buildMapFromMetadata(computeMetadata)

    then:
      roundtrippedMetadata == instanceMetadata
  }

  void "instance metadata with exactly one key-value pair roundtrips properly"() {
    setup:
      def instanceMetadata = [someTestKey: "someTestValue"]

    when:
      def computeMetadata = GCEUtil.buildMetadataFromMap(instanceMetadata)
      def roundtrippedMetadata = GCEUtil.buildMapFromMetadata(computeMetadata)

    then:
      roundtrippedMetadata == instanceMetadata
  }

  void "instance metadata with more than one key-value pair roundtrips properly"() {
    setup:
      def instanceMetadata = [keyA: "valueA", keyB: "valueB", keyC: "valueC"]

    when:
      def computeMetadata = GCEUtil.buildMetadataFromMap(instanceMetadata)
      def roundtrippedMetadata = GCEUtil.buildMapFromMetadata(computeMetadata)

    then:
      roundtrippedMetadata == instanceMetadata
  }

  void "queryInstanceUrls should return matching instances from one zone"() {
    setup:
      def computeMock = Mock(Compute)
      def instancesMock = Mock(Compute.Instances)
      def instancesAggregatedListMock = Mock(Compute.Instances.AggregatedList)
      def zoneToInstancesMap = [
        "zones/asia-east1-a": new InstancesScopedList(),
        "zones/asia-east1-b": new InstancesScopedList(),
        "zones/asia-east1-c": new InstancesScopedList(),
        "zones/europe-west1-b": new InstancesScopedList(),
        "zones/europe-west1-c": new InstancesScopedList(),
        "zones/europe-west1-c": new InstancesScopedList(),
        "zones/us-central1-a": new InstancesScopedList(),
        "zones/us-central1-b": new InstancesScopedList(instances: [new Instance(name: INSTANCE_LOCAL_NAME_1, selfLink: INSTANCE_URL_1),
                                                                   new Instance(name: INSTANCE_LOCAL_NAME_2, selfLink: INSTANCE_URL_2)]),
        "zones/us-central1-c": new InstancesScopedList(),
        "zones/us-central1-f": new InstancesScopedList()
      ]
      def instanceAggregatedList = new InstanceAggregatedList(items: zoneToInstancesMap)

    when:
      def instanceUrls =
        GCEUtil.queryInstanceUrls(PROJECT_NAME, REGION, ["some-instance-name-1", "some-instance-name-2"], computeMock, taskMock, PHASE, executor)
    then:
      1 * computeMock.instances() >> instancesMock
      1 * instancesMock.aggregatedList(PROJECT_NAME) >> instancesAggregatedListMock
      1 * instancesAggregatedListMock.execute() >> instanceAggregatedList
      instanceUrls == [INSTANCE_URL_1, INSTANCE_URL_2]
  }

  void "queryInstanceUrls should return matching instances from two zones"() {
    setup:
      def computeMock = Mock(Compute)
      def instancesMock = Mock(Compute.Instances)
      def instancesAggregatedListMock = Mock(Compute.Instances.AggregatedList)
      def zoneToInstancesMap = [
        "zones/asia-east1-a": new InstancesScopedList(),
        "zones/asia-east1-b": new InstancesScopedList(),
        "zones/asia-east1-c": new InstancesScopedList(),
        "zones/europe-west1-b": new InstancesScopedList(),
        "zones/europe-west1-c": new InstancesScopedList(),
        "zones/europe-west1-c": new InstancesScopedList(),
        "zones/us-central1-a": new InstancesScopedList(),
        "zones/us-central1-b": new InstancesScopedList(instances: [new Instance(name: INSTANCE_LOCAL_NAME_1, selfLink: INSTANCE_URL_1)]),
        "zones/us-central1-c": new InstancesScopedList(),
        "zones/us-central1-f": new InstancesScopedList(instances: [new Instance(name: INSTANCE_LOCAL_NAME_2, selfLink: INSTANCE_URL_2)])
      ]
      def instanceAggregatedList = new InstanceAggregatedList(items: zoneToInstancesMap)

    when:
      def instanceUrls =
        GCEUtil.queryInstanceUrls(PROJECT_NAME, REGION, ["some-instance-name-1", "some-instance-name-2"], computeMock, taskMock, PHASE, executor)

    then:
      1 * computeMock.instances() >> instancesMock
      1 * instancesMock.aggregatedList(PROJECT_NAME) >> instancesAggregatedListMock
      1 * instancesAggregatedListMock.execute() >> instanceAggregatedList
      instanceUrls == [INSTANCE_URL_1, INSTANCE_URL_2]
  }

  void "queryInstanceUrls should throw exception when instance cannot be found"() {
    setup:
      def computeMock = Mock(Compute)
      def instancesMock = Mock(Compute.Instances)
      def instancesAggregatedListMock = Mock(Compute.Instances.AggregatedList)
      def zoneToInstancesMap = [
        "zones/asia-east1-a": new InstancesScopedList(),
        "zones/asia-east1-b": new InstancesScopedList(),
        "zones/asia-east1-c": new InstancesScopedList(),
        "zones/europe-west1-b": new InstancesScopedList(),
        "zones/europe-west1-c": new InstancesScopedList(),
        "zones/europe-west1-c": new InstancesScopedList(),
        "zones/us-central1-a": new InstancesScopedList(),
        "zones/us-central1-b": new InstancesScopedList(),
        "zones/us-central1-c": new InstancesScopedList(instances: [new Instance(name: INSTANCE_LOCAL_NAME_1, selfLink: INSTANCE_URL_1)]),
        "zones/us-central1-f": new InstancesScopedList()
      ]
      def instanceAggregatedList = new InstanceAggregatedList(items: zoneToInstancesMap)

    when:
      GCEUtil.queryInstanceUrls(PROJECT_NAME, REGION, ["some-instance-name-1", "some-instance-name-2"], computeMock, taskMock, PHASE, executor)

    then:
      1 * computeMock.instances() >> instancesMock
      1 * instancesMock.aggregatedList(PROJECT_NAME) >> instancesAggregatedListMock
      1 * instancesAggregatedListMock.execute() >> instanceAggregatedList

      def exc = thrown GoogleResourceNotFoundException
      exc.message == "Instances [$INSTANCE_LOCAL_NAME_2] not found."
  }

  void "queryInstanceUrls should throw exception when instance is found but in a different region"() {
    setup:
      def computeMock = Mock(Compute)
      def instancesMock = Mock(Compute.Instances)
      def instancesAggregatedListMock = Mock(Compute.Instances.AggregatedList)
      def zoneToInstancesMap = [
        "zones/asia-east1-a": new InstancesScopedList(),
        "zones/asia-east1-b": new InstancesScopedList(),
        "zones/asia-east1-c": new InstancesScopedList(),
        "zones/europe-west1-b": new InstancesScopedList(instances: [new Instance(name: INSTANCE_LOCAL_NAME_1, selfLink: INSTANCE_URL_1)]),
        "zones/europe-west1-c": new InstancesScopedList(),
        "zones/europe-west1-c": new InstancesScopedList(instances: [new Instance(name: INSTANCE_LOCAL_NAME_2, selfLink: INSTANCE_URL_2)]),
        "zones/us-central1-a": new InstancesScopedList(),
        "zones/us-central1-b": new InstancesScopedList(),
        "zones/us-central1-c": new InstancesScopedList(),
        "zones/us-central1-f": new InstancesScopedList()
      ]
      def instanceAggregatedList = new InstanceAggregatedList(items: zoneToInstancesMap)

    when:
      GCEUtil.queryInstanceUrls(PROJECT_NAME, REGION, ["some-instance-name-1", "some-instance-name-2"], computeMock, taskMock, PHASE, executor)

    then:
      1 * computeMock.instances() >> instancesMock
      1 * instancesMock.aggregatedList(PROJECT_NAME) >> instancesAggregatedListMock
      1 * instancesAggregatedListMock.execute() >> instanceAggregatedList

      def exc = thrown GoogleResourceNotFoundException
      exc.message == "Instances [$INSTANCE_LOCAL_NAME_1, $INSTANCE_LOCAL_NAME_2] not found."
  }

  @Unroll
  void "buildServiceAccount should return an empty list when either email or authScopes are unspecified"() {
    expect:
      GCEUtil.buildServiceAccount(serviceAccountEmail, authScopes) == []

    where:
      serviceAccountEmail                      | authScopes
      null                                     | ["some-scope"]
      ""                                       | ["some-scope"]
      "something@test.iam.gserviceaccount.com" | null
      "something@test.iam.gserviceaccount.com" | []
  }

  @Unroll
  void "buildServiceAccount should prepend base url if necessary"() {
    expect:
      GCEUtil.buildServiceAccount("default", authScopes) == expectedServiceAccount

    where:
      authScopes                                                   || expectedServiceAccount
      ["cloud-platform"]                                           || [new ServiceAccount(email: "default", scopes: ["https://www.googleapis.com/auth/cloud-platform"])]
      ["devstorage.read_only"]                                     || [new ServiceAccount(email: "default", scopes: ["https://www.googleapis.com/auth/devstorage.read_only"])]
      ["https://www.googleapis.com/auth/logging.write", "compute"] || [new ServiceAccount(email: "default", scopes: ["https://www.googleapis.com/auth/logging.write", "https://www.googleapis.com/auth/compute"])]
  }

  @Unroll
  void "calibrateTargetSizeWithAutoscaler should adjust target size to within autoscaler min/max range if necessary"() {
    when:
      def autoscalingPolicy = new GoogleAutoscalingPolicy(minNumReplicas: minNumReplicas, maxNumReplicas: maxNumReplicas)
      def description = new BasicGoogleDeployDescription(targetSize: origTargetSize, autoscalingPolicy: autoscalingPolicy)
      GCEUtil.calibrateTargetSizeWithAutoscaler(description)

    then:
      description.targetSize == expectedTargetSize

    where:
      origTargetSize | minNumReplicas | maxNumReplicas | expectedTargetSize
      3              | 5              | 7              | 5
      9              | 5              | 7              | 7
      6              | 5              | 7              | 6
  }

  @Unroll
  void "checkAllForwardingRulesExist should fail if any loadbalancers aren't found"() {
    setup:
      def application = "my-application"
      def task = Mock(Task)
      def phase = "BASE_PHASE"
      // Note: the findAll lets us use the @Unroll feature to make this test more compact.
      def forwardingRuleNames = [networkLB?.name, httpLB?.name].findAll { it != null }
      def loadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def loadBalancers = [networkLB, httpLB].findAll { it != null }
      def notFoundNames = ['bogus-name']
      loadBalancerProvider.getApplicationLoadBalancers("") >> loadBalancers

    when:
      def foundLoadBalancers = GCEUtil.queryAllLoadBalancers(loadBalancerProvider, forwardingRuleNames, task, phase)

    then:
      foundLoadBalancers.collect { it.name } == forwardingRuleNames

    when:
      foundLoadBalancers = GCEUtil.queryAllLoadBalancers(loadBalancerProvider, forwardingRuleNames + 'bogus-name', task, phase)

    then:
      def resourceNotFound = thrown(GoogleResourceNotFoundException)
      def msg = "Load balancers $notFoundNames not found."
      resourceNotFound.message == msg.toString()

    where:
      networkLB                                                | httpLB
      new GoogleNetworkLoadBalancer(name: "network").getView() | new GoogleHttpLoadBalancer(name: "http").getView()
      null                                                     | new GoogleHttpLoadBalancer(name: "http").getView()
      new GoogleNetworkLoadBalancer(name: "network").getView() | null
      null                                                     | null
  }

  @Unroll
  void "should add http load balancer backend if metadata exists"() {
    setup:
      def loadBalancerNameList = lbNames
      def serverGroup =
        new GoogleServerGroup(
          name: 'application-derp-v000',
          region: REGION,
          regional: isRegional,
          zone: ZONE,
          asg: [
            (GCEUtil.GLOBAL_LOAD_BALANCER_NAMES): loadBalancerNameList,
          ],
          launchConfig: [
            instanceTemplate: new InstanceTemplate(name: "irrelevant-instance-template-name",
              properties: [
                'metadata': new Metadata(items: [
                  new Metadata.Items(
                    key: (GCEUtil.LOAD_BALANCING_POLICY),
                    value: "{\"balancingMode\": \"UTILIZATION\",\"maxUtilization\": 0.80, \"namedPorts\": [{\"name\": \"http\", \"port\": 8080}], \"capacityScaler\": 0.77}"
                  ),
                  new Metadata.Items(
                    key: (GCEUtil.BACKEND_SERVICE_NAMES),
                    value: backendServiceNames
                  )
                ])
              ])
          ]).view
      def computeMock = Mock(Compute)
      def backendServicesMock = Mock(Compute.BackendServices)
      def backendSvcGetMock = Mock(Compute.BackendServices.Get)
      def backendUpdateMock = Mock(Compute.BackendServices.Update)
      def googleLoadBalancerProviderMock = Mock(GoogleLoadBalancerProvider)

      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)

      googleLoadBalancerProviderMock.getApplicationLoadBalancers("") >> loadBalancerList
      def task = Mock(Task)

      def googleOperationPoller = Mock(GoogleOperationPoller)
      def updateOpName = 'updateOp'
      def bs = new BackendService(backends: [])
      if (lbNames) {
        serverGroup.launchConfig.instanceTemplate.properties.metadata.items.add(
          new Metadata.Items(
            key: (GCEUtil.GLOBAL_LOAD_BALANCER_NAMES),
            value: lbNames.join(",").trim()
          )
        )
      }

    when:
      GCEUtil.addHttpLoadBalancerBackends(computeMock, new ObjectMapper(), PROJECT_NAME, serverGroup, googleLoadBalancerProviderMock, task, "PHASE", googleOperationPoller, executor)

    then:
      _ * computeMock.backendServices() >> backendServicesMock
      _ * backendServicesMock.get(PROJECT_NAME, 'backend-service') >> backendSvcGetMock
      _ * backendSvcGetMock.execute() >> bs
      _ * backendServicesMock.update(PROJECT_NAME, 'backend-service', bs) >> backendUpdateMock
      _ * backendUpdateMock.execute() >> [name: updateOpName] // Mock for async op
      _ * googleOperationPoller.waitForGlobalOperation(computeMock, PROJECT_NAME, updateOpName, null, task, _, _)

      _ * computeMock.globalForwardingRules() >> globalForwardingRules
      _ * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      _ * globalForwardingRulesList.execute() >> new ForwardingRuleList(items: [])

      _ * computeMock.forwardingRules() >> forwardingRules
      _ * forwardingRules.list(PROJECT_NAME, _) >> forwardingRulesList
      _ * forwardingRulesList.execute() >> new ForwardingRuleList(items: [])
      bs.backends.size() == lbNames.size()

    where:
      isRegional | location | loadBalancerList                                                         | lbNames                          | backendServiceNames
      false      | ZONE     |  [new GoogleHttpLoadBalancer(name: 'spinnaker-http-load-balancer').view] | ['spinnaker-http-load-balancer'] | 'backend-service'
      true       | REGION   |  [new GoogleHttpLoadBalancer(name: 'spinnaker-http-load-balancer').view] | ['spinnaker-http-load-balancer'] | 'backend-service'
      false      | ZONE     |  [new GoogleHttpLoadBalancer(name: 'spinnaker-http-load-balancer').view] | ['spinnaker-http-load-balancer'] | 'backend-service'
      true       | REGION   |  [new GoogleHttpLoadBalancer(name: 'spinnaker-http-load-balancer').view] | ['spinnaker-http-load-balancer'] | 'backend-service'
      false      | ZONE     |  []                                                                      | []                               | null
      true       | REGION   |  []                                                                      | []                               | null
  }

  @Unroll
  void "should derive project id from #fullResourceLink"() {
    expect:
      GCEUtil.deriveProjectId(fullResourceLink) == "my-test-project"

    where:
      fullResourceLink << [
        "https://compute.googleapis.com/compute/v1/projects/my-test-project/global/firewalls/name-a",
        "compute.googleapis.com/compute/v1/projects/my-test-project/global/firewalls/name-a",
        "compute/v1/projects/my-test-project/global/firewalls/name-a",
        "projects/my-test-project/global/firewalls/name-a"
      ]
  }

  @Unroll
  void "should not derive project id from #fullResourceLink"() {
    when:
      GCEUtil.deriveProjectId(fullResourceLink)

    then:
      thrown IllegalArgumentException

    where:
      fullResourceLink << [
        null,
        "",
        "https://compute.googleapis.com/compute/v1/my-test-project/global/firewalls/name-a"
      ]
  }

  @Unroll
  void "should create a new health check with portSpecification #portSpec"() {
    setup:
      def description = new GoogleHealthCheck(
        name: "hc-name",
        healthCheckType: GoogleHealthCheck.HealthCheckType.HTTP,
        port: port,
        portSpecification: portSpec,
        requestPath: "/health",
        checkIntervalSec: 5,
        timeoutSec: 5,
        healthyThreshold: 2,
        unhealthyThreshold: 2
      )

    when:
      def hc = GCEUtil.createNewHealthCheck(description)

    then:
      hc.httpHealthCheck.port == expectedPort
      hc.httpHealthCheck.portSpecification == portSpec

    where:
      port | portSpec           || expectedPort
      80   | 'USE_FIXED_PORT'   || 80
      null | 'USE_SERVING_PORT' || null
      80   | null               || 80
  }

  void "should create a new GRPC health check with grpcServiceName and serving port"() {
    setup:
      def description = new GoogleHealthCheck(
        name: "hc-name",
        healthCheckType: GoogleHealthCheck.HealthCheckType.GRPC,
        portSpecification: 'USE_SERVING_PORT',
        grpcServiceName: "com.example.Service",
        checkIntervalSec: 5,
        timeoutSec: 5,
        healthyThreshold: 2,
        unhealthyThreshold: 2
      )

    when:
      def hc = GCEUtil.createNewHealthCheck(description)

    then:
      hc.grpcHealthCheck.port == null
      hc.grpcHealthCheck.portSpecification == 'USE_SERVING_PORT'
      hc.grpcHealthCheck.grpcServiceName == "com.example.Service"
  }

  @Unroll
  void "should detect whether a health check needs an update (#port/#portSpec -> #newPort/#newPortSpec)"() {
    setup:
      def existingHC = new HealthCheck(
        checkIntervalSec: 5,
        timeoutSec: 5,
        healthyThreshold: 2,
        unhealthyThreshold: 2,
        httpHealthCheck: new HttpHealthCheck(
          port: port,
          portSpecification: portSpec,
          requestPath: "/health"
        )
      )
      def description = new GoogleHealthCheck(
        healthCheckType: GoogleHealthCheck.HealthCheckType.HTTP,
        port: newPort,
        portSpecification: newPortSpec,
        requestPath: "/health",
        checkIntervalSec: 5,
        timeoutSec: 5,
        healthyThreshold: 2,
        unhealthyThreshold: 2
      )

    expect:
      GCEUtil.healthCheckShouldBeUpdated(existingHC, description) == shouldUpdate

    where:
      port | portSpec           | newPort | newPortSpec        || shouldUpdate
      80   | 'USE_FIXED_PORT'   | 80      | 'USE_FIXED_PORT'   || false
      80   | null               | 80      | 'USE_FIXED_PORT'   || false
      80   | 'USE_FIXED_PORT'   | 80      | null               || false
      80   | 'USE_FIXED_PORT'   | 81      | 'USE_FIXED_PORT'   || true
      80   | 'USE_FIXED_PORT'   | null    | 'USE_SERVING_PORT' || true
      null | 'USE_SERVING_PORT' | null    | 'USE_SERVING_PORT' || false
      // A leftover port alongside USE_SERVING_PORT must not cause an update on every upsert.
      null | 'USE_SERVING_PORT' | 80      | 'USE_SERVING_PORT' || false
      null | 'USE_SERVING_PORT' | 80      | 'USE_FIXED_PORT'   || true
  }

  @Unroll
  void "canonicalizeTargetShape should return #expected for #targetShape"() {
    expect:
      GCEUtil.canonicalizeTargetShape(targetShape) == expected

    where:
      targetShape        || expected
      null               || null
      ""                 || null
      "   "              || null
      " any "            || "ANY"
      "even"             || "EVEN"
      "ANY_SINGLE_ZONE"  || "ANY_SINGLE_ZONE"
  }

  void "buildCertificateMapUrl should build global certificate manager URL"() {
    expect:
      GCEUtil.buildCertificateMapUrl(PROJECT_NAME, "my-map") ==
        "//certificatemanager.googleapis.com/projects/${PROJECT_NAME}/locations/global/certificateMaps/my-map"
  }

  void "add regional external network backend from cached load balancer"() {
    setup:
      def compute = Mock(Compute)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def backendService = new BackendService(name: "backend-service", loadBalancingScheme: "EXTERNAL", backends: [])
      def updateOp = new Operation(name: "update-backend-service")
      def serverGroup = serverGroupView("server-group-v001", "regional-external-lb")
      def loadBalancer = new GoogleRegionalExternalNetworkLoadBalancer(
        name: "regional-external-lb",
        account: ACCOUNT_NAME,
        region: REGION,
        backendService: new GoogleBackendService(name: "backend-service")
      )

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [loadBalancer.view]
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "backend-service") >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService
      1 * backendServices.update(PROJECT_NAME, REGION, "backend-service", { BackendService updated ->
        updated.backends.size() == 1 &&
          updated.backends[0].balancingMode == "CONNECTION" &&
          updated.backends[0].group == GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001")
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> updateOp
      1 * googleOperationPoller.waitForRegionalOperation(compute, PROJECT_NAME, REGION, "update-backend-service", null, taskMock, "compute.${REGION}.backendServices.update", PHASE)
  }

  @Unroll
  void "add regional external network backend ignores cached load balancer from wrong #scopeField"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "regional-external-lb")
      def loadBalancer = new GoogleRegionalExternalNetworkLoadBalancer(
        name: "regional-external-lb",
        account: cachedAccount,
        region: cachedRegion,
        backendService: new GoogleBackendService(name: "backend-service")
      )

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [loadBalancer.view]
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList()
      0 * compute.regionBackendServices()
      0 * googleOperationPoller._

    where:
      scopeField | cachedAccount | cachedRegion
      "account"  | "other-account" | REGION
      "region"   | ACCOUNT_NAME    | "us-east1"
  }

  void "add regional external network backend is idempotent when the server group is already attached"() {
    setup:
      def compute = Mock(Compute)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def groupUrl = GCEUtil.buildRegionalServerGroupUrl(
        PROJECT_NAME, REGION, "server-group-v001")
      def canonicalGroupUrl = groupUrl.replace(
        "https://compute.googleapis.com/", "https://www.googleapis.com/")
      def backendService = new BackendService(
        name: "backend-service",
        loadBalancingScheme: "EXTERNAL",
        backends: [new Backend(group: canonicalGroupUrl, balancingMode: "CONNECTION")])
      def serverGroup = serverGroupView("server-group-v001", "regional-external-lb")
      def loadBalancer = new GoogleRegionalExternalNetworkLoadBalancer(
        name: "regional-external-lb",
        account: ACCOUNT_NAME,
        region: REGION,
        backendService: new GoogleBackendService(name: "backend-service")
      )
      def updateOp = new Operation(name: "update-backend-service")

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [loadBalancer.view]
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "backend-service") >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService
      1 * backendServices.update(PROJECT_NAME, REGION, "backend-service", {
        it.backends*.group == [groupUrl] &&
          it.backends*.balancingMode == ["CONNECTION"]
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> updateOp
      1 * googleOperationPoller.waitForRegionalOperation(
        compute, PROJECT_NAME, REGION, "update-backend-service", null, taskMock,
        "compute.${REGION}.backendServices.update", PHASE)
      backendService.backends*.group == [groupUrl]
  }

  void "add regional external network backend does not query GCP for a name cached as another family"() {
    setup:
      def compute = Mock(Compute)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "shared-lb-name")
      def httpLoadBalancer = new GoogleExternalHttpLoadBalancer(
        name: "shared-lb-name", account: ACCOUNT_NAME, region: REGION)

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [httpLoadBalancer.view]
      0 * compute.forwardingRules()
      0 * compute.regionBackendServices()
      0 * googleOperationPoller._
  }

  void "add regional external network backend falls back only for names absent from the cache"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "shared-lb-name", "missing-lb")
      def httpLoadBalancer = new GoogleExternalHttpLoadBalancer(
        name: "shared-lb-name", account: ACCOUNT_NAME, region: REGION)
      def fallbackBackend = new BackendService(
        name: "fallback-service", loadBalancingScheme: "EXTERNAL", backends: [])

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [httpLoadBalancer.view]
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        new ForwardingRule(
          name: "shared-lb-name",
          loadBalancingScheme: "EXTERNAL",
          backendService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/shadowed-service",
          IPProtocol: "TCP"
        ),
        new ForwardingRule(
          name: "missing-lb",
          loadBalancingScheme: "EXTERNAL",
          backendService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/fallback-service",
          IPProtocol: "TCP"
        )
      ])
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "fallback-service") >> backendServicesGet
      0 * backendServices.get(PROJECT_NAME, REGION, "shadowed-service")
      1 * backendServicesGet.execute() >> fallbackBackend
      1 * backendServices.update(PROJECT_NAME, REGION, "fallback-service", {
        it.backends*.group == [GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001")]
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> new Operation(name: "fallback-update")
      1 * googleOperationPoller.waitForRegionalOperation(
        compute, PROJECT_NAME, REGION, "fallback-update", null, taskMock,
        "compute.${REGION}.backendServices.update", PHASE)
  }

  void "add regional external network backend skips the GCP lookup when no load balancer is named"() {
    setup:
      def compute = Mock(Compute)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001")

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> []
      // Listing every forwarding rule in the region can only ever match an empty name set.
      0 * compute.forwardingRules()
      0 * compute.regionBackendServices()
      0 * googleOperationPoller._
  }

  void "add regional external network backend attaches once for a duplicated load balancer name"() {
    setup:
      def compute = Mock(Compute)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "dup-lb", "dup-lb")
      def cachedLoadBalancer = new GoogleRegionalExternalNetworkLoadBalancer(
        name: "dup-lb",
        account: ACCOUNT_NAME,
        region: REGION,
        backendService: new GoogleBackendService(name: "dup-service")
      )
      def cachedBackend = new BackendService(
        name: "dup-service", loadBalancingScheme: "EXTERNAL", backends: [])

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [cachedLoadBalancer.view]
      // Every duplicate resolves from the cache, so nothing is missing and no fallback is needed.
      0 * compute.forwardingRules()
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "dup-service") >> backendServicesGet
      1 * backendServicesGet.execute() >> cachedBackend
      1 * backendServices.update(PROJECT_NAME, REGION, "dup-service", {
        it.backends*.group == [GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001")]
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> new Operation(name: "dup-update")
      1 * googleOperationPoller.waitForRegionalOperation(
        compute, PROJECT_NAME, REGION, "dup-update", null, taskMock,
        "compute.${REGION}.backendServices.update", PHASE)
  }

  void "add regional external network backends falls back per missing cached load balancer"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def backendServices = Mock(Compute.RegionBackendServices)
      def cachedGet = Mock(Compute.RegionBackendServices.Get)
      def fallbackGet = Mock(Compute.RegionBackendServices.Get)
      def cachedUpdate = Mock(Compute.RegionBackendServices.Update)
      def fallbackUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "cached-lb", "missing-lb")
      def cachedLoadBalancer = new GoogleRegionalExternalNetworkLoadBalancer(
        name: "cached-lb",
        account: ACCOUNT_NAME,
        region: REGION,
        backendService: new GoogleBackendService(name: "cached-service")
      )
      def cachedBackend = new BackendService(
        name: "cached-service", loadBalancingScheme: "EXTERNAL", backends: [])
      def fallbackBackend = new BackendService(
        name: "fallback-service", loadBalancingScheme: "EXTERNAL", backends: [])

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [cachedLoadBalancer.view]
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        new ForwardingRule(
          name: "missing-lb",
          loadBalancingScheme: "EXTERNAL",
          backendService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/fallback-service",
          IPProtocol: "TCP"
        )
      ])
      4 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "cached-service") >> cachedGet
      1 * backendServices.get(PROJECT_NAME, REGION, "fallback-service") >> fallbackGet
      1 * cachedGet.execute() >> cachedBackend
      1 * fallbackGet.execute() >> fallbackBackend
      1 * backendServices.update(PROJECT_NAME, REGION, "cached-service", {
        it.backends*.group == [GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001")]
      }) >> cachedUpdate
      1 * backendServices.update(PROJECT_NAME, REGION, "fallback-service", {
        it.backends*.group == [GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001")]
      }) >> fallbackUpdate
      1 * cachedUpdate.execute() >> new Operation(name: "cached-update")
      1 * fallbackUpdate.execute() >> new Operation(name: "fallback-update")
      1 * googleOperationPoller.waitForRegionalOperation(
        compute, PROJECT_NAME, REGION, "cached-update", null, taskMock,
        "compute.${REGION}.backendServices.update", PHASE)
      1 * googleOperationPoller.waitForRegionalOperation(
        compute, PROJECT_NAME, REGION, "fallback-update", null, taskMock,
        "compute.${REGION}.backendServices.update", PHASE)
  }

  void "add regional external network backends falls back to server group names and deduplicates backend services"() {
    setup:
      def compute = Mock(Compute)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = new GoogleServerGroup(
        name: "server-group-v001",
        account: ACCOUNT_NAME,
        region: REGION,
        regional: true,
        asg: [(GCEUtil.REGIONAL_LOAD_BALANCER_NAMES): ["cached-lb-a", "cached-lb-b"]]
      ).view
      def backendService = new BackendService(
        name: "shared-service", loadBalancingScheme: "EXTERNAL", backends: [])
      def loadBalancers = ["cached-lb-a", "cached-lb-b"].collect { String loadBalancerName ->
        new GoogleRegionalExternalNetworkLoadBalancer(
          name: loadBalancerName,
          account: ACCOUNT_NAME,
          region: REGION,
          backendService: new GoogleBackendService(name: "shared-service")
        ).view
      }

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> loadBalancers
      0 * compute.forwardingRules()
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "shared-service") >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService
      1 * backendServices.update(PROJECT_NAME, REGION, "shared-service", { BackendService updated ->
        updated.backends.size() == 1 &&
          updated.backends[0].balancingMode == "CONNECTION" &&
          updated.backends[0].group ==
          GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001")
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> new Operation(name: "update-backend-service")
      1 * googleOperationPoller.waitForRegionalOperation(
        compute, PROJECT_NAME, REGION, "update-backend-service", null, taskMock,
        "compute.${REGION}.backendServices.update", PHASE)
  }

  void "add regional external network backend from live fallback forwarding rule"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def backendService = new BackendService(name: "backend-service", loadBalancingScheme: "EXTERNAL", backends: [])
      def updateOp = new Operation(name: "update-backend-service")
      def serverGroup = serverGroupView("server-group-v001", "regional-external-lb")

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> []
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        new ForwardingRule(
          name: "regional-external-lb",
          loadBalancingScheme: "EXTERNAL",
          backendService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/backend-service",
          IPProtocol: "UDP"
        )
      ])
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "backend-service") >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService
      1 * backendServices.update(PROJECT_NAME, REGION, "backend-service", { BackendService updated ->
        updated.backends.size() == 1 &&
          updated.backends[0].balancingMode == "CONNECTION" &&
          updated.backends[0].group == GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001")
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> updateOp
      1 * googleOperationPoller.waitForRegionalOperation(compute, PROJECT_NAME, REGION, "update-backend-service", null, taskMock, "compute.${REGION}.backendServices.update", PHASE)
  }

  void "add regional external network backend tolerates empty live fallback forwarding rule list"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "regional-external-lb")

    when:
      GCEUtil.addRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> []
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList()
      0 * compute.regionBackendServices()
      0 * googleOperationPoller._
  }

  void "destroy regional external network backend from cached load balancer"() {
    setup:
      def compute = Mock(Compute)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def backendService = new BackendService(
        name: "backend-service",
        loadBalancingScheme: "EXTERNAL",
        backends: [
          new Backend(group: GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001"))
        ])
      def updateOp = new Operation(name: "update-backend-service")
      def serverGroup = serverGroupView("server-group-v001", "regional-external-lb")
      def loadBalancer = new GoogleRegionalExternalNetworkLoadBalancer(
        name: "regional-external-lb",
        account: ACCOUNT_NAME,
        region: REGION,
        backendService: new GoogleBackendService(name: "backend-service")
      )

    when:
      GCEUtil.destroyRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [loadBalancer.view]
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "backend-service") >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService
      1 * backendServices.update(PROJECT_NAME, REGION, "backend-service", { BackendService updated ->
        updated.backends.isEmpty()
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> updateOp
      1 * googleOperationPoller.waitForRegionalOperation(compute, PROJECT_NAME, REGION, "update-backend-service", null, taskMock, "compute.${REGION}.backendServices.update", PHASE)
  }

  void "destroy regional external network backend does not query GCP for a name cached as another family"() {
    setup:
      def compute = Mock(Compute)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "shared-lb-name")
      def httpLoadBalancer = new GoogleExternalHttpLoadBalancer(
        name: "shared-lb-name", account: ACCOUNT_NAME, region: REGION)

    when:
      GCEUtil.destroyRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [httpLoadBalancer.view]
      0 * compute.forwardingRules()
      0 * compute.regionBackendServices()
      0 * googleOperationPoller._
  }

  void "destroy regional external network backend falls back only for names absent from the cache"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "shared-lb-name", "missing-lb")
      def httpLoadBalancer = new GoogleExternalHttpLoadBalancer(
        name: "shared-lb-name", account: ACCOUNT_NAME, region: REGION)
      def fallbackBackend = new BackendService(
        name: "fallback-service",
        loadBalancingScheme: "EXTERNAL",
        backends: [new Backend(
          group: GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001"))]
      )

    when:
      GCEUtil.destroyRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [httpLoadBalancer.view]
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        new ForwardingRule(
          name: "shared-lb-name",
          loadBalancingScheme: "EXTERNAL",
          backendService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/shadowed-service",
          IPProtocol: "TCP"
        ),
        new ForwardingRule(
          name: "missing-lb",
          loadBalancingScheme: "EXTERNAL",
          backendService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/fallback-service",
          IPProtocol: "TCP"
        )
      ])
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "fallback-service") >> backendServicesGet
      0 * backendServices.get(PROJECT_NAME, REGION, "shadowed-service")
      1 * backendServicesGet.execute() >> fallbackBackend
      1 * backendServices.update(PROJECT_NAME, REGION, "fallback-service", {
        it.backends.isEmpty()
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> new Operation(name: "fallback-update")
      1 * googleOperationPoller.waitForRegionalOperation(
        compute, PROJECT_NAME, REGION, "fallback-update", null, taskMock,
        "compute.${REGION}.backendServices.update", PHASE)
  }

  void "destroy regional external network backend skips the GCP lookup when no load balancer is named"() {
    setup:
      def compute = Mock(Compute)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001")

    when:
      GCEUtil.destroyRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> []
      // Listing every forwarding rule in the region can only ever match an empty name set.
      0 * compute.forwardingRules()
      0 * compute.regionBackendServices()
      0 * googleOperationPoller._
  }

  void "destroy regional external network backends falls back per missing cached load balancer"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def backendServices = Mock(Compute.RegionBackendServices)
      def cachedGet = Mock(Compute.RegionBackendServices.Get)
      def fallbackGet = Mock(Compute.RegionBackendServices.Get)
      def cachedUpdate = Mock(Compute.RegionBackendServices.Update)
      def fallbackUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def groupUrl = GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001")
      def serverGroup = serverGroupView("server-group-v001", "cached-lb", "missing-lb")
      def cachedLoadBalancer = new GoogleRegionalExternalNetworkLoadBalancer(
        name: "cached-lb",
        account: ACCOUNT_NAME,
        region: REGION,
        backendService: new GoogleBackendService(name: "cached-service")
      )
      def cachedBackend = new BackendService(
        name: "cached-service", loadBalancingScheme: "EXTERNAL",
        backends: [new Backend(group: groupUrl)])
      def fallbackBackend = new BackendService(
        name: "fallback-service", loadBalancingScheme: "EXTERNAL",
        backends: [new Backend(group: groupUrl)])

    when:
      GCEUtil.destroyRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [cachedLoadBalancer.view]
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        new ForwardingRule(
          name: "missing-lb",
          loadBalancingScheme: "EXTERNAL",
          backendService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/fallback-service",
          IPProtocol: "UDP"
        )
      ])
      4 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "cached-service") >> cachedGet
      1 * backendServices.get(PROJECT_NAME, REGION, "fallback-service") >> fallbackGet
      1 * cachedGet.execute() >> cachedBackend
      1 * fallbackGet.execute() >> fallbackBackend
      1 * backendServices.update(PROJECT_NAME, REGION, "cached-service", {
        it.backends.isEmpty()
      }) >> cachedUpdate
      1 * backendServices.update(PROJECT_NAME, REGION, "fallback-service", {
        it.backends.isEmpty()
      }) >> fallbackUpdate
      1 * cachedUpdate.execute() >> new Operation(name: "cached-update")
      1 * fallbackUpdate.execute() >> new Operation(name: "fallback-update")
      1 * googleOperationPoller.waitForRegionalOperation(
        compute, PROJECT_NAME, REGION, "cached-update", null, taskMock,
        "compute.${REGION}.backendServices.update", PHASE)
      1 * googleOperationPoller.waitForRegionalOperation(
        compute, PROJECT_NAME, REGION, "fallback-update", null, taskMock,
        "compute.${REGION}.backendServices.update", PHASE)
  }

  void "destroy regional external network backends falls back to server group names and deduplicates backend services"() {
    setup:
      def compute = Mock(Compute)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def groupUrl = GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001")
      def serverGroup = new GoogleServerGroup(
        name: "server-group-v001",
        account: ACCOUNT_NAME,
        region: REGION,
        regional: true,
        asg: [(GCEUtil.GLOBAL_LOAD_BALANCER_NAMES): ["cached-lb-a", "cached-lb-b"]]
      ).view
      def backendService = new BackendService(
        name: "shared-service",
        loadBalancingScheme: "EXTERNAL",
        backends: [new Backend(group: groupUrl)])
      def loadBalancers = ["cached-lb-a", "cached-lb-b"].collect { String loadBalancerName ->
        new GoogleRegionalExternalNetworkLoadBalancer(
          name: loadBalancerName,
          account: ACCOUNT_NAME,
          region: REGION,
          backendService: new GoogleBackendService(name: "shared-service")
        ).view
      }

    when:
      GCEUtil.destroyRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> loadBalancers
      0 * compute.forwardingRules()
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "shared-service") >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService
      1 * backendServices.update(PROJECT_NAME, REGION, "shared-service", {
        it.backends.isEmpty()
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> new Operation(name: "update-backend-service")
      1 * googleOperationPoller.waitForRegionalOperation(
        compute, PROJECT_NAME, REGION, "update-backend-service", null, taskMock,
        "compute.${REGION}.backendServices.update", PHASE)
  }

  void "destroy regional external network backend from live fallback and skip wrong backend scheme"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "regional-external-lb")
      def backendService = new BackendService(
        name: "backend-service",
        loadBalancingScheme: backendScheme,
        backends: [
          new Backend(group: GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001"))
        ])
      def updateOp = new Operation(name: "update-backend-service")

    when:
      GCEUtil.destroyRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> []
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        new ForwardingRule(
          name: "regional-external-lb",
          loadBalancingScheme: "EXTERNAL",
          backendService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/backend-service",
          IPProtocol: "TCP"
        )
      ])
      (backendScheme == "EXTERNAL" ? 2 : 1) * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "backend-service") >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService
      updateCalls * backendServices.update(PROJECT_NAME, REGION, "backend-service", { BackendService updated ->
        updated.backends.isEmpty()
      }) >> backendServicesUpdate
      updateCalls * backendServicesUpdate.execute() >> updateOp
      updateCalls * googleOperationPoller.waitForRegionalOperation(compute, PROJECT_NAME, REGION, "update-backend-service", null, taskMock, "compute.${REGION}.backendServices.update", PHASE)

    where:
      backendScheme | updateCalls
      "EXTERNAL"    | 1
      "INTERNAL"    | 0
  }

  void "destroy regional external network backend tolerates empty live fallback forwarding rule list"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "regional-external-lb")

    when:
      GCEUtil.destroyRegionalExternalNetworkLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> []
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList()
      0 * compute.regionBackendServices()
      0 * googleOperationPoller._
  }

  void "destroy external http backend uses metadata fallback when server group load balancers are empty"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def targetHttpProxies = Mock(Compute.RegionTargetHttpProxies)
      def targetHttpProxyGet = Mock(Compute.RegionTargetHttpProxies.Get)
      def urlMaps = Mock(Compute.RegionUrlMaps)
      def urlMapGet = Mock(Compute.RegionUrlMaps.Get)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupView("server-group-v001", "external-http-listener")
      def backendService = new BackendService(
        name: "backend-service",
        loadBalancingScheme: "EXTERNAL_MANAGED",
        backends: [
          new Backend(group: GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001"))
        ])
      def updateOp = new Operation(name: "update-backend-service")

    when:
      GCEUtil.destroyExternalHttpLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> []
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        new ForwardingRule(
          name: "external-http-listener",
          loadBalancingScheme: "EXTERNAL_MANAGED",
          target: "projects/${PROJECT_NAME}/regions/${REGION}/targetHttpProxies/external-proxy"
        )
      ])
      1 * compute.regionTargetHttpProxies() >> targetHttpProxies
      1 * targetHttpProxies.get(PROJECT_NAME, REGION, "external-proxy") >> targetHttpProxyGet
      1 * targetHttpProxyGet.execute() >> new TargetHttpProxy(
        urlMap: "projects/${PROJECT_NAME}/regions/${REGION}/urlMaps/external-map")
      1 * compute.regionUrlMaps() >> urlMaps
      1 * urlMaps.get(PROJECT_NAME, REGION, "external-map") >> urlMapGet
      1 * urlMapGet.execute() >> new UrlMap(
        name: "external-map",
        defaultService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/backend-service")
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "backend-service") >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService
      1 * backendServices.update(PROJECT_NAME, REGION, "backend-service", { BackendService updated ->
        updated.backends.isEmpty()
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> updateOp
      1 * googleOperationPoller.waitForRegionalOperation(compute, PROJECT_NAME, REGION, "update-backend-service", null, taskMock, "compute.regionBackendService.update", PHASE)
  }

  void "internal add fallback ignores regional external passthrough forwarding rules"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def serverGroup = serverGroupViewWithMetadata("server-group-v001", [
        (GCEUtil.REGIONAL_LOAD_BALANCER_NAMES): "regional-external-lb",
        (GCEUtil.REGIONAL_EXTERNAL_LOAD_BALANCER_NAMES): "regional-external-lb",
      ])

    when:
      GCEUtil.addInternalLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> []
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        new ForwardingRule(
          name: "regional-external-lb",
          loadBalancingScheme: "EXTERNAL",
          backendService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/backend-service",
          IPProtocol: "TCP"
        )
      ])
      0 * compute.regionBackendServices()
  }

  void "internal destroy fallback ignores regional external passthrough forwarding rules"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def serverGroup = serverGroupView("server-group-v001", "regional-external-lb")

    when:
      GCEUtil.destroyInternalLoadBalancerBackends(
        compute,
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> []
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        new ForwardingRule(
          name: "regional-external-lb",
          loadBalancingScheme: "EXTERNAL",
          backendService: "projects/${PROJECT_NAME}/regions/${REGION}/backendServices/backend-service",
          IPProtocol: "TCP"
        )
      ])
      0 * compute.regionBackendServices()
  }

  @Unroll
  void "#helper skips a removed listener that metadata tags as regional external"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def globalForwardingRules = Mock(Compute.GlobalForwardingRules)
      def globalForwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def serverGroup = serverGroupViewWithMetadata("server-group-v001", [
        (GCEUtil.REGIONAL_LOAD_BALANCER_NAMES): "live-listener,removed-listener",
        (GCEUtil.REGIONAL_EXTERNAL_LOAD_BALANCER_NAMES): "live-listener,removed-listener",
      ])
      def liveListener = new GoogleExternalHttpLoadBalancer(name: "live-listener", account: ACCOUNT_NAME, region: REGION)

    when:
      invokeStrictLookupAddHelper(helper, compute, serverGroup, googleLoadBalancerProvider, googleOperationPoller)

    then:
      notThrown(GoogleResourceNotFoundException)
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [liveListener.view]
      _ * compute.forwardingRules() >> forwardingRules
      _ * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      _ * forwardingRulesList.execute() >> new ForwardingRuleList(items: [])
      _ * compute.globalForwardingRules() >> globalForwardingRules
      _ * globalForwardingRules.list(PROJECT_NAME) >> globalForwardingRulesList
      _ * globalForwardingRulesList.execute() >> new ForwardingRuleList(items: [])
      0 * compute.backendServices()
      0 * compute.regionBackendServices()

    where:
      helper << STRICT_LOOKUP_ADD_HELPERS
  }

  @Unroll
  void "#helper still fails when an untagged regional name is missing from the cache"() {
    setup:
      def compute = Mock(Compute)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def serverGroup = serverGroupViewWithMetadata("server-group-v001", [
        (GCEUtil.REGIONAL_LOAD_BALANCER_NAMES): "live-listener,removed-listener",
      ])
      def liveListener = new GoogleExternalHttpLoadBalancer(name: "live-listener", account: ACCOUNT_NAME, region: REGION)

    when:
      invokeStrictLookupAddHelper(helper, compute, serverGroup, googleLoadBalancerProvider, Mock(GoogleOperationPoller))

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [liveListener.view]
      def exc = thrown(GoogleResourceNotFoundException)
      exc.message == "Load balancers [removed-listener] not found."

    where:
      helper << STRICT_LOOKUP_ADD_HELPERS
  }

  void "add external http backend attaches the live listener when metadata still lists a removed listener"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesList = Mock(Compute.ForwardingRules.List)
      def backendServices = Mock(Compute.RegionBackendServices)
      def backendServicesGet = Mock(Compute.RegionBackendServices.Get)
      def backendServicesUpdate = Mock(Compute.RegionBackendServices.Update)
      def googleLoadBalancerProvider = Mock(GoogleLoadBalancerProvider)
      def googleOperationPoller = Mock(GoogleOperationPoller)
      def serverGroup = serverGroupViewWithMetadata("server-group-v001", [
        (GCEUtil.REGIONAL_LOAD_BALANCER_NAMES): "live-listener,removed-listener",
        (GCEUtil.REGIONAL_EXTERNAL_LOAD_BALANCER_NAMES): "live-listener,removed-listener",
        (GCEUtil.LOAD_BALANCING_POLICY): '{"balancingMode": "UTILIZATION", "maxUtilization": 0.80, "capacityScaler": 1.0}',
      ])
      def liveListener = new GoogleExternalHttpLoadBalancer(
        name: "live-listener",
        account: ACCOUNT_NAME,
        region: REGION,
        defaultService: new GoogleBackendService(name: "managed-backend"),
        hostRules: [])
      def backendService = new BackendService(name: "managed-backend", loadBalancingScheme: "EXTERNAL_MANAGED", backends: [])
      def serverGroupUrl = GCEUtil.buildRegionalServerGroupUrl(PROJECT_NAME, REGION, "server-group-v001")

    when:
      GCEUtil.addExternalHttpLoadBalancerBackends(
        compute,
        new ObjectMapper(),
        PROJECT_NAME,
        serverGroup,
        googleLoadBalancerProvider,
        taskMock,
        PHASE,
        googleOperationPoller,
        executor)

    then:
      1 * googleLoadBalancerProvider.getApplicationLoadBalancers("") >> [liveListener.view]
      1 * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.list(PROJECT_NAME, REGION) >> forwardingRulesList
      1 * forwardingRulesList.execute() >> new ForwardingRuleList(items: [])
      2 * compute.regionBackendServices() >> backendServices
      1 * backendServices.get(PROJECT_NAME, REGION, "managed-backend") >> backendServicesGet
      1 * backendServicesGet.execute() >> backendService
      1 * backendServices.update(PROJECT_NAME, REGION, "managed-backend", { BackendService updated ->
        updated.backends*.group == [serverGroupUrl]
      }) >> backendServicesUpdate
      1 * backendServicesUpdate.execute() >> new Operation(name: "update-backend-service")
      1 * googleOperationPoller.waitForRegionalOperation(compute, PROJECT_NAME, REGION, "update-backend-service", null, taskMock, "compute.regionBackendService.update", PHASE)
  }

  private static final List<String> STRICT_LOOKUP_ADD_HELPERS = [
    "addHttpLoadBalancerBackends",
    "addInternalHttpLoadBalancerBackends",
    "addInternalLoadBalancerBackends",
    "addSslLoadBalancerBackends",
    "addTcpLoadBalancerBackends",
  ]

  private void invokeStrictLookupAddHelper(String helper,
                                     Compute compute,
                                     GoogleServerGroup.View serverGroup,
                                     GoogleLoadBalancerProvider googleLoadBalancerProvider,
                                     GoogleOperationPoller googleOperationPoller) {
    if (helper == "addInternalLoadBalancerBackends") {
      GCEUtil.addInternalLoadBalancerBackends(
        compute, PROJECT_NAME, serverGroup, googleLoadBalancerProvider, taskMock, PHASE, googleOperationPoller, executor)
    } else {
      GCEUtil."$helper"(
        compute, new ObjectMapper(), PROJECT_NAME, serverGroup, googleLoadBalancerProvider, taskMock, PHASE, googleOperationPoller, executor)
    }
  }

  private static GoogleServerGroup.View serverGroupViewWithMetadata(String serverGroupName, Map<String, String> metadata) {
    new GoogleServerGroup(
      name: serverGroupName,
      account: ACCOUNT_NAME,
      region: REGION,
      regional: true,
      launchConfig: [
        instanceTemplate: new InstanceTemplate(properties: new InstanceProperties(metadata: GCEUtil.buildMetadataFromMap(metadata)))
      ],
      asg: [(GCEUtil.REGIONAL_LOAD_BALANCER_NAMES): metadata[GCEUtil.REGIONAL_LOAD_BALANCER_NAMES]?.tokenize(",") ?: []]
    ).view
  }

  private static GoogleServerGroup.View serverGroupView(String serverGroupName, String... loadBalancerNames) {
    new GoogleServerGroup(
      name: serverGroupName,
      account: ACCOUNT_NAME,
      region: REGION,
      regional: true,
      launchConfig: [
        instanceTemplate: new InstanceTemplate(properties: new InstanceProperties(metadata: new Metadata(items: [
          new Metadata.Items(
            key: GCEUtil.REGIONAL_LOAD_BALANCER_NAMES,
            value: loadBalancerNames.join(",")
          )
        ])))
      ],
      asg: [(GCEUtil.REGIONAL_LOAD_BALANCER_NAMES): loadBalancerNames as List]
    ).view
  }

  @Unroll
  void "buildShieldedInstanceConfig only sets explicitly provided fields (#secureBoot/#vtpm/#integrity)"() {
    given:
      def description = new BasicGoogleDeployDescription(
        enableSecureBoot: secureBoot,
        enableVtpm: vtpm,
        enableIntegrityMonitoring: integrity)

    when:
      def config = GCEUtil.buildShieldedInstanceConfig(description)

    then:
      // Omitted (null) description fields stay null so GCP defaults apply; explicit false/true pass through.
      config.getEnableSecureBoot() == secureBoot
      config.getEnableVtpm() == vtpm
      config.getEnableIntegrityMonitoring() == integrity

    where:
      secureBoot | vtpm  | integrity
      null       | null  | null
      false      | false | false
      true       | true  | true
      true       | null  | false
  }

  void "buildInstanceDescriptionFromTemplate reads v1 shieldedInstanceConfig"() {
    given:
      def template = shieldedInstanceTemplate()
      template.properties.shieldedInstanceConfig = new ShieldedInstanceConfig(
        enableSecureBoot: true,
        enableVtpm: false,
        enableIntegrityMonitoring: true)

    when:
      def description = GCEUtil.buildInstanceDescriptionFromTemplate(PROJECT_NAME, template)

    then:
      description.enableSecureBoot
      !description.enableVtpm
      description.enableIntegrityMonitoring
  }

  void "buildInstanceDescriptionFromTemplate falls back to legacy shieldedVmConfig"() {
    given:
      def template = shieldedInstanceTemplate()
      // Legacy beta key is not a typed v1 accessor; store it on GenericJson for read-path fallback.
      template.properties.set("shieldedVmConfig", new ShieldedInstanceConfig(
        enableSecureBoot: false,
        enableVtpm: true,
        enableIntegrityMonitoring: false
      ))

    when:
      def description = GCEUtil.buildInstanceDescriptionFromTemplate(PROJECT_NAME, template)

    then:
      !description.enableSecureBoot
      description.enableVtpm
      !description.enableIntegrityMonitoring
  }

  void "buildInstanceDescriptionFromTemplate reads legacy shieldedVmConfig from wire JSON map"() {
    given:
      def template = shieldedInstanceTemplate()
      // Real Compute client responses store unknown nested objects as Map-like JSON values.
      def legacyWireValue = GsonFactory.defaultInstance.fromString(
        '{"enableSecureBoot":false,"enableVtpm":true,"enableIntegrityMonitoring":false}',
        Object
      )
      template.properties.set("shieldedVmConfig", legacyWireValue)

    when:
      def description = GCEUtil.buildInstanceDescriptionFromTemplate(PROJECT_NAME, template)

    then:
      !(legacyWireValue instanceof ShieldedInstanceConfig)
      !description.enableSecureBoot
      description.enableVtpm
      !description.enableIntegrityMonitoring
  }

  void "buildInstanceDescriptionFromTemplate prefers shieldedInstanceConfig over legacy key"() {
    given:
      def template = shieldedInstanceTemplate()
      template.properties.shieldedInstanceConfig = new ShieldedInstanceConfig(
        enableSecureBoot: true,
        enableVtpm: false,
        enableIntegrityMonitoring: true)
      template.properties.set("shieldedVmConfig", new ShieldedInstanceConfig(
        enableSecureBoot: false,
        enableVtpm: true,
        enableIntegrityMonitoring: false
      ))

    when:
      def description = GCEUtil.buildInstanceDescriptionFromTemplate(PROJECT_NAME, template)

    then:
      description.enableSecureBoot
      !description.enableVtpm
      description.enableIntegrityMonitoring
  }

  void "deleteGlobalListener waits for the forwarding rule delete before deleting the target proxy"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.GlobalForwardingRules)
      def forwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def forwardingRulesDelete = Mock(Compute.GlobalForwardingRules.Delete)
      def targetHttpProxies = Mock(Compute.TargetHttpProxies)
      def targetHttpProxiesDelete = Mock(Compute.TargetHttpProxies.Delete)
      def poller = Mock(GoogleOperationPoller)
      def proxyDeleteOp = new Operation(name: "proxy-delete")

    when:
      def result = GCEUtil.deleteGlobalListener(
        compute, PROJECT_NAME, "listener", PHASE, 42L, taskMock, poller, SafeRetry.withoutDelay(), executor)

    then:
      _ * compute.globalForwardingRules() >> forwardingRules
      1 * forwardingRules.get(PROJECT_NAME, "listener") >> forwardingRulesGet
      1 * forwardingRulesGet.execute() >> new ForwardingRule(
        name: "listener",
        target: "projects/$PROJECT_NAME/global/targetHttpProxies/listener-proxy")
      1 * forwardingRules.delete(PROJECT_NAME, "listener") >> forwardingRulesDelete
      1 * forwardingRulesDelete.execute() >> new Operation(name: "rule-delete")

    then:
      1 * poller.waitForGlobalOperation(compute, PROJECT_NAME, "rule-delete", 42L, taskMock, _, PHASE)

    then:
      _ * compute.targetHttpProxies() >> targetHttpProxies
      1 * targetHttpProxies.delete(PROJECT_NAME, "listener-proxy") >> targetHttpProxiesDelete
      1 * targetHttpProxiesDelete.execute() >> proxyDeleteOp
      result == proxyDeleteOp
  }

  void "deleteGlobalListener deletes the target proxy when the forwarding rule is already gone"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.GlobalForwardingRules)
      def forwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def forwardingRulesDelete = Mock(Compute.GlobalForwardingRules.Delete)
      def targetTcpProxies = Mock(Compute.TargetTcpProxies)
      def targetTcpProxiesDelete = Mock(Compute.TargetTcpProxies.Delete)
      def poller = Mock(GoogleOperationPoller)
      def proxyDeleteOp = new Operation(name: "proxy-delete")

    when:
      def result = GCEUtil.deleteGlobalListener(
        compute, PROJECT_NAME, "listener", PHASE, null, taskMock, poller, SafeRetry.withoutDelay(), executor)

    then:
      _ * compute.globalForwardingRules() >> forwardingRules
      2 * forwardingRules.get(PROJECT_NAME, "listener") >> forwardingRulesGet
      2 * forwardingRulesGet.execute() >>> [new ForwardingRule(
        name: "listener",
        target: "projects/$PROJECT_NAME/global/targetTcpProxies/listener-proxy")] >> {
        throw GoogleApiTestUtils.makeGoogleJsonResponseException(404)
      }
      1 * forwardingRules.delete(PROJECT_NAME, "listener") >> forwardingRulesDelete
      1 * forwardingRulesDelete.execute() >> { throw GoogleApiTestUtils.makeGoogleJsonResponseException(404) }
      0 * poller._
      _ * compute.targetTcpProxies() >> targetTcpProxies
      1 * targetTcpProxies.delete(PROJECT_NAME, "listener-proxy") >> targetTcpProxiesDelete
      1 * targetTcpProxiesDelete.execute() >> proxyDeleteOp
      result == proxyDeleteOp
  }

  void "deleteRegionalListener waits for the forwarding rule delete before deleting the target proxy"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesGet = Mock(Compute.ForwardingRules.Get)
      def forwardingRulesDelete = Mock(Compute.ForwardingRules.Delete)
      def targetHttpsProxies = Mock(Compute.RegionTargetHttpsProxies)
      def targetHttpsProxiesDelete = Mock(Compute.RegionTargetHttpsProxies.Delete)
      def poller = Mock(GoogleOperationPoller)
      def proxyDeleteOp = new Operation(name: "proxy-delete")

    when:
      def result = GCEUtil.deleteRegionalListener(
        compute, PROJECT_NAME, REGION, "listener", PHASE, 42L, taskMock, poller, SafeRetry.withoutDelay(), executor)

    then:
      _ * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.get(PROJECT_NAME, REGION, "listener") >> forwardingRulesGet
      1 * forwardingRulesGet.execute() >> new ForwardingRule(
        name: "listener",
        target: "projects/$PROJECT_NAME/regions/$REGION/targetHttpsProxies/listener-proxy")
      1 * forwardingRules.delete(PROJECT_NAME, REGION, "listener") >> forwardingRulesDelete
      1 * forwardingRulesDelete.execute() >> new Operation(name: "rule-delete")

    then:
      1 * poller.waitForRegionalOperation(compute, PROJECT_NAME, REGION, "rule-delete", 42L, taskMock, _, PHASE)

    then:
      _ * compute.regionTargetHttpsProxies() >> targetHttpsProxies
      1 * targetHttpsProxies.delete(PROJECT_NAME, REGION, "listener-proxy") >> targetHttpsProxiesDelete
      1 * targetHttpsProxiesDelete.execute() >> proxyDeleteOp
      result == proxyDeleteOp
  }

  void "deleteRegionalListener keeps the target proxy when the forwarding rule delete fails"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesGet = Mock(Compute.ForwardingRules.Get)
      def forwardingRulesDelete = Mock(Compute.ForwardingRules.Delete)
      def poller = Mock(GoogleOperationPoller)

    when:
      GCEUtil.deleteRegionalListener(
        compute, PROJECT_NAME, REGION, "listener", PHASE, null, taskMock, poller, SafeRetry.withoutDelay(), executor)

    then:
      _ * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.get(PROJECT_NAME, REGION, "listener") >> forwardingRulesGet
      1 * forwardingRulesGet.execute() >> new ForwardingRule(
        name: "listener",
        target: "projects/$PROJECT_NAME/regions/$REGION/targetHttpProxies/listener-proxy")
      1 * forwardingRules.delete(PROJECT_NAME, REGION, "listener") >> forwardingRulesDelete
      1 * forwardingRulesDelete.execute() >> new Operation(name: "rule-delete")
      1 * poller.waitForRegionalOperation(compute, PROJECT_NAME, REGION, "rule-delete", null, taskMock, _, PHASE) >> {
        throw new GoogleOperationException("Failed to complete operation")
      }
      0 * compute.regionTargetHttpProxies()
      thrown(GoogleOperationException)
  }

  void "deleteRegionalListener deletes the target proxy when the forwarding rule is already gone"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesGet = Mock(Compute.ForwardingRules.Get)
      def forwardingRulesDelete = Mock(Compute.ForwardingRules.Delete)
      def targetHttpProxies = Mock(Compute.RegionTargetHttpProxies)
      def targetHttpProxiesDelete = Mock(Compute.RegionTargetHttpProxies.Delete)
      def poller = Mock(GoogleOperationPoller)
      def proxyDeleteOp = new Operation(name: "proxy-delete")

    when:
      def result = GCEUtil.deleteRegionalListener(
        compute, PROJECT_NAME, REGION, "listener", PHASE, null, taskMock, poller, SafeRetry.withoutDelay(), executor)

    then:
      _ * compute.forwardingRules() >> forwardingRules
      2 * forwardingRules.get(PROJECT_NAME, REGION, "listener") >> forwardingRulesGet
      2 * forwardingRulesGet.execute() >>> [new ForwardingRule(
        name: "listener",
        target: "projects/$PROJECT_NAME/regions/$REGION/targetHttpProxies/listener-proxy")] >> {
        throw GoogleApiTestUtils.makeGoogleJsonResponseException(404)
      }
      1 * forwardingRules.delete(PROJECT_NAME, REGION, "listener") >> forwardingRulesDelete
      1 * forwardingRulesDelete.execute() >> { throw GoogleApiTestUtils.makeGoogleJsonResponseException(404) }
      0 * poller._
      _ * compute.regionTargetHttpProxies() >> targetHttpProxies
      1 * targetHttpProxies.delete(PROJECT_NAME, REGION, "listener-proxy") >> targetHttpProxiesDelete
      1 * targetHttpProxiesDelete.execute() >> proxyDeleteOp
      result == proxyDeleteOp
  }

  void "deleteGlobalListener deletes a listed rule's target proxy when the rule is gone before it is read"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.GlobalForwardingRules)
      def forwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def targetSslProxies = Mock(Compute.TargetSslProxies)
      def targetSslProxiesDelete = Mock(Compute.TargetSslProxies.Delete)
      def poller = Mock(GoogleOperationPoller)
      def proxyDeleteOp = new Operation(name: "proxy-delete")
      def listedRule = new ForwardingRule(
        name: "listener",
        target: "projects/$PROJECT_NAME/global/targetSslProxies/listener-proxy")

    when:
      def result = GCEUtil.deleteGlobalListener(
        compute, PROJECT_NAME, listedRule, PHASE, null, taskMock, poller, SafeRetry.withoutDelay(), executor)

    then:
      _ * compute.globalForwardingRules() >> forwardingRules
      1 * forwardingRules.get(PROJECT_NAME, "listener") >> forwardingRulesGet
      1 * forwardingRulesGet.execute() >> { throw GoogleApiTestUtils.makeGoogleJsonResponseException(404) }
      0 * forwardingRules.delete(*_)
      0 * poller._
      _ * compute.targetSslProxies() >> targetSslProxies
      1 * targetSslProxies.delete(PROJECT_NAME, "listener-proxy") >> targetSslProxiesDelete
      1 * targetSslProxiesDelete.execute() >> proxyDeleteOp
      result == proxyDeleteOp
  }

  void "deleteRegionalListener deletes a listed rule's target proxy when the rule is gone before it is read"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesGet = Mock(Compute.ForwardingRules.Get)
      def targetHttpProxies = Mock(Compute.RegionTargetHttpProxies)
      def targetHttpProxiesDelete = Mock(Compute.RegionTargetHttpProxies.Delete)
      def poller = Mock(GoogleOperationPoller)
      def proxyDeleteOp = new Operation(name: "proxy-delete")
      def listedRule = new ForwardingRule(
        name: "listener",
        target: "projects/$PROJECT_NAME/regions/$REGION/targetHttpProxies/listener-proxy")

    when:
      def result = GCEUtil.deleteRegionalListener(
        compute, PROJECT_NAME, REGION, listedRule, PHASE, null, taskMock, poller, SafeRetry.withoutDelay(), executor)

    then:
      _ * compute.forwardingRules() >> forwardingRules
      1 * forwardingRules.get(PROJECT_NAME, REGION, "listener") >> forwardingRulesGet
      1 * forwardingRulesGet.execute() >> { throw GoogleApiTestUtils.makeGoogleJsonResponseException(404) }
      0 * forwardingRules.delete(*_)
      0 * poller._
      _ * compute.regionTargetHttpProxies() >> targetHttpProxies
      1 * targetHttpProxies.delete(PROJECT_NAME, REGION, "listener-proxy") >> targetHttpProxiesDelete
      1 * targetHttpProxiesDelete.execute() >> proxyDeleteOp
      result == proxyDeleteOp
  }

  void "deleteGlobalListener keeps the target proxy when the forwarding rule is still in use"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.GlobalForwardingRules)
      def forwardingRulesGet = Mock(Compute.GlobalForwardingRules.Get)
      def forwardingRulesDelete = Mock(Compute.GlobalForwardingRules.Delete)
      def poller = Mock(GoogleOperationPoller)
      def rule = new ForwardingRule(
        name: "listener",
        target: "projects/$PROJECT_NAME/global/targetHttpProxies/listener-proxy")

    when:
      GCEUtil.deleteGlobalListener(
        compute, PROJECT_NAME, "listener", PHASE, null, taskMock, poller, SafeRetry.withoutDelay(), executor)

    then:
      _ * compute.globalForwardingRules() >> forwardingRules
      2 * forwardingRules.get(PROJECT_NAME, "listener") >> forwardingRulesGet
      2 * forwardingRulesGet.execute() >> rule
      _ * forwardingRules.delete(PROJECT_NAME, "listener") >> forwardingRulesDelete
      (1.._) * forwardingRulesDelete.execute() >> {
        throw GoogleApiTestUtils.makeGoogleJsonResponseException(400, "resourceInUseByAnotherResource")
      }
      0 * poller._
      0 * compute.targetHttpProxies()
      def e = thrown(IllegalStateException)
      e.message.contains("Global forwarding rule listener is still used by another resource")
  }

  void "deleteRegionalListener keeps the target proxy when the forwarding rule is still in use"() {
    setup:
      def compute = Mock(Compute)
      def forwardingRules = Mock(Compute.ForwardingRules)
      def forwardingRulesGet = Mock(Compute.ForwardingRules.Get)
      def forwardingRulesDelete = Mock(Compute.ForwardingRules.Delete)
      def poller = Mock(GoogleOperationPoller)
      def rule = new ForwardingRule(
        name: "listener",
        target: "projects/$PROJECT_NAME/regions/$REGION/targetHttpProxies/listener-proxy")

    when:
      GCEUtil.deleteRegionalListener(
        compute, PROJECT_NAME, REGION, "listener", PHASE, null, taskMock, poller, SafeRetry.withoutDelay(), executor)

    then:
      _ * compute.forwardingRules() >> forwardingRules
      2 * forwardingRules.get(PROJECT_NAME, REGION, "listener") >> forwardingRulesGet
      2 * forwardingRulesGet.execute() >> rule
      _ * forwardingRules.delete(PROJECT_NAME, REGION, "listener") >> forwardingRulesDelete
      (1.._) * forwardingRulesDelete.execute() >> {
        throw GoogleApiTestUtils.makeGoogleJsonResponseException(400, "resourceInUseByAnotherResource")
      }
      0 * poller._
      0 * compute.regionTargetHttpProxies()
      def e = thrown(IllegalStateException)
      e.message.contains("Forwarding rule listener in $REGION is still used by another resource")
  }

  private static InstanceTemplate shieldedInstanceTemplate() {
    new InstanceTemplate(
      name: "example-template",
      properties: new InstanceProperties(
        machineType: "e2-standard-2",
        disks: [new AttachedDisk(
          boot: true,
          autoDelete: true,
          initializeParams: new AttachedDiskInitializeParams(
            sourceImage: "projects/debian-cloud/global/images/debian-11",
            diskType: "pd-ssd",
            diskSizeGb: 10))],
        networkInterfaces: [
          new NetworkInterface(network: "projects/${PROJECT_NAME}/global/networks/default")
        ]))
  }

  private static final String GLOBAL_URL_PREFIX = "https://compute.googleapis.com/compute/v1/projects/$PROJECT_NAME/global"

  private static UrlMap urlMap(String name, String backendService) {
    return new UrlMap(name: name, defaultService: "$GLOBAL_URL_PREFIX/backendServices/$backendService")
  }

  private static ForwardingRule forwardingRule(String name, String proxyCollection, String proxyName) {
    return new ForwardingRule(name: name, target: "$GLOBAL_URL_PREFIX/$proxyCollection/$proxyName")
  }

  private static GoogleJsonResponseException jsonException(int code, String reason) {
    def errorInfo = new GoogleJsonError.ErrorInfo(domain: "global", message: reason, reason: reason)
    def details = new GoogleJsonError(code: code, errors: [errorInfo], message: reason)
    def builder = new HttpResponseException.Builder(code, reason, new HttpHeaders()).setMessage("$code $reason")
    return new GoogleJsonResponseException(builder, details)
  }

  void "resolveHttpLoadBalancerNamesMetadata lists target proxies instead of getting one per forwarding rule"() {
    setup:
      def computeMock = Mock(Compute)
      def urlMaps = Mock(Compute.UrlMaps)
      def urlMapsList = Mock(Compute.UrlMaps.List)
      def forwardingRules = Mock(Compute.GlobalForwardingRules)
      def forwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def httpProxies = Mock(Compute.TargetHttpProxies)
      def httpProxiesList = Mock(Compute.TargetHttpProxies.List)
      def httpsProxies = Mock(Compute.TargetHttpsProxies)
      def httpsProxiesList = Mock(Compute.TargetHttpsProxies.List)

      computeMock.urlMaps() >> urlMaps
      urlMaps.list(PROJECT_NAME) >> urlMapsList
      urlMapsList.execute() >> new UrlMapList(items: [urlMap("um-a", "bs-a"), urlMap("um-b", "bs-b")])
      computeMock.globalForwardingRules() >> forwardingRules
      forwardingRules.list(PROJECT_NAME) >> forwardingRulesList
      forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        forwardingRule("fr-a", "targetHttpProxies", "proxy-a"),
        forwardingRule("fr-b", "targetHttpsProxies", "proxy-b"),
        forwardingRule("fr-c", "targetHttpProxies", "proxy-c"),
        forwardingRule("fr-ssl", "targetSslProxies", "proxy-ssl"),
      ])
      computeMock.targetHttpProxies() >> httpProxies
      httpProxies.list(PROJECT_NAME) >> httpProxiesList
      computeMock.targetHttpsProxies() >> httpsProxies
      httpsProxies.list(PROJECT_NAME) >> httpsProxiesList

    when:
      def names = GCEUtil.resolveHttpLoadBalancerNamesMetadata(
        ["bs-a"], computeMock, PROJECT_NAME, PHASE, SafeRetry.withoutDelay(), executor)

    then:
      1 * httpProxiesList.execute() >> new TargetHttpProxyList(items: [
        new TargetHttpProxy(name: "proxy-a", urlMap: "$GLOBAL_URL_PREFIX/urlMaps/um-a"),
        new TargetHttpProxy(name: "proxy-c", urlMap: "$GLOBAL_URL_PREFIX/urlMaps/um-b"),
      ])
      1 * httpsProxiesList.execute() >> new TargetHttpsProxyList(items: [
        new TargetHttpsProxy(name: "proxy-b", urlMap: "$GLOBAL_URL_PREFIX/urlMaps/um-a"),
      ])
      0 * httpProxies.get(*_)
      0 * httpsProxies.get(*_)
      names == ["fr-a", "fr-b"]
  }

  void "resolveHttpLoadBalancerNamesMetadata retries transient 503 errors"() {
    setup:
      def computeMock = Mock(Compute)
      def urlMaps = Mock(Compute.UrlMaps)
      def urlMapsList = Mock(Compute.UrlMaps.List)
      def forwardingRules = Mock(Compute.GlobalForwardingRules)
      def forwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def httpProxies = Mock(Compute.TargetHttpProxies)
      def httpProxiesList = Mock(Compute.TargetHttpProxies.List)

      computeMock.urlMaps() >> urlMaps
      urlMaps.list(PROJECT_NAME) >> urlMapsList
      computeMock.globalForwardingRules() >> forwardingRules
      forwardingRules.list(PROJECT_NAME) >> forwardingRulesList
      computeMock.targetHttpProxies() >> httpProxies
      httpProxies.list(PROJECT_NAME) >> httpProxiesList

    when:
      def names = GCEUtil.resolveHttpLoadBalancerNamesMetadata(
        ["bs-a"], computeMock, PROJECT_NAME, PHASE, SafeRetry.withoutDelay(), executor)

    then:
      2 * urlMapsList.execute() >>
        { throw jsonException(503, "backendError") } >>
        new UrlMapList(items: [urlMap("um-a", "bs-a")])
      2 * forwardingRulesList.execute() >>
        { throw jsonException(500, "backendError") } >>
        new ForwardingRuleList(items: [forwardingRule("fr-a", "targetHttpProxies", "proxy-a")])
      3 * httpProxiesList.execute() >>
        { throw jsonException(503, "backendError") } >>
        { throw jsonException(503, "backendError") } >>
        new TargetHttpProxyList(items: [new TargetHttpProxy(name: "proxy-a", urlMap: "$GLOBAL_URL_PREFIX/urlMaps/um-a")])
      names == ["fr-a"]
  }

  void "resolveHttpLoadBalancerNamesMetadata does not retry non-transient errors"() {
    setup:
      def computeMock = Mock(Compute)
      def urlMaps = Mock(Compute.UrlMaps)
      def urlMapsList = Mock(Compute.UrlMaps.List)

      computeMock.urlMaps() >> urlMaps
      urlMaps.list(PROJECT_NAME) >> urlMapsList

    when:
      GCEUtil.resolveHttpLoadBalancerNamesMetadata(
        ["bs-a"], computeMock, PROJECT_NAME, PHASE, SafeRetry.withoutDelay(), executor)

    then:
      1 * urlMapsList.execute() >> { throw jsonException(403, "forbidden") }
      thrown(GoogleOperationException)
  }

  void "resolveHttpLoadBalancerNamesMetadata follows list pagination"() {
    setup:
      def computeMock = Mock(Compute)
      def urlMaps = Mock(Compute.UrlMaps)
      def urlMapsList = Mock(Compute.UrlMaps.List)
      def forwardingRules = Mock(Compute.GlobalForwardingRules)
      def forwardingRulesList = Mock(Compute.GlobalForwardingRules.List)
      def httpProxies = Mock(Compute.TargetHttpProxies)
      def httpProxiesList = Mock(Compute.TargetHttpProxies.List)

      computeMock.urlMaps() >> urlMaps
      urlMaps.list(PROJECT_NAME) >> urlMapsList
      urlMapsList.execute() >> new UrlMapList(items: [urlMap("um-a", "bs-a")])
      computeMock.globalForwardingRules() >> forwardingRules
      forwardingRules.list(PROJECT_NAME) >> forwardingRulesList
      forwardingRulesList.execute() >> new ForwardingRuleList(items: [
        forwardingRule("fr-1", "targetHttpProxies", "proxy-1"),
        forwardingRule("fr-2", "targetHttpProxies", "proxy-2"),
      ])
      computeMock.targetHttpProxies() >> httpProxies
      httpProxies.list(PROJECT_NAME) >> httpProxiesList

    when:
      def names = GCEUtil.resolveHttpLoadBalancerNamesMetadata(
        ["bs-a"], computeMock, PROJECT_NAME, PHASE, SafeRetry.withoutDelay(), executor)

    then:
      2 * httpProxiesList.execute() >>
        new TargetHttpProxyList(
          items: [new TargetHttpProxy(name: "proxy-1", urlMap: "$GLOBAL_URL_PREFIX/urlMaps/um-a")],
          nextPageToken: "page-2") >>
        new TargetHttpProxyList(
          items: [new TargetHttpProxy(name: "proxy-2", urlMap: "$GLOBAL_URL_PREFIX/urlMaps/um-a")])
      1 * httpProxiesList.setPageToken("page-2")
      names == ["fr-1", "fr-2"]
  }

  void "resolveHttpLoadBalancerNamesMetadata skips forwarding rule and proxy lookups when no URL map uses the backend services"() {
    setup:
      def computeMock = Mock(Compute)
      def urlMaps = Mock(Compute.UrlMaps)
      def urlMapsList = Mock(Compute.UrlMaps.List)

      computeMock.urlMaps() >> urlMaps
      urlMaps.list(PROJECT_NAME) >> urlMapsList
      urlMapsList.execute() >> new UrlMapList(items: [urlMap("um-b", "bs-b")])

    when:
      def names = GCEUtil.resolveHttpLoadBalancerNamesMetadata(
        ["bs-a"], computeMock, PROJECT_NAME, PHASE, SafeRetry.withoutDelay(), executor)

    then:
      0 * computeMock.globalForwardingRules()
      0 * computeMock.targetHttpProxies()
      0 * computeMock.targetHttpsProxies()
      names == []
  }
}
