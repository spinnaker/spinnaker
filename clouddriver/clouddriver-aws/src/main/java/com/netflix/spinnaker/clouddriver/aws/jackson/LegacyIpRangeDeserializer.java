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

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.deser.std.DelegatingDeserializer;
import java.io.IOException;
import software.amazon.awssdk.services.ec2.model.IpRange;

/**
 * Reads an EC2 {@link IpRange} that was cached as a bare CIDR string.
 *
 * <p>A security group cached by an AWS SDK v1 clouddriver lists {@code IpPermission.ipRanges} as
 * CIDR strings (v1's {@code getIpRanges()}) and keeps the described ranges under {@code
 * ipv4Ranges}. SDK v2 models {@code ipRanges} as {@link IpRange} objects, so a v2 clouddriver that
 * reads such an entry fails with "no String-argument constructor/factory method to deserialize from
 * String value ('0.0.0.0/0')". This wraps the {@code IpRange} builder deserializer so a string
 * becomes {@code IpRange.builder().cidrIp(string)}; an object is read as before.
 *
 * <p>The v1 {@code ipv4Ranges} entries carry descriptions but are not read (the property does not
 * exist on the v2 model), so a range read from a v1 entry has no description. The entry is
 * rewritten in the v2 shape the next time the caching agent runs.
 */
class LegacyIpRangeDeserializer extends DelegatingDeserializer {

  LegacyIpRangeDeserializer(JsonDeserializer<?> delegate) {
    super(delegate);
  }

  @Override
  protected JsonDeserializer<?> newDelegatingInstance(JsonDeserializer<?> newDelegatee) {
    return new LegacyIpRangeDeserializer(newDelegatee);
  }

  @Override
  public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
    if (p.hasToken(JsonToken.VALUE_STRING)) {
      return IpRange.builder().cidrIp(p.getText().trim());
    }
    return super.deserialize(p, ctxt);
  }

  /** The class Jackson binds {@code IpRange} members to, which is the builder, not the model. */
  static boolean handles(Class<?> beanClass) {
    return beanClass == IpRange.serializableBuilderClass();
  }
}
