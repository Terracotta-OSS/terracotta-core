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
package com.tc.services;

import com.tc.objectserver.api.ManagedEntity;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.Logger;
import org.terracotta.entity.BasicServiceConfiguration;
import org.terracotta.entity.ServiceConfiguration;
import org.terracotta.monitoring.IMonitoringProducer;
import org.terracotta.monitoring.IStripeMonitoring;
import org.terracotta.monitoring.PlatformServer;
import org.terracotta.server.Server;
import org.terracotta.server.ServerEnv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link IStripeMonitoring} gained {@code replayNode} and {@code requiresLocalDeliveryOnPassive} as default methods.
 * An implementation written before those methods existed only implements the original six methods.  These tests use
 * such an implementation to confirm that the server keeps behaving the way it did for that implementation:
 * <ul>
 * <li>nothing is delivered while the server is passive</li>
 * <li>everything is delivered, with the same return values, while the server is active</li>
 * <li>on promotion the nodes cached while passive are replayed with {@code addNode}</li>
 * <li>{@code serverDidBecomeActive} is only seen once and only by the platform consumer</li>
 * </ul>
 */
public class IStripeMonitoringLegacyBehaviorTest {

  private static final long PLATFORM_CONSUMER = 0;
  private static final long ENTITY_CONSUMER = 1;

  private final List<String> events = new ArrayList<>();
  private PlatformServer local;
  private LegacyStripeMonitoring platformMonitoring;
  private LegacyStripeMonitoring entityMonitoring;
  private LocalMonitoringProducer producer;

  @Before
  public void setUp() throws Exception {
    ServerEnv.setDefaultServer(mock(Server.class));
    local = mock(PlatformServer.class);
    platformMonitoring = new LegacyStripeMonitoring("platform");
    entityMonitoring = new LegacyStripeMonitoring("entity");

    TerracottaServiceProviderRegistry registry = mock(TerracottaServiceProviderRegistry.class);
    InternalServiceRegistry platformRegistry = registryFor(platformMonitoring);
    InternalServiceRegistry entityRegistry = registryFor(entityMonitoring);
    when(registry.subRegistry(PLATFORM_CONSUMER)).thenReturn(platformRegistry);
    when(registry.subRegistry(ENTITY_CONSUMER)).thenReturn(entityRegistry);
    producer = new LocalMonitoringProducer(getClass().getClassLoader(), registry, local, null);
    producer.start();
  }

  @After
  public void tearDown() {
    producer.close();
  }

  // ----- the interface itself -----

  @Test
  public void testDefaultMethodsDoNotChangeLegacyImplementation() {
    assertFalse("legacy implementations do not want delivery on a passive", platformMonitoring.requiresLocalDeliveryOnPassive());

    String[] parents = {"a", "b"};
    platformMonitoring.replayNode(local, parents, "name", "value");

    assertEquals("replay must be an add for a legacy implementation", List.of("platform:add:local:[a, b]:name=value"), events);
  }

  // ----- IStripeMonitoringWrapper -----

  @Test
  public void testActiveWrapperDeliversEverythingToLegacyImplementation() {
    IStripeMonitoringWrapper wrapper = wrapper(false);

    wrapper.addNode(local, new String[] {"a"}, "n", "v");
    wrapper.removeNode(local, new String[] {"a"}, "n");
    wrapper.pushBestEffortsData(local, "stat", "1");

    assertEquals(List.of("platform:add:local:[a]:n=v", "platform:remove:local:[a]:n", "platform:push:local:stat=1"), events);
  }

  @Test
  public void testActiveWrapperReportsAcceptanceByLegacyImplementation() {
    IStripeMonitoringWrapper wrapper = wrapper(false);

    assertTrue(wrapper.addNode(local, new String[] {"a"}, "n", "v"));
    assertTrue(wrapper.removeNode(local, new String[] {"a"}, "n"));
  }

  @Test
  public void testActiveWrapperReportsRejectionByLegacyImplementation() {
    platformMonitoring.acceptNodes = false;
    IStripeMonitoringWrapper wrapper = wrapper(false);

    assertFalse(wrapper.addNode(local, new String[] {"a"}, "n", "v"));
    assertFalse(wrapper.removeNode(local, new String[] {"a"}, "n"));
    assertEquals(2, events.size());
  }

  @Test
  public void testPassiveWrapperDeliversNothingToLegacyImplementation() {
    IStripeMonitoringWrapper wrapper = wrapper(true);

    wrapper.addNode(local, new String[] {"a"}, "n", "v");
    wrapper.removeNode(local, new String[] {"a"}, "n");
    wrapper.pushBestEffortsData(local, "stat", "1");

    assertEquals(Collections.emptyList(), events);
    assertFalse(wrapper.requiresLocalDeliveryOnPassive());
  }

  @Test
  public void testWrapperDeliversToLegacyImplementationOnceActive() {
    AtomicBoolean passive = new AtomicBoolean(true);
    IStripeMonitoringWrapper wrapper = new IStripeMonitoringWrapper(passive::get, Collections.singletonList(platformMonitoring), mock(Logger.class));
    wrapper.addNode(local, new String[0], "before", "v");

    wrapper.serverDidBecomeActive(local);
    passive.set(false);
    wrapper.addNode(local, new String[0], "after", "v");

    assertEquals(List.of("platform:active", "platform:add:local:[]:after=v"), events);
  }

  @Test
  public void testWrapperReplayIsAnAddForLegacyImplementation() {
    wrapper(false).replayNode(local, new String[] {"a"}, "n", "v");

    assertEquals(List.of("platform:add:local:[a]:n=v"), events);
  }

  // ----- LocalMonitoringProducer as a passive -----

