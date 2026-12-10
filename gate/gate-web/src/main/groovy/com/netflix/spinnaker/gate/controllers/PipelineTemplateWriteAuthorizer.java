/*
 * Copyright 2026 Wise, plc.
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
package com.netflix.spinnaker.gate.controllers;

import com.netflix.spinnaker.fiat.shared.FiatPermissionEvaluator;
import com.netflix.spinnaker.fiat.shared.FiatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationTrustResolver;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

@Component
public class PipelineTemplateWriteAuthorizer {
  private final AuthenticationTrustResolver trustResolver = new AuthenticationTrustResolverImpl();
  private final FiatStatus fiatStatus;
  private final FiatPermissionEvaluator fiatPermissionEvaluator;

  private final boolean requireAdmin;

  public PipelineTemplateWriteAuthorizer(
      FiatStatus fiatStatus,
      FiatPermissionEvaluator fiatPermissionEvaluator,
      @Value("${pipeline-templates.write.require-admin:true}") boolean requireAdmin) {
    this.fiatStatus = fiatStatus;
    this.fiatPermissionEvaluator = fiatPermissionEvaluator;
    this.requireAdmin = requireAdmin;
  }

  void check() {
    if (!requireAdmin) {
      return;
    }
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null
        || !authentication.isAuthenticated()
        || trustResolver.isAnonymous(authentication)
        || !fiatStatus.isEnabled()
        || !fiatPermissionEvaluator.isAdmin(authentication)) {
      throw new AccessDeniedException("Pipeline template writes require a Fiat administrator");
    }
  }
}
