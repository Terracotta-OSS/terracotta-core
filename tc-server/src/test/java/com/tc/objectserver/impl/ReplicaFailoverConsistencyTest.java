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
package com.tc.objectserver.impl;

import com.tc.l2.state.ConsistencyManager.Transition;
import com.tc.l2.state.ConsistencyManagerImpl;
import com.tc.l2.state.ServerMode;
import com.tc.net.ServerID;
import com.tc.net.groups.Node;
import com.tc.objectserver.core.impl.ManagementTopologyEventCollector;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.management.MBeanServerFactory;
import org.junit.Before;
import org.junit.Test;
import org.terracotta.configuration.FailoverBehavior;
import org.terracotta.server.Server;
import org.terracotta.server.ServerEnv;
import org.terracotta.server.ServerJMX;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Failing over a replica is a manual operation.  The replica leaves its replica configuration and then runs the
 * election that promotes it to active.  In consistency mode the promotion must not be held up waiting for
 * external voters or for peers that are not part of the replica's stripe.
 */
public class ReplicaFailoverConsistencyTest {

  private static final FailoverBehavior CONSISTENCY = new FailoverBehavior(FailoverBehavior.Type.CONSISTENCY, 1);
  private static final FailoverBehavior AVAILABILITY = new FailoverBehavior(FailoverBehavior.Type.AVAILABILITY, 0);

  private final Node replica = new Node("localhost", 9410);
  private final Node peer = new Node("localhost", 9510);

  @Before
  public void setUp() {
    Server server = mock(Server.class);
    ServerJMX jmx = mock(ServerJMX.class);
    when(jmx.getMBeanServer()).thenReturn(MBeanServerFactory.newMBeanServer());
    when(server.getManagement()).thenReturn(jmx);
    ServerEnv.setServer(server);
  }

  // ---- how the external voters are resolved ----

  @Test
  public void testVotersAreIgnoredWhileConfiguredAsReplica() {
    assertEquals(-1, DistributedObjectServer.resolveExternalVoters(CONSISTENCY, false, true, ServerMode.REPLICA_START));
    assertEquals(-1, DistributedObjectServer.resolveExternalVoters(CONSISTENCY, false, true, ServerMode.REPLICA));
  }

  @Test
  public void testVotersAreStillIgnoredAfterReplicaConfigurationIsDropped() {
    // replicaFailoverToActive drops the replica configuration before the promotion election asks for permission
    // so the configuration alone can not be relied on.  The server is still a replica at that point.
    assertEquals(-1, DistributedObjectServer.resolveExternalVoters(CONSISTENCY, false, false, ServerMode.REPLICA));
    assertEquals(-1, DistributedObjectServer.resolveExternalVoters(CONSISTENCY, false, false, ServerMode.REPLICA_START));
  }

  @Test
  public void testVotersAreNotIgnoredOnceNoLongerAReplica() {
    for (ServerMode mode : ServerMode.values()) {
      if (mode != ServerMode.REPLICA && mode != ServerMode.REPLICA_START) {
        assertEquals("voters ignored in " + mode, 1, DistributedObjectServer.resolveExternalVoters(CONSISTENCY, false, false, mode));
      }
    }
  }

  @Test
  public void testVotersForOtherNonConsistentConfigurationsAreUnchanged() {
    assertEquals(-1, DistributedObjectServer.resolveExternalVoters(AVAILABILITY, false, false, ServerMode.PASSIVE));
    assertEquals(-1, DistributedObjectServer.resolveExternalVoters(null, false, false, ServerMode.PASSIVE));
    assertEquals(-1, DistributedObjectServer.resolveExternalVoters(CONSISTENCY, true, false, ServerMode.PASSIVE));
  }

  // ---- the consistency manager uses those voters ----

