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

package com.netflix.spinnaker.orca.clouddriver.pipeline.job;

import com.google.gson.Gson;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.util.Collection;
import java.util.Map;

/**
 * Leaves empty lists and maps out of the JSON written for Kubernetes models.
 *
 * <p>The models initialize every list and map they define to an empty one. Writing those out would
 * add fields nobody configured to the manifest, including fields that older clusters do not know
 * and that kubectl's validation therefore rejects.
 */
class OmitEmptyCollectionsAdapterFactory implements TypeAdapterFactory {
  @Override
  public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
    boolean isMap = Map.class.isAssignableFrom(type.getRawType());
    if (!isMap && !Collection.class.isAssignableFrom(type.getRawType())) {
      return null;
    }
    TypeAdapter<T> delegate = gson.getDelegateAdapter(this, type);
    return new TypeAdapter<T>() {
      @Override
      public void write(JsonWriter out, T value) throws IOException {
        boolean empty =
            value == null
                || (isMap ? ((Map<?, ?>) value).isEmpty() : ((Collection<?>) value).isEmpty());
        // null fields are left out of the enclosing object
        delegate.write(out, empty ? null : value);
      }

      @Override
      public T read(JsonReader in) throws IOException {
        return delegate.read(in);
      }
    };
  }
}
