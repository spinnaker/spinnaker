/*
 * Copyright 2026 DoorDash, Inc.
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

package com.netflix.spinnaker.clouddriver.kubernetes.client;

import com.google.gson.Gson;
import io.kubernetes.client.openapi.JSON;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Date;

/**
 * Gson for the Kubernetes client's generated models that ignores properties the models do not
 * define, and does not insist on the ones they require.
 *
 * <p>The client's default Gson registers a strict type adapter per model that rejects both. Every
 * field a newer API server adds would then fail deserialization of the whole object, as would
 * partial manifests. This Gson keeps the client's date, byte and managed-fields handling but binds
 * models reflectively, so unknown properties are skipped and missing ones are left unset.
 *
 * <p>This is a separate instance: the client's own process-wide Gson ({@link JSON#getGson()}) is
 * left untouched, so typed API calls made through the client still parse strictly.
 */
public final class LenientKubernetesJson {

  private static final Gson GSON = create();

  private LenientKubernetesJson() {}

  public static Gson gson() {
    return GSON;
  }

  private static Gson create() {
    Gson strict = JSON.getGson();
    return JSON.createGson()
        .registerTypeAdapter(Date.class, strict.getAdapter(Date.class))
        .registerTypeAdapter(java.sql.Date.class, strict.getAdapter(java.sql.Date.class))
        .registerTypeAdapter(OffsetDateTime.class, strict.getAdapter(OffsetDateTime.class))
        .registerTypeAdapter(LocalDate.class, strict.getAdapter(LocalDate.class))
        .registerTypeAdapter(byte[].class, strict.getAdapter(byte[].class))
        .create();
  }
}
