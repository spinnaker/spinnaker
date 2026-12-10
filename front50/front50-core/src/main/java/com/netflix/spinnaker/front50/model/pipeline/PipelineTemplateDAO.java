/*
 * Copyright 2017 Netflix, Inc.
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
package com.netflix.spinnaker.front50.model.pipeline;

import com.netflix.spinnaker.front50.model.ItemDAO;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

public interface PipelineTemplateDAO extends ItemDAO<PipelineTemplate> {

  /** Returns the key used to look up a template ID in this store. */
  default String storageKey(String id) {
    return id;
  }

  default Collection<PipelineTemplate> getPipelineTemplatesByScope(List<String> scope) {
    if (scope == null || scope.isEmpty()) {
      return all();
    }

    return all().stream().filter(pt -> pt.containsAnyScope(scope)).collect(Collectors.toList());
  }
}
