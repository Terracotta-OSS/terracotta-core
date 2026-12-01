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

import com.tc.classloader.ServiceLocator;
import com.tc.config.ServerConfigurationManager;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.terracotta.entity.PlatformConfiguration;
import org.terracotta.entity.ServiceProvider;
import org.terracotta.server.Server;
import org.terracotta.server.ServerEnv;

import java.util.Collections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;


public class TerracottaServiceProviderRegistryImplTest {

  private TerracottaServiceProviderRegistryImpl registry;
  private ServerConfigurationManager configuration;
  private PlatformConfiguration platformConfiguration;

  @Before
  public void setUp() throws Exception {
    ServerEnv.setDefaultServer(mock(Server.class));
    registry = new TerracottaServiceProviderRegistryImpl(mock(ServiceLocator.class));
    configuration = mock(ServerConfigurationManager.class);
    platformConfiguration = mock(PlatformConfiguration.class);
  }

  @Test
  public void testServiceRemovedIfInitializationFails() throws Exception {
    ServiceProvider failing = mock(ServiceProvider.class);
    ServiceProvider healthy = mock(ServiceProvider.class);
    when(failing.getProvidedServiceTypes()).thenReturn(Collections.singleton(FailingService.class));
    when(healthy.getProvidedServiceTypes()).thenReturn(Collections.singleton(HealthyService.class));
    when(failing.initialize(nullable(org.terracotta.entity.ServiceProviderConfiguration.class), any(PlatformConfiguration.class))).thenReturn(false);
    when(healthy.initialize(nullable(org.terracotta.entity.ServiceProviderConfiguration.class), any(PlatformConfiguration.class))).thenReturn(true);

    registry.registerExternal(failing);
    registry.registerExternal(healthy);
    Assert.assertTrue(registry.hasUserProvidedServiceProvider(FailingService.class));

    registry.initialize(platformConfiguration, configuration);

    verify(failing).initialize(nullable(org.terracotta.entity.ServiceProviderConfiguration.class), any(PlatformConfiguration.class));
    verify(healthy).initialize(nullable(org.terracotta.entity.ServiceProviderConfiguration.class), any(PlatformConfiguration.class));
    Assert.assertFalse(registry.hasUserProvidedServiceProvider(FailingService.class));
    Assert.assertTrue(registry.hasUserProvidedServiceProvider(HealthyService.class));
  }

  interface FailingService {
  }

  interface HealthyService {
  }
}
