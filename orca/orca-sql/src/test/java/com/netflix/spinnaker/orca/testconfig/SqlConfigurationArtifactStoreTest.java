/*
 * Copyright 2026 McIntosh.farm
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
package com.netflix.spinnaker.orca.testconfig;

import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.spinnaker.config.SqlConfiguration;
import com.netflix.spinnaker.config.SqlMigrationConfiguration;
import com.netflix.spinnaker.kork.artifacts.artifactstore.ArtifactStore;
import com.netflix.spinnaker.kork.artifacts.artifactstore.ArtifactStoreConfiguration;
import com.netflix.spinnaker.kork.sql.test.SqlTestUtil;
import com.netflix.spinnaker.orca.test.Retrofit2TestConfig;
import net.javacrumbs.shedlock.core.LockProvider;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Orca's {@link SqlConfiguration} takes {@code DSLContext} and {@code DataSource} by type (as
 * {@code dsl} and {@code datasource}, which match no bean name), so the SQL artifact store must not
 * add a second bean of either type.
 */
class SqlConfigurationArtifactStoreTest {

  private static final SqlTestUtil.TestDatabase database = SqlTestUtil.initTcMysqlDatabase();

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withPropertyValues(
              "sql.enabled=true",
              "sql.external-lock.enabled=true",
              "sql.connectionPools.default.default=true",
              "sql.connectionPools.default.jdbcUrl=" + SqlTestUtil.tcJdbcUrl,
              "sql.migration.jdbcUrl=" + SqlTestUtil.tcJdbcUrl,
              "artifact-store.type=sql")
          // See SqlConfigurationTest for why bean definition overriding is needed here.
          .withAllowBeanDefinitionOverriding(true)
          .withConfiguration(
              UserConfigurations.of(
                  SqlConfiguration.class,
                  SqlMigrationConfiguration.class,
                  ArtifactStoreConfiguration.class,
                  Retrofit2TestConfig.class));

  @AfterEach
  void cleanup() {
    // Don't leave lingering state for other tests that assume ArtifactStore.instance is null.
    ReflectionTestUtils.setField(ArtifactStore.class, "instance", null);
  }

  @Test
  void orcaSqlConfigurationStartsWithSqlArtifactStore() {
    runner.run(
        ctx -> {
          assertThat(ctx).hasNotFailed();
          assertThat(ctx).hasSingleBean(DSLContext.class);
          assertThat(ctx).hasSingleBean(LockProvider.class);
        });
  }
}
