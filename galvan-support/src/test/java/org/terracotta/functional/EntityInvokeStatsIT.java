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
package org.terracotta.functional;

import com.terracotta.diagnostic.Diagnostics;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.terracotta.connection.Connection;
import org.terracotta.connection.DiagnosticsFactory;
import org.terracotta.connection.entity.EntityRef;
import org.terracotta.entity.map.ConcurrentClusteredMap;
import org.terracotta.entity.map.MapConfig;
import org.terracotta.monitoring.EntityInvokeMetrics;
import org.terracotta.testing.plugin.InvokeMetricsControl;
import org.terracotta.testing.rules.BasicExternalClusterBuilder;
import org.terracotta.testing.rules.Cluster;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * Confirms that {@link EntityInvokeMetrics} reports invoke counts consistently at every level of the
 * hierarchy: the individual entity, the entity type and the server wide total.
 * <p>
 * The metrics are obtained from inside of each server by {@link InvokeMetricsControl}, which calls
 * {@code Server.queryClusterState(EntityInvokeMetrics.class)} and publishes the answers over the
 * diagnostic port.  Every {@code put} on the clustered map is exactly one replicated invoke, so the number of
 * invokes seen by the active and by the passive must be identical at every level.
 */
public class EntityInvokeStatsIT {

  private static final String TYPE = ConcurrentClusteredMap.class.getName();
  private static final String METRICS = InvokeMetricsControl.MBEAN_NAME;
  private static final long MISSING = InvokeMetricsControl.MISSING;
  private static final long TIMEOUT_SECONDS = 60;

  @Rule
  public final Cluster CLUSTER = BasicExternalClusterBuilder.newCluster(2)
      .withClientReconnectWindowTime(30)
      .build();

  @Test
  public void testInvokeCountsReportedAtEveryLevel() throws Exception {
    CLUSTER.getClusterControl().waitForRunningPassivesInStandby();

    String active = findServer("ACTIVE");
    String passive = findServer("PASSIVE");

    Map<String, Integer> expected = new LinkedHashMap<>();
    expected.put("alpha", 3);
    expected.put("beta", 7);
    expected.put("gamma", 12);

    try (Connection connection = CLUSTER.newConnection()) {
      Map<String, ConcurrentClusteredMap<String, String>> maps = new LinkedHashMap<>();
      for (String name : expected.keySet()) {
        EntityRef<ConcurrentClusteredMap, MapConfig, Void> ref = connection.getEntityRef(ConcurrentClusteredMap.class, 1L, name);
        ref.create(new MapConfig(1, name));
        ConcurrentClusteredMap<String, String> map = ref.fetchEntity(null);
        map.setTypes(String.class, String.class);
        maps.put(name, map);
      }

      // wait for both servers to know about all of the entities and take the baseline.
      // Lifecycle actions are not invokes but do not assume the baseline is zero.
      Stats activeBase = awaitEntities(active, expected.keySet());
      Stats passiveBase = awaitEntities(passive, expected.keySet());

      long total = 0;
      for (Map.Entry<String, Integer> e : expected.entrySet()) {
        for (int i = 0; i < e.getValue(); i++) {
          maps.get(e.getKey()).put("key" + i, "value" + i);
        }
        total += e.getValue();
      }

      awaitDeltas(active, activeBase, expected, total);
      awaitDeltas(passive, passiveBase, expected, total);

      for (ConcurrentClusteredMap<String, String> map : maps.values()) {
        map.close();
      }
    }
  }

  @Test
  public void testReadsAndWritesAreCounted() throws Exception {
    CLUSTER.getClusterControl().waitForRunningPassivesInStandby();
    String active = findServer("ACTIVE");

    try (Connection connection = CLUSTER.newConnection()) {
      EntityRef<ConcurrentClusteredMap, MapConfig, Void> ref = connection.getEntityRef(ConcurrentClusteredMap.class, 1L, "solo");
      ref.create(new MapConfig(1, "solo"));
      ConcurrentClusteredMap<String, String> map = ref.fetchEntity(null);
      map.setTypes(String.class, String.class);

      Stats before = awaitEntities(active, Collections.singleton("solo"));
      assertEquals("no invokes expected on a freshly created entity", 0L, before.entities.get("solo").longValue());

      for (int i = 0; i < 5; i++) {
        map.put("k" + i, "v" + i);
      }
      Map<String, Integer> expected = new LinkedHashMap<>();
      expected.put("solo", 5);
      awaitDeltas(active, before, expected, 5);

      // a read is still an invoke and must be counted by the active at every level
      for (int i = 0; i < 5; i++) {
        assertEquals("v" + i, map.get("k" + i));
      }
      expected.put("solo", 10);
      awaitDeltas(active, before, expected, 10);
      map.close();
    }
  }

