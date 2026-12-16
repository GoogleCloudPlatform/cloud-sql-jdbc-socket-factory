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

import com.google.api.gax.core.FixedCredentialsProvider;
import com.google.api.gax.grpc.InstantiatingGrpcChannelProvider;
import com.google.api.gax.rpc.FixedHeaderProvider;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.cloud.monitoring.v3.MetricServiceClient;
import com.google.cloud.monitoring.v3.MetricServiceSettings;
import com.google.cloud.sql.ConnectorConfig;
import com.google.cloud.sql.CredentialFactory;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongUpDownCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.metrics.Aggregation;
import io.opentelemetry.sdk.metrics.ExplicitBucketHistogramOptions;
import io.opentelemetry.sdk.metrics.InstrumentSelector;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.View;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns built-in metrics lifecycle for one {@link Connector}: default-on/universe gating, lazy
 * shared {@link MetricServiceClient}, per-project OTel {@link SdkMeterProvider} running on the
 * connector's shared {@link ScheduledExecutorService}, per-instance recorders, abandoned-socket
 * {@link InstrumentedSocket.Tracker}, and bounded shutdown flush.
 */
final class TelemetryManager {
  private static final Logger logger = LoggerFactory.getLogger(TelemetryManager.class);

  /** Test hook allowing unit tests to inject or disable Monitoring client creation. */
  @FunctionalInterface
  interface ClientFactory {
    MetricServiceClient create(
        GoogleCredentials credentials, String universeDomain, String quotaProject, String userAgent)
        throws IOException;
  }

  static volatile ClientFactory clientFactoryOverride = null;
  static volatile Function<String, String> metadataFetcherOverride = null;

  private final ConnectorConfig config;
  private final CredentialFactory credentialFactory;
  private final ScheduledExecutorService executor;
  private final String userAgent;
  private final String connectorVersion;
  private final boolean enabled;
  private final String effectiveUniverseDomain;
  private final String applicationName;

  private final InstrumentedSocket.Tracker socketTracker = new InstrumentedSocket.Tracker();
  private final ConcurrentHashMap<String, ProjectProvider> providers = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, MetricRecorder> recorders = new ConcurrentHashMap<>();

  private final Object initLock = new Object();
  private volatile boolean initialized = false;
  private volatile boolean closed = false;
  private volatile MetricServiceClient monitoringClient;
  private volatile ScheduledFuture<?> reaperFuture;
  private String clientUid = "";
  private String clientRegion = TelemetryConstants.UNKNOWN_VALUE;
  private String computePlatform = TelemetryConstants.UNKNOWN_VALUE;
  private String principal = "";

  TelemetryManager(
      ConnectorConfig config,
      CredentialFactory credentialFactory,
      ScheduledExecutorService executor,
      String userAgent,
      String connectorVersion) {
    this(config, credentialFactory, executor, userAgent, connectorVersion, System::getenv);
  }

  TelemetryManager(
      ConnectorConfig config,
      CredentialFactory credentialFactory,
      ScheduledExecutorService executor,
      String userAgent,
      String connectorVersion,
      Function<String, String> envGetter) {
    this.config = config;
    this.credentialFactory = credentialFactory;
    this.executor = executor;
    this.userAgent = userAgent == null ? "" : userAgent;
    this.connectorVersion =
        connectorVersion == null || connectorVersion.isEmpty() ? "unknown" : connectorVersion;
    this.applicationName = config.getApplicationName() == null ? "" : config.getApplicationName();

    String ud = config.getUniverseDomain();
    if (ud == null || ud.trim().isEmpty()) {
      ud = envGetter.apply("GOOGLE_CLOUD_UNIVERSE_DOMAIN");
    }
    this.effectiveUniverseDomain =
        (ud == null || ud.trim().isEmpty())
            ? TelemetryConstants.DEFAULT_UNIVERSE_DOMAIN
            : ud.trim();

    if (config.getEnableBuiltInMetrics() != null) {
      this.enabled = config.getEnableBuiltInMetrics();
    } else if (!TelemetryConstants.DEFAULT_UNIVERSE_DOMAIN.equals(effectiveUniverseDomain)) {
      logger.debug(
          "built-in metrics are off by default in universe '{}'; set"
              + " cloudSqlEnableBuiltInMetrics=true to enable them",
          effectiveUniverseDomain);
      this.enabled = false;
    } else if (config.getAdminRootUrl() != null
        && !TelemetryConstants.isDefaultUniverseEndpoint(config.getAdminRootUrl())) {
      logger.debug(
          "built-in metrics are off by default for custom admin API endpoint '{}'; set"
              + " cloudSqlEnableBuiltInMetrics=true to enable them",
          config.getAdminRootUrl());
      this.enabled = false;
    } else {
      this.enabled = true;
    }
  }

