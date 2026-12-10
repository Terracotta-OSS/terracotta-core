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
import com.tc.exception.ZapDirtyDbServerNodeException;
import com.tc.l2.dup.RelayMessage;
import com.tc.objectserver.entity.MessagePayload;
import com.tc.l2.msg.ReplicationMessage;
import com.tc.l2.msg.ReplicationResultCode;
import com.tc.l2.msg.SyncReplicationActivity;
import com.tc.l2.msg.SyncReplicationActivity.ActivityID;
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
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class DuplicationTransactionHandler {
  private static final Logger PLOGGER = LoggerFactory.getLogger(MessagePayload.class);
  private static final Logger LOGGER = LoggerFactory.getLogger(DuplicationTransactionHandler.class);


  private final GroupManager<AbstractGroupMessage> groupManager;
  private final GroupEventsListener listener;
  private volatile long currentSequence = 0L;
  private final Map<ActivityID, CompletableFuture<ReplicationResultCode>> waitFors = new ConcurrentHashMap<>();

  public DuplicationTransactionHandler(StateManager stateMgr, Predicate<NodeID> duplicator, GroupManager<AbstractGroupMessage> groupManager, ServerMode initialState) {
    this.groupManager = groupManager;
    this.listener = new GroupEventsListener() {
      @Override
      public void nodeJoined(NodeID nodeID) {
        try {
          if (duplicator.test(nodeID)) {
            switch (stateMgr.getCurrentMode()) {
              case REPLICA_START:
                /**
                 * only request sync over zero persistent state.  If there is state associated
                 * with the initial state, zap yourself, clear the dirty db and then request sync
                 */
                if (initialState != ServerMode.START) {
                  throw new ZapDirtyDbServerNodeException("initial state is not valid for duplication " + stateMgr.getCurrentMode());
                } else {
                  TCLogging.getConsoleLogger().info("requesting duplication sync");
                  stateMgr.moveToPassiveSyncing(nodeID);
                  groupManager.sendTo(nodeID, RelayMessage.createStartSync());
                }
                break;
              case REPLICA:
                TCLogging.getConsoleLogger().info("requesting duplication resume from: {}", currentSequence);
                groupManager.sendTo(nodeID, RelayMessage.createResumeMessage(currentSequence));
                break;
              default:
                throw new ZapDirtyDbServerNodeException("invalid state for duplication " + stateMgr.getCurrentMode());
            }
          }
        } catch (GroupException ge) {

        }
      }

      @Override
      public void nodeLeft(NodeID nodeID) {
          TCLogging.getConsoleLogger().info("replica connection is down: {}", nodeID);
      }
    };
    this.groupManager.registerForGroupEvents(listener);
  }

  private final EventHandler<RelayMessage> eventHandler = new AbstractEventHandler<RelayMessage>() {
   private Stage<ReplicationMessage> sendToNext;

   @Override
    public void handleEvent(RelayMessage message) throws EventHandlerException {
     switch (message.getType()) {
       case RelayMessage.RELAY_INVALID:
         throw new ZapDirtyDbServerNodeException("duplicate server is no longer in sync with relay");
       case RelayMessage.RELAY_SUCCESS:
         TCLogging.getConsoleLogger().info("relay resume is successful");
         break;
       default:
         try {
           processMessage(sendToNext, message);
         } catch (Throwable t) {
           // We don't expect to see an exception executing a replicated message.
           // TODO:  Find a better way to handle this error.
           throw Assert.failure("Unexpected exception executing replicated message", t);
         }break;
     }
    }

    @Override
    protected void initialize(ConfigurationContext context) {
      super.initialize(context);
      sendToNext = context.getStage(ServerConfigurationContext.PASSIVE_REPLICATION_STAGE, ReplicationMessage.class);
    }

    @Override
    public void destroy() {
      super.destroy();
      groupManager.unregisterForGroupEvents(listener);
    }


  };

  public EventHandler<RelayMessage> getEventHandler() {
    return eventHandler;
  }

  private void processMessage(Stage<ReplicationMessage> sendToNext, RelayMessage rep) throws ServerException {
    if (rep.getType() == RelayMessage.RELAY_BATCH) {
      for (ReplicationMessage msg : rep.getMessages()) {
        for (SyncReplicationActivity a : msg.getActivities()) {
          if (a.getActivityType() == SyncReplicationActivity.ActivityType.SYNC_ENTITY_BEGIN) {
            waitFors.put(a.getActivityID(), new CompletableFuture<>());
          }
        }
        if (currentSequence+1 != msg.getSequenceID()) {
          throw new ZapDirtyDbServerNodeException("sequence mismatch occured current: " + currentSequence + " incoming: " + msg.getSequenceID());
        } else {
          currentSequence += 1;
        }
        sendToNext.getSink().addToSink(msg);

        for (ActivityID a : waitFors.keySet()) {
          try {
            if (waitFors.get(a).get() == ReplicationResultCode.FAIL) {
              throw new ZapDirtyDbServerNodeException("create entity failed");
            }
          } catch (ExecutionException | InterruptedException ee) {
            throw new ZapDirtyDbServerNodeException("create entity failed", ee);
          }
        }
        waitFors.clear();
      }
    } else {
      throw new UnsupportedOperationException("relay message:" + rep);
    }
  }

  public void acknowledge(ServerID activeSender, SyncReplicationActivity activity, ReplicationResultCode code) {
    CompletableFuture<ReplicationResultCode> result = waitFors.get(activity.getActivityID());
    if (result != null) {
      result.complete(code);
    } else if (code == ReplicationResultCode.FAIL) {
      throw new ZapDirtyDbServerNodeException("replication action failed. type:" + activity.getActivityType());
    }
  }

  public void ackReceived(ServerID activeSender, SyncReplicationActivity activity, Future<Void> future) {

  }
}
