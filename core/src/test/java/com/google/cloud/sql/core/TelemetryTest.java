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

import com.google.api.MetricDescriptor;
import com.google.api.client.googleapis.json.GoogleJsonError;
import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.http.HttpHeaders;
import com.google.api.client.http.HttpRequestInitializer;
import com.google.api.client.http.HttpResponseException;
import com.google.api.gax.core.BackgroundResource;
import com.google.api.gax.core.NoCredentialsProvider;
import com.google.api.gax.grpc.GrpcStatusCode;
import com.google.api.gax.grpc.GrpcTransportChannel;
import com.google.api.gax.rpc.ApiExceptionFactory;
import com.google.api.gax.rpc.ClientContext;
import com.google.api.gax.rpc.ErrorDetails;
import com.google.api.gax.rpc.FixedTransportChannelProvider;
import com.google.api.gax.rpc.TransportChannel;
import com.google.api.gax.rpc.TransportChannelProvider;
import com.google.auth.Credentials;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.ComputeEngineCredentials;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ImpersonatedCredentials;
import com.google.cloud.monitoring.v3.MetricServiceClient;
import com.google.cloud.monitoring.v3.MetricServiceSettings;
import com.google.cloud.sql.AuthType;
import com.google.cloud.sql.ComputePlatform;
import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.CredentialFactory;
import com.google.cloud.sql.IpType;
import com.google.monitoring.v3.CreateTimeSeriesRequest;
import com.google.monitoring.v3.MetricServiceGrpc;
import com.google.monitoring.v3.TimeSeries;
import com.google.protobuf.Any;
import com.google.protobuf.Empty;
import com.google.rpc.ErrorInfo;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.common.InstrumentationScopeInfo;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.internal.data.ImmutableLongPointData;
import io.opentelemetry.sdk.metrics.internal.data.ImmutableMetricData;
import io.opentelemetry.sdk.metrics.internal.data.ImmutableSumData;
import io.opentelemetry.sdk.resources.Resource;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.naming.NameNotFoundException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class TelemetryTest {
  @Rule public final GrpcCleanupRule grpcCleanup = new GrpcCleanupRule();

  private FakeMetricService fakeService;
  private MetricServiceClient metricClient;
  private ScheduledExecutorService executor;

  private static final class FakeMetricService extends MetricServiceGrpc.MetricServiceImplBase {
    final List<CreateTimeSeriesRequest> requests = new CopyOnWriteArrayList<>();
    final List<Long> observedDeadlinesRemainingMs = new CopyOnWriteArrayList<>();
    final AtomicReference<Status> nextError = new AtomicReference<>();
    final AtomicReference<Runnable> onRequest = new AtomicReference<>();

    @Override
    public void createServiceTimeSeries(
        CreateTimeSeriesRequest request, StreamObserver<Empty> responseObserver) {
      Deadline deadline = Context.current().getDeadline();
      if (deadline != null) {
        observedDeadlinesRemainingMs.add(deadline.timeRemaining(TimeUnit.MILLISECONDS));
      }
      Status err = nextError.get();
      if (err != null) {
        responseObserver.onError(err.asRuntimeException());
        return;
      }
      requests.add(request);
      Runnable hook = onRequest.get();
      if (hook != null) {
        hook.run();
      }
      responseObserver.onNext(Empty.getDefaultInstance());
      responseObserver.onCompleted();
    }
  }

  @Before
  public void setUp() throws Exception {
    ServiceTimeSeriesExporter.resetPermanentErrorWarningForTests();
    fakeService = new FakeMetricService();
    String serverName = InProcessServerBuilder.generateName();
    grpcCleanup.register(
        InProcessServerBuilder.forName(serverName)
            .directExecutor()
            .addService(fakeService)
            .build()
            .start());
    ManagedChannel channel =
        grpcCleanup.register(InProcessChannelBuilder.forName(serverName).directExecutor().build());
    MetricServiceSettings settings =
        MetricServiceSettings.newBuilder()
            .setTransportChannelProvider(
                FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel)))
            .setCredentialsProvider(NoCredentialsProvider.create())
            .build();
    metricClient = MetricServiceClient.create(settings);
    executor = Executors.newSingleThreadScheduledExecutor();
  }

  @After
  public void tearDown() {
    ServiceTimeSeriesExporter.resetWarnSinkForTests();
    ServiceTimeSeriesExporter.resetPermanentErrorWarningForTests();
    TelemetryConstants.resetMetadataCacheForTests();
    TelemetryManager.clientFactoryOverride = null;
    TelemetryManager.metadataFetcherOverride = null;
    if (metricClient != null) {
      metricClient.close();
    }
    if (executor != null) {
      executor.shutdownNow();
    }
  }

  @Test
  public void testExponentialBuckets() {
    List<Double> lat = TelemetryConstants.CONNECT_LATENCY_BUCKETS_MS;
    assertThat(lat).hasSize(20);
    assertThat(lat.get(0)).isEqualTo(1.0);
    assertThat(lat.get(lat.size() - 1)).isEqualTo(300_000.0);
    for (int i = 1; i < lat.size(); i++) {
      assertThat(lat.get(i)).isGreaterThan(lat.get(i - 1));
    }

    List<Double> dur = TelemetryConstants.CONNECTION_DURATION_BUCKETS_S;
    assertThat(dur).hasSize(50);
    assertThat(dur.get(0)).isEqualTo(0.1);
    assertThat(dur.get(dur.size() - 1)).isEqualTo(86_400.0);
    for (int i = 1; i < dur.size(); i++) {
      assertThat(dur.get(i)).isGreaterThan(dur.get(i - 1));
    }
  }

  @Test
  public void testComputePlatformParsing() {
    assertThat(ComputePlatform.fromString("gce")).isEqualTo(ComputePlatform.GCE);
    assertThat(ComputePlatform.fromString("GKE")).isEqualTo(ComputePlatform.GKE);
    assertThat(ComputePlatform.fromString(" cloud_run ")).isEqualTo(ComputePlatform.CLOUD_RUN);
    assertThat(ComputePlatform.fromString("app_engine")).isEqualTo(ComputePlatform.APP_ENGINE);
    assertThat(ComputePlatform.fromString("cloud_functions"))
        .isEqualTo(ComputePlatform.CLOUD_FUNCTIONS);
    assertThat(ComputePlatform.fromString("ai_studio")).isEqualTo(ComputePlatform.AI_STUDIO);
    assertThrows(IllegalArgumentException.class, () -> ComputePlatform.fromString(null));
    assertThrows(IllegalArgumentException.class, () -> ComputePlatform.fromString("   "));
    assertThrows(IllegalArgumentException.class, () -> ComputePlatform.fromString("aws_lambda"));
  }

  @Test
  public void testIsDefaultUniverseEndpoint() {
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint(null)).isTrue();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("")).isTrue();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("https://sqladmin.googleapis.com/"))
        .isTrue();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("  https://sqladmin.googleapis.com/  "))
        .isTrue();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("sqladmin.googleapis.com")).isTrue();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("googleapis.com")).isTrue();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("https://sqladmin.googleapis.com.:443"))
        .isTrue();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("https://sqladmin.s3nsapis.fr/"))
        .isFalse();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("  https://sqladmin.s3nsapis.fr/  "))
        .isFalse();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("https://notgoogleapis.com/"))
        .isFalse();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("http://localhost:8080/")).isFalse();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("http://sqladmin.googleapis.com/"))
        .isFalse();
    assertThat(
            TelemetryConstants.isDefaultUniverseEndpoint("https://sqladmin.googleapis.com:8443/"))
        .isFalse();
    assertThat(
            TelemetryConstants.isDefaultUniverseEndpoint("https://user@sqladmin.googleapis.com/"))
        .isFalse();
    assertThat(
            TelemetryConstants.isDefaultUniverseEndpoint(
                "https://evil.com\\@sqladmin.googleapis.com/"))
        .isFalse();
    assertThat(
            TelemetryConstants.isDefaultUniverseEndpoint(
                "https://sqladmin.googleapis.com/\r\nX-Injected: 1"))
        .isFalse();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("https://sqladmin.googleapis.com/\0"))
        .isFalse();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("https://..googleapis.com/")).isFalse();
    assertThat(TelemetryConstants.isDefaultUniverseEndpoint("https://sqladmin.googleapis.com:443/"))
        .isTrue();
  }

  @Test
  public void testDetectors() {
    assertThat(TelemetryConstants.detectDatabaseEngineType("MYSQL_8_0")).isEqualTo("mysql");
    assertThat(TelemetryConstants.detectDatabaseEngineType("POSTGRES_15")).isEqualTo("postgresql");
    assertThat(TelemetryConstants.detectDatabaseEngineType("SQLSERVER_2022_STANDARD"))
        .isEqualTo("sqlserver");
    assertThat(TelemetryConstants.detectDatabaseEngineType("OTHER")).isEqualTo("unknown");
    assertThat(TelemetryConstants.detectDatabaseEngineType(null)).isEqualTo("unknown");

    assertThat(TelemetryConstants.parseClientRegionFromZone("projects/123/zones/us-central1-a"))
        .isEqualTo("us-central1");
    assertThat(
            TelemetryConstants.parseClientRegionFromZone("  projects/123/zones/us-central1-a \n"))
        .isEqualTo("us-central1");
    assertThat(TelemetryConstants.parseClientRegionFromZone("europe-west4-b"))
        .isEqualTo("europe-west4");
    assertThat(TelemetryConstants.parseClientRegionFromZone(null)).isEqualTo("unknown");

    Map<String, String> env = new HashMap<>();
    assertThat(TelemetryConstants.detectComputePlatform(env::get, false)).isEqualTo("unknown");
    assertThat(TelemetryConstants.detectComputePlatform(env::get, true)).isEqualTo("gce");
    env.put("FUNCTION_NAME", "fn");
    assertThat(TelemetryConstants.detectComputePlatform(env::get, true))
        .isEqualTo("cloud_functions");
    env.put("GAE_SERVICE", "svc");
    assertThat(TelemetryConstants.detectComputePlatform(env::get, true)).isEqualTo("app_engine");
    env.put("K_SERVICE", "run");
    assertThat(TelemetryConstants.detectComputePlatform(env::get, true)).isEqualTo("cloud_run");
    env.put("KUBERNETES_SERVICE_HOST", "10.0.0.1");
    assertThat(TelemetryConstants.detectComputePlatform(env::get, true)).isEqualTo("gke");
  }

  @Test
  public void testClassifyDialErrorPrecedence() {
    assertClassified(
        TelemetryConstants.classifyDialError(null, false), "", TelemetryConstants.CONNECT_SUCCESS);
    assertClassified(
        TelemetryConstants.classifyDialError(new ResourceExhaustedException("quota"), true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_RESOURCE_EXHAUSTED);
    assertClassified(
        TelemetryConstants.classifyDialError(
            Status.RESOURCE_EXHAUSTED.withDescription("limit").asRuntimeException(), false),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_RESOURCE_EXHAUSTED);
    assertClassified(
        TelemetryConstants.classifyDialError(
            Status.PERMISSION_DENIED.withDescription("denied").asRuntimeException(), false),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_AUTH_ERROR);
    assertClassified(
        TelemetryConstants.classifyDialError(
            Status.UNAUTHENTICATED.withDescription("unauth").asRuntimeException(), false),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_AUTH_ERROR);
    assertClassified(
        TelemetryConstants.classifyDialError(
            Status.UNAVAILABLE.withDescription("down").asRuntimeException(), false),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_API_CALL_FAILED);
    assertClassified(
        TelemetryConstants.classifyDialError(
            Status.DEADLINE_EXCEEDED.withDescription("slow").asRuntimeException(), false),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_API_CALL_FAILED);

    GoogleJsonError rateLimit = new GoogleJsonError();
    GoogleJsonError.ErrorInfo info = new GoogleJsonError.ErrorInfo();
    info.setReason("rateLimitExceeded");
    rateLimit.setErrors(Collections.singletonList(info));
    GoogleJsonResponseException gjre403Rate =
        new GoogleJsonResponseException(
            new HttpResponseException.Builder(403, "Forbidden", new HttpHeaders()), rateLimit);
    assertClassified(
        TelemetryConstants.classifyDialError(gjre403Rate, true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_RESOURCE_EXHAUSTED);

    HttpResponseException http403 =
        new HttpResponseException.Builder(403, "Forbidden", new HttpHeaders()).build();
    assertClassified(
        TelemetryConstants.classifyDialError(http403, true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_AUTH_ERROR);
    HttpResponseException http429 =
        new HttpResponseException.Builder(429, "Too Many Requests", new HttpHeaders()).build();
    assertClassified(
        TelemetryConstants.classifyDialError(http429, true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_RESOURCE_EXHAUSTED);

    assertClassified(
        TelemetryConstants.classifyDialError(new IllegalArgumentException("bad"), true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_USER_ERROR);
    assertClassified(
        TelemetryConstants.classifyDialError(
            new IllegalArgumentException("DNS TXT lookup failed", new NameNotFoundException("nx")),
            true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_DNS_LOOKUP_ERROR);
    assertClassified(
        TelemetryConstants.classifyDialError(
            new IllegalStateException("Error refreshing credentials com.example.Creds"), true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_AUTH_ERROR);
    assertClassified(
        TelemetryConstants.classifyDialError(
            new IllegalStateException("Access Token has length of zero"), true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_AUTH_ERROR);
    assertClassified(
        TelemetryConstants.classifyDialError(new UnknownHostException("no-host"), true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_DNS_LOOKUP_ERROR);
    assertClassified(
        TelemetryConstants.classifyDialError(new NameNotFoundException("nxdomain"), true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_DNS_LOOKUP_ERROR);
    assertClassified(
        TelemetryConstants.classifyDialError(new IOException("refresh failed"), true),
        TelemetryConstants.PART_CLIENT_TO_PROXY,
        TelemetryConstants.STATUS_REFRESH_FAILED_ERROR);
    assertClassified(
        TelemetryConstants.classifyDialError(new IOException("tcp reset"), false),
        TelemetryConstants.UNKNOWN_VALUE,
        TelemetryConstants.STATUS_UNKNOWN_ERROR);
  }

  private static void assertClassified(
      TelemetryConstants.ClassifiedError got, String part, String status) {
    assertThat(got.connectionPart).isEqualTo(part);
    assertThat(got.status).isEqualTo(status);
  }

  @Test
  public void testProjectProviderExportsAllFiveMetricsWithResourceLabelsAndBounds() {
    TelemetryManager.ProjectProvider provider =
        new TelemetryManager.ProjectProvider(
            "my-proj",
            metricClient,
            executor,
            "uid-123",
            "billing-app",
            "us-central1",
            "gke",
            "1.31.3",
            "sa@my-proj.iam.gserviceaccount.com",
            TimeUnit.MINUTES.toMillis(10));

    MetricRecorder mr = provider.createRecorder("my-proj", "us-central1", "my-inst", "postgresql");
    MetricAttributes ok = MetricAttributes.success(AuthType.IAM, IpType.PRIVATE);
    mr.recordOpenConnection(ok);
    mr.recordConnectLatencies(ok, 42.5);
    mr.recordOpenConnectionCount(ok);
    mr.recordClosedConnection(ok);
    mr.recordClosedConnectionCount(ok);
    mr.recordConnectionDuration(ok, 12.25);

    assertThat(provider.shutdown().join(5, TimeUnit.SECONDS).isSuccess()).isTrue();
    assertThat(fakeService.requests).isNotEmpty();

    Map<String, TimeSeries> byType = new HashMap<>();
    for (CreateTimeSeriesRequest req : fakeService.requests) {
      assertThat(req.getName()).isEqualTo("projects/my-proj");
      for (TimeSeries ts : req.getTimeSeriesList()) {
        byType.put(ts.getMetric().getType(), ts);
      }
    }

    assertThat(byType.keySet())
        .containsExactly(
            "cloudsql.googleapis.com/client/connector/open_connection_count",
            "cloudsql.googleapis.com/client/connector/connect_latencies",
            "cloudsql.googleapis.com/client/connector/open_connections",
            "cloudsql.googleapis.com/client/connector/closed_connection_count",
            "cloudsql.googleapis.com/client/connector/connection_durations");

    for (TimeSeries ts : byType.values()) {
      assertThat(ts.getResource().getType()).isEqualTo("cloudsql.googleapis.com/InstanceClient");
      Map<String, String> res = ts.getResource().getLabelsMap();
      assertThat(res).containsEntry("resource_container", "my-proj");
      assertThat(res).containsEntry("resource_id", "my-proj:my-inst");
      assertThat(res).containsEntry("client_uid", "uid-123");
      assertThat(res).containsEntry("application_name", "billing-app");
      assertThat(res).containsEntry("region", "us-central1");
      assertThat(res).containsEntry("client_region", "us-central1");
      assertThat(res).containsEntry("compute_platform", "gke");
      assertThat(res).containsEntry("connector_type", "java");
      assertThat(res).containsEntry("connector_version", "1.31.3");
      assertThat(res).containsEntry("database_engine_type", "postgresql");
      assertThat(res).hasSize(10);
    }

    TimeSeries openConn = byType.get("cloudsql.googleapis.com/client/connector/open_connections");
    assertThat(openConn.getMetricKind()).isEqualTo(MetricDescriptor.MetricKind.GAUGE);
    assertThat(openConn.getPoints(0).getInterval().hasStartTime()).isFalse();
    assertThat(openConn.getPoints(0).getValue().getInt64Value()).isEqualTo(0L);

    TimeSeries openCount =
        byType.get("cloudsql.googleapis.com/client/connector/open_connection_count");
    assertThat(openCount.getMetricKind()).isEqualTo(MetricDescriptor.MetricKind.CUMULATIVE);
    assertThat(openCount.getPoints(0).getInterval().hasStartTime()).isTrue();
    assertThat(openCount.getMetric().getLabelsMap()).containsEntry("instance_auth_type", "iam");
    assertThat(openCount.getMetric().getLabelsMap()).containsEntry("instance_ip_type", "private");
    assertThat(openCount.getMetric().getLabelsMap()).containsEntry("connection_part", "");
    assertThat(openCount.getMetric().getLabelsMap()).containsEntry("status", "success");

    TimeSeries latTs = byType.get("cloudsql.googleapis.com/client/connector/connect_latencies");
    assertThat(
            latTs
                .getPoints(0)
                .getValue()
                .getDistributionValue()
                .getBucketOptions()
                .getExplicitBuckets()
                .getBoundsList())
        .hasSize(20);

    TimeSeries durTs = byType.get("cloudsql.googleapis.com/client/connector/connection_durations");
    assertThat(
            durTs
                .getPoints(0)
                .getValue()
                .getDistributionValue()
                .getBucketOptions()
                .getExplicitBuckets()
                .getBoundsList())
        .hasSize(50);
  }

  @Test
  public void testExporterBatchesOver200TimeSeries() {
    TelemetryManager.ProjectProvider provider =
        new TelemetryManager.ProjectProvider(
            "my-proj",
            metricClient,
            executor,
            "uid-batch",
            "",
            "unknown",
            "unknown",
            "1.31.3",
            "",
            TimeUnit.MINUTES.toMillis(10));

    // Create 205 distinct resource_id series on open_connection_count.
    for (int i = 0; i < 205; i++) {
      MetricRecorder mr = provider.createRecorder("my-proj", "us-central1", "inst-" + i, "mysql");
      mr.recordOpenConnectionCount(MetricAttributes.success(AuthType.PASSWORD, IpType.PUBLIC));
    }

    assertThat(provider.shutdown().join(5, TimeUnit.SECONDS).isSuccess()).isTrue();
    assertThat(fakeService.requests.size()).isAtLeast(2);
    int totalSeries = 0;
    for (CreateTimeSeriesRequest req : fakeService.requests) {
      assertThat(req.getTimeSeriesCount()).isAtMost(TelemetryConstants.MAX_BATCH_WRITE);
      totalSeries += req.getTimeSeriesCount();
    }
    assertThat(totalSeries).isEqualTo(205);
  }

  @Test
  public void testExporterBackoffPermanentWarningAndHints() {
    List<String> warnings = new ArrayList<>();
    ServiceTimeSeriesExporter.warnSink = warnings::add;
    ServiceTimeSeriesExporter exporter =
        new ServiceTimeSeriesExporter(
            "my-proj",
            metricClient,
            "sa@my-proj.iam.gserviceaccount.com",
            1_000L,
            4_000L,
            200L,
            800L);

    // 1. Permanent PERMISSION_DENIED sets initial permanent backoff and emits warning ONCE.
    StatusRuntimeException denied =
        Status.PERMISSION_DENIED.withDescription("permission denied").asRuntimeException();
    exporter.handleExportError(denied);
    assertThat(exporter.getBackoffMsForTests()).isEqualTo(1_000L);
    assertThat(warnings).hasSize(1);
    assertThat(warnings.get(0)).doesNotContain("\n");
    assertThat(warnings.get(0)).contains("roles/monitoring.metricWriter");
    assertThat(warnings.get(0)).contains("sa@my-proj.iam.gserviceaccount.com");
    assertThat(warnings.get(0)).contains("cloudSqlEnableBuiltInMetrics=false");

    // Second permanent failure doubles backoff and does NOT warn again.
    exporter.handleExportError(denied);
    assertThat(exporter.getBackoffMsForTests()).isEqualTo(2_000L);
    assertThat(warnings).hasSize(1);

    // 2. Transient UNAVAILABLE resets tier to transient backoff.
    exporter.handleExportError(Status.UNAVAILABLE.withDescription("down").asRuntimeException());
    assertThat(exporter.getBackoffMsForTests()).isEqualTo(200L);

    // 3. Benign CANCELLED and 30s write-too-frequent do not change backoff.
    exporter.handleExportError(Status.CANCELLED.withDescription("ctx").asRuntimeException());
    assertThat(exporter.getBackoffMsForTests()).isEqualTo(200L);
    exporter.handleExportError(
        Status.INVALID_ARGUMENT
            .withDescription(
                "One or more TimeSeries could not be written: points must be written more"
                    + " frequently than the maximum sampling period")
            .asRuntimeException());
    assertThat(exporter.getBackoffMsForTests()).isEqualTo(200L);

    // 4. All 4 remediation hints.
    ErrorDetails scopeDetails =
        ErrorDetails.builder()
            .setRawErrorMessages(
                Collections.singletonList(
                    Any.pack(
                        ErrorInfo.newBuilder()
                            .setReason("ACCESS_TOKEN_SCOPE_INSUFFICIENT")
                            .build())))
            .build();
    Exception scopeErr =
        ApiExceptionFactory.createException(
            "insufficient",
            null,
            GrpcStatusCode.of(Status.Code.PERMISSION_DENIED),
            false,
            scopeDetails);
    String scopeHint =
        exporter.remediationHint(
            scopeErr, TelemetryConstants.collectChain(scopeErr), Status.Code.PERMISSION_DENIED);
    assertThat(scopeHint).contains(TelemetryConstants.MONITORING_WRITE_SCOPE);

    ErrorDetails disabledDetails =
        ErrorDetails.builder()
            .setRawErrorMessages(
                Collections.singletonList(
                    Any.pack(
                        ErrorInfo.newBuilder()
                            .setReason("SERVICE_DISABLED")
                            .putMetadata("containerInfo", "billing-proj-42")
                            .build())))
            .build();
    Exception disabledErr =
        ApiExceptionFactory.createException(
            "disabled",
            null,
            GrpcStatusCode.of(Status.Code.PERMISSION_DENIED),
            false,
            disabledDetails);
    String disabledHint =
        exporter.remediationHint(
            disabledErr,
            TelemetryConstants.collectChain(disabledErr),
            Status.Code.PERMISSION_DENIED);
    assertThat(disabledHint).contains("monitoring.googleapis.com");
    assertThat(disabledHint).contains("billing-proj-42");

    StatusRuntimeException universeErr =
        Status.UNAUTHENTICATED
            .withDescription("configured universe domain mismatch")
            .asRuntimeException();
    String universeHint =
        exporter.remediationHint(
            universeErr, TelemetryConstants.collectChain(universeErr), Status.Code.UNAUTHENTICATED);
    assertThat(universeHint).contains("cloudSqlUniverseDomain");
  }

  @Test
  public void testInstrumentedSocketDoubleCloseIdempotent() throws Exception {
    AtomicInteger closedGauge = new AtomicInteger();
    AtomicInteger closedCount = new AtomicInteger();
    AtomicInteger durations = new AtomicInteger();
    MetricRecorder recorder =
        new MetricRecorder() {
          @Override
          public void recordOpenConnection(MetricAttributes attrs) {}

          @Override
          public void recordClosedConnection(MetricAttributes attrs) {
            closedGauge.incrementAndGet();
          }

          @Override
          public void recordClosedConnectionCount(MetricAttributes attrs) {
            closedCount.incrementAndGet();
          }

          @Override
          public void recordConnectLatencies(MetricAttributes attrs, double latencyMs) {}

          @Override
          public void recordConnectionDuration(MetricAttributes attrs, double durationSec) {
            durations.incrementAndGet();
          }

          @Override
          public void recordOpenConnectionCount(MetricAttributes attrs) {}

          @Override
          public MetricRecorder withDatabaseEngine(String databaseEngineType) {
            return this;
          }

          @Override
          public String getDatabaseEngine() {
            return TelemetryConstants.UNKNOWN_VALUE;
          }
        };
    InstrumentedSocket.Tracker tracker = new InstrumentedSocket.Tracker();
    SSLSocket delegate = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
    delegate.setUseClientMode(true);
    InstrumentedSocket wrapped =
        new InstrumentedSocket(
            delegate,
            recorder,
            MetricAttributes.success(AuthType.PASSWORD, IpType.PUBLIC),
            System.nanoTime(),
            tracker);

    assertThat(wrapped).isInstanceOf(SSLSocket.class);
    assertThat(wrapped.getUseClientMode()).isTrue();
    SSLParameters params = wrapped.getSSLParameters();
    assertThat(params).isNotNull();
    wrapped.setSSLParameters(params);
    assertThat(wrapped.getSupportedCipherSuites()).isNotEmpty();

    wrapped.close();
    wrapped.close();
    tracker.tick();
    assertThat(closedGauge.get()).isEqualTo(1);
    assertThat(closedCount.get()).isEqualTo(1);
    assertThat(durations.get()).isEqualTo(1);
  }

  @Test
  public void testDetectPrincipalImpersonatedAndGceMetadataGating() {
    GoogleCredentials source = GoogleCredentials.create(new AccessToken("tok", null));
    ImpersonatedCredentials impersonated =
        ImpersonatedCredentials.create(
            source, "target-sa@my-proj.iam.gserviceaccount.com", null, Collections.emptyList(), 60);
    AtomicBoolean metadataCalled = new AtomicBoolean(false);
    String principal =
        TelemetryConstants.detectPrincipal(
            impersonated,
            url -> {
              metadataCalled.set(true);
              return "gce-sa@my-proj.iam.gserviceaccount.com";
            },
            true);
    assertThat(principal).isEqualTo("target-sa@my-proj.iam.gserviceaccount.com");
    assertThat(metadataCalled.get()).isFalse();

    // Off-GCP must not query metadata even for ComputeEngineCredentials.
    ComputeEngineCredentials gceCreds = ComputeEngineCredentials.create();
    assertThat(
            TelemetryConstants.detectPrincipal(
                gceCreds,
                url -> {
                  metadataCalled.set(true);
                  return "gce-sa@my-proj.iam.gserviceaccount.com";
                },
                false))
        .isEmpty();
    assertThat(metadataCalled.get()).isFalse();

    // Non-GCE credentials on GCE must not query metadata email.
    assertThat(
            TelemetryConstants.detectPrincipal(
                source,
                url -> {
                  metadataCalled.set(true);
                  return "gce-sa@my-proj.iam.gserviceaccount.com";
                },
                true))
        .isEmpty();
    assertThat(metadataCalled.get()).isFalse();

    // ComputeEngineCredentials on GCE queries metadata email.
    assertThat(
            TelemetryConstants.detectPrincipal(
                gceCreds,
                url -> {
                  metadataCalled.set(true);
                  return "gce-sa@my-proj.iam.gserviceaccount.com";
                },
                true))
        .isEqualTo("gce-sa@my-proj.iam.gserviceaccount.com");
    assertThat(metadataCalled.get()).isTrue();
  }

  @Test
  public void testExporterNegativeNanoTimeDoesNotSuppressExportsAndBackoffExpires() {
    AtomicLong fakeNanoTime = new AtomicLong(-10_000_000_000L);
    ServiceTimeSeriesExporter exporter =
        new ServiceTimeSeriesExporter(
            "my-proj",
            metricClient,
            "sa@my-proj.iam.gserviceaccount.com",
            1_000L,
            4_000L,
            100L,
            400L,
            fakeNanoTime::get);

    MetricData sampleMetric =
        ImmutableMetricData.createLongSum(
            Resource.empty(),
            InstrumentationScopeInfo.empty(),
            TelemetryConstants.OPEN_CONNECTION_COUNT,
            "",
            TelemetryConstants.UNIT_COUNT,
            ImmutableSumData.create(
                true,
                AggregationTemporality.CUMULATIVE,
                Collections.singletonList(
                    ImmutableLongPointData.create(
                        1_000_000_000L,
                        1_000_000_000L,
                        Attributes.of(
                            AttributeKey.stringKey(TelemetryConstants.RESOURCE_CONTAINER),
                            "my-proj",
                            AttributeKey.stringKey(TelemetryConstants.RESOURCE_ID),
                            "my-proj:my-inst",
                            AttributeKey.stringKey(TelemetryConstants.STATUS),
                            TelemetryConstants.CONNECT_SUCCESS),
                        1L))));

    // Before any error, negative System.nanoTime() must NOT suppress exports.
    assertThat(exporter.export(Collections.singletonList(sampleMetric)).isSuccess()).isTrue();
    assertThat(fakeService.requests).hasSize(1);
    // Same-ms cumulative interval must advance endTime rather than shifting startTime backwards.
    TimeSeries written = fakeService.requests.get(0).getTimeSeries(0);
    assertThat(written.getPoints(0).getInterval().getStartTime().getSeconds()).isEqualTo(1L);
    assertThat(written.getPoints(0).getInterval().getStartTime().getNanos()).isEqualTo(0);
    assertThat(written.getPoints(0).getInterval().getEndTime().getSeconds()).isEqualTo(1L);
    assertThat(written.getPoints(0).getInterval().getEndTime().getNanos()).isEqualTo(1_000_000);

    // UNAUTHENTICATED wrapping SocketTimeoutException must use transient backoff (100ms).
    StatusRuntimeException unauthTimeout =
        Status.UNAUTHENTICATED
            .withDescription("token timeout")
            .withCause(new SocketTimeoutException("read timed out"))
            .asRuntimeException();
    exporter.handleExportError(unauthTimeout);
    assertThat(exporter.getBackoffMsForTests()).isEqualTo(100L);

    // While within backoff window (still negative nanoTime), exports are suppressed.
    exporter.export(Collections.singletonList(sampleMetric));
    assertThat(fakeService.requests).hasSize(1);

    // Advance past max jittered transient backoff (120ms -> advance 200ms) -> export resumes.
    fakeNanoTime.addAndGet(TimeUnit.MILLISECONDS.toNanos(200L));
    exporter.export(Collections.singletonList(sampleMetric));
    assertThat(fakeService.requests).hasSize(2);

    // Wrapped InterruptedException restores thread interrupt status and does not trigger backoff.
    try {
      exporter.handleExportError(new RuntimeException("wrapped", new InterruptedException("stop")));
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      assertThat(exporter.getBackoffMsForTests()).isEqualTo(0L);
    } finally {
      Thread.interrupted(); // clear interrupt flag for test runner
    }
  }

  @Test
  public void testImmutableInstanceRecorderEngineUpgradePreservesOpenConnectionsPairing() {
    TelemetryManager.clientFactoryOverride =
        (creds, universeDomain, quotaProject, userAgent) -> metricClient;
    TelemetryManager.metadataFetcherOverride = url -> null;

    TelemetryManager manager =
        new TelemetryManager(
            new ConnectorConfig.Builder().build(),
            new StubCredentialFactory(),
            "ua",
            "1.31.3",
            k -> null);
    CloudSqlInstanceName instanceName = new CloudSqlInstanceName("my-proj:us-central1:my-inst");
    MetricAttributes attrs = MetricAttributes.success(AuthType.PASSWORD, IpType.PUBLIC);

    // Open first connection while database engine is still "unknown".
    MetricRecorder unknownRecorder =
        manager.getRecorder(instanceName, TelemetryConstants.UNKNOWN_VALUE);
    assertThat(unknownRecorder.getDatabaseEngine()).isEqualTo(TelemetryConstants.UNKNOWN_VALUE);
    unknownRecorder.recordOpenConnection(attrs);

    // Discover real engine -> cached recorder is replaced with a new immutable instance.
    MetricRecorder pgRecorder =
        manager.getRecorder(instanceName, TelemetryConstants.ENGINE_POSTGRESQL);
    assertThat(pgRecorder).isNotSameInstanceAs(unknownRecorder);
    assertThat(pgRecorder.getDatabaseEngine()).isEqualTo(TelemetryConstants.ENGINE_POSTGRESQL);
    assertThat(unknownRecorder.getDatabaseEngine()).isEqualTo(TelemetryConstants.UNKNOWN_VALUE);

    // Open second connection on "postgresql", then close both connections on their own recorders.
    pgRecorder.recordOpenConnection(attrs);
    unknownRecorder.recordClosedConnection(attrs);
    pgRecorder.recordClosedConnection(attrs);

    manager.shutdown();

    Map<String, Long> openConnsByEngine = new HashMap<>();
    for (CreateTimeSeriesRequest req : fakeService.requests) {
      for (TimeSeries ts : req.getTimeSeriesList()) {
        if ((TelemetryConstants.METRIC_PREFIX + "/" + TelemetryConstants.OPEN_CONNECTIONS)
            .equals(ts.getMetric().getType())) {
          String engine = ts.getResource().getLabelsMap().get("database_engine_type");
          openConnsByEngine.put(engine, ts.getPoints(0).getValue().getInt64Value());
        }
      }
    }
    assertThat(openConnsByEngine).containsEntry("unknown", 0L);
    assertThat(openConnsByEngine).containsEntry("postgresql", 0L);
  }

  private static void createAbandonedInstrumentedSocket(
      MetricRecorder recorder, InstrumentedSocket.Tracker tracker) throws Exception {
    SSLSocket delegate = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
    new InstrumentedSocket(
        delegate,
        recorder,
        MetricAttributes.success(AuthType.PASSWORD, IpType.PUBLIC),
        System.nanoTime(),
        tracker);
  }

  @Test
  public void testInstrumentedSocketTrackerReapsAbandonedSocket() throws Exception {
    AtomicInteger openGauge = new AtomicInteger();
    AtomicInteger closedCount = new AtomicInteger();
    AtomicInteger durations = new AtomicInteger();
    MetricRecorder recorder =
        new MetricRecorder() {
          @Override
          public MetricRecorder withDatabaseEngine(String databaseEngineType) {
            return this;
          }

          @Override
          public String getDatabaseEngine() {
            return TelemetryConstants.ENGINE_POSTGRESQL;
          }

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
            closedCount.incrementAndGet();
          }

          @Override
          public void recordConnectLatencies(MetricAttributes attrs, double latencyMs) {}

          @Override
          public void recordConnectionDuration(MetricAttributes attrs, double durationSec) {
            durations.incrementAndGet();
          }

          @Override
          public void recordOpenConnectionCount(MetricAttributes attrs) {}
        };

    InstrumentedSocket.Tracker tracker = new InstrumentedSocket.Tracker();
    createAbandonedInstrumentedSocket(recorder, tracker);
    assertThat(openGauge.get()).isEqualTo(1);

    for (int i = 0; i < 40 && openGauge.get() > 0; i++) {
      System.gc();
      Thread.sleep(25);
      tracker.tick();
    }

    assertThat(openGauge.get()).isEqualTo(0);
    assertThat(closedCount.get()).isEqualTo(1);
    assertThat(durations.get()).isEqualTo(1);
  }

  @Test
  public void testSanitizeForLogAndClientRegionValidation() {
    assertThat(
            TelemetryConstants.sanitizeForLog(
                "bad\r\n\u001B[31minjected\u001B[0m\u0007\u2028\u2029text"))
        .isEqualTo("bad injectedtext");
    assertThat(TelemetryConstants.parseClientRegionFromZone("../evil-a")).isEqualTo("unknown");
    assertThat(TelemetryConstants.parseClientRegionFromZone("us_central1-a")).isEqualTo("unknown");
    assertThat(TelemetryConstants.parseClientRegionFromZone("123-region-a")).isEqualTo("unknown");
    assertThat(TelemetryConstants.parseClientRegionFromZone("us-central1\r\ninjected-a"))
        .isEqualTo("unknown");
    StringBuilder tooLong = new StringBuilder("a");
    for (int i = 0; i < 65; i++) {
      tooLong.append('b');
    }
    assertThat(TelemetryConstants.parseClientRegionFromZone(tooLong + "-a")).isEqualTo("unknown");
  }

  @Test
  public void testExporterFiltersOverflowMissingResourceIdAndUnknownLabels() {
    ServiceTimeSeriesExporter exporter =
        new ServiceTimeSeriesExporter(
            "my-proj", metricClient, "sa@my-proj.iam.gserviceaccount.com");
    MetricData metricData =
        ImmutableMetricData.createLongSum(
            Resource.empty(),
            InstrumentationScopeInfo.empty(),
            TelemetryConstants.OPEN_CONNECTION_COUNT,
            "",
            TelemetryConstants.UNIT_COUNT,
            ImmutableSumData.create(
                true,
                AggregationTemporality.CUMULATIVE,
                Arrays.asList(
                    // 1. Overflow point must be dropped.
                    ImmutableLongPointData.create(
                        1_000_000_000L,
                        2_000_000_000L,
                        Attributes.of(
                            AttributeKey.stringKey(TelemetryConstants.RESOURCE_ID),
                            "my-proj:my-inst",
                            AttributeKey.booleanKey(TelemetryConstants.OTEL_METRIC_OVERFLOW_KEY),
                            true),
                        1L),
                    // 2. Point missing resource_id must be dropped.
                    ImmutableLongPointData.create(
                        1_000_000_000L,
                        2_000_000_000L,
                        Attributes.of(
                            AttributeKey.stringKey(TelemetryConstants.STATUS),
                            TelemetryConstants.CONNECT_SUCCESS),
                        1L),
                    // 3. Valid point keeps allowlisted labels and strips unknown labels.
                    ImmutableLongPointData.create(
                        1_000_000_000L,
                        2_000_000_000L,
                        Attributes.of(
                            AttributeKey.stringKey(TelemetryConstants.RESOURCE_ID),
                            "my-proj:my-inst",
                            AttributeKey.stringKey(TelemetryConstants.STATUS),
                            TelemetryConstants.CONNECT_SUCCESS,
                            AttributeKey.stringKey("rogue_label"),
                            "evil"),
                        1L))));

    List<TimeSeries> series = exporter.toTimeSeries(Collections.singletonList(metricData));
    assertThat(series).hasSize(1);
    assertThat(series.get(0).getResource().getLabelsMap())
        .containsEntry("resource_id", "my-proj:my-inst");
    assertThat(series.get(0).getMetric().getLabelsMap()).containsEntry("status", "success");
    assertThat(series.get(0).getMetric().getLabelsMap()).doesNotContainKey("rogue_label");
  }

  @SuppressWarnings("deprecation")
  @Test
  public void testMonitoringSettingsPreservesUserAgentQuotaProjectAndApiClientHeaders()
      throws Exception {
    TelemetryManager.clientFactoryOverride =
        (creds, universeDomain, quotaProject, userAgent) -> metricClient;
    TelemetryManager.metadataFetcherOverride = url -> null;

    ConnectorConfig cfg =
        new ConnectorConfig.Builder().withAdminQuotaProject("quota-proj-123").build();
    TelemetryManager manager =
        new TelemetryManager(
            cfg,
            new StubCredentialFactory(),
            "cloud-sql-java-connector/1.31.3",
            "1.31.3",
            k -> null);
    try {
      MetricServiceSettings settings =
          manager.buildMonitoringSettings(GoogleCredentials.create(new AccessToken("tok", null)));
      TransportChannelProvider realProvider = settings.getTransportChannelProvider();
      assertThat(realProvider.needsHeaders()).isTrue();
      assertThat(settings.getQuotaProjectId()).isEqualTo("quota-proj-123");

      // Wrap the real provider's needsHeaders() contract to capture the exact merged headers map
      // that GAX ClientContext passes to TransportChannelProvider#withHeaders(...).
      AtomicReference<Map<String, String>> capturedHeaders = new AtomicReference<>();
      TransportChannelProvider capturingProvider =
          new TransportChannelProvider() {
            @Override
            public boolean shouldAutoClose() {
              return true;
            }

            @Override
            public boolean needsExecutor() {
              return false;
            }

            @Override
            public TransportChannelProvider withExecutor(ScheduledExecutorService exec) {
              return this;
            }

            @Override
            public TransportChannelProvider withExecutor(Executor exec) {
              return this;
            }

            @Override
            public boolean needsHeaders() {
              return realProvider.needsHeaders();
            }

            @Override
            public TransportChannelProvider withHeaders(Map<String, String> headers) {
              capturedHeaders.set(new HashMap<>(headers));
              return this;
            }

            @Override
            public boolean needsEndpoint() {
              return false;
            }

            @Override
            public TransportChannelProvider withEndpoint(String endpoint) {
              return this;
            }

            @Override
            public boolean acceptsPoolSize() {
              return false;
            }

            @Override
            public TransportChannelProvider withPoolSize(int size) {
              return this;
            }

            @Override
            public TransportChannel getTransportChannel() {
              return GrpcTransportChannel.create(
                  grpcCleanup.register(
                      InProcessChannelBuilder.forName(InProcessServerBuilder.generateName())
                          .directExecutor()
                          .build()));
            }

            @Override
            public String getTransportName() {
              return realProvider.getTransportName();
            }

            @Override
            public boolean needsCredentials() {
              return false;
            }

            @Override
            public TransportChannelProvider withCredentials(Credentials creds) {
              return this;
            }
          };

      ClientContext ctx =
          ClientContext.create(
              settings.toBuilder().setTransportChannelProvider(capturingProvider).build());
      try {
        Map<String, String> merged = capturedHeaders.get();
        assertThat(merged).isNotNull();
        assertThat(merged).containsEntry("user-agent", "cloud-sql-java-connector/1.31.3");
        assertThat(merged).containsEntry("x-goog-user-project", "quota-proj-123");
        assertThat(merged).containsKey("x-goog-api-client");
        assertThat(merged.get("x-goog-api-client")).isNotEmpty();
      } finally {
        for (BackgroundResource resource : ctx.getBackgroundResources()) {
          resource.close();
        }
        ctx.getTransportChannel().close();
      }
    } finally {
      manager.shutdown();
    }
  }

  @Test
  public void testEarlyNonBlockingRecorderBuffersAndReplaysOnceInitCompletes() throws Exception {
    CountDownLatch initGate = new CountDownLatch(1);
    TelemetryManager.clientFactoryOverride =
        (creds, universeDomain, quotaProject, userAgent) -> {
          try {
            initGate.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
          }
          return metricClient;
        };
    TelemetryManager.metadataFetcherOverride = url -> null;

    TelemetryManager manager =
        new TelemetryManager(
            new ConnectorConfig.Builder().withApplicationName("r2dbc-startup").build(),
            new StubCredentialFactory(),
            "ua",
            "1.31.3",
            k -> null);
    CloudSqlInstanceName instanceName = new CloudSqlInstanceName("my-proj:us-central1:my-inst");
    MetricAttributes ok = MetricAttributes.success(AuthType.IAM, IpType.PRIVATE);

    // Non-blocking getRecorder returns immediately while async init is blocked on initGate.
    MetricRecorder earlyRecorder =
        manager.getRecorder(instanceName, TelemetryConstants.ENGINE_POSTGRESQL, false);
    assertThat(earlyRecorder).isNotSameInstanceAs(NullMetricRecorder.INSTANCE);
    earlyRecorder.recordOpenConnection(ok);
    earlyRecorder.recordConnectLatencies(ok, 15.0);
    earlyRecorder.recordOpenConnectionCount(ok);
    earlyRecorder.recordClosedConnection(ok);
    earlyRecorder.recordClosedConnectionCount(ok);
    earlyRecorder.recordConnectionDuration(ok, 2.5);

    // Release initGate and shut down -> buffered metrics must replay and export all 5 metrics once.
    initGate.countDown();
    manager.awaitInitialization(5000L);
    manager.shutdown();

    Map<String, List<TimeSeries>> byType = new HashMap<>();
    for (CreateTimeSeriesRequest req : fakeService.requests) {
      for (TimeSeries ts : req.getTimeSeriesList()) {
        byType.computeIfAbsent(ts.getMetric().getType(), k -> new ArrayList<>()).add(ts);
      }
    }
    assertThat(byType.keySet())
        .containsExactly(
            "cloudsql.googleapis.com/client/connector/open_connection_count",
            "cloudsql.googleapis.com/client/connector/connect_latencies",
            "cloudsql.googleapis.com/client/connector/open_connections",
            "cloudsql.googleapis.com/client/connector/closed_connection_count",
            "cloudsql.googleapis.com/client/connector/connection_durations");
    for (Map.Entry<String, List<TimeSeries>> entry : byType.entrySet()) {
      assertThat(entry.getValue()).hasSize(1);
    }
    assertThat(
            byType
                .get("cloudsql.googleapis.com/client/connector/open_connections")
                .get(0)
                .getPoints(0)
                .getValue()
                .getInt64Value())
        .isEqualTo(0L);
    assertThat(
            byType
                .get("cloudsql.googleapis.com/client/connector/open_connection_count")
                .get(0)
                .getPoints(0)
                .getValue()
                .getInt64Value())
        .isEqualTo(1L);
    assertThat(
            byType
                .get("cloudsql.googleapis.com/client/connector/closed_connection_count")
                .get(0)
                .getPoints(0)
                .getValue()
                .getInt64Value())
        .isEqualTo(1L);
    assertThat(
            byType
                .get("cloudsql.googleapis.com/client/connector/connect_latencies")
                .get(0)
                .getPoints(0)
                .getValue()
                .getDistributionValue()
                .getCount())
        .isEqualTo(1L);
    assertThat(
            byType
                .get("cloudsql.googleapis.com/client/connector/connection_durations")
                .get(0)
                .getPoints(0)
                .getValue()
                .getDistributionValue()
                .getCount())
        .isEqualTo(1L);
  }

  @Test
  public void testPendingRecorderHighVolumeOverflowPreservesOpenConnectionsBalance()
      throws Exception {
    CountDownLatch initGate = new CountDownLatch(1);
    TelemetryManager.clientFactoryOverride =
        (creds, universeDomain, quotaProject, userAgent) -> {
          try {
            initGate.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
          }
          return metricClient;
        };
    TelemetryManager.metadataFetcherOverride = url -> null;

    TelemetryManager manager =
        new TelemetryManager(
            new ConnectorConfig.Builder().withApplicationName("high-volume-startup").build(),
            new StubCredentialFactory(),
            "ua",
            "1.31.3",
            k -> null);
    CloudSqlInstanceName instanceName = new CloudSqlInstanceName("my-proj:us-central1:my-inst");
    MetricAttributes ok = MetricAttributes.success(AuthType.PASSWORD, IpType.PUBLIC);

    MetricRecorder earlyRecorder =
        manager.getRecorder(instanceName, TelemetryConstants.ENGINE_POSTGRESQL, false);

    // Perform 300 cold opens while async init is still in flight (exceeding the 256 histogram cap),
    // then resolve init and perform all 300 closes. open_connections must balance to exactly 0.
    int totalConns = 300;
    for (int i = 0; i < totalConns; i++) {
      earlyRecorder.recordOpenConnection(ok);
      earlyRecorder.recordConnectLatencies(ok, 10.0);
      earlyRecorder.recordOpenConnectionCount(ok);
    }

    initGate.countDown();
    manager.awaitInitialization(5000L);

    for (int i = 0; i < totalConns; i++) {
      earlyRecorder.recordClosedConnection(ok);
      earlyRecorder.recordClosedConnectionCount(ok);
      earlyRecorder.recordConnectionDuration(ok, 1.5);
    }
    manager.shutdown();

    Map<String, List<TimeSeries>> byType = new HashMap<>();
    for (CreateTimeSeriesRequest req : fakeService.requests) {
      for (TimeSeries ts : req.getTimeSeriesList()) {
        byType.computeIfAbsent(ts.getMetric().getType(), k -> new ArrayList<>()).add(ts);
      }
    }
    assertThat(byType.get("cloudsql.googleapis.com/client/connector/open_connections")).hasSize(1);
    assertThat(
            byType
                .get("cloudsql.googleapis.com/client/connector/open_connections")
                .get(0)
                .getPoints(0)
                .getValue()
                .getInt64Value())
        .isEqualTo(0L);
    assertThat(
            byType
                .get("cloudsql.googleapis.com/client/connector/open_connection_count")
                .get(0)
                .getPoints(0)
                .getValue()
                .getInt64Value())
        .isEqualTo((long) totalConns);
    assertThat(
            byType
                .get("cloudsql.googleapis.com/client/connector/closed_connection_count")
                .get(0)
                .getPoints(0)
                .getValue()
                .getInt64Value())
        .isEqualTo((long) totalConns);
    // Raw histogram samples buffered before resolve() are capped at MAX_PENDING_HISTOGRAM_SAMPLES.
    assertThat(
            byType
                .get("cloudsql.googleapis.com/client/connector/connect_latencies")
                .get(0)
                .getPoints(0)
                .getValue()
                .getDistributionValue()
                .getCount())
        .isEqualTo((long) TelemetryConstants.MAX_PENDING_HISTOGRAM_SAMPLES);
    // Post-resolve duration samples are recorded directly onto the real recorder without capping.
    assertThat(
            byType
                .get("cloudsql.googleapis.com/client/connector/connection_durations")
                .get(0)
                .getPoints(0)
                .getValue()
                .getDistributionValue()
                .getCount())
        .isEqualTo((long) totalConns);
  }

  @Test
  public void testExporterMultiBatchPerBatchRemainingTimeoutAndTailSkipNoBackoff() {
    AtomicLong fakeNanoTime = new AtomicLong(1_000_000_000L);
    ServiceTimeSeriesExporter exporter =
        new ServiceTimeSeriesExporter(
            "my-proj",
            metricClient,
            "sa@my-proj.iam.gserviceaccount.com",
            1_000L,
            4_000L,
            200L,
            800L,
            fakeNanoTime::get);

    List<LongPointData> points = new ArrayList<>();
    for (int i = 0; i < 250; i++) {
      points.add(
          ImmutableLongPointData.create(
              1_000_000_000L,
              2_000_000_000L,
              Attributes.of(
                  AttributeKey.stringKey(TelemetryConstants.RESOURCE_CONTAINER),
                  "my-proj",
                  AttributeKey.stringKey(TelemetryConstants.RESOURCE_ID),
                  "my-proj:inst-" + i,
                  AttributeKey.stringKey(TelemetryConstants.STATUS),
                  TelemetryConstants.CONNECT_SUCCESS),
              1L));
    }
    MetricData twoBatchMetric =
        ImmutableMetricData.createLongSum(
            Resource.empty(),
            InstrumentationScopeInfo.empty(),
            TelemetryConstants.OPEN_CONNECTION_COUNT,
            "",
            TelemetryConstants.UNIT_COUNT,
            ImmutableSumData.create(true, AggregationTemporality.CUMULATIVE, points));

    // Part 1: Batch 1 consumes 14.5s of the 15s budget -> Batch 2 receives remaining ~500ms
    // timeout.
    fakeService.onRequest.set(
        () -> {
          if (fakeService.requests.size() == 1) {
            fakeNanoTime.addAndGet(TimeUnit.MILLISECONDS.toNanos(14_500L));
          }
        });
    assertThat(exporter.export(Collections.singletonList(twoBatchMetric)).isSuccess()).isTrue();
    assertThat(fakeService.requests).hasSize(2);
    assertThat(fakeService.observedDeadlinesRemainingMs).hasSize(2);
    assertThat(fakeService.observedDeadlinesRemainingMs.get(0)).isGreaterThan(10_000L);
    assertThat(fakeService.observedDeadlinesRemainingMs.get(1)).isAtMost(1_000L);
    assertThat(exporter.getBackoffMsForTests()).isEqualTo(0L);

    // Part 2: Batch 1 exceeds the 15s budget -> Batch 2 is skipped without triggering backoff.
    fakeService.requests.clear();
    fakeService.observedDeadlinesRemainingMs.clear();
    fakeService.onRequest.set(() -> fakeNanoTime.addAndGet(TimeUnit.MILLISECONDS.toNanos(16_000L)));
    assertThat(exporter.export(Collections.singletonList(twoBatchMetric)).isSuccess()).isTrue();
    assertThat(fakeService.requests).hasSize(1);
    assertThat(exporter.getBackoffMsForTests()).isEqualTo(0L);
  }

  @Test
  public void testGceCrossUniverseMismatchDisablesMetrics() {
    AtomicBoolean clientCreated = new AtomicBoolean(false);
    TelemetryManager.clientFactoryOverride =
        (creds, universeDomain, quotaProject, userAgent) -> {
          clientCreated.set(true);
          return metricClient;
        };
    TelemetryManager.metadataFetcherOverride =
        url -> {
          if (TelemetryConstants.METADATA_ZONE_URL.equals(url)) {
            return "projects/123/zones/europe-west9-a";
          }
          if (TelemetryConstants.METADATA_UNIVERSE_URL.equals(url)) {
            return "s3nsapis.fr";
          }
          return null;
        };

    CredentialFactory gceCredFactory =
        new CredentialFactory() {
          @Override
          public HttpRequestInitializer create() {
            return null;
          }

          @Override
          public GoogleCredentials getCredentials() {
            return ComputeEngineCredentials.create();
          }
        };

    // Default universe (googleapis.com) with GCE metadata reporting s3nsapis.fr must refuse export.
    TelemetryManager manager =
        new TelemetryManager(
            new ConnectorConfig.Builder().build(), gceCredFactory, "ua", "1.31.3", k -> null);
    try {
      manager.awaitInitialization(5000L);
      assertThat(clientCreated.get()).isFalse();
      assertThat(
              manager.getRecorder(
                  new CloudSqlInstanceName("my-proj:us-central1:my-inst"),
                  TelemetryConstants.ENGINE_POSTGRESQL))
          .isSameInstanceAs(NullMetricRecorder.INSTANCE);
    } finally {
      manager.shutdown();
    }

    // Fail-closed: metadataFetcherOverride returning null must return null, not googleapis.com.
    assertThat(TelemetryConstants.queryMetadataUniverseDomain(url -> null)).isNull();

    // Explicit universe domain on ComputeEngineCredentials is checked even if metadata matches.
    TelemetryManager.metadataFetcherOverride =
        url -> {
          if (TelemetryConstants.METADATA_ZONE_URL.equals(url)) {
            return "projects/123/zones/us-central1-a";
          }
          if (TelemetryConstants.METADATA_UNIVERSE_URL.equals(url)) {
            return "googleapis.com";
          }
          return null;
        };
    CredentialFactory explicitCrossUniverseGceCredFactory =
        new CredentialFactory() {
          @Override
          public HttpRequestInitializer create() {
            return null;
          }

          @Override
          public GoogleCredentials getCredentials() {
            return ComputeEngineCredentials.newBuilder().setUniverseDomain("s3nsapis.fr").build();
          }
        };
    TelemetryManager explicitMismatch =
        new TelemetryManager(
            new ConnectorConfig.Builder().build(),
            explicitCrossUniverseGceCredFactory,
            "ua",
            "1.31.3",
            k -> null);
    try {
      explicitMismatch.awaitInitialization(5000L);
      assertThat(clientCreated.get()).isFalse();
    } finally {
      explicitMismatch.shutdown();
    }

    // Non-ComputeEngine credentials on GCE must NOT be disabled if universe metadata probe fails.
    TelemetryManager.metadataFetcherOverride =
        url ->
            TelemetryConstants.METADATA_ZONE_URL.equals(url)
                ? "projects/123/zones/us-central1-a"
                : null;
    TelemetryManager keyFileOnGce =
        new TelemetryManager(
            new ConnectorConfig.Builder().build(),
            new StubCredentialFactory(),
            "ua",
            "1.31.3",
            k -> null);
    try {
      keyFileOnGce.awaitInitialization(5000L);
      assertThat(clientCreated.get()).isTrue();
    } finally {
      keyFileOnGce.shutdown();
    }
  }

  @Test
  public void testShutdownWaitsForPendingRecorderReplayBeforeFlushing() throws Exception {
    CountDownLatch initEntered = new CountDownLatch(1);
    CountDownLatch releaseInit = new CountDownLatch(1);
    TelemetryManager.metadataFetcherOverride = url -> null;
    TelemetryManager.clientFactoryOverride =
        (creds, universeDomain, quotaProject, userAgent) -> {
          initEntered.countDown();
          try {
            if (!releaseInit.await(5, TimeUnit.SECONDS)) {
              throw new IOException("Timed out waiting for releaseInit");
            }
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", ie);
          }
          return metricClient;
        };

    TelemetryManager manager =
        new TelemetryManager(
            new ConnectorConfig.Builder().build(),
            new StubCredentialFactory(),
            "ua",
            "1.31.3",
            k -> null);
    CloudSqlInstanceName instanceName = new CloudSqlInstanceName("my-proj:us-central1:my-inst");
    MetricAttributes failAttrs =
        MetricAttributes.failure(
            AuthType.PASSWORD,
            IpType.PUBLIC,
            TelemetryConstants.PART_CLIENT_TO_PROXY,
            TelemetryConstants.STATUS_AUTH_ERROR);

    MetricRecorder pending =
        manager.getRecorder(instanceName, TelemetryConstants.UNKNOWN_VALUE, false);
    pending.recordConnectLatencies(failAttrs, 5.0);
    pending.recordOpenConnectionCount(failAttrs);

    assertThat(initEntered.await(5, TimeUnit.SECONDS)).isTrue();
    // Release async init from another thread shortly after shutdown() begins so shutdown() must
    // block on initFuture (including PendingRecorder replay after initialized=true) before flush.
    executor.schedule(releaseInit::countDown, 25, TimeUnit.MILLISECONDS);
    manager.shutdown();

    List<TimeSeries> openCounts = new ArrayList<>();
    for (CreateTimeSeriesRequest req : fakeService.requests) {
      for (TimeSeries ts : req.getTimeSeriesList()) {
        if ((TelemetryConstants.METRIC_PREFIX + "/" + TelemetryConstants.OPEN_CONNECTION_COUNT)
            .equals(ts.getMetric().getType())) {
          openCounts.add(ts);
        }
      }
    }
    assertThat(openCounts).hasSize(1);
    assertThat(openCounts.get(0).getMetric().getLabelsMap()).containsEntry("status", "auth_error");
  }
}
