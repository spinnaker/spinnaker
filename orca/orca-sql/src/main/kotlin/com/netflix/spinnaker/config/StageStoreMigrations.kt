/*
 * Copyright 2026 DoorDash, Inc.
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
package com.netflix.spinnaker.config

import com.netflix.spinnaker.kork.sql.migration.SpringLiquibaseProxy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.InitializingBean
import org.springframework.core.io.ResourceLoader

/**
 * Applies each stage store's Liquibase changelog before [com.netflix.spinnaker.orca.sql.pipeline.persistence.StageStoreRouter]
 * is used.
 *
 * This bean is not a [liquibase.integration.spring.SpringLiquibase]. kork registers the main
 * migration only when no bean of that type exists, so another one can skip it.
 */
class StageStoreMigrations(
  private val properties: StageStoreProperties,
  private val resourceLoader: ResourceLoader,
  private val sqlReadOnly: Boolean
) : InitializingBean {

  private val log = LoggerFactory.getLogger(javaClass)

  /** Runs for every configured store, even when routing is disabled, so readers have the schema. */
  override fun afterPropertiesSet() {
    properties.stores.forEach { (name, store) ->
      val migration = store.migration ?: return@forEach
      log.info("Migrating stage store '{}' (sql.read-only={})", name, sqlReadOnly)
      // The proxy is not a Spring bean, so it never receives ResourceLoaderAware callbacks.
      val loader = resourceLoader
      SpringLiquibaseProxy(migration, sqlReadOnly).apply {
        setResourceLoader(loader)
        afterPropertiesSet()
      }
    }
  }
}
