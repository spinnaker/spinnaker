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
package com.netflix.spinnaker.orca.pipelinetemplate.pipeline

import com.netflix.spinnaker.orca.api.pipeline.graph.TaskNode
import com.netflix.spinnaker.orca.pipeline.graph.StageGraphBuilderImpl
import com.netflix.spinnaker.orca.pipeline.model.PipelineExecutionImpl
import com.netflix.spinnaker.orca.pipeline.model.StageExecutionImpl
import com.netflix.spinnaker.orca.pipelinetemplate.tasks.UpdatePipelineTemplateTask
import spock.lang.Specification

class UpdatePipelineTemplateStageSpec extends Specification {

  def "updates the template without planning or re-saving its dependents"() {
    given:
    def stageBuilder = new UpdatePipelineTemplateStage()
    def stage = new StageExecutionImpl(PipelineExecutionImpl.newPipeline("orca"), "updatePipelineTemplate", [:])
    def afterStages = StageGraphBuilderImpl.afterStages(stage)

    when:
    def tasks = TaskNode.build(TaskNode.GraphType.FULL) { builder ->
      stageBuilder.taskGraph(stage, builder)
    }
    stageBuilder.afterStages(stage, afterStages)

    then:
    tasks.collect { it.implementingClass } == [UpdatePipelineTemplateTask]
    afterStages.build().isEmpty()
  }
}
