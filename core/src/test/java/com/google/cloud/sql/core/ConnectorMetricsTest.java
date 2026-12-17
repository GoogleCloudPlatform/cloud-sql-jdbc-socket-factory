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
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.api.gax.core.NoCredentialsProvider;
import com.google.api.gax.grpc.GrpcTransportChannel;
import com.google.api.gax.rpc.FixedTransportChannelProvider;
import com.google.cloud.monitoring.v3.MetricServiceClient;
import com.google.cloud.monitoring.v3.MetricServiceSettings;
import com.google.cloud.sql.ComputePlatform;
import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.IpType;
import com.google.cloud.sql.v1beta4.DataPacket;
import com.google.cloud.sql.v1beta4.StreamSqlDataResponse;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import com.google.monitoring.v3.CreateTimeSeriesRequest;
import com.google.monitoring.v3.MetricServiceGrpc;
import com.google.monitoring.v3.TimeSeries;
import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSocket;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class ConnectorMetricsTest extends CloudSqlCoreTestingBase {
  private static final long TEST_MAX_REFRESH_MS = 5000L;
  private static final String INSTANCE = "myProject:myRegion:myInstance";

  @Rule public final GrpcCleanupRule grpcCleanup = new GrpcCleanupRule();

  private ListeningScheduledExecutorService defaultExecutor;
  private FakeMetricService fakeMetricService;
  private String metricServerName;
  private FakeSslServer sslServer;

  private static final class FakeMetricService extends MetricServiceGrpc.MetricServiceImplBase {
    final List<CreateTimeSeriesRequest> requests = new CopyOnWriteArrayList<>();

    @Override
    public void createServiceTimeSeries(
        CreateTimeSeriesRequest request, StreamObserver<Empty> responseObserver) {
      requests.add(request);
      responseObserver.onNext(Empty.getDefaultInstance());
      responseObserver.onCompleted();
    }

    List<TimeSeries> allSeries(String shortName) {
      String fullType = TelemetryConstants.METRIC_PREFIX + "/" + shortName;
      List<TimeSeries> out = new CopyOnWriteArrayList<>();
      for (CreateTimeSeriesRequest req : requests) {
        for (TimeSeries ts : req.getTimeSeriesList()) {
          if (fullType.equals(ts.getMetric().getType())) {
            out.add(ts);
          }
        }
      }
      return out;
    }
  }

  @Before
  public void setUp() throws Exception {
    super.setup();
    defaultExecutor = InternalConnectorRegistry.getDefaultExecutor();
    fakeMetricService = new FakeMetricService();
    metricServerName = InProcessServerBuilder.generateName();
    grpcCleanup.register(
        InProcessServerBuilder.forName(metricServerName)
            .directExecutor()
            .addService(fakeMetricService)
            .build()
            .start());
    TelemetryManager.clientFactoryOverride =
        (creds, universeDomain, quotaProject, userAgent) -> {
          ManagedChannel ch =
              grpcCleanup.register(
                  InProcessChannelBuilder.forName(metricServerName).directExecutor().build());
          MetricServiceSettings settings =
              MetricServiceSettings.newBuilder()
                  .setTransportChannelProvider(
                      FixedTransportChannelProvider.create(GrpcTransportChannel.create(ch)))
                  .setCredentialsProvider(NoCredentialsProvider.create())
                  .build();
          return MetricServiceClient.create(settings);
        };
    TelemetryManager.metadataFetcherOverride = url -> null;
  }

  @After
  public void tearDown() throws Exception {
    if (sslServer != null) {
      sslServer.stop();
    }
    if (defaultExecutor != null) {
      defaultExecutor.shutdownNow();
    }
  }

  @Test
  public void testTelemetryManagerDefaultOnAndUniverseGating() {
    TelemetryManager defaultOn =
        new TelemetryManager(
            new ConnectorConfig.Builder().build(),
            new StubCredentialFactory(),
            defaultExecutor,
            "ua",
            "1.31.3",
            k -> null);
    assertThat(defaultOn.isEnabled()).isTrue();

    TelemetryManager explicitOff =
        new TelemetryManager(
            new ConnectorConfig.Builder().withEnableBuiltInMetrics(false).build(),
            new StubCredentialFactory(),
            defaultExecutor,
            "ua",
            "1.31.3",
            k -> null);
    assertThat(explicitOff.isEnabled()).isFalse();

    TelemetryManager tpcDefaultOff =
        new TelemetryManager(
            new ConnectorConfig.Builder().withUniverseDomain("s3nsapis.fr").build(),
            new StubCredentialFactory(),
            defaultExecutor,
            "ua",
            "1.31.3",
            k -> null);
    assertThat(tpcDefaultOff.isEnabled()).isFalse();

    TelemetryManager tpcEnvOff =
        new TelemetryManager(
            new ConnectorConfig.Builder().build(),
            new StubCredentialFactory(),
            defaultExecutor,
            "ua",
            "1.31.3",
            k -> "GOOGLE_CLOUD_UNIVERSE_DOMAIN".equals(k) ? "s3nsapis.fr" : null);
    assertThat(tpcEnvOff.isEnabled()).isFalse();

    TelemetryManager tpcExplicitOn =
        new TelemetryManager(
            new ConnectorConfig.Builder()
                .withUniverseDomain("s3nsapis.fr")
                .withEnableBuiltInMetrics(true)
                .build(),
            new StubCredentialFactory(),
            defaultExecutor,
            "ua",
            "1.31.3",
            k -> null);
    assertThat(tpcExplicitOn.isEnabled()).isTrue();

    TelemetryManager customEndpointOff =
        new TelemetryManager(
            new ConnectorConfig.Builder().withAdminRootUrl("https://custom.example.com/").build(),
            new StubCredentialFactory(),
            defaultExecutor,
            "ua",
            "1.31.3",
            k -> null);
    assertThat(customEndpointOff.isEnabled()).isFalse();

    TelemetryManager customEndpointExplicitOn =
        new TelemetryManager(
            new ConnectorConfig.Builder()
                .withAdminRootUrl("https://custom.example.com/")
                .withEnableBuiltInMetrics(true)
                .build(),
            new StubCredentialFactory(),
            defaultExecutor,
            "ua",
            "1.31.3",
            k -> null);
    assertThat(customEndpointExplicitOn.isEnabled()).isTrue();

    TelemetryManager googleapisEndpointOn =
        new TelemetryManager(
            new ConnectorConfig.Builder()
                .withAdminRootUrl("https://sqladmin.googleapis.com/")
                .build(),
            new StubCredentialFactory(),
            defaultExecutor,
            "ua",
            "1.31.3",
            k -> null);
    assertThat(googleapisEndpointOn.isEnabled()).isTrue();
  }

  @Test
  public void testDirectIpConnectAndCloseEmitsAllFiveMetrics() throws Exception {
    sslServer = new FakeSslServer();
    int port = sslServer.start(PUBLIC_IP);

    ConnectorConfig cc =
        new ConnectorConfig.Builder()
            .withApplicationName("checkout-service")
            .withComputePlatform(ComputePlatform.CLOUD_RUN)
            .build();
    ConnectionConfig config =
        new ConnectionConfig.Builder()
            .withCloudSqlInstance(INSTANCE)
            .withIpTypes("PRIMARY")
            .withConnectorConfig(cc)
            .build();

    Connector connector = newDirectConnector(cc, port, fakeSuccessHttpTransport(Duration.ZERO));
    try {
      Socket socket = connector.connect(config, TEST_MAX_REFRESH_MS);
      assertThat(socket).isInstanceOf(InstrumentedSocket.class);
      assertThat(socket).isInstanceOf(SSLSocket.class);
      String line =
          new BufferedReader(new InputStreamReader(socket.getInputStream(), UTF_8)).readLine();
      assertThat(line).isEqualTo(SERVER_MESSAGE);
      // Double close must be idempotent (only 1 closed_connection_count and 1 open_connections -1).
      socket.close();
      socket.close();
    } finally {
      connector.close();
    }

    List<TimeSeries> openCount = fakeMetricService.allSeries("open_connection_count");
    assertThat(openCount).hasSize(1);
    assertThat(openCount.get(0).getPoints(0).getValue().getInt64Value()).isEqualTo(1L);
    assertThat(openCount.get(0).getMetric().getLabelsMap()).containsEntry("status", "success");
    assertThat(openCount.get(0).getMetric().getLabelsMap()).containsEntry("connection_part", "");
    assertThat(openCount.get(0).getMetric().getLabelsMap())
        .containsEntry("instance_ip_type", "public");
    assertThat(openCount.get(0).getMetric().getLabelsMap())
        .containsEntry("instance_auth_type", "built_in");
    assertThat(openCount.get(0).getResource().getLabelsMap())
        .containsEntry("application_name", "checkout-service");
    assertThat(openCount.get(0).getResource().getLabelsMap())
        .containsEntry("compute_platform", "cloud_run");
    assertThat(openCount.get(0).getResource().getLabelsMap())
        .containsEntry("database_engine_type", "postgresql");

    List<TimeSeries> openConns = fakeMetricService.allSeries("open_connections");
    assertThat(openConns).hasSize(1);
    assertThat(openConns.get(0).getPoints(0).getValue().getInt64Value()).isEqualTo(0L);

    List<TimeSeries> closedCount = fakeMetricService.allSeries("closed_connection_count");
    assertThat(closedCount).hasSize(1);
    assertThat(closedCount.get(0).getPoints(0).getValue().getInt64Value()).isEqualTo(1L);
    assertThat(closedCount.get(0).getMetric().getLabelsMap()).containsEntry("status", "success");

    List<TimeSeries> latencies = fakeMetricService.allSeries("connect_latencies");
    assertThat(latencies).hasSize(1);
    assertThat(latencies.get(0).getPoints(0).getValue().getDistributionValue().getCount())
        .isEqualTo(1L);

    List<TimeSeries> durations = fakeMetricService.allSeries("connection_durations");
    assertThat(durations).hasSize(1);
    assertThat(durations.get(0).getPoints(0).getValue().getDistributionValue().getCount())
        .isEqualTo(1L);
  }

  @Test
  public void testBuiltInMetricsDisabledEmitsNothing() throws Exception {
    sslServer = new FakeSslServer();
    int port = sslServer.start(PUBLIC_IP);

    ConnectorConfig cc = new ConnectorConfig.Builder().withEnableBuiltInMetrics(false).build();
    ConnectionConfig config =
        new ConnectionConfig.Builder()
            .withCloudSqlInstance(INSTANCE)
            .withIpTypes("PRIMARY")
            .withConnectorConfig(cc)
            .build();

    Connector connector = newDirectConnector(cc, port, fakeSuccessHttpTransport(Duration.ZERO));
    try {
      Socket socket = connector.connect(config, TEST_MAX_REFRESH_MS);
      assertThat(socket).isNotInstanceOf(InstrumentedSocket.class);
      socket.close();
    } finally {
      connector.close();
    }

    assertThat(fakeMetricService.requests).isEmpty();
  }

  @Test
  public void testDirectIpAuthErrorRecordsClassifiedFailureWithoutOpenLeak() {
    ConnectorConfig cc = new ConnectorConfig.Builder().build();
    ConnectionConfig config =
        new ConnectionConfig.Builder()
            .withCloudSqlInstance(INSTANCE)
            .withIpTypes("PRIMARY")
            .withConnectorConfig(cc)
            .build();

    Connector connector =
        newDirectConnector(
            cc, InternalConnectorRegistry.DEFAULT_SERVER_PROXY_PORT, fakeNotAuthorizedException());
    try {
      assertThrows(RuntimeException.class, () -> connector.connect(config, TEST_MAX_REFRESH_MS));
    } finally {
      connector.close();
    }

    List<TimeSeries> openCount = fakeMetricService.allSeries("open_connection_count");
    assertThat(openCount).hasSize(1);
    assertThat(openCount.get(0).getMetric().getLabelsMap()).containsEntry("status", "auth_error");
    assertThat(openCount.get(0).getMetric().getLabelsMap())
        .containsEntry("connection_part", "client_to_proxy");

    assertThat(fakeMetricService.allSeries("connect_latencies")).hasSize(1);
    assertThat(fakeMetricService.allSeries("closed_connection_count")).isEmpty();
    assertThat(fakeMetricService.allSeries("open_connections")).isEmpty();
  }

  @Test
  public void testSqlDataCleanSessionAndResourceExhaustedCooldownMetrics() throws Exception {
    FakeSqlDataService fakeSqlData = new FakeSqlDataService();
    String sqlDataServerName = InProcessServerBuilder.generateName();
    grpcCleanup.register(
        InProcessServerBuilder.forName(sqlDataServerName)
            .directExecutor()
            .addService(fakeSqlData)
            .build()
            .start());
    ManagedChannel sqlDataChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(sqlDataServerName).directExecutor().build());

    ConnectorConfig cc =
        new ConnectorConfig.Builder()
            .withSqlDataEndpoint("unused")
            .withResourceExhaustedCooldownPeriod(Duration.ofSeconds(30))
            .build();
    SqlDataClient sqlDataClient =
        new SqlDataClient(cc, new StubCredentialFactory(), "test-ua", sqlDataChannel);
    ConnectionInfoRepositoryFactory repoFactory =
        new StubConnectionInfoRepositoryFactory(fakeSuccessHttpTransport(Duration.ZERO));
    Connector connector =
        new Connector(
            cc,
            repoFactory,
            stubCredentialFactoryProvider.getInstanceCredentialFactory(cc),
            defaultExecutor,
            clientKeyPair,
            10,
            TEST_MAX_REFRESH_MS,
            InternalConnectorRegistry.DEFAULT_SERVER_PROXY_PORT,
            null,
            null,
            new ProtocolHandler("test"),
            sqlDataClient);

    ConnectionConfig config =
        new ConnectionConfig.Builder()
            .withCloudSqlInstance(INSTANCE)
            .withIpTypes(Collections.singletonList(IpType.SQL_DATA))
            .withConnectorConfig(cc)
            .build();

    try {
      // 1. Clean SQL Data session: read 1 byte then close.
      Socket s1 = connector.connect(config, TEST_MAX_REFRESH_MS);
      assertThat(fakeSqlData.requests.poll(5, TimeUnit.SECONDS)).isNotNull();
      fakeSqlData.responseObserver.onNext(
          StreamSqlDataResponse.newBuilder()
              .setData(DataPacket.newBuilder().setData(ByteString.copyFromUtf8("ok")).build())
              .build());
      byte[] buf = new byte[2];
      assertThat(s1.getInputStream().read(buf)).isEqualTo(2);
      s1.close();
      s1.close();

      // 2. Next session receives RESOURCE_EXHAUSTED -> enters cooldown.
      Socket s2 = connector.connect(config, TEST_MAX_REFRESH_MS);
      assertThat(fakeSqlData.requests.poll(5, TimeUnit.SECONDS)).isNotNull();
      fakeSqlData.responseObserver.onError(
          Status.RESOURCE_EXHAUSTED.withDescription("limit").asRuntimeException());
      assertThrows(IOException.class, () -> s2.getInputStream().read(buf));
      s2.close();

      // 3. Immediate subsequent connect during cooldown fails fast with ResourceExhaustedException.
      assertThrows(
          ResourceExhaustedException.class, () -> connector.connect(config, TEST_MAX_REFRESH_MS));
    } finally {
      connector.close();
    }

    Map<String, Long> openByStatus = new HashMap<>();
    for (TimeSeries ts : fakeMetricService.allSeries("open_connection_count")) {
      String status = ts.getMetric().getLabelsMap().get("status");
      long val = ts.getPoints(0).getValue().getInt64Value();
      openByStatus.put(status, openByStatus.getOrDefault(status, 0L) + val);
    }
    assertThat(openByStatus.get("success")).isEqualTo(1L);
    assertThat(openByStatus.get("resource_exhausted")).isEqualTo(2L);

    Map<String, Long> closedByStatus = new HashMap<>();
    for (TimeSeries ts : fakeMetricService.allSeries("closed_connection_count")) {
      String status = ts.getMetric().getLabelsMap().get("status");
      long val = ts.getPoints(0).getValue().getInt64Value();
      closedByStatus.put(status, closedByStatus.getOrDefault(status, 0L) + val);
    }
    assertThat(closedByStatus.get("success")).isEqualTo(1L);
    assertThat(closedByStatus).doesNotContainKey("resource_exhausted");

    List<TimeSeries> openConns = fakeMetricService.allSeries("open_connections");
    assertThat(openConns).hasSize(1);
    assertThat(openConns.get(0).getPoints(0).getValue().getInt64Value()).isEqualTo(0L);
  }

  @Test
  public void testClosingOneNamedConnectorDoesNotShutdownSharedExecutorForSecondConnector()
      throws Exception {
    sslServer = new FakeSslServer();
    int port = sslServer.start(PUBLIC_IP);

    ConnectionInfoRepositoryFactory repoFactory =
        new StubConnectionInfoRepositoryFactory(fakeSuccessHttpTransport(Duration.ZERO));
    InternalConnectorRegistry registry =
        new InternalConnectorRegistry(
            clientKeyPair,
            repoFactory,
            stubCredentialFactoryProvider,
            port,
            TEST_MAX_REFRESH_MS,
            defaultExecutor);

    try {
      registry.register(
          "conn-a", new ConnectorConfig.Builder().withApplicationName("app-a").build());
      registry.register(
          "conn-b", new ConnectorConfig.Builder().withApplicationName("app-b").build());

      ConnectionConfig cfgA =
          new ConnectionConfig.Builder()
              .withCloudSqlInstance(INSTANCE)
              .withIpTypes("PRIMARY")
              .withNamedConnector("conn-a")
              .build();
      ConnectionConfig cfgB =
          new ConnectionConfig.Builder()
              .withCloudSqlInstance(INSTANCE)
              .withIpTypes("PRIMARY")
              .withNamedConnector("conn-b")
              .build();

      Socket sA = registry.connect(cfgA);
      sA.close();

      // Closing conn-a shuts down its TelemetryManager / PeriodicMetricReader, which MUST NOT
      // shut down the shared InternalConnectorRegistry executor.
      registry.close("conn-a");
      assertThat(defaultExecutor.isShutdown()).isFalse();

      // Second named connector continues dialing and exporting metrics cleanly.
      Socket sB = registry.connect(cfgB);
      assertThat(sB).isInstanceOf(SSLSocket.class);
      sB.close();
      registry.close("conn-b");
    } finally {
      registry.shutdown();
    }

    Map<String, Long> openByApp = new HashMap<>();
    for (TimeSeries ts : fakeMetricService.allSeries("open_connection_count")) {
      String app = ts.getResource().getLabelsMap().get("application_name");
      long val = ts.getPoints(0).getValue().getInt64Value();
      openByApp.put(app, openByApp.getOrDefault(app, 0L) + val);
    }
    assertThat(openByApp).containsEntry("app-a", 1L);
    assertThat(openByApp).containsEntry("app-b", 1L);
  }

  private Connector newDirectConnector(
      ConnectorConfig cc, int port, com.google.api.client.http.HttpTransport transport) {
    ConnectionInfoRepositoryFactory factory = new StubConnectionInfoRepositoryFactory(transport);
    return new Connector(
        cc,
        factory,
        stubCredentialFactoryProvider.getInstanceCredentialFactory(cc),
        defaultExecutor,
        clientKeyPair,
        10,
        TEST_MAX_REFRESH_MS,
        port,
        null,
        new ProtocolHandler("test"));
  }
}
