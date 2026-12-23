/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.cloud.sql.core;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.RefreshStrategy;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.ConnectionFactoryOptions;
import io.r2dbc.spi.ConnectionFactoryProvider;
import io.r2dbc.spi.R2dbcNonTransientResourceException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;

public class CloudSqlConnectionFactoryTest extends CloudSqlCoreTestingBase {

  private ListeningScheduledExecutorService executor;
  private StubConnectionInfoRepository repository;
  private InternalConnectorRegistry registry;
  private ConnectionConfig config;

  @Before
  public void setUpRegistry() throws Exception {
    super.setup();
    executor = InternalConnectorRegistry.getDefaultExecutor();
    repository = new StubConnectionInfoRepository();
    registry =
        new InternalConnectorRegistry(
            clientKeyPair,
            new StubConnectionInfoRepositoryFactory(repository),
            stubCredentialFactoryProvider,
            InternalConnectorRegistry.DEFAULT_SERVER_PROXY_PORT,
            5000L,
            executor);
    // The lazy strategy only fetches connection info when it is asked for it and the cached
    // data is missing or invalidated, so the refresh count shows whether forceRefresh() ran.
    config =
        new ConnectionConfig.Builder()
            .withCloudSqlInstance("myProject:myRegion:myInstance")
            .withConnectorConfig(
                new ConnectorConfig.Builder().withRefreshStrategy(RefreshStrategy.LAZY).build())
            .build();
  }

  @After
  public void tearDownRegistry() {
    registry.shutdown();
    executor.shutdownNow();
  }

  @Test
  public void create_forcesRefreshWhenTlsHandshakeFails() throws Exception {
    Throwable handshakeFailure =
        new R2dbcNonTransientResourceException(
            "Cannot connect to 10.1.1.1:3307",
            new SSLHandshakeException("PKIX path building failed"));
    CloudSqlConnectionFactory factory = newFactory(handshakeFailure);

    Throwable thrown = assertThrows(Throwable.class, () -> Mono.from(factory.create()).block());

    // The original error still reaches the caller.
    assertThat(thrown).isSameInstanceAs(handshakeFailure);
    assertThat(repository.getRefreshCount()).isEqualTo(1);

    // The refresh runs in the background; once it has invalidated the cached info, the next
    // lookup fetches fresh data.
    long deadline = System.currentTimeMillis() + 5000;
    while (repository.getRefreshCount() < 2 && System.currentTimeMillis() < deadline) {
      registry.getConnectionMetadata(config);
      Thread.sleep(50);
    }
    assertThat(repository.getRefreshCount()).isEqualTo(2);
  }

  private CloudSqlConnectionFactory newFactory(Throwable connectError) {
    return new CloudSqlConnectionFactory(
        config,
        () -> new FailingConnectionFactoryProvider(connectError),
        ConnectionFactoryOptions.builder(),
        () -> registry);
  }

  private static class FailingConnectionFactoryProvider implements ConnectionFactoryProvider {
    private final Throwable error;

    FailingConnectionFactoryProvider(Throwable error) {
      this.error = error;
    }

    @Override
    public ConnectionFactory create(ConnectionFactoryOptions options) {
      return new ConnectionFactory() {
        @Override
        public Publisher<? extends Connection> create() {
          return Mono.error(error);
        }

        @Override
        public ConnectionFactoryMetadata getMetadata() {
          return () -> "failing";
        }
      };
    }

    @Override
    public boolean supports(ConnectionFactoryOptions options) {
      return true;
    }

    @Override
    public String getDriver() {
      return "failing";
    }
  }
}
