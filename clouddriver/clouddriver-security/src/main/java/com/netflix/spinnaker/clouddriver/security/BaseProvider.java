/*
 * Copyright 2020 Armory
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

package com.netflix.spinnaker.clouddriver.security;

import com.google.common.collect.ImmutableList;
import com.netflix.spinnaker.cats.agent.AccountAware;
import com.netflix.spinnaker.cats.agent.Agent;
import com.netflix.spinnaker.cats.agent.AgentScheduler;
import com.netflix.spinnaker.cats.agent.AgentSchedulerAware;
import com.netflix.spinnaker.cats.module.CatsModule;
import com.netflix.spinnaker.cats.module.CatsModuleAware;
import com.netflix.spinnaker.cats.provider.Provider;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public abstract class BaseProvider extends AgentSchedulerAware implements Provider {
  private static final Logger log = LoggerFactory.getLogger(BaseProvider.class);

  private final Collection<Agent> agents = Collections.newSetFromMap(new ConcurrentHashMap<>());

  // `agents`, `accountByAgent` and `agentCountByAccount` are only changed together while holding
  // this lock, so the account index always describes exactly the agents in `agents`. Readers that
  // need a consistent view (getAgents, getScheduledAccounts) take it too, so that they never
  // observe
  // the middle of replaceAgentsForAccounts.
  private final Object agentsLock = new Object();

  // The account name each AccountAware agent reported when it was added. Removal uses this value
  // rather than asking the agent again, so the index stays correct even if the name changes.
  private final Map<Agent, String> accountByAgent = new HashMap<>();

  private final Map<String, Integer> agentCountByAccount = new ConcurrentHashMap<>();

  public final Collection<Agent> getAgents() {
    synchronized (agentsLock) {
      return ImmutableList.copyOf(agents);
    }
  }

  /**
   * @return a snapshot of the names of the accounts that have at least one {@link AccountAware}
   *     agent in this provider
   */
  final Set<String> getScheduledAccounts() {
    synchronized (agentsLock) {
      return new HashSet<>(agentCountByAccount.keySet());
    }
  }

  public final void addAgents(Collection<? extends Agent> agentsToSchedule) {
    // Read account names before taking the lock, so agent code never runs while it's held.
    Agent[] batch = agentsToSchedule.toArray(new Agent[0]);
    String[] accountNames = accountNamesOf(batch);

    synchronized (agentsLock) {
      addToIndex(batch, accountNames);
    }

    scheduleAgents(agentsToSchedule);
  }

  /**
   * Swaps the agents of the given accounts for {@code newAgents}, so that the accounts are never
   * without agents while their credentials change.
   *
   * <p>Removing the old agents and adding the new ones as separate steps leaves a window in which
   * the accounts have no agents at all, and anything that compares stored cache data against the
   * agents that exist (such as the unknown agent cleanup) treats the accounts' data as orphaned.
   * The new agents must be built before calling this: if building them fails, nothing has been
   * changed and the existing agents keep running.
   *
   * <p>The provider's agents change in one step, as seen through {@link #getAgents()} and {@link
   * #getScheduledAccounts()}. Agent schedulers identify agents by their agent type, so a new agent
   * replaces an old agent of the same type in the scheduler without it being unscheduled first;
   * only old agents whose type has no replacement are unscheduled.
   *
   * @param accountNames the accounts whose current agents are replaced
   * @param newAgents the agents to add, which may be for accounts not in {@code accountNames}
   */
  public final void replaceAgentsForAccounts(
      Collection<String> accountNames, Collection<? extends Agent> newAgents) {
    // Run agent code (handlesAccount, getAccountName) before taking the lock.
    Agent[] batch = newAgents.toArray(new Agent[0]);
    String[] batchAccountNames = accountNamesOf(batch);
    List<Agent> oldAgents =
        agents.stream()
            .filter(agent -> accountNames.stream().anyMatch(agent::handlesAccount))
            .collect(Collectors.toList());

    List<Agent> removed = new ArrayList<>();
    synchronized (agentsLock) {
      for (Agent oldAgent : oldAgents) {
        if (agents.remove(oldAgent)) {
          unindexAgent(oldAgent);
          removed.add(oldAgent);
        }
      }
      addToIndex(batch, batchAccountNames);
    }

    scheduleAgents(newAgents);

    AgentScheduler<?> scheduler = getAgentScheduler();
    if (scheduler != null) {
      Set<String> replacedTypes =
          newAgents.stream().map(Agent::getAgentType).collect(Collectors.toSet());
      removed.stream()
          .filter(agent -> !replacedTypes.contains(agent.getAgentType()))
          .forEach(scheduler::unschedule);
    }
  }

  private void scheduleAgents(Collection<? extends Agent> agentsToSchedule) {
    AgentScheduler<?> agentScheduler = getAgentScheduler();
    if (agentScheduler instanceof CatsModuleAware) {
      CatsModule catsModule = ((CatsModuleAware) agentScheduler).getCatsModule();
      agentsToSchedule.forEach(
          agent ->
              agentScheduler.schedule(
                  agent,
                  agent.getAgentExecution(catsModule.getProviderRegistry()),
                  catsModule.getExecutionInstrumentation()));
    }
  }

  private static String[] accountNamesOf(Agent[] batch) {
    String[] accountNames = new String[batch.length];
    for (int i = 0; i < batch.length; i++) {
      accountNames[i] = accountNameOf(batch[i]);
    }
    return accountNames;
  }

  /** Must be called while holding {@code agentsLock}. */
  private void addToIndex(Agent[] batch, String[] accountNames) {
    for (int i = 0; i < batch.length; i++) {
      if (agents.add(batch[i]) && accountNames[i] != null) {
        accountByAgent.put(batch[i], accountNames[i]);
        agentCountByAccount.merge(accountNames[i], 1, Integer::sum);
      }
    }
  }

  public final void removeAgentsForAccounts(Collection<String> namesOfDeletedAccounts) {
    namesOfDeletedAccounts.forEach(
        nameOfDeletedAccount -> {
          AgentScheduler<?> scheduler = getAgentScheduler();
          List<Agent> agentsToDelete =
              agents.stream()
                  .filter(agent -> agent.handlesAccount(nameOfDeletedAccount))
                  .collect(Collectors.toList());
          if (scheduler != null) {
            agentsToDelete.forEach(scheduler::unschedule);
          }
          synchronized (agentsLock) {
            agentsToDelete.forEach(
                agent -> {
                  if (agents.remove(agent)) {
                    unindexAgent(agent);
                  }
                });
          }
        });
  }

  private static String accountNameOf(Agent agent) {
    if (!(agent instanceof AccountAware)) {
      return null;
    }
    try {
      return ((AccountAware) agent).getAccountName();
    } catch (RuntimeException e) {
      // A failing getAccountName must not stop the agent from being added and scheduled.
      log.warn(
          "Unable to read the account name of agent {}; it won't count as scheduled for any account",
          agent.getAgentType(),
          e);
      return null;
    }
  }

  private void unindexAgent(Agent agent) {
    String accountName = accountByAgent.remove(agent);
    if (accountName == null) {
      return;
    }
    agentCountByAccount.computeIfPresent(
        accountName, (name, count) -> count == 1 ? null : count - 1);
  }
}