  @Test
  public void testPassiveDoesNotDeliverToLegacyImplementation() {
    IMonitoringProducer service = service(ENTITY_CONSUMER);

    service.addNode(new String[0], "n", "v");
    service.addNode(new String[] {"n"}, "child", "v");
    service.removeNode(new String[] {"n"}, "child");
    service.pushBestEffortsData("stat", "1");

    assertEquals(Collections.emptyList(), events);
  }

  @Test
  public void testPassiveReportsNodesAsStored() {
    IMonitoringProducer service = service(ENTITY_CONSUMER);

    assertTrue("cached on the passive", service.addNode(new String[0], "n", "v"));
    assertTrue("cached on the passive", service.addNode(new String[] {"n"}, "child", "v"));
  }

  // ----- LocalMonitoringProducer after promotion to active -----

  @Test
  public void testPromotionReplaysCachedNodesToLegacyImplementationAsAdds() {
    IMonitoringProducer service = service(ENTITY_CONSUMER);
    service.addNode(new String[0], "root", "r");
    service.addNode(new String[] {"root"}, "child", "c");

    producer.serverIsActive();

    assertEquals(List.of("platform:active", "entity:add:local:[]:root=r", "entity:add:local:[root]:child=c"), events);
  }

  @Test
  public void testPromotionFlushesBestEffortsWithoutTellingEntityConsumerTheServerIsActive() {
    IMonitoringProducer service = service(ENTITY_CONSUMER);
    service.pushBestEffortsData("stat", "1");
    service.pushBestEffortsData("stat", "2");

    producer.serverIsActive();

    // only the latest value is kept and serverDidBecomeActive is only ever called for the platform consumer
    assertEquals(List.of("platform:active", "entity:active", "entity:push:local:stat=2"), events);
  }

  @Test
  public void testServiceObtainedAfterPromotionPassesThroughToLegacyImplementation() {
    producer.serverIsActive();
    events.clear();
    IMonitoringProducer service = service(ENTITY_CONSUMER);

    service.addNode(new String[0], "n", "v");
    service.removeNode(new String[0], "n");
    service.pushBestEffortsData("stat", "1");

    assertEquals(List.of("entity:add:local:[]:n=v", "entity:remove:local:[]:n", "entity:push:local:stat=1"), events);
  }

  @Test
  public void testActiveReportsAcceptanceByLegacyImplementationToTheProducer() {
    producer.serverIsActive();
    IMonitoringProducer service = service(ENTITY_CONSUMER);

    assertTrue(service.addNode(new String[0], "n", "v"));
    assertTrue(service.removeNode(new String[0], "n"));
  }

  @Test
  public void testServiceObtainedWhilePassiveReportsAcceptanceAfterPromotion() {
    IMonitoringProducer service = service(ENTITY_CONSUMER);
    producer.serverIsActive();

    assertTrue(service.addNode(new String[0], "n", "v"));
    assertTrue(service.removeNode(new String[0], "n"));
  }

  @Test
  public void testActiveReportsRejectionByLegacyImplementationToTheProducer() {
    producer.serverIsActive();
    IMonitoringProducer service = service(ENTITY_CONSUMER);
    entityMonitoring.acceptNodes = false;

    assertFalse(service.addNode(new String[0], "n", "v"));
    assertFalse(service.removeNode(new String[0], "n"));
  }

  // ----- helpers -----

  private IStripeMonitoringWrapper wrapper(boolean passive) {
    return new IStripeMonitoringWrapper(() -> passive, Collections.singletonList(platformMonitoring), mock(Logger.class));
  }

  private IMonitoringProducer service(long consumerID) {
    ServiceConfiguration<IMonitoringProducer> config = new BasicServiceConfiguration<>(IMonitoringProducer.class);
    IMonitoringProducer service = producer.getService(consumerID, mock(ManagedEntity.class), config);
    assertNotNull(service);
    return service;
  }

  @SuppressWarnings("unchecked")
  private static InternalServiceRegistry registryFor(IStripeMonitoring monitoring) throws Exception {
    InternalServiceRegistry registry = mock(InternalServiceRegistry.class);
    when(registry.getServices(any(ServiceConfiguration.class))).thenReturn(Collections.singletonList(monitoring));
    return registry;
  }

  /**
   * Written against the original interface:  implements the six original methods and nothing else so
   * {@code replayNode} and {@code requiresLocalDeliveryOnPassive} are the defaults.
   */
  private class LegacyStripeMonitoring implements IStripeMonitoring {
    private final String name;
    boolean acceptNodes = true;

    LegacyStripeMonitoring(String name) {
      this.name = name;
    }

    private String who(PlatformServer sender) {
      return sender == local ? "local" : "other";
    }

    @Override
    public void serverDidBecomeActive(PlatformServer self) {
      events.add(name + ":active");
    }

    @Override
    public void serverDidJoinStripe(PlatformServer server) {
      events.add(name + ":join");
    }

    @Override
    public void serverDidLeaveStripe(PlatformServer server) {
      events.add(name + ":leave");
    }

    @Override
    public boolean addNode(PlatformServer sender, String[] parents, String nodeName, Serializable value) {
      events.add(name + ":add:" + who(sender) + ":" + Arrays.toString(parents) + ":" + nodeName + "=" + value);
      return acceptNodes;
    }

    @Override
    public boolean removeNode(PlatformServer sender, String[] parents, String nodeName) {
      events.add(name + ":remove:" + who(sender) + ":" + Arrays.toString(parents) + ":" + nodeName);
      return acceptNodes;
    }

    @Override
    public void pushBestEffortsData(PlatformServer sender, String dataName, Serializable data) {
      events.add(name + ":push:" + who(sender) + ":" + dataName + "=" + data);
    }
  }
}