  boolean isEnabled() {
    return enabled;
  }

  InstrumentedSocket.Tracker getSocketTracker() {
    return socketTracker;
  }

  MetricRecorder getRecorder(CloudSqlInstanceName instanceName, String databaseEngineType) {
    if (!enabled || closed || instanceName == null) {
      return NullMetricRecorder.INSTANCE;
    }
    String key =
        instanceName.getProjectId()
            + ":"
            + instanceName.getRegionId()
            + ":"
            + instanceName.getInstanceId();
    MetricRecorder existing = recorders.get(key);
    if (existing != null) {
      if (databaseEngineType != null
          && !databaseEngineType.isEmpty()
          && !TelemetryConstants.UNKNOWN_VALUE.equals(databaseEngineType)) {
        existing.setDatabaseEngine(databaseEngineType);
      }
      return existing;
    }

    ensureInitialized();
    MetricServiceClient client = this.monitoringClient;
    if (client == null || closed) {
      return NullMetricRecorder.INSTANCE;
    }

    ProjectProvider provider =
        providers.computeIfAbsent(
            instanceName.getProjectId(),
            projectId ->
                new ProjectProvider(
                    projectId,
                    client,
                    executor,
                    clientUid,
                    applicationName,
                    clientRegion,
                    computePlatform,
                    connectorVersion,
                    principal,
                    TelemetryConstants.DEFAULT_EXPORT_INTERVAL_MS));
    MetricRecorder created =
        recorders.computeIfAbsent(
            key,
            k ->
                provider.createRecorder(
                    instanceName.getProjectId(),
                    instanceName.getRegionId(),
                    instanceName.getInstanceId(),
                    databaseEngineType));
    if (databaseEngineType != null
        && !databaseEngineType.isEmpty()
        && !TelemetryConstants.UNKNOWN_VALUE.equals(databaseEngineType)) {
      created.setDatabaseEngine(databaseEngineType);
    }
    return created;
  }

  void setRecorderForTests(CloudSqlInstanceName instanceName, MetricRecorder recorder) {
    String key =
        instanceName.getProjectId()
            + ":"
            + instanceName.getRegionId()
            + ":"
            + instanceName.getInstanceId();
    recorders.put(key, recorder);
  }

  private void ensureInitialized() {
    if (initialized || !enabled || closed) {
      return;
    }
    synchronized (initLock) {
      if (initialized || !enabled || closed) {
        return;
      }
      initialized = true;
      try {
        this.clientUid = UUID.randomUUID().toString();
        GoogleCredentials creds = credentialFactory.getCredentials();
        ClientFactory factory = clientFactoryOverride;
        if (factory != null) {
          this.monitoringClient =
              factory.create(
                  creds, effectiveUniverseDomain, config.getAdminQuotaProject(), userAgent);
        } else {
          this.monitoringClient = createDefaultMonitoringClient(creds);
        }

        if (this.monitoringClient != null) {
          Function<String, String> metaFetcher =
              metadataFetcherOverride != null
                  ? metadataFetcherOverride
                  : TelemetryConstants::queryMetadata;
          String zoneText = metaFetcher.apply(TelemetryConstants.METADATA_ZONE_URL);
          this.clientRegion = TelemetryConstants.parseClientRegionFromZone(zoneText);
          if (config.getComputePlatform() != null) {
            this.computePlatform = config.getComputePlatform().getValue();
          } else {
            this.computePlatform =
                TelemetryConstants.detectComputePlatform(System::getenv, zoneText != null);
          }
          this.principal = TelemetryConstants.detectPrincipal(creds, metaFetcher);

          if (!executor.isShutdown()) {
            this.reaperFuture =
                executor.scheduleAtFixedRate(
                    socketTracker::tick,
                    InstrumentedSocket.Tracker.REAP_INTERVAL_MILLIS,
                    InstrumentedSocket.Tracker.REAP_INTERVAL_MILLIS,
                    TimeUnit.MILLISECONDS);
          }
        }
      } catch (Throwable err) {
        logger.debug("Built-in metrics exporter failed to initialize: {}", err.toString());
        this.monitoringClient = null;
      }
    }
  }

