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

import com.google.cloud.sql.AuthType;
import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.IpType;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import io.r2dbc.spi.Batch;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import io.r2dbc.spi.ConnectionFactoryOptions;
import io.r2dbc.spi.ConnectionFactoryProvider;
import io.r2dbc.spi.IsolationLevel;
import io.r2dbc.spi.Statement;
import io.r2dbc.spi.TransactionDefinition;
import io.r2dbc.spi.ValidationDepth;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.reactivestreams.Publisher;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

@RunWith(JUnit4.class)
public class R2dbcMetricsTest extends CloudSqlCoreTestingBase {
  private static final String TEST_INSTANCE = "myProject:myRegion:myInstance";

  private ListeningScheduledExecutorService defaultExecutor;
  private InternalConnectorRegistry registry;

  private static class RecordingMetricRecorder implements MetricRecorder {
    final AtomicInteger openGauge = new AtomicInteger();
    final List<MetricAttributes> openCounts = new CopyOnWriteArrayList<>();
    final List<MetricAttributes> closedCounts = new CopyOnWriteArrayList<>();
    final List<Double> latenciesMs = new CopyOnWriteArrayList<>();
    final List<Double> durationsSec = new CopyOnWriteArrayList<>();
    volatile String engine = TelemetryConstants.UNKNOWN_VALUE;

    @Override
    public void recordOpenConnection(MetricAttributes attrs) {
      openGauge.incrementAndGet();
    }

    @Override
    public void recordClosedConnection(MetricAttributes attrs) {
      openGauge.decrementAndGet();
    }

    @Override
    public void recordClosedConnectionCount(MetricAttributes attrs) {
      closedCounts.add(attrs);
    }

    @Override
    public void recordConnectLatencies(MetricAttributes attrs, double latencyMs) {
      latenciesMs.add(latencyMs);
    }

    @Override
    public void recordConnectionDuration(MetricAttributes attrs, double durationSec) {
      durationsSec.add(durationSec);
    }

    @Override
    public void recordOpenConnectionCount(MetricAttributes attrs) {
      openCounts.add(attrs);
    }

    @Override
    public MetricRecorder withDatabaseEngine(String databaseEngineType) {
      this.engine = databaseEngineType;
      return this;
    }

    @Override
    public String getDatabaseEngine() {
      return engine;
    }
  }

  @Before
  public void setUp() throws Exception {
    super.setup();
    defaultExecutor = InternalConnectorRegistry.getDefaultExecutor();
    ConnectionInfoRepositoryFactory repoFactory =
        new StubConnectionInfoRepositoryFactory(fakeSuccessHttpTransport(Duration.ZERO));
    registry =
        new InternalConnectorRegistry(
            clientKeyPair,
            repoFactory,
            stubCredentialFactoryProvider,
            InternalConnectorRegistry.DEFAULT_SERVER_PROXY_PORT,
            5000L,
            defaultExecutor);
  }

  @After
  public void tearDown() {
    if (registry != null) {
      registry.shutdown();
    }
    if (defaultExecutor != null) {
      defaultExecutor.shutdownNow();
    }
  }

  @Test
  public void testR2dbcCreateAndCloseRecordsLifecycleMetricsIdempotently() {
    ConnectorConfig connectorConfig = new ConnectorConfig.Builder().build();
    ConnectionConfig config =
        new ConnectionConfig.Builder()
            .withCloudSqlInstance(TEST_INSTANCE)
            .withIpTypes("PRIVATE")
            .withAuthType(AuthType.IAM)
            .withConnectorConfig(connectorConfig)
            .build();

    RecordingMetricRecorder recorder = new RecordingMetricRecorder();
    registry
        .getConnector(config)
        .getTelemetryManager()
        .setRecorderForTests(new CloudSqlInstanceName(TEST_INSTANCE), recorder);

    Connection delegateConn = new StubR2dbcConnection();
    ConnectionFactoryProvider delegateProvider = stubProvider(Mono.just(delegateConn));
    CloudSqlConnectionFactory factory =
        new CloudSqlConnectionFactory(
            config, () -> delegateProvider, ConnectionFactoryOptions.builder(), () -> registry);

    Connection conn = Mono.from(factory.create()).block();
    assertThat(conn).isInstanceOf(CloudSqlConnection.class);
    assertThat(recorder.openGauge.get()).isEqualTo(1);
    assertThat(recorder.openCounts).hasSize(1);
    assertThat(recorder.openCounts.get(0).getAttemptStatus()).isEqualTo("success");
    assertThat(recorder.openCounts.get(0).getIpType()).isEqualTo(IpType.PRIVATE);
    assertThat(recorder.openCounts.get(0).getAuthType()).isEqualTo(AuthType.IAM);
    assertThat(recorder.latenciesMs).hasSize(1);
    assertThat(recorder.engine).isEqualTo("postgresql");

    // Closing twice must only record close metrics once.
    Mono.from(conn.close()).block();
    Mono.from(conn.close()).block();

    assertThat(recorder.openGauge.get()).isEqualTo(0);
    assertThat(recorder.closedCounts).hasSize(1);
    assertThat(recorder.closedCounts.get(0).getDialStatus()).isEqualTo("success");
    assertThat(recorder.durationsSec).hasSize(1);
  }