  @Test
  public void testUnknownTypeAndEntityAreNotReported() throws Exception {
    CLUSTER.getClusterControl().waitForRunningPassivesInStandby();
    String active = findServer("ACTIVE");

    try (Diagnostics d = connect(active)) {
      assertEquals(MISSING, number(d.invoke(METRICS, "invokeCountForType", "no.such.Type")));
      assertEquals(MISSING, number(d.invoke(METRICS, "invokeCountForId", "no.such.Type", "nothing")));
      assertEquals(MISSING, number(d.invoke(METRICS, "invokeCountForId", TYPE, "nothing")));
    }
  }

  private Stats awaitEntities(String hostPort, Set<String> names) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
    Stats stats = null;
    while (System.nanoTime() < end) {
      stats = readStats(hostPort, names);
      if (!stats.entities.containsValue(MISSING) && stats.type != MISSING) {
        return stats;
      }
      TimeUnit.MILLISECONDS.sleep(500);
    }
    fail("entities " + names + " never reported by " + hostPort + " found " + stats);
    return null;
  }

  /**
   * Wait for the metrics reported by a server to reach the expected values.  Statistics are recorded
   * as an invoke completes so they can lag slightly behind the response the client observes.
   */
  private void awaitDeltas(String hostPort, Stats base, Map<String, Integer> expected, long expectedTotal) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
    String last = null;
    while (System.nanoTime() < end) {
      Stats now = readStats(hostPort, expected.keySet());
      last = check(base, now, expected, expectedTotal);
      if (last == null) {
        return;
      }
      TimeUnit.MILLISECONDS.sleep(500);
    }
    fail("invoke metrics for " + hostPort + " did not converge: " + last);
  }

  /**
   * @return null if everything matches, otherwise a description of the first mismatch
   */
  private static String check(Stats base, Stats now, Map<String, Integer> expected, long expectedTotal) {
    long entitySum = 0;
    for (Map.Entry<String, Integer> e : expected.entrySet()) {
      long delta = now.entities.get(e.getKey()) - base.entities.get(e.getKey());
      if (delta != e.getValue()) {
        return "entity " + e.getKey() + " expected " + e.getValue() + " invokes but was " + delta;
      }
      entitySum += delta;
    }
    long typeDelta = now.type - base.type;
    if (typeDelta != expectedTotal || typeDelta != entitySum) {
      return "type " + TYPE + " expected " + expectedTotal + " invokes (entities " + entitySum + ") but was " + typeDelta;
    }
    long globalDelta = now.global - base.global;
    if (globalDelta != expectedTotal) {
      return "global expected " + expectedTotal + " invokes but was " + globalDelta;
    }
    return null;
  }

  private String findServer(String statePrefix) throws Exception {
    for (String hostPort : CLUSTER.getClusterHostPorts()) {
      try (Diagnostics d = connect(hostPort)) {
        if (d.getState().startsWith(statePrefix)) {
          return hostPort;
        }
      }
    }
    fail("no server in state " + statePrefix);
    return null;
  }

  private static Diagnostics connect(String hostPort) throws Exception {
    String[] hp = hostPort.split("[:]");
    return (Diagnostics)DiagnosticsFactory.connect(InetSocketAddress.createUnresolved(hp[0], Integer.parseInt(hp[1])), new Properties());
  }

  private static Stats readStats(String hostPort, Set<String> names) throws Exception {
    Stats stats = new Stats();
    try (Diagnostics d = connect(hostPort)) {
      stats.global = number(d.invoke(METRICS, "getInvokeCount"));
      stats.type = number(d.invoke(METRICS, "invokeCountForType", TYPE));
      for (String name : names) {
        stats.entities.put(name, number(d.invoke(METRICS, "invokeCountForId", TYPE, name)));
      }
    }
    return stats;
  }

  private static long number(String value) {
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException e) {
      throw new AssertionError("expected a number from the server but was: " + value, e);
    }
  }

  private static class Stats {
    long global;
    long type;
    final Map<String, Long> entities = new LinkedHashMap<>();

    @Override
    public String toString() {
      return "global=" + global + " type=" + type + " entities=" + entities;
    }
  }
}
