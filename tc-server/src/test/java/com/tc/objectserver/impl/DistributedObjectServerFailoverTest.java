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

import com.tc.l2.state.ServerMode;
import java.util.EnumSet;
import java.util.Set;
import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * A server promoted to active from a mode that already holds live passive entities must promote them in
 * place and never load them from persistence a second time.  Loading them again would create a second
 * managed entity (and a second active server entity) for every existing entity, leaking the first.
 */
public class DistributedObjectServerFailoverTest {

  /**
   * The only modes {@code StateManagerImpl.moveToActiveState} accepts as the previous mode.
   */
  private static final Set<ServerMode> LEGAL_PREVIOUS_MODES = EnumSet.of(ServerMode.INITIAL, ServerMode.START,
          ServerMode.PASSIVE, ServerMode.REPLICA_START, ServerMode.REPLICA);

  /**
   * Modes in which passive entities have been created by replication and are live in memory.
   */
  private static final Set<ServerMode> LIVE_ENTITY_MODES = EnumSet.of(ServerMode.PASSIVE, ServerMode.REPLICA);

  @Test
  public void testFailoverFromPassiveDoesNotReloadEntities() {
    assertThat(DistributedObjectServer.isFailoverFrom(ServerMode.PASSIVE), is(true));
  }

  @Test
  public void testFailoverFromReplicaDoesNotReloadEntities() {
    assertThat(DistributedObjectServer.isFailoverFrom(ServerMode.REPLICA), is(true));
  }

  @Test
  public void testStartupModesStillLoadEntities() {
    // restarted servers have persisted entities that have never been loaded
    assertThat(DistributedObjectServer.isFailoverFrom(ServerMode.INITIAL), is(false));
    assertThat(DistributedObjectServer.isFailoverFrom(ServerMode.START), is(false));
    assertThat(DistributedObjectServer.isFailoverFrom(ServerMode.REPLICA_START), is(false));
  }

  @Test
  public void testEveryLegalPreviousModeIsClassified() {
    for (ServerMode mode : LEGAL_PREVIOUS_MODES) {
      assertThat("unexpected classification for " + mode,
              DistributedObjectServer.isFailoverFrom(mode), is(LIVE_ENTITY_MODES.contains(mode)));
    }
  }

  @Test
  public void testNoOtherModeIsTreatedAsFailover() {
    // modes that can never precede ACTIVE must not be classified as failover either
    for (ServerMode mode : EnumSet.complementOf(EnumSet.copyOf(LIVE_ENTITY_MODES))) {
      assertThat("unexpected failover classification for " + mode,
              DistributedObjectServer.isFailoverFrom(mode), is(false));
    }
  }

  @Test
  public void testReplicaMirrorsPassiveStandby() {
    // REPLICA is documented as PASSIVE-STANDBY over a relay link so they must be treated identically
    assertThat(DistributedObjectServer.isFailoverFrom(ServerMode.REPLICA),
            is(DistributedObjectServer.isFailoverFrom(ServerMode.PASSIVE)));
    assertThat(ServerMode.REPLICA.canBeActive(), is(ServerMode.PASSIVE.canBeActive()));
    assertThat(ServerMode.REPLICA.containsData(), is(ServerMode.PASSIVE.containsData()));
    assertThat(ServerMode.REPLICA.isStartup(), is(ServerMode.PASSIVE.isStartup()));
  }
}
