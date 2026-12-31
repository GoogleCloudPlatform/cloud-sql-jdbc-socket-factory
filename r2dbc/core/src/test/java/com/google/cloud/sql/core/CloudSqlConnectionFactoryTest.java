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
import io.r2dbc.spi.R2dbcPermissionDeniedException;
import java.net.ConnectException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLHandshakeException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Hooks;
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
    Hooks.resetOnErrorDropped();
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

  @Test
  public void create_forcesRefreshWhenIoExceptionIsDeepInTheCauseChain() throws Exception {
    // e.g. Netty wraps the handshake failure in a DecoderException before the driver wraps it.
    Throwable connectFailure =
        new R2dbcNonTransientResourceException(
            "Cannot connect",
            new RuntimeException("decoder", new ConnectException("Connection refused")));
    CloudSqlConnectionFactory factory = newFactory(connectFailure);

    assertThrows(Throwable.class, () -> Mono.from(factory.create()).block());

    assertRefreshedInBackground();
  }

  @Test
  public void create_doesNotForceRefreshWhenAuthenticationFails() throws Exception {
    Throwable badPassword =
        new R2dbcPermissionDeniedException("password authentication failed for user \"me\"");
    CloudSqlConnectionFactory factory = newFactory(badPassword);

    for (int i = 0; i < 5; i++) {
      Throwable thrown = assertThrows(Throwable.class, () -> Mono.from(factory.create()).block());
      assertThat(thrown).isSameInstanceAs(badPassword);
    }

    assertNotRefreshed();
  }

  @Test
  public void create_doesNotForceRefreshOnError() throws Exception {
    // An Error is never a stale-certificate symptom, even if it carries an IOException cause.
    Throwable error = new AssertionError("boom", new SSLHandshakeException("PKIX"));
    CloudSqlConnectionFactory factory = newFactory(error);

    assertThrows(Throwable.class, () -> Mono.from(factory.create()).block());

    assertNotRefreshed();
  }

  @Test
  public void create_handlesFailedBackgroundRefresh() throws Exception {
    List<Throwable> dropped = new CopyOnWriteArrayList<>();
    Hooks.onErrorDropped(dropped::add);
    registry.register(
        "my-connector",
        new ConnectorConfig.Builder().withRefreshStrategy(RefreshStrategy.LAZY).build());
    ConnectionConfig namedConfig =
        new ConnectionConfig.Builder()
            .withCloudSqlInstance("myProject:myRegion:myInstance")
            .withNamedConnector("my-connector")
            .build();
    Throwable handshakeFailure =
        new R2dbcNonTransientResourceException(
            "Cannot connect", new SSLHandshakeException("PKIX path building failed"));
    // Close the named connector while the connect is in flight, so forceRefresh() throws.
    CloudSqlConnectionFactory factory =
        new CloudSqlConnectionFactory(
            namedConfig,
            () ->
                new FailingConnectionFactoryProvider(
                    handshakeFailure, () -> registry.close("my-connector")),
            ConnectionFactoryOptions.builder(),
            () -> registry);

    Throwable thrown = assertThrows(Throwable.class, () -> Mono.from(factory.create()).block());
    assertThat(thrown).isSameInstanceAs(handshakeFailure);

    // Wait for the background refresh to run and fail.
    TimeUnit.MILLISECONDS.sleep(500);
    assertThat(dropped).isEmpty();
  }

  private void assertRefreshedInBackground() throws InterruptedException {
    assertThat(repository.getRefreshCount()).isEqualTo(1);
    long deadline = System.currentTimeMillis() + 5000;
    while (repository.getRefreshCount() < 2 && System.currentTimeMillis() < deadline) {
      registry.getConnectionMetadata(config);
      Thread.sleep(50);
    }
    assertThat(repository.getRefreshCount()).isEqualTo(2);
  }

  private void assertNotRefreshed() throws InterruptedException {
    // Give a background refresh, if one was wrongly scheduled, time to invalidate the cache.
    TimeUnit.MILLISECONDS.sleep(500);
    registry.getConnectionMetadata(config);
    assertThat(repository.getRefreshCount()).isEqualTo(1);
  }

  private CloudSqlConnectionFactory newFactory(Throwable connectError) {
    return new CloudSqlConnectionFactory(
        config,
        () -> new FailingConnectionFactoryProvider(connectError, () -> {}),
        ConnectionFactoryOptions.builder(),
        () -> registry);
  }

  private static class FailingConnectionFactoryProvider implements ConnectionFactoryProvider {
    private final Throwable error;
    private final Runnable beforeFailing;

    FailingConnectionFactoryProvider(Throwable error, Runnable beforeFailing) {
      this.error = error;
      this.beforeFailing = beforeFailing;
    }

    @Override
    public ConnectionFactory create(ConnectionFactoryOptions options) {
      return new ConnectionFactory() {
        @Override
        public Publisher<? extends Connection> create() {
          return Mono.defer(
              () -> {
                beforeFailing.run();
                return Mono.error(error);
              });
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
