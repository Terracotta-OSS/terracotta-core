/*
 *  Copyright Terracotta, Inc.
 *  Copyright IBM Corp. 2026
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */
package com.tc.objectserver.entity;

import java.time.Duration;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.function.Supplier;
import org.terracotta.monitoring.EntityInvokeMetrics;

/**
 *
 */
public class EntityInvokeCountWithRefresh implements EntityInvokeMetrics {

  private final Supplier<EntityInvokeMetrics> dataSource;
  private final Duration ttl = Duration.ofMinutes(1);
  private Instant updateTime;
  private EntityInvokeMetrics data;

  public EntityInvokeCountWithRefresh(Supplier<EntityInvokeMetrics> dataSource) {
    this.dataSource = dataSource;
    refresh();
  }

  private synchronized EntityInvokeMetrics refresh() {
    if (updateTime == null || Duration.between(updateTime, Instant.now()).compareTo(ttl) > 0) {
      updateTime = Instant.now();
      data = dataSource.get();
    }
    return data;
  }

  @Override
  public long getInvokeCount() {
    return refresh().getInvokeCount();
  }

  @Override
  public OptionalLong getInvokeCountForType(String type) {
    return refresh().getInvokeCountForType(type);
  }

  @Override
  public OptionalLong getInvokeCountForId(String type, String name) {
    return refresh().getInvokeCountForId(type, name);
  }
}
