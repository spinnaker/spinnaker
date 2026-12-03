/*
 * Copyright 2026 spinnaker.io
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

package com.netflix.spinnaker.clouddriver.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.netflix.spinnaker.cats.agent.AccountAware;
import com.netflix.spinnaker.cats.agent.Agent;
import com.netflix.spinnaker.cats.agent.AgentExecution;
import com.netflix.spinnaker.cats.agent.AgentScheduler;
import com.netflix.spinnaker.cats.agent.ExecutionInstrumentation;
import com.netflix.spinnaker.cats.module.CatsModule;
import com.netflix.spinnaker.cats.module.CatsModuleAware;
import com.netflix.spinnaker.cats.provider.ProviderRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class BaseProviderTest {

  private final TestProvider provider = new TestProvider();

  @Test
  void reportsTheAccountsOfAccountAwareAgents() {
    provider.addAgents(
        List.of(
            new AccountAgent("type-1", "account-a"),
            new AccountAgent("type-2", "account-a"),
            new AccountAgent("type-3", "account-b"),
            new PlainAgent("type-4")));

    assertThat(provider.getScheduledAccounts()).containsExactlyInAnyOrder("account-a", "account-b");
    assertThat(ProviderUtils.getScheduledAccounts(provider))
        .containsExactlyInAnyOrder("account-a", "account-b");
  }

  @Test
  void removingAnAccountRemovesOnlyThatAccount() {
    AccountAgent a1 = new AccountAgent("type-1", "account-a");
    AccountAgent a2 = new AccountAgent("type-2", "account-a");
    AccountAgent b1 = new AccountAgent("type-3", "account-b");
    PlainAgent plain = new PlainAgent("type-4");
    provider.addAgents(List.of(a1, a2, b1, plain));

    provider.removeAgentsForAccounts(List.of("account-a", "account-without-agents"));

    assertThat(provider.getScheduledAccounts()).containsExactly("account-b");
    assertThat(provider.getAgents()).containsExactlyInAnyOrder(b1, plain);
  }

  @Test
  void anAccountIsScheduledAgainWhenItsAgentsAreAddedBack() {
    provider.addAgents(List.of(new AccountAgent("type-1", "account-a")));
    provider.removeAgentsForAccounts(List.of("account-a"));
    assertThat(provider.getScheduledAccounts()).isEmpty();

    provider.addAgents(List.of(new AccountAgent("type-1", "account-a")));

    assertThat(provider.getScheduledAccounts()).containsExactly("account-a");
  }

  @Test
  void returnsASnapshotThatLaterChangesDoNotAffect() {
    provider.addAgents(List.of(new AccountAgent("type-1", "account-a")));

    Set<String> before = ProviderUtils.getScheduledAccounts(provider);
    provider.addAgents(List.of(new AccountAgent("type-2", "account-b")));
    provider.removeAgentsForAccounts(List.of("account-a"));

    assertThat(before).containsExactly("account-a");
    assertThat(provider.getScheduledAccounts()).containsExactly("account-b");
  }

  @Test
  void listingScheduledAccountsDoesNotReadEveryAgent() {
    AtomicInteger accountNameReads = new AtomicInteger();
    for (int i = 0; i < 100; i++) {
      provider.addAgents(
          List.of(new CountingAccountAgent("type-" + i, "account-" + (i % 10), accountNameReads)));
    }
    accountNameReads.set(0);

    for (int i = 0; i < 5; i++) {
      assertThat(ProviderUtils.getScheduledAccounts(provider)).hasSize(10);
    }

    assertThat(accountNameReads).hasValue(0);
  }

  @Test
  void agentsWithoutAnAccountNameAreKeptButNotReported() {
    AccountAgent unnamed = new AccountAgent("type-1", null);
    AccountAgent named = new AccountAgent("type-2", "account-a");
    provider.addAgents(List.of(unnamed, named));

    assertThat(provider.getScheduledAccounts()).containsExactly("account-a");

    provider.removeAgentsForAccounts(List.of("account-a"));

    assertThat(provider.getScheduledAccounts()).isEmpty();
    assertThat(provider.getAgents()).containsExactly(unnamed);
  }

  @Test
  void anAgentThatCannotReportItsAccountIsStillAdded() {
    AccountAgent broken =
        new AccountAgent("type-1", "unused") {
          @Override
          public String getAccountName() {
            throw new IllegalStateException("no account");
          }
        };
    AccountAgent named = new AccountAgent("type-2", "account-a");

    provider.addAgents(List.of(broken, named));

    assertThat(provider.getAgents()).containsExactlyInAnyOrder(broken, named);
    assertThat(provider.getScheduledAccounts()).containsExactly("account-a");
  }

  @Test
  void anAgentEqualToOneAlreadyAddedIsNotIndexed() {
    provider.addAgents(List.of(new SameTypeAgent("type-1", "account-a")));

    provider.addAgents(List.of(new SameTypeAgent("type-1", "account-b")));

    assertThat(provider.getAgents()).hasSize(1);
    assertThat(provider.getScheduledAccounts()).containsExactly("account-a");
  }

  @Test
  void removalUsesTheAccountNameReportedWhenTheAgentWasAdded() {
    RenamableAgent agent = new RenamableAgent("type-1", "account-a");
    provider.addAgents(List.of(agent));

    agent.accountName = "account-b";
    provider.removeAgentsForAccounts(List.of("account-b"));

    assertThat(provider.getAgents()).isEmpty();
    assertThat(provider.getScheduledAccounts()).isEmpty();
  }

  @Test
  void concurrentAddsAndRemovalsKeepTheIndexInLineWithTheAgents() throws Exception {
    int accounts = 4;
    int threadsPerAccount = 2;
    int iterations = 2_000;
    List<AccountAgent> agents = new ArrayList<>();
    for (int i = 0; i < accounts; i++) {
      agents.add(new AccountAgent("type-" + i, "account-" + i));
    }

    ExecutorService executor = Executors.newFixedThreadPool(accounts * threadsPerAccount * 2);
    CyclicBarrier start = new CyclicBarrier(accounts * threadsPerAccount * 2);
    List<Future<?>> tasks = new ArrayList<>();
    try {
      for (AccountAgent agent : agents) {
        for (int t = 0; t < threadsPerAccount; t++) {
          tasks.add(
              executor.submit(
                  () -> {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                      provider.addAgents(List.of(agent));
                    }
                    return null;
                  }));
          tasks.add(
              executor.submit(
                  () -> {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                      provider.removeAgentsForAccounts(List.of(agent.getAccountName()));
                    }
                    return null;
                  }));
        }
      }
      for (Future<?> task : tasks) {
        task.get(1, TimeUnit.MINUTES);
      }
    } finally {
      executor.shutdownNow();
    }

    Set<String> accountsOfRemainingAgents =
        provider.getAgents().stream()
            .map(agent -> ((AccountAware) agent).getAccountName())
            .collect(Collectors.toSet());
    assertThat(provider.getScheduledAccounts()).isEqualTo(accountsOfRemainingAgents);
  }

  @Test
  void replacingAnAccountSwapsItsAgentsAndLeavesOthersAlone() {
    AccountAgent oldA = new AccountAgent("type-1", "account-a");
    AccountAgent otherB = new AccountAgent("type-2", "account-b");
    PlainAgent plain = new PlainAgent("type-3");
    provider.addAgents(List.of(oldA, otherB, plain));
    AccountAgent newA = new AccountAgent("type-1", "account-a");

    provider.replaceAgentsForAccounts(List.of("account-a"), List.of(newA));

    assertThat(provider.getAgents()).containsExactlyInAnyOrder(newA, otherB, plain);
    assertThat(provider.getScheduledAccounts()).containsExactlyInAnyOrder("account-a", "account-b");
  }

  @Test
  void replacingWithNoAgentsRemovesTheAccount() {
    provider.addAgents(List.of(new AccountAgent("type-1", "account-a")));

    provider.replaceAgentsForAccounts(List.of("account-a"), List.of());

    assertThat(provider.getAgents()).isEmpty();
    assertThat(provider.getScheduledAccounts()).isEmpty();
  }

  @Test
  void replacingAnAccountThatHasNoAgentsJustAddsTheNewOnes() {
    AccountAgent newA = new AccountAgent("type-1", "account-a");

    provider.replaceAgentsForAccounts(List.of("account-a"), List.of(newA));

    assertThat(provider.getAgents()).containsExactly(newA);
    assertThat(provider.getScheduledAccounts()).containsExactly("account-a");
  }

  @Test
  void aReplacementEqualToTheOldAgentTakesItsPlace() {
    SameTypeAgent oldAgent = new SameTypeAgent("type-1", "account-a");
    provider.addAgents(List.of(oldAgent));
    SameTypeAgent newAgent = new SameTypeAgent("type-1", "account-a");

    provider.replaceAgentsForAccounts(List.of("account-a"), List.of(newAgent));

    assertThat(provider.getAgents()).hasSize(1);
    assertThat(provider.getAgents().iterator().next()).isSameAs(newAgent);
    assertThat(provider.getScheduledAccounts()).containsExactly("account-a");
  }

  @Test
  void replacingSchedulesTheNewAgentsAndOnlyUnschedulesTypesWithoutAReplacement() {
    RecordingScheduler scheduler = new RecordingScheduler();
    provider.setAgentScheduler(scheduler);
    AccountAgent kept = new AccountAgent("type-kept", "account-a");
    AccountAgent dropped = new AccountAgent("type-dropped", "account-a");
    provider.addAgents(List.of(kept, dropped));
    scheduler.events.clear();
    AccountAgent replacement = new AccountAgent("type-kept", "account-a");
    AccountAgent added = new AccountAgent("type-added", "account-a");

    provider.replaceAgentsForAccounts(List.of("account-a"), List.of(replacement, added));

    // A scheduler identifies agents by type, so unscheduling the old "type-kept" agent after
    // scheduling its replacement would unschedule the replacement.
    assertThat(scheduler.events)
        .containsExactly("schedule type-kept", "schedule type-added", "unschedule type-dropped");
  }

  @Test
  void nothingIsSwappedOrScheduledWhenTheCallerFailsToBuildTheNewAgents() {
    RecordingScheduler scheduler = new RecordingScheduler();
    provider.setAgentScheduler(scheduler);
    AccountAgent existing = new AccountAgent("type-1", "account-a");
    provider.addAgents(List.of(existing));
    scheduler.events.clear();

    // Agents are built before replaceAgentsForAccounts is called, so a failure to build them
    // never reaches the provider.
    assertThatThrownBy(
            () ->
                provider.replaceAgentsForAccounts(
                    List.of("account-a"), buildAgents(() -> new IllegalStateException("boom"))))
        .isInstanceOf(IllegalStateException.class);

    assertThat(provider.getAgents()).containsExactly(existing);
    assertThat(scheduler.events).isEmpty();
  }

  @Test
  void anAccountIsNeverObservedWithoutAgentsWhileItsAgentsAreReplaced() throws Exception {
    provider.addAgents(List.of(new AccountAgent("type-1", "account-a")));
    AtomicBoolean done = new AtomicBoolean();
    AtomicInteger observedWithoutAgents = new AtomicInteger();
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> reader =
          executor.submit(
              () -> {
                while (!done.get()) {
                  if (!provider.getScheduledAccounts().contains("account-a")
                      || provider.getAgents().isEmpty()) {
                    observedWithoutAgents.incrementAndGet();
                  }
                }
              });
      Future<?> writer =
          executor.submit(
              () -> {
                for (int i = 0; i < 20_000; i++) {
                  provider.replaceAgentsForAccounts(
                      List.of("account-a"), List.of(new AccountAgent("type-1", "account-a")));
                }
                done.set(true);
              });
      writer.get(1, TimeUnit.MINUTES);
      reader.get(1, TimeUnit.MINUTES);
    } finally {
      done.set(true);
      executor.shutdownNow();
    }

    assertThat(observedWithoutAgents).hasValue(0);
  }

  private static List<Agent> buildAgents(Supplier<RuntimeException> failure) {
    throw failure.get();
  }

  private static class TestProvider extends BaseProvider {
    @Override
    public String getProviderName() {
      return "test";
    }
  }

  /** Records the scheduling calls it receives; like the real ones it is aware of a cats module. */
  private static class RecordingScheduler extends CatsModuleAware implements AgentScheduler {
    final List<String> events = new CopyOnWriteArrayList<>();

    RecordingScheduler() {
      CatsModule catsModule = mock(CatsModule.class);
      setCatsModule(catsModule);
    }

    @Override
    public void schedule(
        Agent agent, AgentExecution agentExecution, ExecutionInstrumentation instrumentation) {
      events.add("schedule " + agent.getAgentType());
    }

    @Override
    public void unschedule(Agent agent) {
      events.add("unschedule " + agent.getAgentType());
    }
  }

  private static class PlainAgent implements Agent {
    private final String agentType;

    PlainAgent(String agentType) {
      this.agentType = agentType;
    }

    @Override
    public String getAgentType() {
      return agentType;
    }

    @Override
    public String getProviderName() {
      return "test";
    }

    @Override
    public AgentExecution getAgentExecution(ProviderRegistry providerRegistry) {
      return agent -> {};
    }
  }

  private static class AccountAgent extends PlainAgent implements AccountAware {
    private final String accountName;

    AccountAgent(String agentType, String accountName) {
      super(agentType);
      this.accountName = accountName;
    }

    @Override
    public String getAccountName() {
      return accountName;
    }
  }

  /** Equal to any other instance with the same agent type, whatever its account. */
  private static class SameTypeAgent extends AccountAgent {
    SameTypeAgent(String agentType, String accountName) {
      super(agentType, accountName);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof SameTypeAgent
          && ((SameTypeAgent) o).getAgentType().equals(getAgentType());
    }

    @Override
    public int hashCode() {
      return getAgentType().hashCode();
    }
  }

  private static class RenamableAgent extends PlainAgent implements AccountAware {
    private volatile String accountName;

    RenamableAgent(String agentType, String accountName) {
      super(agentType);
      this.accountName = accountName;
    }

    @Override
    public String getAccountName() {
      return accountName;
    }
  }

  private static class CountingAccountAgent extends AccountAgent {
    private final AtomicInteger accountNameReads;

    CountingAccountAgent(String agentType, String accountName, AtomicInteger accountNameReads) {
      super(agentType, accountName);
      this.accountNameReads = accountNameReads;
    }

    @Override
    public String getAccountName() {
      accountNameReads.incrementAndGet();
      return super.getAccountName();
    }
  }
}
