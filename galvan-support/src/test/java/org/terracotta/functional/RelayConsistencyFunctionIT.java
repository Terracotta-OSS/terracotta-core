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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import org.junit.ClassRule;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.terracotta.connection.Connection;
import org.terracotta.connection.Diagnostics;
import org.terracotta.connection.DiagnosticsFactory;
import org.terracotta.connection.entity.EntityRef;
import org.terracotta.entity.map.ConcurrentClusteredMap;
import org.terracotta.entity.map.MapConfig;
import org.terracotta.testing.config.DefaultStartupCommandBuilder;
import org.terracotta.testing.config.ServerInfo;
import org.terracotta.testing.rules.BasicExternalClusterBuilder;
import org.terracotta.testing.rules.Cluster;

/**
 * Replica failover with both clusters in consistency mode and three servers per cluster.  A replica is promoted by
 * an operator after the source cluster is lost.  The other servers of the replica stripe are gone at that point and
 * no external voters are configured, a consistency check that counts them as peers would deny the promotion.
 */
public class RelayConsistencyFunctionIT {

  private static final Logger LOGGER = LoggerFactory.getLogger(RelayConsistencyFunctionIT.class);

  // consistency with no external voters
  @ClassRule
  public static final Cluster CLUSTER1 = BasicExternalClusterBuilder.newCluster(3)
          .startupBuilder(RelayStartupCommandBuilder::new)
          .withStripeName("cluster1")
          .withClientReconnectWindowTime(30)
          .withFailoverPriorityVoterCount(0)
      .build();
  @ClassRule
  public static final Cluster CLUSTER2 = BasicExternalClusterBuilder.newCluster(3)
          .startupBuilder(RelayStartupCommandBuilder::new)
          .withStripeName("cluster2")
          .withClientReconnectWindowTime(30)
          .withFailoverPriorityVoterCount(0)
      .build();

  private static final AtomicReference<String> RELAY_SRC = new AtomicReference<>();
  private static final AtomicReference<String> RELAY_DST = new AtomicReference<>();

  @Test
  public void testFailoverReplicaInConsistencyMode() throws Exception {
// start both clusters to solidfy config and set the source and dest
    CLUSTER2.getClusterControl().waitForRunningPassivesInStandby();
    CLUSTER1.getClusterControl().waitForRunningPassivesInStandby();
//  shutdown both clusters and restart with relays
    CLUSTER2.getClusterControl().terminateAllServers();
    CLUSTER1.getClusterControl().terminateAllServers();
//  start both clusters
    CLUSTER2.getClusterControl().startAllServers();
    CLUSTER1.getClusterControl().startAllServers();
    CLUSTER1.getClusterControl().waitForActive();

    List<ServerInfo> replicaStripe = CLUSTER2.getClusterInfo().getServersInfo();
    ServerInfo replica = replicaStripe.get(1);  // replica is always position 1 based on RelayStartupCommandBuilder

    waitForState(replica, "PASSIVE-REPLICA");

//  create an entity on the source cluster, it is replicated to the replica
    try (Connection source = CLUSTER1.newConnection()) {
      EntityRef<ConcurrentClusteredMap, MapConfig, Void> ref = source.getEntityRef(ConcurrentClusteredMap.class, 1L, "replicated");
      ref.create(new MapConfig(8, "replicated"));
    }
    TimeUnit.SECONDS.sleep(5);

//  lose everything but the replica in the replica stripe, the replica stays a replica
    for (int i = 0; i < replicaStripe.size(); i++) {
      forceTerminateIfNotReplica(replicaStripe.get(i));
    }
    waitForState(replica, "PASSIVE-REPLICA");

//  lose the source cluster and promote the replica, no election help is available from peers or voters
    CLUSTER1.getClusterControl().terminateAllServers();
    try (Diagnostics d = DiagnosticsFactory.connect(replica.getAddress(), null)) {
      String state = d.getState();
      int turns = 0;
      while (!state.equals("ACTIVE-COORDINATOR")) {
        LOGGER.info("leaving group in {} state {}", state, d.invoke("TerracottaServer", "replicaFailoverToActive"));
        TimeUnit.SECONDS.sleep(2);
        state = d.getState();
        if (turns++ > 30) {
          LOGGER.warn(d.getClusterState());
          throw new RuntimeException("replica was not promoted, currently " + state);
        }
      }
    }

//  the replicated entity must be usable
    try (Connection promoted = CLUSTER2.newConnection()) {
      EntityRef<ConcurrentClusteredMap, MapConfig, Void> ref = promoted.getEntityRef(ConcurrentClusteredMap.class, 1L, "replicated");
      ConcurrentClusteredMap<String, String> map = ref.fetchEntity(null);
      map.setTypes(String.class, String.class);
      map.put("key", "value");
      assertEquals("value", map.get("key"));
      map.close();
      ref.destroy();
    }
    try (Diagnostics d = DiagnosticsFactory.connect(replica.getAddress(), null)) {
      assertEquals("ACTIVE-COORDINATOR", d.getState());
    }
  }

  private static boolean forceTerminateIfNotReplica(ServerInfo server) {
    try (Diagnostics d = DiagnosticsFactory.connect(server.getAddress(), null)) {
      if (!d.getState().equals("PASSIVE-REPLICA")) {
        d.forceTerminateServer();
        return true;
      }
    } catch (Exception e) {
      // the server may already be down
      LOGGER.info("unable to terminate {}", server.getName(), e);
    }
    return false;
  }

  private static void waitForState(ServerInfo server, String expected) throws Exception {
    String state = "UNREACHABLE";
    for (int turns = 0; turns < 60; turns++) {
      try (Diagnostics d = DiagnosticsFactory.connect(server.getAddress(), null)) {
        state = d.getState();
      } catch (Exception e) {
        // the server may be restarting
        state = "UNREACHABLE";
      }
      if (state.equals(expected)) {
        return;
      }
      LOGGER.info("waiting for {} currently {}", expected, state);
      TimeUnit.SECONDS.sleep(2);
    }
    throw new RuntimeException("timeout waiting for " + expected + " currently " + state);
  }

  private static class RelayStartupCommandBuilder extends DefaultStartupCommandBuilder {

    public RelayStartupCommandBuilder() {
    }

    @Override
    public String[] build() {
      if (this.getStripeName().equals("cluster1") &&
              this.getServerName().equals(getStripeConfiguration().getClusterInfo().getServersInfo().get(1).getName())) {
        if (RELAY_DST.get() != null && RELAY_SRC.get() != null) {
          List<String> sup = new ArrayList<>(List.of(super.build()));
          sup.add("-source");
          sup.add(RELAY_DST.get());
          return sup.toArray(String[]::new);
        } else {
          ServerInfo server = this.getStripeConfiguration().getClusterInfo().getServersInfo().get(1);
          RELAY_SRC.set(server.getAddress().getHostString() + ":" + server.getServerPort() + ":" + server.getGroupPort());
        }
      } else if (this.getStripeName().equals("cluster2") &&
              this.getServerName().equals(getStripeConfiguration().getClusterInfo().getServersInfo().get(1).getName())) {
        if (RELAY_SRC.get() != null && RELAY_DST.get() != null) {
          List<String> sup = new ArrayList<>(List.of(super.build()));
          sup.add("-destination");
          sup.add(RELAY_SRC.get());
          return sup.toArray(String[]::new);
        } else {
          ServerInfo server = this.getStripeConfiguration().getClusterInfo().getServersInfo().get(1);
          RELAY_DST.set(server.getAddress().getHostString() + ":" + server.getServerPort());
        }
      }
      return super.build();
    }
  }

}
