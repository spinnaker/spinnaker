/*
 * Copyright 2014 Netflix, Inc.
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

package com.netflix.spinnaker.cats.agent;

import com.netflix.spinnaker.kork.annotations.Beta;
import java.util.Collection;
import java.util.function.Function;

/** An AgentScheduler manages the execution of a CachingAgent. */
@Beta
public interface AgentScheduler {
  void schedule(
      Agent agent,
      AgentExecution agentExecution,
      ExecutionInstrumentation executionInstrumentation);

  /**
   * Schedules several agents at once, for example all the agents of a newly added account.
   * Schedulers that pay a cost per call (such as a database round trip) can override this to batch
   * that cost; the default schedules each agent in turn.
   */
  default void scheduleAll(
      Collection<? extends Agent> agents,
      Function<Agent, AgentExecution> agentExecutionFor,
      ExecutionInstrumentation executionInstrumentation) {
    for (Agent agent : agents) {
      schedule(agent, agentExecutionFor.apply(agent), executionInstrumentation);
    }
  }

  default void unschedule(Agent agent) {}
}
