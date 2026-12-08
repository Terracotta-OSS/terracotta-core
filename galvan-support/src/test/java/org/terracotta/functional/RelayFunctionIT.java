/*
 *  Copyright Terracotta, Inc.
 *  Copyright IBM Corp. 2024, 2026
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
 *
 */
public class RelayFunctionIT {

  private static Logger LOGGER = LoggerFactory.getLogger(RelayFunctionIT.class);

  @ClassRule
  public static final Cluster CLUSTER1 = BasicExternalClusterBuilder.newCluster(2)
          .startupBuilder(RelayStartupCommandBuilder::new)
          .withStripeName("cluster1")
          .withClientReconnectWindowTime(30)
      .build();
  @ClassRule
  public static final Cluster CLUSTER2 = BasicExternalClusterBuilder.newCluster(2)
          .startupBuilder(RelayStartupCommandBuilder::new)
          .withStripeName("cluster2")
          .withClientReconnectWindowTime(30)
      .build();

  private static final AtomicReference<String> RELAY_SRC = new AtomicReference<>();
  private static final AtomicReference<String> RELAY_DST = new AtomicReference<>();

  @Test
  public void testClusterHostPorts() throws Exception {
// start both clusters to solidfy config and set the source and dest
    CLUSTER2.getClusterControl().waitForRunningPassivesInStandby();
    CLUSTER1.getClusterControl().waitForRunningPassivesInStandby();
//  shutdown both clusters and restart with relays
    CLUSTER2.getClusterControl().terminateAllServers();
    CLUSTER1.getClusterControl().terminateAllServers();
//  start both clusters
    CLUSTER2.getClusterControl().startAllServers();
    CLUSTER1.getClusterControl().startAllServers();
// shutdown the active of cluster 2
    CLUSTER2.getClusterControl().waitForActive();
    CLUSTER2.getClusterControl().terminateActive();

    try (Diagnostics d = DiagnosticsFactory.connect(CLUSTER2.getClusterInfo().getServersInfo().get(1).getAddress(), null)) {
      String state = d.getState();
      int turns = 0;
      while (!state.equals("PASSIVE-REPLICA")) {
        System.out.println("waiting for PASSIVE-REPLICA currently " + state);
        TimeUnit.SECONDS.sleep(2);
        state = d.getState();
        if (turns++ > 60) {
          LOGGER.warn(d.getClusterState());
          throw new RuntimeException("timeout");
        }
      }
    }

    CLUSTER2.getClusterControl().waitForRunningPassivesInStandby();
// terminate all servers of the source cluster
    CLUSTER1.getClusterControl().terminateAllServers();
// connect to the RELAY-REPLICA and clear relay status and leaveGroup to start election
    try (Diagnostics d = DiagnosticsFactory.connect(CLUSTER2.getClusterInfo().getServersInfo().get(1).getAddress(), null)) {
      String state = d.getState();
      while (!state.equals("ACTIVE-COORDINATOR")) {
        System.out.println("leaving group in " + state + " state " + d.invoke("TerracottaServer", "replicaFailoverToActive"));
        TimeUnit.SECONDS.sleep(2);
        state = d.getState();
      }
    }

//  wait for active of replica cluster
    CLUSTER2.getClusterControl().waitForActive();
    CLUSTER2.getClusterControl().startAllServers();
    CLUSTER2.getClusterControl().waitForRunningPassivesInStandby();
 }