  @Test
  public void testR2dbcDelegateCreateFailureRecordsErrorMetrics() {
    ConnectorConfig connectorConfig = new ConnectorConfig.Builder().build();
    ConnectionConfig config =
        new ConnectionConfig.Builder()
            .withCloudSqlInstance(TEST_INSTANCE)
            .withIpTypes("PUBLIC")
            .withConnectorConfig(connectorConfig)
            .build();

    RecordingMetricRecorder recorder = new RecordingMetricRecorder();
    registry
        .getConnector(config)
        .getTelemetryManager()
        .setRecorderForTests(new CloudSqlInstanceName(TEST_INSTANCE), recorder);

    ConnectionFactoryProvider failingProvider =
        stubProvider(
            Mono.error(new UncheckedIOException(new IOException("tcp connection refused"))));
    CloudSqlConnectionFactory factory =
        new CloudSqlConnectionFactory(
            config, () -> failingProvider, ConnectionFactoryOptions.builder(), () -> registry);

    assertThrows(UncheckedIOException.class, () -> Mono.from(factory.create()).block());

    assertThat(recorder.openGauge.get()).isEqualTo(0);
    assertThat(recorder.openCounts).hasSize(1);
    assertThat(recorder.openCounts.get(0).getAttemptStatus()).isEqualTo("unknown_error");
    assertThat(recorder.openCounts.get(0).getConnectionPart()).isEqualTo("unknown");
    assertThat(recorder.closedCounts).isEmpty();
    assertThat(recorder.latenciesMs).hasSize(1);
  }