  /**
   * Mirror the wiring in {@link DistributedObjectServer}: the voters are resolved every time they are asked for
   * from the mode of the server and whether the replica configuration is still in effect.
   */
  private ConsistencyManagerImpl consistencyManager(AtomicReference<ServerMode> mode, AtomicBoolean replicaConfigured, Node... stripe) {
    ManagementTopologyEventCollector collector = mock(ManagementTopologyEventCollector.class);
    TopologyManager topology = new TopologyManager(replica, () -> new HashSet<>(asList(stripe)),
        () -> DistributedObjectServer.resolveExternalVoters(CONSISTENCY, false, replicaConfigured.get(), mode.get()));
    return new ConsistencyManagerImpl(collector, mode::get, topology);
  }

  @Test
  public void testReplicaPromotionIsGrantedInConsistencyModeWithoutOverride() throws Exception {
    AtomicReference<ServerMode> mode = new AtomicReference<>(ServerMode.REPLICA);
    AtomicBoolean replicaConfigured = new AtomicBoolean(true);
    ConsistencyManagerImpl consistency = consistencyManager(mode, replicaConfigured, replica, peer);

    // the peer of the stripe is gone and there are no voters.  Same sequence as replicaFailoverToActive
    replicaConfigured.set(false);

    assertTrue(consistency.requestTransition(mode.get(), mock(ServerID.class), Transition.MOVE_TO_ACTIVE));
    assertFalse(consistency.isVoting());
    assertFalse(consistency.isBlocked());
  }

  @Test
  public void testPromotionOfAPassiveStillRequiresVotesInConsistencyMode() throws Exception {
    AtomicReference<ServerMode> mode = new AtomicReference<>(ServerMode.PASSIVE);
    ConsistencyManagerImpl consistency = consistencyManager(mode, new AtomicBoolean(false), replica, peer);

    assertFalse(consistency.requestTransition(mode.get(), mock(ServerID.class), Transition.MOVE_TO_ACTIVE));
    assertTrue(consistency.isBlocked());
  }

  @Test
  public void testPromotionOfAPassiveIsGrantedByOverride() throws Exception {
    AtomicReference<ServerMode> mode = new AtomicReference<>(ServerMode.PASSIVE);
    ConsistencyManagerImpl consistency = consistencyManager(mode, new AtomicBoolean(false), replica, peer);

    assertFalse(consistency.requestTransition(mode.get(), mock(ServerID.class), Transition.MOVE_TO_ACTIVE));
    consistency.allowLastTransition();
    assertTrue(consistency.requestTransition(mode.get(), mock(ServerID.class), Transition.MOVE_TO_ACTIVE));
    assertFalse(consistency.isBlocked());
  }

  // ---- topology ----

  @Test
  public void testPeersDoNotIncludeServersOutsideTheStripe() throws Exception {
    // a stripe that does not list this server.  The peer is not connected, the server can not be promoted by itself
    AtomicReference<ServerMode> mode = new AtomicReference<>(ServerMode.PASSIVE);
    ConsistencyManagerImpl consistency = consistencyManager(mode, new AtomicBoolean(false), peer);

    assertFalse("the one server of the stripe is not connected",
        consistency.requestTransition(mode.get(), mock(ServerID.class), new Topology(replica, new HashSet<>(asList(peer))), Transition.MOVE_TO_ACTIVE));
  }

  @Test
  public void testConnectedPeerGrantsPromotionWithoutVoters() throws Exception {
    AtomicReference<ServerMode> mode = new AtomicReference<>(ServerMode.PASSIVE);
    ConsistencyManagerImpl consistency = consistencyManager(mode, new AtomicBoolean(false), replica, peer);
    consistency.nodeJoined(new ServerID(peer.getServerNodeName(), peer.getServerNodeName().getBytes()));

    assertTrue(consistency.requestTransition(mode.get(), mock(ServerID.class),
        new Topology(replica, new HashSet<>(asList(replica, peer))), Transition.MOVE_TO_ACTIVE));
  }
}