  /**
   * End to end check that a replica holding replicated entities promotes them in place when it fails over to
   * active.  The pre-fix reload path is only reachable with persisted state, which galvan servers do not have,
   * so the decision itself is covered by DistributedObjectServerFailoverTest.
   */
  @Test
  public void testFailoverReplicaKeepsReplicatedEntities() throws Exception {
// start both clusters to solidfy config and set the source and dest
    CLUSTER2.getClusterControl().waitForRunningPassivesInStandby();
    CLUSTER1.getClusterControl().waitForRunningPassivesInStandby();
//  shutdown both clusters and restart with relays
    CLUSTER2.getClusterControl().terminateAllServers();
    CLUSTER1.getClusterControl().terminateAllServers();
//  start both clusters
    CLUSTER2.getClusterControl().startAllServers();
    CLUSTER1.getClusterControl().startAllServers();
// shutdown the active of cluster 2, the remaining server becomes the replica
    CLUSTER2.getClusterControl().waitForActive();
    CLUSTER2.getClusterControl().terminateActive();

    ServerInfo replica = CLUSTER2.getClusterInfo().getServersInfo().get(1);
    waitForState(replica, "PASSIVE-REPLICA");

//  create an entity on the source cluster, it is replicated to the replica
    try (Connection source = CLUSTER1.newConnection()) {
      EntityRef<ConcurrentClusteredMap, MapConfig, Void> ref = source.getEntityRef(ConcurrentClusteredMap.class, 1L, "replicated");
      ref.create(new MapConfig(8, "replicated"));
    }
    TimeUnit.SECONDS.sleep(5);

// terminate all servers of the source cluster and promote the replica
    CLUSTER1.getClusterControl().terminateAllServers();
    try (Diagnostics d = DiagnosticsFactory.connect(replica.getAddress(), null)) {
      String state = d.getState();
      while (!state.equals("ACTIVE-COORDINATOR")) {
        LOGGER.info("leaving group in {} state {}", state, d.invoke("TerracottaServer", "replicaFailoverToActive"));
        TimeUnit.SECONDS.sleep(2);
        state = d.getState();
      }
    }
    CLUSTER2.getClusterControl().waitForActive();

//  the promoted entity must be usable and must not have been duplicated
    try (Connection promoted = CLUSTER2.newConnection()) {
      EntityRef<ConcurrentClusteredMap, MapConfig, Void> ref = promoted.getEntityRef(ConcurrentClusteredMap.class, 1L, "replicated");
      ConcurrentClusteredMap<String, String> map = ref.fetchEntity(null);
      map.setTypes(String.class, String.class);
      map.put("key", "value");
      assertEquals("value", map.get("key"));
      map.close();
      ref.destroy();
    }
//  the active is still the same server and is still active
    try (Diagnostics d = DiagnosticsFactory.connect(replica.getAddress(), null)) {
      assertEquals("ACTIVE-COORDINATOR", d.getState());
    }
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

  @Test
  public void testRestartRelay() throws Exception {
// start both clusters to solidfy config and set the source and dest
    CLUSTER2.getClusterControl().waitForRunningPassivesInStandby();
    CLUSTER1.getClusterControl().waitForRunningPassivesInStandby();
//  shutdown both clusters and restart with relays
    CLUSTER2.getClusterControl().terminateAllServers();
    CLUSTER1.getClusterControl().terminateAllServers();
//  start both clusters
    CLUSTER2.getClusterControl().startAllServers();
    CLUSTER1.getClusterControl().startAllServers();
// shutdown the active of cluster 2
    CLUSTER2.getClusterControl().waitForActive();
    CLUSTER2.getClusterControl().terminateActive();

    List<ServerInfo> servers = CLUSTER1.getClusterInfo().getServersInfo();
    for (ServerInfo info : servers) {
      try (Diagnostics d = DiagnosticsFactory.connect(info.getAddress(), null)) {
        String state = d.getState();
        if (state.equals("PASSIVE-RELAY-CONNECTED")) {
          String val = d.restartServer();
          while (state.equals("PASSIVE-RELAY-CONNECTED")) {
            Thread.sleep(1000);
            state = d.getState();
          }
        }
      } catch (Exception e) {
        e.printStackTrace();
      }
    }

    boolean found = false;
    while (!found) {
      Thread.sleep(1000);
      for (ServerInfo info : servers) {
        try (Diagnostics d = DiagnosticsFactory.connect(info.getAddress(), null)) {
          String state = d.getState();
          if (state.equals("PASSIVE-RELAY-CONNECTED")) {
            found = true;
          }
        }
      }
    }

    try (Diagnostics d = DiagnosticsFactory.connect(CLUSTER2.getClusterInfo().getServersInfo().get(1).getAddress(), null)) {
      String state = d.getState();
      int turns = 0;
      while (!state.equals("PASSIVE-REPLICA")) {
        System.out.println("waiting for PASSIVE-REPLICA currently " + state);
        TimeUnit.SECONDS.sleep(2);
        state = d.getState();
        if (turns++ > 60) {
          LOGGER.warn(d.getClusterState());
          throw new RuntimeException("timeout");
        }
      }
    }
  }

  @Test
  public void testRestartReplica() throws Exception {
// start both clusters to solidfy config and set the source and dest
    CLUSTER2.getClusterControl().waitForRunningPassivesInStandby();
    CLUSTER1.getClusterControl().waitForRunningPassivesInStandby();
//  shutdown both clusters and restart with relays
    CLUSTER2.getClusterControl().terminateAllServers();
    CLUSTER1.getClusterControl().terminateAllServers();
//  start both clusters
    CLUSTER2.getClusterControl().startAllServers();
    CLUSTER1.getClusterControl().startAllServers();
// shutdown the active of cluster 2
    CLUSTER2.getClusterControl().waitForActive();
    CLUSTER2.getClusterControl().terminateActive();

    List<ServerInfo> servers = CLUSTER2.getClusterInfo().getServersInfo();
    ServerInfo replica = null;
    while (replica == null) {
      for (ServerInfo info : servers) {
        try (Diagnostics d = DiagnosticsFactory.connect(info.getAddress(), null)) {
          String state = d.getState();
          if (state.equals("PASSIVE-REPLICA")) {
            String val = d.restartServer();
            replica = info;
            while (state.equals("PASSIVE-REPLICA")) {
              Thread.sleep(1000);
              state = d.getState();
            }
          }
        } catch (Exception e) {
          e.printStackTrace();
          if (replica != null) {
            break;
          }
        }
      }
    }

    boolean found = false;
    while (!found) {
      Thread.sleep(1000);
      try (Diagnostics d = DiagnosticsFactory.connect(replica.getAddress(), null)) {
        String state = d.getState();
        if (state.equals("PASSIVE-REPLICA")) {
          found = true;
        }
      } catch (Exception e) {
        e.printStackTrace();
      }
    }
  }

  @Test
  public void testFailoverReplicaStart() throws Exception {
// start both clusters to solidfy config and set the source and dest
    CLUSTER2.getClusterControl().waitForRunningPassivesInStandby();
    CLUSTER1.getClusterControl().waitForRunningPassivesInStandby();
//  shutdown both clusters and restart with relays
    CLUSTER2.getClusterControl().terminateAllServers();
    CLUSTER1.getClusterControl().terminateAllServers();

    RELAY_DST.set("localhost:6655");
    RELAY_SRC.set("localhost:6656:6699");

    CLUSTER2.getClusterControl().startAllServers();

    List<ServerInfo> servers = CLUSTER2.getClusterInfo().getServersInfo();
    ServerInfo replica = null;
    while (replica == null) {
      for (ServerInfo info : servers) {
        try (Diagnostics d = DiagnosticsFactory.connect(info.getAddress(), null)) {
          String state = d.getState();
          if (!state.equals("PASSIVE-REPLICA-START")) {
            d.forceTerminateServer();
          }
        } catch (Exception e) {
          e.printStackTrace();
          if (replica != null) {
            break;
          }
        }
      }
      for (ServerInfo info : servers) {
        try (Diagnostics d = DiagnosticsFactory.connect(info.getAddress(), null)) {
          String state = d.getState();
          replica = info;
          if (state.equals("PASSIVE-REPLICA-START")) {
             d.invoke("TerracottaServer", "replicaFailoverToActive");
             while (!state.equals("ACTIVE-COORDINATOR")) {
               Thread.sleep(5_000);
               state = d.getState();
            }
          }
        } catch (Exception e) {
          e.printStackTrace();
          if (replica != null) {
            break;
          }
        }
      }
    }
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