  @Test
  public void testR2dbcDiscardAndSyncCloseFailureDoNotLeakOpenConnections() {
    ConnectorConfig connectorConfig = new ConnectorConfig.Builder().build();
    ConnectionConfig config =
        new ConnectionConfig.Builder()
            .withCloudSqlInstance(TEST_INSTANCE)
            .withIpTypes("PUBLIC")
            .withConnectorConfig(connectorConfig)
            .build();

    RecordingMetricRecorder recorder = new RecordingMetricRecorder();
    registry
        .getConnector(config)
        .getTelemetryManager()
        .setRecorderForTests(new CloudSqlInstanceName(TEST_INSTANCE), recorder);

    // 1. Synchronous throw from delegate.close() still runs onClose and decrements
    // open_connections.
    Connection throwingCloseConn =
        new StubR2dbcConnection() {
          @Override
          public Publisher<Void> close() {
            throw new IllegalStateException("sync close error");
          }
        };
    CloudSqlConnectionFactory syncThrowFactory =
        new CloudSqlConnectionFactory(
            config,
            () -> stubProvider(Mono.just(throwingCloseConn)),
            ConnectionFactoryOptions.builder(),
            () -> registry);
    Connection opened = Mono.from(syncThrowFactory.create()).block();
    assertThat(recorder.openGauge.get()).isEqualTo(1);
    assertThrows(IllegalStateException.class, opened::close);
    assertThat(recorder.openGauge.get()).isEqualTo(0);
    assertThat(recorder.closedCounts).hasSize(1);

    // 2. Reactive cancellation before emission does not leak open_connections even if sink emits.
    Sinks.One<Connection> pendingSink = Sinks.one();
    CloudSqlConnectionFactory cancelFactory =
        new CloudSqlConnectionFactory(
            config,
            () -> stubProvider(pendingSink.asMono()),
            ConnectionFactoryOptions.builder(),
            () -> registry);
    Disposable sub = Mono.from(cancelFactory.create()).subscribe();
    sub.dispose();
    pendingSink.tryEmitValue(new StubR2dbcConnection());
    assertThat(recorder.openGauge.get()).isEqualTo(0);

    // 3. Cancellation racing with connection open closes delegate and decrements open_connections.
    AtomicInteger delegateCloses = new AtomicInteger();
    Connection racingConn =
        new StubR2dbcConnection() {
          @Override
          public Publisher<Void> close() {
            delegateCloses.incrementAndGet();
            return Mono.empty();
          }
        };
    AtomicReference<Disposable> subRef = new AtomicReference<>();
    RecordingMetricRecorder racingRecorder =
        new RecordingMetricRecorder() {
          @Override
          public void recordOpenConnection(MetricAttributes attrs) {
            super.recordOpenConnection(attrs);
            // Simulate downstream timeout/cancel firing concurrently while open is being recorded.
            Disposable active = subRef.get();
            if (active != null) {
              active.dispose();
            }
          }
        };
    registry
        .getConnector(config)
        .getTelemetryManager()
        .setRecorderForTests(new CloudSqlInstanceName(TEST_INSTANCE), racingRecorder);
    Sinks.One<Connection> racingSink = Sinks.one();
    CloudSqlConnectionFactory racingFactory =
        new CloudSqlConnectionFactory(
            config,
            () -> stubProvider(racingSink.asMono()),
            ConnectionFactoryOptions.builder(),
            () -> registry);
    subRef.set(Mono.from(racingFactory.create()).subscribe());
    racingSink.tryEmitValue(racingConn);
    assertThat(delegateCloses.get()).isEqualTo(1);
    assertThat(racingRecorder.openGauge.get()).isEqualTo(0);
    assertThat(racingRecorder.closedCounts).hasSize(1);

    // 4. Synchronous throw from delegate provider inside Mono.defer is recorded as dial failure.
    registry
        .getConnector(config)
        .getTelemetryManager()
        .setRecorderForTests(new CloudSqlInstanceName(TEST_INSTANCE), recorder);
    ConnectionFactoryProvider syncFailingProvider =
        new ConnectionFactoryProvider() {
          @Override
          public ConnectionFactory create(ConnectionFactoryOptions connectionFactoryOptions) {
            throw new IllegalArgumentException("bad r2dbc option");
          }

          @Override
          public boolean supports(ConnectionFactoryOptions connectionFactoryOptions) {
            return true;
          }

          @Override
          public String getDriver() {
            return "stub";
          }
        };
    CloudSqlConnectionFactory syncFailFactory =
        new CloudSqlConnectionFactory(
            config, () -> syncFailingProvider, ConnectionFactoryOptions.builder(), () -> registry);
    int prevOpenCounts = recorder.openCounts.size();
    assertThrows(IllegalArgumentException.class, () -> Mono.from(syncFailFactory.create()).block());
    assertThat(recorder.openCounts).hasSize(prevOpenCounts + 1);
    assertThat(recorder.openCounts.get(prevOpenCounts).getAttemptStatus()).isEqualTo("user_error");
    assertThat(recorder.openGauge.get()).isEqualTo(0);
  }

  @Test
  public void testR2dbcGetConnectionMetadataFailureRecordsRefreshFailedError() {
    InternalConnectorRegistry failingRegistry =
        new InternalConnectorRegistry(
            clientKeyPair,
            new StubConnectionInfoRepositoryFactory(fakeBadGatewayException()),
            stubCredentialFactoryProvider,
            InternalConnectorRegistry.DEFAULT_SERVER_PROXY_PORT,
            500L,
            defaultExecutor);
    try {
      ConnectorConfig connectorConfig = new ConnectorConfig.Builder().build();
      ConnectionConfig config =
          new ConnectionConfig.Builder()
              .withCloudSqlInstance(TEST_INSTANCE)
              .withIpTypes("PUBLIC")
              .withConnectorConfig(connectorConfig)
              .build();

      RecordingMetricRecorder recorder = new RecordingMetricRecorder();
      failingRegistry
          .getConnector(config)
          .getTelemetryManager()
          .setRecorderForTests(new CloudSqlInstanceName(TEST_INSTANCE), recorder);

      CloudSqlConnectionFactory factory =
          new CloudSqlConnectionFactory(
              config,
              () -> stubProvider(Mono.just(new StubR2dbcConnection())),
              ConnectionFactoryOptions.builder(),
              () -> failingRegistry);

      RuntimeException thrown =
          assertThrows(RuntimeException.class, () -> Mono.from(factory.create()).block());
      assertThat(thrown).hasMessageThat().contains("Unable to get valid instance data within");

      assertThat(recorder.openGauge.get()).isEqualTo(0);
      assertThat(recorder.openCounts).hasSize(1);
      assertThat(recorder.openCounts.get(0).getAttemptStatus()).isEqualTo("refresh_failed_error");
      assertThat(recorder.openCounts.get(0).getConnectionPart()).isEqualTo("client_to_proxy");
      assertThat(recorder.closedCounts).isEmpty();
      assertThat(recorder.latenciesMs).hasSize(1);
    } finally {
      failingRegistry.shutdown();
    }
  }

