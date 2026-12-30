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
package com.netflix.spinnaker.orca.sql

import com.netflix.spinnaker.kork.sql.config.SqlProperties
import javax.sql.DataSource
import liquibase.integration.spring.SpringLiquibase
import org.slf4j.LoggerFactory
import org.springframework.jdbc.datasource.SingleConnectionDataSource

/**
 * Proxies Spring's Liquibase bean to allow multiple, independent Liquibase
 * changesets to be used within a single Orca application.
 *
 * The use case behind this is to allow private extensions to make additional
 * database schema changes atop OSS.
 *
 * IMPORTANT: While using this, ensure that you do not make any changes to any
 * OSS schemas, and namespace tables that you've created so not to collide with
 * potential future Orca changes. Spinnaker's OSS schema cannot and will not
 * make considerations for custom integrations layered atop its schema.
 */
class SpringLiquibaseProxy(
  private val sqlProperties: SqlProperties
) : SpringLiquibase() {

  private val managedDataSources = mutableListOf<SingleConnectionDataSource>()

  init {
    changeLog = "classpath:db/changelog-master.yml"
    dataSource = createDataSource()
  }

  /**
   * Everything has to be done in afterPropertiesSet, because that's how Spring
   * expects things to be done for cleanup purposes, etc.
   */
  override fun afterPropertiesSet() {
    try {
      // First do the OSS migrations
      super.afterPropertiesSet()

      SpringLiquibase().apply {
        changeLog = "classpath:db/changelog-keiko.yml"
        dataSource = createDataSource()
        resourceLoader = this@SpringLiquibaseProxy.resourceLoader
      }.afterPropertiesSet()

      // Then if anything else has been defined, do that afterwards
      sqlProperties.migration.additionalChangeLogs
        .filter { !it.isEmpty() }
        .map {
          SpringLiquibase().apply {
            changeLog = "classpath:$it"
            dataSource = createDataSource()
            resourceLoader = this@SpringLiquibaseProxy.resourceLoader
          }
        }
        .forEach {
          it.afterPropertiesSet()
        }
    } finally {
      destroyDataSources()
    }
  }

  private fun createDataSource(): DataSource =
    sqlProperties.migration.run {
      val ds = SingleConnectionDataSource(jdbcUrl, user, password, true)
      if (driver != null) {
        ds.setDriverClassName(driver)
      }
      managedDataSources.add(ds)
      ds
    }

  private fun destroyDataSources() {
    managedDataSources.forEach { ds ->
      try {
        ds.destroy()
      } catch (e: Exception) {
        logger.warn("Failed to close migration DataSource", e)
      }
    }
    managedDataSources.clear()
  }

  companion object {
    private val logger = LoggerFactory.getLogger(SpringLiquibaseProxy::class.java)
  }
}
