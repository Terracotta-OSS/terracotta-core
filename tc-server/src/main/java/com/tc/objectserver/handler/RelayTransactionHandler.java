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
package com.tc.objectserver.handler;

import com.tc.async.api.AbstractEventHandler;
import com.tc.async.api.ConfigurationContext;
import com.tc.async.api.EventHandler;
import com.tc.async.api.EventHandlerException;
import com.tc.async.api.Stage;
import com.tc.exception.ServerException;
import com.tc.l2.dup.RelayMessage;
import com.tc.objectserver.entity.MessagePayload;
import com.tc.l2.msg.ReplicationMessage;
import com.tc.l2.msg.ReplicationResultCode;
import com.tc.l2.msg.SyncReplicationActivity;
import com.tc.l2.state.ServerMode;
import com.tc.l2.state.StateManager;
import com.tc.logging.TCLogging;
import com.tc.net.NodeID;
import com.tc.net.ServerID;
import com.tc.net.groups.AbstractGroupMessage;
import com.tc.net.groups.GroupEventsListener;
import com.tc.net.groups.GroupException;
import com.tc.net.groups.GroupManager;
import com.tc.objectserver.core.api.ServerConfigurationContext;
import com.tc.util.Assert;
import com.tc.util.SimpleRingBuffer;
import com.tc.util.concurrent.ThreadUtil;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class RelayTransactionHandler {
  private static final Logger PLOGGER = LoggerFactory.getLogger(MessagePayload.class);
  private static final Logger LOGGER = LoggerFactory.getLogger(RelayTransactionHandler.class);

  private final GroupManager<AbstractGroupMessage> groupManager;
  private final GroupEventsListener listener;
  private final PassiveAckSender ackSender;
  private final Stage<Runnable> relaySender;
  private StateManager stateMgr;
  private ServerID endTarget = ServerID.NULL_ID;
  private ServerID activeID = ServerID.NULL_ID;
  private long generationOffset = 1L;
  private volatile GroupMessageBatchContext<RelayMessage, ReplicationMessage> forward;

  private final SimpleRingBuffer<ReplicationMessage> history = new SimpleRingBuffer<>(5000);

  public RelayTransactionHandler(Stage<Runnable> sendToActive, GroupManager<AbstractGroupMessage> groupManager) {
    this.groupManager = groupManager;
    this.ackSender = new PassiveAckSender(groupManager, m->true, sendToActive.getSink());
    this.relaySender = sendToActive;
    this.listener = new GroupEventsListener() {
      @Override
      public void nodeJoined(NodeID nodeID) {

      }

      @Override
      public void nodeLeft(NodeID nodeID) {
        if (nodeID.equals(endTarget)) {
          clearForward();
        } else if (nodeID.equals(activeID)) {
          clearHistory();
        }
      }
    };
    this.groupManager.registerForGroupEvents(this.listener);
  }

  private static RelayMessage createRelayMessage(ReplicationMessage first) {
    RelayMessage msg = RelayMessage.createRelayBatch();
    msg.addToBatch(first);
    return msg;
  }

  private final EventHandler<ReplicationMessage> eventHorizon = new AbstractEventHandler<ReplicationMessage>() {
    @Override
    public void handleEvent(ReplicationMessage message) throws EventHandlerException {
      try {
        processMessage(message);
      } catch (Throwable t) {
        // We don't expect to see an exception executing a replicated message.
        // TODO:  Find a better way to handle this error.
        throw Assert.failure("Unexpected exception executing replicated message", t);
      }
    }

    @Override
    protected void initialize(ConfigurationContext context) {
      ServerConfigurationContext scxt = (ServerConfigurationContext)context;
      stateMgr = scxt.getL2Coordinator().getStateManager();
    }

    @Override
    public void destroy() {
      groupManager.unregisterForGroupEvents(listener);
    }
  };

  public boolean resumeRelayConsumer(ServerID node, long lastSeen) {
    NodeID active = stateMgr.getActiveNodeID();
    TCLogging.getConsoleLogger().info("remote node connected for resumption of duplication {}", node);
    if (stateMgr.getCurrentMode() == ServerMode.RELAY_CONNECTED && !active.isNull() && endTarget.equals(node)) {
      return replayHistory(new GroupMessageBatchContext<>(RelayTransactionHandler::createRelayMessage, groupManager, node, Integer.MAX_VALUE, 1, n->sendToRelayTarget(getBatch())), lastSeen);
    } else {
      return false;
    }
  }

  public boolean registerRelayConsumer(ServerID node) {
    NodeID active = stateMgr.getActiveNodeID();
    int tries = 0;
    //  wait a little to see if an active is elected and set
    while (stateMgr.getCurrentMode() == ServerMode.RELAY && active.isNull()) {
      if (!stateMgr.waitForElectionToComplete()) {
        ThreadUtil.reallySleep(1_000);
      }
      active = stateMgr.getActiveNodeID();
      if (tries++ > 5) break;
    }

    active = stateMgr.getActiveNodeID();
    TCLogging.getConsoleLogger().info("remote node connected for duplication {} active is: {} current state is: {}", node, active, stateMgr.getCurrentMode());
    if (stateMgr.getCurrentMode() == ServerMode.RELAY && !active.isNull() && endTarget.isNull()) {
      boolean replayed = replayHistory(new GroupMessageBatchContext<>(RelayTransactionHandler::createRelayMessage, groupManager, node, Integer.MAX_VALUE, 1, n->sendToRelayTarget(getBatch())), 0L);
      Assert.assertFalse(replayed);
      ackSender.requestPassiveSync(active);
      endTarget = node;
      // starting fresh
      stateMgr.moveToRelayConnectedMode();
      return true;
    } else {
      return false;
    }
  }

  public EventHandler<ReplicationMessage> getEventHandler() {
    return eventHorizon;
  }

  private void processMessage(ReplicationMessage rep) throws ServerException {
    if (PLOGGER.isDebugEnabled()) {
      PLOGGER.debug("RECEIVED:" + rep.getDebugId());
    }
    if (LOGGER.isDebugEnabled()) {
      LOGGER.debug("BATCH:" + rep.getSequenceID());
    }
    ServerID activeSender = rep.messageFrom();
    for (SyncReplicationActivity activity : rep.getActivities()) {
      ackSender.acknowledge(activeSender, activity, ReplicationResultCode.NONE);
    }
    addToHistory(rep);

    GroupMessageBatchContext<RelayMessage, ReplicationMessage> batch = getBatch();
    if (batch != null) {
      if (batch.batchMessage(rep)) {
        sendToRelayTarget(batch);
      }
    }
  }

  private synchronized void addToHistory(ReplicationMessage msg) {
    history.put(msg);
    msg.setSequenceID(generationOffset + msg.getSequenceID());
  }

  private synchronized boolean replayHistory(GroupMessageBatchContext<RelayMessage, ReplicationMessage> batcher, long lastSeen) {
    boolean valid = history.stream().filter(m->m.getSequenceID() == lastSeen).findFirst().isPresent();
    if (lastSeen == 0) {
      Assert.assertTrue(history.isEmpty());
    }
    if (valid) {
      history.stream().filter(m->m.getSequenceID() > lastSeen).forEach(batcher::batchMessage);
      sendToRelayTarget(batcher);
    }
    this.forward = batcher;
    this.activeID = (ServerID)stateMgr.getActiveNodeID();
    return valid;
  }

  private synchronized void clearHistory() {
    this.activeID = null;
    generationOffset = this.history.stream().mapToLong(ReplicationMessage::getSequenceID).max().orElse(1L);
    this.history.clear();
  }

  private synchronized void clearForward() {
    this.forward = null;
  }

  private synchronized GroupMessageBatchContext<RelayMessage, ReplicationMessage> getBatch() {
    return this.forward;
  }

  private void sendToRelayTarget(GroupMessageBatchContext<RelayMessage, ReplicationMessage> batch) {
    // If we created this message, enqueue the decision to flush it (the other case where we may flush is network
    //  available).
    this.relaySender.getSink().addToSink(() -> {
      try {
        if (batch != null) {
          batch.flushBatch();
        }
      } catch (GroupException group) {
        LOGGER.info("error sending relay message", group);
        clearForward();
      }
    });
  }
}
