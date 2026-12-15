/*
 * Copyright 2019 Armory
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
 *
 */

package com.netflix.spinnaker.clouddriver.kubernetes.provider.view

import com.netflix.spinnaker.clouddriver.kubernetes.caching.view.model.KubernetesManifestContainer
import com.netflix.spinnaker.clouddriver.kubernetes.caching.view.provider.KubernetesManifestProvider
import com.netflix.spinnaker.clouddriver.kubernetes.description.manifest.KubernetesManifest
import com.netflix.spinnaker.clouddriver.kubernetes.op.job.KubectlJobExecutor
import com.netflix.spinnaker.clouddriver.kubernetes.security.KubernetesCredentials
import com.netflix.spinnaker.clouddriver.security.AccountCredentials
import com.netflix.spinnaker.clouddriver.security.AccountCredentialsProvider
import spock.lang.Specification

class KubernetesJobProviderSpec extends Specification {

  def "getFileContents return a map with properties"() {
    given:
    def mockCredentials = Mock(KubernetesCredentials) {
      jobLogs(*_) >> logs
    }

    def mockAccountCredentialsProvider = Mock(AccountCredentialsProvider) {
      getCredentials(*_) >> Mock(AccountCredentials) {
        getCredentials(*_) >> mockCredentials
      }
    }

    def testManifest = new KubernetesManifest()
    testManifest.putAll([
      apiVersion: 'batch/v1',
      kind: 'Job',
      metadata: [
        name: 'a',
        namespace: 'b',
      ]
    ])

    def mockManifestProvider = Mock(KubernetesManifestProvider) {
      getManifest(*_) >> KubernetesManifestContainer.builder()
        .account("a")
        .name("a")
        .manifest(testManifest)
        .build()
    }

    when:
    def provider = new KubernetesJobProvider(mockAccountCredentialsProvider, mockManifestProvider, true)
    def logResult = provider.getFileContents("a", "b", "c", "d")

    then:
    logResult == result

    where:
    logs                                  | result
    "SPINNAKER_PROPERTY_a=b"              | [a: 'b']
    "Spinnaker_Property_a=b"              | [:]
    'SPINNAKER_CONFIG_JSON={"a": "b"}'    | [a: 'b']
    'SPINNAKER_CONFIG_JSON={"a": "b}'     | null
    'SPINNAKER_CONFIG_JSON=syntax error'  | null
    "doesn't contain any magic strings"   | [:]
  }

  def "if getFileContents throws an exception, then logResult == null"() {
    given:
    def mockCredentials = Mock(KubernetesCredentials) {
      jobLogs(*_) >> {
        throw new KubectlJobExecutor.KubectlException("some exception while getting logs", new Exception())
      }
    }

    def mockAccountCredentialsProvider = Mock(AccountCredentialsProvider) {
      getCredentials(*_) >> Mock(AccountCredentials) {
        getCredentials(*_) >> mockCredentials
      }
    }

    def testManifest = new KubernetesManifest()
    testManifest.putAll([
      apiVersion: 'batch/v1',
      kind: 'Job',
      metadata: [
        name: 'a',
        namespace: 'b',
      ]
    ])

    def mockManifestProvider = Mock(KubernetesManifestProvider) {
      getManifest(*_) >> KubernetesManifestContainer.builder()
        .account("a")
        .name("a")
        .manifest(testManifest)
        .build()
    }

    when:
    def provider = new KubernetesJobProvider(mockAccountCredentialsProvider, mockManifestProvider, true)
    def logResult = provider.getFileContents("a", "b", "c", "d")

    then:
    logResult == null
  }

  def "getFileContentsFromPod should return a map with properties if there are no errors"() {
    given:
    def mockCredentials = Mock(KubernetesCredentials) {
      isNamespaceAllowed("b") >> true
      logs(*_) >> podLogs
    }

    def mockAccountCredentialsProvider = Mock(AccountCredentialsProvider) {
      getCredentials(*_) >> Mock(AccountCredentials) {
        getCredentials(*_) >> mockCredentials
      }
    }

    def mockManifestProvider = Mock(KubernetesManifestProvider)

    when:
    def provider = new KubernetesJobProvider(mockAccountCredentialsProvider, mockManifestProvider, true)
    def logResult = provider.getFileContentsFromPod("a", "b", "c", "d")

    then:
    logResult == result

    where:
    podLogs                               | result
    "SPINNAKER_PROPERTY_a=b"              | [a: 'b']
    "Spinnaker_Property_a=b"              | [:]
    'SPINNAKER_CONFIG_JSON={"a": "b"}'    | [a: 'b']
    'SPINNAKER_CONFIG_JSON={"a": "b}'     | null
    'SPINNAKER_CONFIG_JSON=syntax error'  | null
    "doesn't contain any magic strings"   | [:]
  }

  def "getFileContentsFromPod does not read logs in a namespace the account does not permit"() {
    given:
    def mockCredentials = Mock(KubernetesCredentials) {
      isNamespaceAllowed("forbidden") >> false
    }

    def mockAccountCredentialsProvider = Mock(AccountCredentialsProvider) {
      getCredentials(*_) >> Mock(AccountCredentials) {
        getCredentials(*_) >> mockCredentials
      }
    }

    def provider = new KubernetesJobProvider(mockAccountCredentialsProvider, Mock(KubernetesManifestProvider), true)

    when:
    def result = provider.getFileContentsFromPod("a", "forbidden", "c", "d")

    then:
    result == null
    0 * mockCredentials.logs(*_)
  }

  def "if getFileContentsFromPod throws an exception, then logResult == null"() {
    given:
    def mockCredentials = Mock(KubernetesCredentials) {
      isNamespaceAllowed("b") >> true
      logs(*_) >> {
        throw new KubectlJobExecutor.KubectlException("some exception while getting logs", new Exception())
      }
    }

    def mockAccountCredentialsProvider = Mock(AccountCredentialsProvider) {
      getCredentials(*_) >> Mock(AccountCredentials) {
        getCredentials(*_) >> mockCredentials
      }
    }

    def mockManifestProvider = Mock(KubernetesManifestProvider)

    when:
    def provider = new KubernetesJobProvider(mockAccountCredentialsProvider, mockManifestProvider, true)
    def logResult = provider.getFileContentsFromPod("a", "b", "c", "d")

    then:
    logResult == null
  }
}
