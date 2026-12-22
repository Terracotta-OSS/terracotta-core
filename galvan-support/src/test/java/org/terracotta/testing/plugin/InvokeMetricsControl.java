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
package org.terracotta.testing.plugin;

import com.tc.classloader.BuiltinService;
import java.util.Collection;
import java.util.Collections;
import java.util.OptionalLong;
import javax.management.NotCompliantMBeanException;
import javax.management.StandardMBean;
import org.terracotta.entity.PlatformConfiguration;
import org.terracotta.entity.ServiceConfiguration;
import org.terracotta.entity.ServiceProvider;
import org.terracotta.entity.ServiceProviderCleanupException;
import org.terracotta.entity.ServiceProviderConfiguration;
import org.terracotta.monitoring.EntityInvokeMetrics;
import org.terracotta.server.Server;
import org.terracotta.server.ServerEnv;

/**
 * Exposes the {@link EntityInvokeMetrics} of a server through the diagnostic port so that tests running
 * outside of the server can query them.  The MBean is registered with the name {@code EntityInvokeMetrics}.
 */
@BuiltinService
public class InvokeMetricsControl implements ServiceProvider {

  public static final String MBEAN_NAME = "EntityInvokeMetrics";

  @Override
  public boolean initialize(ServiceProviderConfiguration spc, PlatformConfiguration pc) {
    try {
      ServerEnv.getServer().getManagement().registerMBean(MBEAN_NAME, new InvokeMetricsController(ServerEnv.getServer()));
      return true;
    } catch (NotCompliantMBeanException | RuntimeException e) {
      return false;
    }
  }

  @Override
  public <T> T getService(long l, ServiceConfiguration<T> sc) {
    return null;
  }

  @Override
  public Collection<Class<?>> getProvidedServiceTypes() {
    return Collections.emptySet();
  }

  @Override
  public void prepareForSynchronization() throws ServiceProviderCleanupException {

  }

  public static class InvokeMetricsController extends StandardMBean implements InvokeMetricsControlInterface {
    private final Server server;

    public InvokeMetricsController(Server server) throws NotCompliantMBeanException {
      super(InvokeMetricsControlInterface.class, false);
      this.server = server;
    }

    // the metrics are cached for a period of time so ask the server for a new instance on every call
    private EntityInvokeMetrics metrics() {
      return server.queryClusterState(EntityInvokeMetrics.class);
    }

    @Override
    public long getInvokeCount() {
      return metrics().getInvokeCount();
    }

    @Override
    public long invokeCountForType(String type) {
      return metrics().getInvokeCountForType(type).orElse(MISSING);
    }

    @Override
    public long invokeCountForId(String type, String name) {
      OptionalLong count = metrics().getInvokeCountForId(type, name);
      return count.orElse(MISSING);
    }
  }

  public static final long MISSING = -1L;

  /**
   * Operations are not named {@code getXXX} because the diagnostic layer treats those as attribute reads and
   * drops any arguments.
   */
  public interface InvokeMetricsControlInterface {
    long getInvokeCount();

    /**
     * @return the invoke count of the type or {@link InvokeMetricsControl#MISSING} if the type is unknown
     */
    long invokeCountForType(String type);

    /**
     * @return the invoke count of the entity or {@link InvokeMetricsControl#MISSING} if the entity is unknown
     */
    long invokeCountForId(String type, String name);
  }
}
