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
package com.tc.objectserver.handler;

import com.tc.exception.ZapDirtyDbServerNodeException;
import com.tc.l2.state.ServerMode;
import com.tc.l2.state.StateManager;
import com.tc.net.NodeID;
import com.tc.net.ServerID;
import com.tc.net.groups.AbstractGroupMessage;
import com.tc.net.groups.GroupEventsListener;
import com.tc.net.groups.GroupManager;

import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link DuplicationTransactionHandler}.
 *
 * <p>A duplication sync may only be requested when the server started from a clear
 * persistent state ({@link ServerMode#START}).  Any other initial state means the local
 * data may be dirty and the server must be zapped instead of requesting a sync.
 */
public class DuplicationTransactionHandlerTest {

  @SuppressWarnings("unchecked")
  private final GroupManager<AbstractGroupMessage> groupManager = mock(GroupManager.class);
  private final StateManager stateManager = mock(StateManager.class);
  private final ServerID relayNode = new ServerID("relay", "relay".getBytes());
  private final AtomicReference<GroupEventsListener> capturedListener = new AtomicReference<>();

  @Before
  public void setUp() throws Exception {
    doAnswer(inv -> {
      capturedListener.set(inv.getArgument(0));
      return null;
    }).when(groupManager).registerForGroupEvents(any(GroupEventsListener.class));
  }

  @Test
  public void requestsSync_whenInitialStateIsClear() throws Exception {
    when(stateManager.getCurrentMode()).thenReturn(ServerMode.REPLICA_START);
    new DuplicationTransactionHandler(stateManager, n -> true, groupManager, ServerMode.START);

    capturedListener.get().nodeJoined(relayNode);

    verify(stateManager).moveToPassiveSyncing(relayNode);
    verify(groupManager).sendTo(any(NodeID.class), any(AbstractGroupMessage.class));
  }

  @Test
  public void doesNotRequestSync_whenInitialStateIsNotClear() throws Exception {
    when(stateManager.getCurrentMode()).thenReturn(ServerMode.REPLICA_START);
    for (ServerMode initial : ServerMode.values()) {
      if (initial == ServerMode.START) {
        continue;
      }
      GroupEventsListener listener = register(initial);
      assertThrows("initial state " + initial, ZapDirtyDbServerNodeException.class,
          () -> listener.nodeJoined(relayNode));
    }

    verify(stateManager, never()).moveToPassiveSyncing(any());
    verify(groupManager, never()).sendTo(any(NodeID.class), any(AbstractGroupMessage.class));
  }

  @Test
  public void ignoresNodeThatIsNotDuplicationTarget() throws Exception {
    when(stateManager.getCurrentMode()).thenReturn(ServerMode.REPLICA_START);
    new DuplicationTransactionHandler(stateManager, n -> false, groupManager, ServerMode.ACTIVE);

    capturedListener.get().nodeJoined(relayNode);

    verify(stateManager, never()).moveToPassiveSyncing(any());
    verify(groupManager, never()).sendTo(any(NodeID.class), any(AbstractGroupMessage.class));
  }

  private GroupEventsListener register(ServerMode initial) {
    capturedListener.set(null);
    new DuplicationTransactionHandler(stateManager, n -> true, groupManager, initial);
    return capturedListener.get();
  }
}
