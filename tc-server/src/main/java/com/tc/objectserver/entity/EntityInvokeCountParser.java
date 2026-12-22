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

import java.util.Map;
import java.util.OptionalLong;
import java.util.Collection;
import org.terracotta.monitoring.EntityInvokeMetrics;

/**
 *
 */
public class EntityInvokeCountParser implements EntityInvokeMetrics {

  private final Map<String, ?> data;

  public EntityInvokeCountParser(Map data) {
    this.data = data;
  }
  @Override
  public long getInvokeCount() {
    Object count = decend(this.data, new String[] {"invokeRuntimes","TOTAL", "count"});
    if (count instanceof Long c) return c;
    return 0L;
  }

  @Override
  public OptionalLong getInvokeCountForType(String type) {
    Object count = decend(this.data, new String[] {"typeInvokeRuntimes",type,"TOTAL", "count"});
    if (count instanceof Long c) return OptionalLong.of(c);
    return OptionalLong.empty();
  }

  @Override
  public OptionalLong getInvokeCountForId(String type, String name) {
    Object list = decend(this.data, new String[] {"entities"});
    if (list instanceof Collection c) {
      for (Object i : c) {
        if (i instanceof Map e) {
          String ct = String.valueOf(decend(e, new String[] {"type"}));
          String cn = String.valueOf(decend(e, new String[] {"name"}));
          if (ct.equals(type) && cn.equals(name)) {
            if (decend(e, new String[]{"invokeRuntimes", "TOTAL", "count"}) instanceof Long count) {
              return OptionalLong.of(count);
            }
          }
        }
      }
    }
    return OptionalLong.empty();
  }

  @SuppressWarnings("unchecked")
  private static Object decend(Map<String, ?> target, String[] path) {
    Object prospect = target;
    for (String key : path) {
      if (prospect instanceof Map m) {
        target = (Map<String, Object>)m;
      } else {
        return null;
      }
      prospect = target.get(key);
    }
    return prospect;
  }
}
