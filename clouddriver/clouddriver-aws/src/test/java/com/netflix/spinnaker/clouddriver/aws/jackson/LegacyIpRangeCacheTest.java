/*
 * Copyright 2026 Harness, Inc.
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

package com.netflix.spinnaker.clouddriver.aws.jackson;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;

/**
 * A security group cached by an AWS SDK v1 clouddriver stores {@code ipRanges} as a list of CIDR
 * strings (v1's {@code IpPermission.getIpRanges()}), with the described ranges under {@code
 * ipv4Ranges}. SDK v2 reads {@code ipRanges} as {@link IpRange} objects, so a cache shared with, or
 * left behind by, a v1 clouddriver must still deserialize.
 */
final class LegacyIpRangeCacheTest {

  private static final TypeReference<Map<String, Object>> ATTRIBUTES = new TypeReference<>() {};

  private final ObjectMapper objectMapper =
      AwsObjectMapperFactory.createConfigured().registerModule(new AwsSdkV2Module());

  @Test
  void readsIpRangesCachedAsCidrStrings() throws Exception {
    // Shape written by clouddriver 1.36 (SDK v1), ingress and egress alike.
    String legacy =
        """
        {
          "groupId": "sg-1",
          "groupName": "app",
          "ipPermissions": [
            {
              "ipProtocol": "tcp",
              "fromPort": 443,
              "toPort": 443,
              "ipRanges": ["10.0.0.0/8", "192.168.0.0/16"],
              "ipv4Ranges": [
                {"cidrIp": "10.0.0.0/8", "description": "corp"},
                {"cidrIp": "192.168.0.0/16"}
              ]
            }
          ],
          "ipPermissionsEgress": [
            {"ipProtocol": "-1", "ipRanges": ["0.0.0.0/0"], "ipv4Ranges": [{"cidrIp": "0.0.0.0/0"}]}
          ]
        }
        """;

    SecurityGroup group = objectMapper.readValue(legacy, SecurityGroup.class);

    IpPermission ingress = group.ipPermissions().get(0);
    assertThat(ingress.ipRanges())
        .extracting(IpRange::cidrIp)
        .containsExactly("10.0.0.0/8", "192.168.0.0/16");
    assertThat(group.ipPermissionsEgress().get(0).ipRanges())
        .extracting(IpRange::cidrIp)
        .containsExactly("0.0.0.0/0");
  }

  @Test
  void readsIpRangesCachedAsObjects() throws Exception {
    // Shape written by an SDK v2 clouddriver.
    String current =
        """
        {
          "groupId": "sg-1",
          "ipPermissions": [
            {
              "ipProtocol": "tcp",
              "ipRanges": [{"cidrIp": "10.0.0.0/8", "description": "corp"}]
            }
          ]
        }
        """;

    SecurityGroup group = objectMapper.readValue(current, SecurityGroup.class);

    IpRange range = group.ipPermissions().get(0).ipRanges().get(0);
    assertThat(range.cidrIp()).isEqualTo("10.0.0.0/8");
    assertThat(range.description()).isEqualTo("corp");
  }

  @Test
  void ipRangesStillRoundTripAsObjects() {
    SecurityGroup group =
        SecurityGroup.builder()
            .groupId("sg-1")
            .ipPermissions(
                IpPermission.builder()
                    .ipProtocol("tcp")
                    .ipRanges(IpRange.builder().cidrIp("10.0.0.0/8").description("corp").build())
                    .build())
            .build();

    Map<String, Object> attributes = objectMapper.convertValue(group, ATTRIBUTES);
    SecurityGroup roundTripped = objectMapper.convertValue(attributes, SecurityGroup.class);

    List<?> permissions = (List<?>) attributes.get("ipPermissions");
    assertThat(((Map<?, ?>) permissions.get(0)).get("ipRanges"))
        .isEqualTo(List.of(Map.of("cidrIp", "10.0.0.0/8", "description", "corp")));
    assertThat(roundTripped.ipPermissions().get(0).ipRanges())
        .extracting(IpRange::cidrIp, IpRange::description)
        .containsExactly(org.assertj.core.groups.Tuple.tuple("10.0.0.0/8", "corp"));
  }
}
