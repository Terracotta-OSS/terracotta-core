/*
 * Copyright Terracotta, Inc.
 * Copyright IBM Corp. 2026
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.tc.services;

import com.tc.objectserver.api.ManagedEntity;
import java.util.Collections;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.terracotta.entity.BasicServiceConfiguration;
import org.terracotta.entity.ServiceConfiguration;
import org.terracotta.monitoring.IMonitoringProducer;
import org.terracotta.monitoring.IStripeMonitoring;
import org.terracotta.monitoring.PlatformServer;
import org.terracotta.server.Server;
import org.terracotta.server.ServerEnv;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies the passive handling of {@link LocalMonitoringProducer}:
 * <ul>
 * <li>a service obtained while passive must start delivering to the underlying {@link IStripeMonitoring}
 * once the server is promoted to active</li>
 * <li>a node that was cached on a passive and forwarded to the active must still be delivered to an underlying
 * {@link IStripeMonitoring} that requires local delivery on passive</li>
 * </ul>
 */
public class LocalMonitoringProducerPassiveTest {

  private static final long CONSUMER = 1;

  private PlatformServer local;
  private IStripeMonitoring collector;
  private LocalMonitoringProducer producer;

  @Before
  @SuppressWarnings("unchecked")
  public void setUp() throws Exception {
    ServerEnv.setDefaultServer(mock(Server.class));
    local = mock(PlatformServer.class);
    collector = mock(IStripeMonitoring.class);
    when(collector.addNode(any(), any(), any(), any())).thenReturn(true);
    when(collector.removeNode(any(), any(), any())).thenReturn(true);

    InternalServiceRegistry internal = mock(InternalServiceRegistry.class);
    when(internal.getServices(any(ServiceConfiguration.class))).thenReturn(Collections.singletonList(collector));
    TerracottaServiceProviderRegistry registry = mock(TerracottaServiceProviderRegistry.class);
    when(registry.subRegistry(anyLong())).thenReturn(internal);
    producer = new LocalMonitoringProducer(getClass().getClassLoader(), registry, local, null);
    producer.start();
  }

  @After
  public void tearDown() {
    producer.close();
  }

  @Test
  public void testPassiveDoesNotDeliverToCollector() {
    IMonitoringProducer service = service();

    service.addNode(new String[0], "n", "v");
    service.removeNode(new String[0], "n");
    service.pushBestEffortsData("stat", "1");

    verify(collector, never()).addNode(any(), any(), any(), any());
    verify(collector, never()).removeNode(any(), any(), any());
    verify(collector, never()).pushBestEffortsData(any(), any(), any());
  }

  @Test
  public void testServiceObtainedWhilePassiveDeliversAfterPromotion() {
    IMonitoringProducer service = service();
    producer.serverIsActive();

    assertTrue(service.addNode(new String[0], "n", "v"));
    assertTrue(service.removeNode(new String[0], "n"));
    service.pushBestEffortsData("stat", "1");

    verify(collector).addNode(eq(local), any(), eq("n"), eq("v"));
    verify(collector).removeNode(eq(local), any(), eq("n"));
    verify(collector).pushBestEffortsData(eq(local), eq("stat"), eq("1"));
  }

  @Test
  public void testServiceObtainedWhilePassiveReportsRejectionAfterPromotion() {
    when(collector.addNode(any(), any(), any(), any())).thenReturn(false);
    when(collector.removeNode(any(), any(), any())).thenReturn(false);
    IMonitoringProducer service = service();
    producer.serverIsActive();

    assertFalse(service.addNode(new String[0], "n", "v"));
    assertFalse(service.removeNode(new String[0], "n"));
  }

  @Test
  public void testPassiveForwardingToActiveStillDeliversWhenLocalDeliveryRequired() {
    when(collector.requiresLocalDeliveryOnPassive()).thenReturn(Boolean.TRUE);
    LocalMonitoringProducer.ActivePipeWrapper active = mock(LocalMonitoringProducer.ActivePipeWrapper.class);
    IMonitoringProducer service = service();
    producer.sendToNewActive(active);

    service.addNode(new String[0], "n", "v");
    service.removeNode(new String[0], "n");

    verify(active).addNode(eq(CONSUMER), any(), eq("n"), eq("v"));
    verify(active).removeNode(eq(CONSUMER), any(), eq("n"));
    // forwarding to the active must not short circuit the local delivery
    verify(collector).addNode(eq(local), any(), eq("n"), eq("v"));
    verify(collector).removeNode(eq(local), any(), eq("n"));
  }

  @Test
  public void testPassiveForwardingToActiveDoesNotDeliverLocallyByDefault() {
    LocalMonitoringProducer.ActivePipeWrapper active = mock(LocalMonitoringProducer.ActivePipeWrapper.class);
    IMonitoringProducer service = service();
    producer.sendToNewActive(active);

    service.addNode(new String[0], "n", "v");
    service.removeNode(new String[0], "n");

    verify(active).addNode(eq(CONSUMER), any(), eq("n"), eq("v"));
    verify(active).removeNode(eq(CONSUMER), any(), eq("n"));
    verify(collector, never()).addNode(any(), any(), any(), any());
    verify(collector, never()).removeNode(any(), any(), any());
  }

  @Test
  public void testPassiveForwardingToActiveReportsStoredEvenIfCollectorRejects() {
    when(collector.requiresLocalDeliveryOnPassive()).thenReturn(Boolean.TRUE);
    when(collector.addNode(any(), any(), any(), any())).thenReturn(false);
    when(collector.removeNode(any(), any(), any())).thenReturn(false);
    producer.sendToNewActive(mock(LocalMonitoringProducer.ActivePipeWrapper.class));
    IMonitoringProducer service = service();

    assertTrue("stored in the cache", service.addNode(new String[0], "n", "v"));
    assertTrue("removed from the cache", service.removeNode(new String[0], "n"));
  }

  private IMonitoringProducer service() {
    ServiceConfiguration<IMonitoringProducer> config = new BasicServiceConfiguration<>(IMonitoringProducer.class);
    IMonitoringProducer service = producer.getService(CONSUMER, mock(ManagedEntity.class), config);
    assertNotNull(service);
    return service;
  }
}