  @Test
  public void testR2dbcMetricsOptionParsingRejectsInvalidValues() {
    assertThat(
            GcpConnectionFactoryProvider.parseBooleanOption(
                true, GcpConnectionFactoryProvider.ENABLE_BUILTIN_METRICS))
        .isTrue();
    assertThat(
            GcpConnectionFactoryProvider.parseBooleanOption(
                "false", GcpConnectionFactoryProvider.ENABLE_BUILTIN_METRICS))
        .isFalse();
    assertThat(
            GcpConnectionFactoryProvider.parseBooleanOption(
                "", GcpConnectionFactoryProvider.ENABLE_BUILTIN_METRICS))
        .isNull();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GcpConnectionFactoryProvider.parseBooleanOption(
                "not-a-bool", GcpConnectionFactoryProvider.ENABLE_BUILTIN_METRICS));

    assertThat(GcpConnectionFactoryProvider.parseComputePlatform("GKE").getValue())
        .isEqualTo("gke");
    assertThat(GcpConnectionFactoryProvider.parseComputePlatform("")).isNull();
    assertThrows(
        IllegalArgumentException.class,
        () -> GcpConnectionFactoryProvider.parseComputePlatform("invalid_platform"));
  }

  private static ConnectionFactoryProvider stubProvider(Mono<? extends Connection> createResult) {
    return new ConnectionFactoryProvider() {
      @Override
      public ConnectionFactory create(ConnectionFactoryOptions connectionFactoryOptions) {
        return new ConnectionFactory() {
          @Override
          public Publisher<? extends Connection> create() {
            return createResult;
          }

          @Override
          public ConnectionFactoryMetadata getMetadata() {
            return () -> "stub";
          }
        };
      }

      @Override
      public boolean supports(ConnectionFactoryOptions connectionFactoryOptions) {
        return true;
      }

      @Override
      public String getDriver() {
        return "stub";
      }
    };
  }

  private static class StubR2dbcConnection implements Connection {
    @Override
    public Publisher<Void> beginTransaction() {
      return Mono.empty();
    }

    @Override
    public Publisher<Void> beginTransaction(TransactionDefinition definition) {
      return Mono.empty();
    }

    @Override
    public Publisher<Void> close() {
      return Mono.empty();
    }

    @Override
    public Publisher<Void> commitTransaction() {
      return Mono.empty();
    }

    @Override
    public Batch createBatch() {
      return null;
    }

    @Override
    public Publisher<Void> createSavepoint(String name) {
      return Mono.empty();
    }

    @Override
    public Statement createStatement(String sql) {
      return null;
    }

    @Override
    public boolean isAutoCommit() {
      return true;
    }

    @Override
    public io.r2dbc.spi.ConnectionMetadata getMetadata() {
      return null;
    }

    @Override
    public IsolationLevel getTransactionIsolationLevel() {
      return null;
    }

    @Override
    public Publisher<Void> releaseSavepoint(String name) {
      return Mono.empty();
    }

    @Override
    public Publisher<Void> rollbackTransaction() {
      return Mono.empty();
    }

    @Override
    public Publisher<Void> rollbackTransactionToSavepoint(String name) {
      return Mono.empty();
    }

    @Override
    public Publisher<Void> setAutoCommit(boolean autoCommit) {
      return Mono.empty();
    }

    @Override
    public Publisher<Void> setLockWaitTimeout(Duration timeout) {
      return Mono.empty();
    }

    @Override
    public Publisher<Void> setStatementTimeout(Duration timeout) {
      return Mono.empty();
    }

    @Override
    public Publisher<Void> setTransactionIsolationLevel(IsolationLevel isolationLevel) {
      return Mono.empty();
    }

    @Override
    public Publisher<Boolean> validate(ValidationDepth depth) {
      return Mono.just(true);
    }
  }
}
