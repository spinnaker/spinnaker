/*
 * Copyright 2020 Amazon.com, Inc.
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

package com.netflix.spinnaker.igor.codebuild

import com.netflix.spinnaker.kork.web.exceptions.ExceptionMessageDecorator
import com.netflix.spinnaker.kork.web.exceptions.GenericExceptionHandlers
import org.spockframework.spring.SpringBean
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.http.MediaType
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import software.amazon.awssdk.services.codebuild.CodeBuildClient
import software.amazon.awssdk.services.codebuild.model.BatchGetBuildsRequest
import software.amazon.awssdk.services.codebuild.model.BatchGetBuildsResponse
import software.amazon.awssdk.services.codebuild.model.Build
import software.amazon.awssdk.services.codebuild.model.BuildArtifacts
import software.amazon.awssdk.services.codebuild.model.EnvironmentVariable
import software.amazon.awssdk.services.codebuild.model.ExportedEnvironmentVariable
import software.amazon.awssdk.services.codebuild.model.LogsLocation
import software.amazon.awssdk.services.codebuild.model.ProjectSource
import software.amazon.awssdk.services.codebuild.model.ProjectSourceVersion
import software.amazon.awssdk.services.codebuild.model.StartBuildRequest
import software.amazon.awssdk.services.codebuild.model.StartBuildResponse
import software.amazon.awssdk.services.codebuild.model.StopBuildRequest
import software.amazon.awssdk.services.codebuild.model.StopBuildResponse
import spock.lang.Specification

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@ImportAutoConfiguration(Jackson2AutoConfiguration)
@AutoConfigureMockMvc(addFilters = false)
@WebMvcTest(controllers = [AwsCodeBuildController])
@ContextConfiguration(classes = [AwsCodeBuildController, GenericExceptionHandlers])
@TestPropertySource(properties = ["codebuild.enabled=true", "spring.application.name=igor"])
class AwsCodeBuildControllerSpec extends Specification {

  private static final String ACCOUNT = "test-account"
  private static final String BUILD_ID = "test-project:build-id"
  private static final String ARN = "arn:aws:codebuild:us-west-2:123456789012:build/" + BUILD_ID
  private static final String LOG_LINK = "https://example.com/cloudwatch"
  private static final String S3_LINK = "https://example.com/s3"

  @Autowired MockMvc mockMvc
  @SpringBean AwsCodeBuildAccountRepository repository = Mock()
  @SpringBean ExceptionMessageDecorator exceptionMessageDecorator = Mock()

  CodeBuildClient client = Mock()
  AwsCodeBuildAccount account = new AwsCodeBuildAccount(client)

  void setup() {
    repository.getAccount(ACCOUNT) >> account
  }

  def "start build accepts the minimal request and returns the build JSON"() {
    given:
    def expected = StartBuildRequest.builder().projectName("test-project").build()
    def result = build("IN_PROGRESS")

    when:
    def response = mockMvc.perform(post("/codebuild/builds/start/{account}", ACCOUNT)
      .contentType(MediaType.APPLICATION_JSON)
      .content('{"projectName":"test-project"}'))

    then:
    1 * client.startBuild(expected) >> StartBuildResponse.builder().build(result).build()
    assertBuild(response, "IN_PROGRESS")
  }

  def "start build accepts overrides used by Orca"() {
    given:
    def expected = StartBuildRequest.builder()
      .projectName("test-project")
      .sourceTypeOverride("GITHUB")
      .sourceLocationOverride("https://example.com/project")
      .sourceVersion("main")
      .imageOverride("test-image")
      .imagePullCredentialsTypeOverride("SERVICE_ROLE")
      .buildspecOverride("buildspec.yml")
      .environmentVariablesOverride(
        EnvironmentVariable.builder().name("KEY1").value("VALUE1").type("PLAINTEXT").build(),
        EnvironmentVariable.builder().name("KEY2").value("VALUE2").type("PLAINTEXT").build())
      .secondarySourcesOverride(ProjectSource.builder()
        .sourceIdentifier("secondary").type("S3").location("bucket/source.zip").build())
      .secondarySourcesVersionOverride(ProjectSourceVersion.builder()
        .sourceIdentifier("secondary").sourceVersion("version").build())
      .build()
    def result = build("IN_PROGRESS")

    when:
    def response = mockMvc.perform(post("/codebuild/builds/start/{account}", ACCOUNT)
      .contentType(MediaType.APPLICATION_JSON)
      .content('''{
        "projectName":"test-project",
        "sourceTypeOverride":"GITHUB",
        "sourceLocationOverride":"https://example.com/project",
        "sourceVersion":"main",
        "imageOverride":"test-image",
        "imagePullCredentialsTypeOverride":"SERVICE_ROLE",
        "buildspecOverride":"buildspec.yml",
        "environmentVariablesOverride":[
          {"name":"KEY1","value":"VALUE1","type":"PLAINTEXT"},
          {"name":"KEY2","value":"VALUE2","type":"PLAINTEXT"}
        ],
        "secondarySourcesOverride":[
          {"sourceIdentifier":"secondary","type":"S3","location":"bucket/source.zip"}
        ],
        "secondarySourcesVersionOverride":[
          {"sourceIdentifier":"secondary","sourceVersion":"version"}
        ]
      }'''))

    then:
    1 * client.startBuild(expected) >> StartBuildResponse.builder().build(result).build()
    assertBuild(response, "IN_PROGRESS")
  }

  def "get build returns the build JSON used by Orca"() {
    given:
    def expected = BatchGetBuildsRequest.builder().ids(BUILD_ID).build()
    def result = build("SUCCEEDED")

    when:
    def response = mockMvc.perform(get("/codebuild/builds/{account}/{buildId}", ACCOUNT, BUILD_ID))

    then:
    1 * client.batchGetBuilds(expected) >> BatchGetBuildsResponse.builder().builds(result).build()
    assertBuild(response, "SUCCEEDED")
  }

  def "stop build returns the same build JSON shape"() {
    given:
    def expected = StopBuildRequest.builder().id(BUILD_ID).build()
    def result = build("STOPPED")

    when:
    def response = mockMvc.perform(post("/codebuild/builds/stop/{account}/{buildId}", ACCOUNT, BUILD_ID))

    then:
    1 * client.stopBuild(expected) >> StopBuildResponse.builder().build(result).build()
    assertBuild(response, "STOPPED")
  }

  def "get build serializes unspecified logs and exported variables as null"() {
    given:
    def expected = BatchGetBuildsRequest.builder().ids(BUILD_ID).build()
    def result = Build.builder().id(BUILD_ID).arn(ARN).buildStatus("IN_PROGRESS").build()

    when:
    def response = mockMvc.perform(get("/codebuild/builds/{account}/{buildId}", ACCOUNT, BUILD_ID))

    then:
    1 * client.batchGetBuilds(expected) >> BatchGetBuildsResponse.builder().builds(result).build()
    response.andExpect(status().isOk())
      .andExpect(jsonPath('$.arn').value(ARN))
      .andExpect(jsonPath('$.buildStatus').value("IN_PROGRESS"))
      .andExpect(jsonPath('$.logs').hasJsonPath())
      .andExpect(jsonPath('$.logs').doesNotExist())
      .andExpect(jsonPath('$.exportedEnvironmentVariables').hasJsonPath())
      .andExpect(jsonPath('$.exportedEnvironmentVariables').doesNotExist())
  }

  def "start build rejects an incorrectly typed request field without contacting AWS"() {
    when:
    def response = mockMvc.perform(post("/codebuild/builds/start/{account}", ACCOUNT)
      .contentType(MediaType.APPLICATION_JSON)
      .content('{"projectName":"test-project","environmentVariablesOverride":"bad"}'))

    then:
    0 * client._
    response.andExpect(status().isBadRequest())
  }
  def "stop build preserves an empty SDK response"() {
    when:
    def response = mockMvc.perform(post("/codebuild/builds/stop/{account}/{buildId}", ACCOUNT, BUILD_ID))

    then:
    1 * client.stopBuild(StopBuildRequest.builder().id(BUILD_ID).build()) >> StopBuildResponse.builder().build()
    response.andExpect(status().isOk())
      .andExpect(content().string(""))
  }

  private static Build build(String buildStatus) {
    Build.builder()
      .id(BUILD_ID)
      .arn(ARN)
      .projectName("test-project")
      .buildNumber(42L)
      .artifacts(BuildArtifacts.builder().location("arn:aws:s3:::bucket/output.zip").build())
      .buildStatus(buildStatus)
      .logs(LogsLocation.builder().deepLink(LOG_LINK).s3DeepLink(S3_LINK).build())
      .exportedEnvironmentVariables(
        ExportedEnvironmentVariable.builder().name("RESULT").value("VALUE").build())
      .build()
  }

  private static void assertBuild(ResultActions response, String buildStatus) {
    response.andExpect(status().isOk())
      .andExpect(jsonPath('$.id').value(BUILD_ID))
      .andExpect(jsonPath('$.arn').value(ARN))
      .andExpect(jsonPath('$.projectName').value("test-project"))
      .andExpect(jsonPath('$.buildNumber').value(42))
      .andExpect(jsonPath('$.artifacts.location').value("arn:aws:s3:::bucket/output.zip"))
      .andExpect(jsonPath('$.buildStatus').value(buildStatus))
      .andExpect(jsonPath('$.logs.deepLink').value(LOG_LINK))
      .andExpect(jsonPath('$.logs.s3DeepLink').value(S3_LINK))
      .andExpect(jsonPath('$.exportedEnvironmentVariables[0].name').value("RESULT"))
      .andExpect(jsonPath('$.exportedEnvironmentVariables[0].value').value("VALUE"))
  }
}
