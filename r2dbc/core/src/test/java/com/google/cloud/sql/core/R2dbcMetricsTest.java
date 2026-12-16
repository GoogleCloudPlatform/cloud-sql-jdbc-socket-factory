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
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;

@RunWith(JUnit4.class)
public class R2dbcMetricsTest extends CloudSqlCoreTestingBase {
  private static final String TEST_INSTANCE = "myProject:myRegion:myInstance";

  private ListeningScheduledExecutorService defaultExecutor;
  private InternalConnectorRegistry registry;

  private static final class RecordingMetricRecorder implements MetricRecorder {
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
    public void setDatabaseEngine(String databaseEngineType) {
      this.engine = databaseEngineType;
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
        stubProvider(Mono.error(new IOException("tcp connection refused")));
    CloudSqlConnectionFactory factory =
        new CloudSqlConnectionFactory(
            config, () -> failingProvider, ConnectionFactoryOptions.builder(), () -> registry);

    assertThrows(RuntimeException.class, () -> Mono.from(factory.create()).block());

    assertThat(recorder.openGauge.get()).isEqualTo(0);
    assertThat(recorder.openCounts).hasSize(1);
    assertThat(recorder.openCounts.get(0).getAttemptStatus()).isEqualTo("unknown_error");
    assertThat(recorder.openCounts.get(0).getConnectionPart()).isEqualTo("unknown");
    assertThat(recorder.closedCounts).isEmpty();
    assertThat(recorder.latenciesMs).hasSize(1);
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

  private static final class StubR2dbcConnection implements Connection {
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