  private MetricServiceClient createDefaultMonitoringClient(GoogleCredentials creds)
      throws IOException {
    MetricServiceSettings.Builder settings =
        MetricServiceSettings.newBuilder()
            .setCredentialsProvider(FixedCredentialsProvider.create(creds))
            .setUniverseDomain(effectiveUniverseDomain);
    if (config.getAdminQuotaProject() != null && !config.getAdminQuotaProject().isEmpty()) {
      settings.setQuotaProjectId(config.getAdminQuotaProject());
    }
    InstantiatingGrpcChannelProvider.Builder transport =
        MetricServiceSettings.defaultGrpcTransportProviderBuilder()
            .setMaxInboundMetadataSize(TelemetryConstants.MAX_INBOUND_METADATA_SIZE);
    if (!userAgent.isEmpty()) {
      transport.setHeaderProvider(
          FixedHeaderProvider.create(Collections.singletonMap("user-agent", userAgent)));
    }
    settings.setTransportChannelProvider(transport.build());
    return MetricServiceClient.create(settings.build());
  }

  void shutdown() {
    if (closed) {
      return;
    }
    closed = true;
    ScheduledFuture<?> reaper = this.reaperFuture;
    this.reaperFuture = null;
    if (reaper != null) {
      reaper.cancel(false);
    }
    socketTracker.tick();

    List<ProjectProvider> active = new ArrayList<>(providers.values());
    providers.clear();
    recorders.clear();

    if (!active.isEmpty()) {
      List<CompletableResultCode> results = new ArrayList<>(active.size());
      for (ProjectProvider p : active) {
        results.add(p.shutdown());
      }
      CompletableResultCode all = CompletableResultCode.ofAll(results);
      all.join(TelemetryConstants.SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    MetricServiceClient client = this.monitoringClient;
    this.monitoringClient = null;
    if (client != null) {
      try {
        client.close();
      } catch (Exception err) {
        logger.debug("Monitoring client failed to close cleanly: {}", err.toString());
      }
    }
  }

  /** Owns one OTel SdkMeterProvider per GCP project, scheduled on the shared executor. */
  static final class ProjectProvider {
    private static final AttributeKey<String> ATTR_RESOURCE_CONTAINER =
        AttributeKey.stringKey(TelemetryConstants.RESOURCE_CONTAINER);
    private static final AttributeKey<String> ATTR_RESOURCE_ID =
        AttributeKey.stringKey(TelemetryConstants.RESOURCE_ID);
    private static final AttributeKey<String> ATTR_CLIENT_UID =
        AttributeKey.stringKey(TelemetryConstants.CLIENT_UID);
    private static final AttributeKey<String> ATTR_APPLICATION_NAME =
        AttributeKey.stringKey(TelemetryConstants.APPLICATION_NAME);
    private static final AttributeKey<String> ATTR_REGION =
        AttributeKey.stringKey(TelemetryConstants.REGION);
    private static final AttributeKey<String> ATTR_CLIENT_REGION =
        AttributeKey.stringKey(TelemetryConstants.CLIENT_REGION);
    private static final AttributeKey<String> ATTR_COMPUTE_PLATFORM =
        AttributeKey.stringKey(TelemetryConstants.COMPUTE_PLATFORM);
    private static final AttributeKey<String> ATTR_CONNECTOR_TYPE =
        AttributeKey.stringKey(TelemetryConstants.CONNECTOR_TYPE);
    private static final AttributeKey<String> ATTR_CONNECTOR_VERSION =
        AttributeKey.stringKey(TelemetryConstants.CONNECTOR_VERSION);
    private static final AttributeKey<String> ATTR_DATABASE_ENGINE_TYPE =
        AttributeKey.stringKey(TelemetryConstants.DATABASE_ENGINE_TYPE);

    private static final AttributeKey<String> ATTR_AUTH_TYPE =
        AttributeKey.stringKey(TelemetryConstants.INSTANCE_AUTH_TYPE);
    private static final AttributeKey<String> ATTR_IP_TYPE =
        AttributeKey.stringKey(TelemetryConstants.INSTANCE_IP_TYPE);
    private static final AttributeKey<String> ATTR_CONNECTION_PART =
        AttributeKey.stringKey(TelemetryConstants.CONNECTION_PART);
    private static final AttributeKey<String> ATTR_STATUS =
        AttributeKey.stringKey(TelemetryConstants.STATUS);

    private final SdkMeterProvider meterProvider;
    private final LongCounter openConnectionCount;
    private final DoubleHistogram connectLatencies;
    private final LongUpDownCounter openConnections;
    private final LongCounter closedConnectionCount;
    private final DoubleHistogram connectionDurations;
    private final String clientUid;
    private final String applicationName;
    private final String clientRegion;
    private final String computePlatform;
    private final String connectorVersion;
    private final AtomicBoolean shutDown = new AtomicBoolean(false);

    ProjectProvider(
        String projectId,
        MetricServiceClient client,
        ScheduledExecutorService executor,
        String clientUid,
        String applicationName,
        String clientRegion,
        String computePlatform,
        String connectorVersion,
        String principal,
        long exportIntervalMs) {
      this.clientUid = clientUid;
      this.applicationName = applicationName;
      this.clientRegion = clientRegion;
      this.computePlatform = computePlatform;
      this.connectorVersion = connectorVersion;

      ServiceTimeSeriesExporter exporter =
          new ServiceTimeSeriesExporter(projectId, client, principal);
      PeriodicMetricReader reader =
          PeriodicMetricReader.builder(exporter)
              .setExecutor(executor)
              .setInterval(exportIntervalMs, TimeUnit.MILLISECONDS)
              .build();

      // Explicit isolated Resource so OTEL_SERVICE_NAME / OTEL_RESOURCE_ATTRIBUTES never leak.
      Resource resource =
          Resource.create(
              Attributes.of(
                  AttributeKey.stringKey(TelemetryConstants.RESOURCE_TYPE_KEY),
                  TelemetryConstants.MONITORED_RESOURCE));

      this.meterProvider =
          SdkMeterProvider.builder()
              .setResource(resource)
              .registerMetricReader(reader)
              .registerView(
                  InstrumentSelector.builder()
                      .setName(TelemetryConstants.CONNECT_LATENCIES)
                      .build(),
                  View.builder()
                      .setAggregation(
                          Aggregation.explicitBucketHistogram(
                              ExplicitBucketHistogramOptions.builder()
                                  .setBucketBoundaries(
                                      TelemetryConstants.CONNECT_LATENCY_BUCKETS_MS)
                                  .build()))
                      .build())
              .registerView(
                  InstrumentSelector.builder()
                      .setName(TelemetryConstants.CONNECTION_DURATIONS)
                      .build(),
                  View.builder()
                      .setAggregation(
                          Aggregation.explicitBucketHistogram(
                              ExplicitBucketHistogramOptions.builder()
                                  .setBucketBoundaries(
                                      TelemetryConstants.CONNECTION_DURATION_BUCKETS_S)
                                  .build()))
                      .build())
              .build();

      Meter meter =
          meterProvider
              .meterBuilder(TelemetryConstants.METER_NAME)
              .setInstrumentationVersion(connectorVersion)
              .build();
      this.openConnectionCount =
          meter
              .counterBuilder(TelemetryConstants.OPEN_CONNECTION_COUNT)
              .setUnit(TelemetryConstants.UNIT_COUNT)
              .build();
      this.connectLatencies =
          meter
              .histogramBuilder(TelemetryConstants.CONNECT_LATENCIES)
              .setUnit(TelemetryConstants.UNIT_MS)
              .build();
      this.openConnections =
          meter
              .upDownCounterBuilder(TelemetryConstants.OPEN_CONNECTIONS)
              .setUnit(TelemetryConstants.UNIT_COUNT)
              .build();
      this.closedConnectionCount =
          meter
              .counterBuilder(TelemetryConstants.CLOSED_CONNECTION_COUNT)
              .setUnit(TelemetryConstants.UNIT_COUNT)
              .build();
      this.connectionDurations =
          meter
              .histogramBuilder(TelemetryConstants.CONNECTION_DURATIONS)
              .setUnit(TelemetryConstants.UNIT_SECONDS)
              .build();
    }

    MetricRecorder createRecorder(
        String projectId, String region, String instanceId, String databaseEngineType) {
      return new InstanceRecorder(projectId, region, instanceId, databaseEngineType);
    }

    CompletableResultCode shutdown() {
      if (!shutDown.compareAndSet(false, true)) {
        return CompletableResultCode.ofSuccess();
      }
      return meterProvider.shutdown();
    }

    private final class InstanceRecorder implements MetricRecorder {
      private final String projectId;
      private final String resourceId;
      private final String region;
      private volatile String databaseEngine;
      private final AtomicBoolean errorLogged = new AtomicBoolean(false);

      InstanceRecorder(
          String projectId, String region, String instanceId, String databaseEngineType) {
        this.projectId = projectId;
        this.resourceId = projectId + ":" + instanceId;
        this.region = region;
        this.databaseEngine =
            (databaseEngineType == null || databaseEngineType.isEmpty())
                ? TelemetryConstants.UNKNOWN_VALUE
                : databaseEngineType;
      }

      @Override
      public void setDatabaseEngine(String databaseEngineType) {
        if (databaseEngineType != null
            && !databaseEngineType.isEmpty()
            && !TelemetryConstants.UNKNOWN_VALUE.equals(databaseEngineType)) {
          this.databaseEngine = databaseEngineType;
        }
      }

      @Override
      public String getDatabaseEngine() {
        return databaseEngine;
      }

      private AttributesBuilder baseAttributes(MetricAttributes attrs) {
        return Attributes.builder()
            .put(ATTR_RESOURCE_CONTAINER, projectId)
            .put(ATTR_RESOURCE_ID, resourceId)
            .put(ATTR_CLIENT_UID, clientUid)
            .put(ATTR_APPLICATION_NAME, applicationName)
            .put(ATTR_REGION, region)
            .put(ATTR_CLIENT_REGION, clientRegion)
            .put(ATTR_COMPUTE_PLATFORM, computePlatform)
            .put(ATTR_CONNECTOR_TYPE, TelemetryConstants.CONNECTOR_TYPE_JAVA)
            .put(ATTR_CONNECTOR_VERSION, connectorVersion)
            .put(ATTR_DATABASE_ENGINE_TYPE, databaseEngine)
            .put(ATTR_AUTH_TYPE, TelemetryConstants.authTypeValue(attrs.getAuthType()))
            .put(ATTR_IP_TYPE, TelemetryConstants.ipTypeValue(attrs.getIpType()));
      }

      private void safeRecord(String op, Runnable fn) {
        try {
          fn.run();
        } catch (Throwable err) {
          if (errorLogged.compareAndSet(false, true)) {
            logger.debug("Built-in metrics error in {}: {}", op, err.toString());
          }
        }
      }

      @Override
      public void recordOpenConnection(MetricAttributes attrs) {
        safeRecord(
            "recordOpenConnection", () -> openConnections.add(1L, baseAttributes(attrs).build()));
      }

      @Override
      public void recordClosedConnection(MetricAttributes attrs) {
        safeRecord(
            "recordClosedConnection",
            () -> openConnections.add(-1L, baseAttributes(attrs).build()));
      }

      @Override
      public void recordClosedConnectionCount(MetricAttributes attrs) {
        safeRecord(
            "recordClosedConnectionCount",
            () ->
                closedConnectionCount.add(
                    1L, baseAttributes(attrs).put(ATTR_STATUS, attrs.getDialStatus()).build()));
      }

      @Override
      public void recordConnectLatencies(MetricAttributes attrs, double latencyMs) {
        safeRecord(
            "recordConnectLatencies",
            () -> connectLatencies.record(Math.max(0.0, latencyMs), baseAttributes(attrs).build()));
      }

      @Override
      public void recordConnectionDuration(MetricAttributes attrs, double durationSec) {
        safeRecord(
            "recordConnectionDuration",
            () ->
                connectionDurations.record(
                    Math.max(0.0, durationSec), baseAttributes(attrs).build()));
      }

      @Override
      public void recordOpenConnectionCount(MetricAttributes attrs) {
        safeRecord(
            "recordOpenConnectionCount",
            () ->
                openConnectionCount.add(
                    1L,
                    baseAttributes(attrs)
                        .put(ATTR_CONNECTION_PART, attrs.getConnectionPart())
                        .put(ATTR_STATUS, attrs.getAttemptStatus())
                        .build()));
      }
    }
  }
}
