/*
 * Copyright 2018 Netflix, Inc.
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

package com.netflix.spinnaker.clouddriver.lambda.provider.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.cats.agent.Agent;
import com.netflix.spinnaker.cats.agent.AgentProvider;
import com.netflix.spinnaker.clouddriver.aws.jackson.AwsObjectMapperFactory;
import com.netflix.spinnaker.clouddriver.aws.jackson.AwsSdkV2Module;
import com.netflix.spinnaker.clouddriver.aws.provider.AwsProvider;
import com.netflix.spinnaker.clouddriver.aws.security.AmazonClientProvider;
import com.netflix.spinnaker.clouddriver.aws.security.AmazonCredentials;
import com.netflix.spinnaker.clouddriver.aws.security.NetflixAmazonCredentials;
import com.netflix.spinnaker.clouddriver.core.limits.ServiceLimitConfiguration;
import com.netflix.spinnaker.config.LambdaServiceConfig;
import com.netflix.spinnaker.credentials.Credentials;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class LambdaAgentProvider implements AgentProvider {
  private final ObjectMapper objectMapper;
  private final AmazonClientProvider amazonClientProvider;
  private final LambdaServiceConfig lambdaServiceConfig;
  private final ServiceLimitConfiguration serviceLimitConfiguration;
  private final MeterRegistry registry;

  @Autowired
  public LambdaAgentProvider(
      AmazonClientProvider amazonClientProvider,
      LambdaServiceConfig lambdaServiceConfig,
      ServiceLimitConfiguration serviceLimitConfiguration,
      MeterRegistry registry) {
    // Register the v2 SdkPojo serializer so caching-path conversions of AWS SDK v2 model objects
    // (e.g. FunctionConfiguration, AliasConfiguration) produce the expected JSON. v2 models are
    // not standard Jackson beans, so without this the default mapper emits empty/incorrect output.
    this.objectMapper =
        AwsObjectMapperFactory.createConfigured().registerModule(new AwsSdkV2Module());
    this.amazonClientProvider = amazonClientProvider;
    this.lambdaServiceConfig = lambdaServiceConfig;
    this.serviceLimitConfiguration = serviceLimitConfiguration;
    this.registry = registry;
  }

  @Override
  public boolean supports(String providerName) {
    return providerName.equalsIgnoreCase(AwsProvider.PROVIDER_NAME);
  }

  @Override
  public Collection<Agent> agents(Credentials credentials) {
    List<Agent> agents = new ArrayList<>();
    NetflixAmazonCredentials netflixAmazonCredentials = (NetflixAmazonCredentials) credentials;
    if (netflixAmazonCredentials.isLambdaEnabled()) {
      agents.add(
          new IamRoleCachingAgent(objectMapper, netflixAmazonCredentials, amazonClientProvider));

      for (AmazonCredentials.AWSRegion region : netflixAmazonCredentials.getRegions()) {
        agents.add(
            new LambdaCachingAgent(
                objectMapper,
                amazonClientProvider,
                netflixAmazonCredentials,
                region.getName(),
                lambdaServiceConfig,
                serviceLimitConfiguration,
                registry));
      }
    }
    return agents;
  }
}
