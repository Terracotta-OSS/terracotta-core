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
package com.tc.net.utils;

import java.util.Map;
import java.util.Properties;

import com.tc.net.core.event.TCConnectionErrorEvent;
import com.tc.net.core.event.TCConnectionEvent;
import com.tc.net.core.event.TCConnectionEventListener;
import com.tc.objectserver.core.impl.GuardianContext;
import com.tc.objectserver.core.impl.ManagementTopologyEventCollector;
import com.tc.spi.Guardian;

/**
 *
 */
public class ConnectionLogger implements TCConnectionEventListener {

  private final ManagementTopologyEventCollector collector;

  public ConnectionLogger(ManagementTopologyEventCollector collector) {
    this.collector = collector;
  }

  @Override
  public void connectEvent(TCConnectionEvent event) {
    GuardianContext.validate(Guardian.Op.SECURITY_OP, "connection open event", connectionProperties(event));
    this.collector.connectionOpened(event.getSource(), connectionProperties(event));
  }

  @Override
  public void closeEvent(TCConnectionEvent event) {
    GuardianContext.validate(Guardian.Op.SECURITY_OP, "connection close event", connectionProperties(event));
    this.collector.connectionClosed(event.getSource(), connectionProperties(event));
  }

  @Override
  public void errorEvent(TCConnectionErrorEvent errorEvent) {
    Properties props = connectionProperties(errorEvent);
    props.setProperty("error", String.valueOf(errorEvent.getException().getMessage()));
    props.setProperty("messageContext", String.valueOf(errorEvent.getMessageContext()));
    GuardianContext.validate(Guardian.Op.SECURITY_OP, "connection error event", props);

    props = connectionProperties(errorEvent);
    props.setProperty("error", String.valueOf(errorEvent.getException().getMessage()));
    props.setProperty("messageContext", String.valueOf(errorEvent.getMessageContext()));
    this.collector.connectionClosed(errorEvent.getSource(), props);
  }

  @Override
  public void endOfFileEvent(TCConnectionEvent event) {
    GuardianContext.validate(Guardian.Op.SECURITY_OP, "connection eof event", connectionProperties(event));
    this.collector.connectionClosed(event.getSource(), connectionProperties(event));
  }

  private Properties connectionProperties(TCConnectionEvent event) {
    Map<String, ?> state = event.getSource().getState();
    Properties props = new Properties();
    for (String key : state.keySet()) {
      props.setProperty(key, String.valueOf(state.get(key)));
    }
    return props;
  }
}
